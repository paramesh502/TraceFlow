package com.traceflow;

import com.sun.jdi.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Turns JDI {@link Value} mirrors into the JSON-ready model the frontend
 * renders, and builds a per-step heap of objects keyed by their JDI unique id.
 *
 * Value model:
 *   primitive/string -> {"kind":"prim","type":...,"value":...}
 *   reference        -> {"kind":"ref","id":<long>}
 * Heap entries (heap[id]):
 *   array  -> {"kind":"array","type":...,"elements":[value,...]}
 *   map    -> {"kind":"map","type":...,"entries":[[key,value],...]}
 *   list   -> {"kind":"list","type":...,"elements":[value,...]}
 *   set    -> {"kind":"set","type":...,"elements":[value,...]}
 *   object -> {"kind":"object","type":...,"fields":{name:value,...}}
 *
 * Collections are read *structurally* (via their internal fields) rather than by
 * invoking methods on the target VM — method invocation resumes the debuggee
 * thread and invalidates stack frames, which would make stepping fragile. The
 * private field names used here were checked on JDK 21 and 25. If they ever change,
 * the collection shows as an object without fields and tracing continues.
 */
final class Serializer {

    private static final int MAX_ELEMENTS = 200;     // per array/collection
    private static final int MAX_FIELDS = 40;        // per object
    private static final int MAX_HEAP_OBJECTS = 4000; // per step, safety bound
    private static final int MAX_STEP_VALUES = 100_000; // per step, safety bound
    private static final int MAX_STRING = 200;

    /** Fresh per step: id -> serialized object map. */
    private final Map<Long, Map<String, Object>> heap = new LinkedHashMap<>();

    private int values = 0;

    /** Heap with long keys converted to strings, ready for JSON emission. */
    Map<String, Object> heapForJson() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<String, Object>> e : heap.entrySet()) {
            out.put(Long.toString(e.getKey()), e.getValue());
        }
        return out;
    }

    /** Serialize a value, registering any referenced objects into the heap. */
    Map<String, Object> value(Value v) {
        values++;
        if (v == null) return prim("null", null);
        if (v instanceof BooleanValue b) return prim("boolean", b.value());
        if (v instanceof ByteValue b) return prim("byte", (int) b.value());
        if (v instanceof ShortValue s) return prim("short", (int) s.value());
        if (v instanceof IntegerValue i) return prim("int", i.value());
        if (v instanceof LongValue l) return prim("long", l.value());
        if (v instanceof FloatValue f) return prim("float", (double) f.value());
        if (v instanceof DoubleValue d) return prim("double", d.value());
        if (v instanceof CharValue c) return prim("char", String.valueOf(c.value()));
        if (v instanceof StringReference s) {
            return immutable(s, () -> prim("String", cap(s.value())));
        }
        if (v instanceof ArrayReference a) return refTo(a);
        if (v instanceof ObjectReference o) {
            // Unwrap boxed primitives (Integer, Double, ...) so they render
            // inline as their value rather than as wrapper objects.
            if (isBoxed(o.referenceType().name())) {
                return immutable(o, () -> value(getField(o, "value")));
            }
            if (shapeOf(o.referenceType()) == Shape.ENUM) return immutable(o, () -> enumConstant(o));
            return refTo(o);
        }
        return prim("?", v.toString());
    }

    /**
     * Strings, boxed values and enum constants never change, so read each only once
     * per trace: every read is a round trip to the traced JVM.
     */
    private static final Map<ObjectReference, Map<String, Object>> IMMUTABLES = new HashMap<>();
    private static final int MAX_CACHED = 50_000;

    private static Map<String, Object> immutable(ObjectReference obj, Supplier<Map<String, Object>> read) {
        Map<String, Object> cached = IMMUTABLES.get(obj);
        if (cached == null) {
            cached = read.get();
            if (IMMUTABLES.size() < MAX_CACHED) IMMUTABLES.put(obj, cached);
        }
        return cached;
    }

    private Map<String, Object> refTo(ObjectReference obj) {
        long id = obj.uniqueID();
        if (!heap.containsKey(id) && heap.size() < MAX_HEAP_OBJECTS && values < MAX_STEP_VALUES) {
            ensure(obj, id);
        }
        Map<String, Object> ref = new LinkedHashMap<>(4); // sized to fit: created in bulk
        ref.put("kind", "ref");
        ref.put("id", id);
        return ref;
    }

    private void ensure(ObjectReference obj, long id) {
        // Insert an empty placeholder first so cyclic structures terminate.
        Map<String, Object> node = new LinkedHashMap<>();
        heap.put(id, node);

        if (obj instanceof ArrayReference arr) {
            fillArray(arr, node);
            return;
        }
        ReferenceType rt = obj.referenceType();
        String simple = simpleName(rt.name());
        if (simple.matches(".*\\.\\d+") && rt instanceof ClassType anonymous
                && !anonymous.superclass().name().equals("java.lang.Object")) {
            simple = simpleName(anonymous.superclass().name()); // e.g. new LinkedHashMap<>() {...}
        }
        Shape shape = shapeOf(rt);
        try {
            switch (shape) {
                case HASH_MAP, LINKED_MAP, TREE_MAP, MAP_1, MAP_N -> fillMap(obj, shape, node, simple);
                case SET, TREE_SET, SET_12, SET_N -> fillElements("set", setElements(obj, shape), node, simple);
                case ARRAY_LIST, VECTOR, PRIORITY_QUEUE, LINKED_LIST, ARRAY_DEQUE, LIST_12, LIST_N, AS_LIST ->
                        fillElements("list", listElements(obj, shape), node, simple);
                case STRING_BUILDER -> {
                    node.put("kind", "prim");
                    node.put("type", simple);
                    node.put("value", builderText(obj));
                }
                case MAP_ENTRY -> {
                    node.put("kind", "object");
                    node.put("type", "Map.Entry");
                    Map<String, Object> fields = new LinkedHashMap<>();
                    fields.put("key", value(getField(obj, "key")));
                    fields.put("value", value(getField(obj, "value")));
                    node.put("fields", fields);
                }
                case THROWABLE -> fillThrowable(obj, rt, node, simple);
                case OPAQUE -> {
                    node.put("kind", "object");
                    node.put("type", simple.contains("..Lambda") ? "lambda" : simple);
                    node.put("fields", Map.of());
                }
                case ENUM, OBJECT -> fillObject(obj, rt, node, simple);
            }
        } catch (ClassCastException | NullPointerException | IllegalArgumentException e) {
            // A JDK whose collection internals differ from the ones known here.
            node.clear();
            node.put("kind", "object");
            node.put("type", simple);
            node.put("fields", Map.of());
        }
    }

    private void fillArray(ArrayReference arr, Map<String, Object> node) {
        node.put("kind", "array");
        node.put("type", simpleName(arr.referenceType().name()));
        int len = arr.length();
        node.put("length", len);
        List<Object> els = new ArrayList<>();
        int n = Math.min(len, MAX_ELEMENTS);
        List<Value> values = n > 0 ? arr.getValues(0, n) : List.of();
        for (Value el : values) els.add(value(el));
        node.put("elements", els);
        node.put("truncated", len > n);
    }

    private void fillObject(ObjectReference obj, ReferenceType rt, Map<String, Object> node, String simple) {
        node.put("kind", "object");
        node.put("type", simple);
        List<Field> shown = rt.allFields().stream().filter(f -> !f.isStatic()).limit(MAX_FIELDS).toList();
        Map<Field, Value> values = shown.isEmpty() ? Map.of() : obj.getValues(shown);
        Map<String, Object> fields = new LinkedHashMap<>();
        for (Field f : shown) fields.put(f.name(), value(values.get(f)));
        node.put("fields", fields);
    }

    /** Message plus any fields the user's own exception class adds; no JVM internals. */
    private void fillThrowable(ObjectReference obj, ReferenceType rt, Map<String, Object> node, String simple) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("message", value(getField(obj, "detailMessage")));
        for (Field f : rt.allFields()) {
            if (!f.isStatic() && !f.declaringType().name().startsWith("java.")) {
                fields.put(f.name(), value(obj.getValue(f)));
            }
        }
        node.put("kind", "object");
        node.put("type", simple);
        node.put("fields", fields);
    }

    // ---- Structural reads of java.util collections ----

    /** How a class is displayed, decided by its nearest known JDK ancestor. */
    private enum Shape {
        HASH_MAP, LINKED_MAP, TREE_MAP, MAP_1, MAP_N,
        SET, TREE_SET, SET_12, SET_N,
        ARRAY_LIST, VECTOR, PRIORITY_QUEUE, LINKED_LIST, ARRAY_DEQUE, LIST_12, LIST_N, AS_LIST,
        STRING_BUILDER, MAP_ENTRY, THROWABLE, ENUM, OPAQUE, OBJECT
    }

    /** Shared across steps: a class's shape never changes. */
    private static final Map<ReferenceType, Shape> SHAPES = new HashMap<>();

    private static Shape shapeOf(ReferenceType rt) {
        return SHAPES.computeIfAbsent(rt, t -> {
            if (t.name().contains("$$Lambda")) return Shape.OPAQUE;
            for (ClassType c = t instanceof ClassType ct ? ct : null; c != null; c = c.superclass()) {
                Shape known = knownShape(c.name());
                if (known != null) return known;
            }
            return Shape.OBJECT;
        });
    }

    private static Shape knownShape(String name) {
        return switch (name) {
            case "java.util.HashMap" -> Shape.HASH_MAP;
            case "java.util.LinkedHashMap" -> Shape.LINKED_MAP;
            case "java.util.TreeMap" -> Shape.TREE_MAP;
            case "java.util.ImmutableCollections$Map1" -> Shape.MAP_1;
            case "java.util.ImmutableCollections$MapN", "java.util.Collections$EmptyMap" -> Shape.MAP_N;
            case "java.util.HashSet" -> Shape.SET; // and LinkedHashSet
            case "java.util.TreeSet" -> Shape.TREE_SET;
            case "java.util.ImmutableCollections$Set12" -> Shape.SET_12;
            case "java.util.ImmutableCollections$SetN", "java.util.Collections$EmptySet" -> Shape.SET_N;
            case "java.util.ArrayList" -> Shape.ARRAY_LIST;
            case "java.util.Vector" -> Shape.VECTOR; // and Stack
            case "java.util.PriorityQueue" -> Shape.PRIORITY_QUEUE;
            case "java.util.LinkedList" -> Shape.LINKED_LIST;
            case "java.util.ArrayDeque" -> Shape.ARRAY_DEQUE;
            case "java.util.ImmutableCollections$List12" -> Shape.LIST_12;
            case "java.util.ImmutableCollections$ListN", "java.util.Collections$EmptyList" -> Shape.LIST_N;
            case "java.util.Arrays$ArrayList" -> Shape.AS_LIST;
            case "java.lang.StringBuilder", "java.lang.StringBuffer" -> Shape.STRING_BUILDER;
            case "java.util.HashMap$Node", "java.util.TreeMap$Entry", "java.util.KeyValueHolder",
                 "java.util.AbstractMap$SimpleEntry", "java.util.AbstractMap$SimpleImmutableEntry" -> Shape.MAP_ENTRY;
            case "java.lang.Throwable" -> Shape.THROWABLE;
            case "java.lang.Enum" -> Shape.ENUM;
            case "java.util.Scanner", "java.util.Random", "java.lang.Thread", "java.lang.Class" -> Shape.OPAQUE;
            default -> name.startsWith("java.io.") || name.startsWith("java.util.stream.")
                    || name.startsWith("java.util.regex.") ? Shape.OPAQUE : null;
        };
    }

    private void fillMap(ObjectReference obj, Shape shape, Map<String, Object> node, String simple) {
        List<Object> entries = new ArrayList<>();
        for (Value[] e : mapEntries(obj, shape)) entries.add(List.of(value(e[0]), value(e[1])));
        node.put("kind", "map");
        node.put("type", displayName(simple, "Map"));
        node.put("entries", entries);
    }

    private void fillElements(String kind, List<Value> elements, Map<String, Object> node, String simple) {
        List<Object> els = new ArrayList<>();
        for (Value v : elements) els.add(value(v));
        node.put("kind", kind);
        node.put("type", displayName(simple, kind.equals("set") ? "Set" : "List"));
        node.put("elements", els);
    }

    /** List.of() and friends have internal class names; show the interface instead. */
    private static String displayName(String simple, String iface) {
        return simple.startsWith("ImmutableCollections.") || simple.startsWith("Collections.")
                || simple.equals("Arrays.ArrayList") ? iface : simple;
    }

    /** Arrays starting with {key, value}, in iteration order, up to MAX_ELEMENTS. */
    private static List<Value[]> mapEntries(ObjectReference map, Shape shape) {
        List<Value[]> out = new ArrayList<>();
        switch (shape) {
            case HASH_MAP -> {
                ArrayReference table = (ArrayReference) getField(map, "table");
                if (table == null) break;
                for (Value bucket : table.getValues()) {
                    addChain(out, (ObjectReference) bucket, "next");
                }
            }
            case LINKED_MAP -> addChain(out, (ObjectReference) getField(map, "head"), "after");
            case TREE_MAP -> {
                Deque<Value[]> path = new ArrayDeque<>();
                ObjectReference n = (ObjectReference) getField(map, "root");
                while ((n != null || !path.isEmpty()) && out.size() < MAX_ELEMENTS) {
                    while (n != null) {
                        Value[] node = getFields(n, "key", "value", "left", "right");
                        path.push(node);
                        n = (ObjectReference) node[2];
                    }
                    Value[] node = path.pop();
                    out.add(node);
                    n = (ObjectReference) node[3];
                }
            }
            case MAP_1 -> out.add(new Value[] {getField(map, "k0"), getField(map, "v0")});
            case MAP_N -> {
                List<Value> table = arrayValues(map, "table", Integer.MAX_VALUE);
                for (int i = 0; i + 1 < table.size() && out.size() < MAX_ELEMENTS; i += 2) {
                    if (table.get(i) != null) out.add(new Value[] {table.get(i), table.get(i + 1)});
                }
            }
            default -> throw new IllegalArgumentException("not a map: " + shape);
        }
        return out;
    }

    private static void addChain(List<Value[]> out, ObjectReference first, String nextField) {
        for (ObjectReference n = first; n != null && out.size() < MAX_ELEMENTS; ) {
            Value[] node = getFields(n, "key", "value", nextField);
            out.add(node);
            n = (ObjectReference) node[2];
        }
    }

    private static List<Value> setElements(ObjectReference set, Shape shape) {
        return switch (shape) {
            case SET_12 -> pair(set);
            case SET_N -> arrayValues(set, "elements", Integer.MAX_VALUE).stream()
                    .filter(v -> v != null).limit(MAX_ELEMENTS).toList();
            default -> {
                // HashSet and TreeSet keep their members as the keys of a map.
                ObjectReference map = (ObjectReference) getField(set, shape == Shape.TREE_SET ? "m" : "map");
                List<Value> keys = new ArrayList<>();
                for (Value[] e : mapEntries(map, shapeOf(map.referenceType()))) keys.add(e[0]);
                yield keys;
            }
        };
    }

    private static List<Value> listElements(ObjectReference list, Shape shape) {
        return switch (shape) {
            case ARRAY_LIST -> arrayValues(list, "elementData", intField(list, "size"));
            case VECTOR -> arrayValues(list, "elementData", intField(list, "elementCount"));
            case PRIORITY_QUEUE -> arrayValues(list, "queue", intField(list, "size"));
            case LIST_N -> arrayValues(list, "elements", MAX_ELEMENTS);
            case AS_LIST -> arrayValues(list, "a", MAX_ELEMENTS);
            case LIST_12 -> pair(list);
            case LINKED_LIST -> {
                List<Value> out = new ArrayList<>();
                ObjectReference n = (ObjectReference) getField(list, "first");
                while (n != null && out.size() < MAX_ELEMENTS) {
                    Value[] node = getFields(n, "item", "next");
                    out.add(node[0]);
                    n = (ObjectReference) node[1];
                }
                yield out;
            }
            case ARRAY_DEQUE -> {
                // Circular buffer: elements run from head to tail, wrapping around.
                List<Value> ring = arrayValues(list, "elements", Integer.MAX_VALUE);
                int tail = intField(list, "tail");
                List<Value> out = new ArrayList<>();
                for (int i = intField(list, "head"); i != tail && out.size() < MAX_ELEMENTS; i = (i + 1) % ring.size()) {
                    out.add(ring.get(i));
                }
                yield out;
            }
            default -> throw new IllegalArgumentException("not a list: " + shape);
        };
    }

    /** List.of/Set.of with one or two elements; a plain Object marks "no second element". */
    private static List<Value> pair(ObjectReference obj) {
        List<Value> out = new ArrayList<>();
        out.add(getField(obj, "e0"));
        Value second = getField(obj, "e1");
        if (second != null && !second.type().name().equals("java.lang.Object")) out.add(second);
        return out;
    }

    private static String builderText(ObjectReference builder) {
        boolean latin1 = ((ByteValue) getField(builder, "coder")).value() == 0;
        int count = intField(builder, "count");
        int shown = Math.min(count, MAX_STRING);
        ArrayReference bytes = (ArrayReference) getField(builder, "value");
        List<Value> raw = shown == 0 ? List.of() : bytes.getValues(0, latin1 ? shown : shown * 2);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            // UTF-16 data is in the machine's byte order; x86 and ARM are little-endian.
            text.append((char) (latin1 ? byteAt(raw, i) : byteAt(raw, 2 * i) | byteAt(raw, 2 * i + 1) << 8));
        }
        return count > shown ? text + "…" : text.toString();
    }

    private static int byteAt(List<Value> bytes, int i) {
        return ((ByteValue) bytes.get(i)).value() & 0xFF;
    }

    // ---- helpers ----

    private static Value getField(ObjectReference obj, String name) {
        Field f = obj.referenceType().fieldByName(name);
        return f == null ? null : obj.getValue(f);
    }

    /** Several fields in one round trip to the traced JVM. */
    private static Value[] getFields(ObjectReference obj, String... names) {
        ReferenceType type = obj.referenceType();
        List<Field> fields = new ArrayList<>();
        for (String name : names) fields.add(type.fieldByName(name));
        Map<Field, Value> values = obj.getValues(fields);
        Value[] out = new Value[names.length];
        for (int i = 0; i < out.length; i++) out[i] = values.get(fields.get(i));
        return out;
    }

    private static int intField(ObjectReference obj, String name) {
        return ((IntegerValue) getField(obj, name)).value();
    }

    /** First {@code max} values of an array field; empty if the field is null or absent. */
    private static List<Value> arrayValues(ObjectReference obj, String field, int max) {
        ArrayReference array = (ArrayReference) getField(obj, field);
        int n = array == null ? 0 : Math.min(array.length(), max);
        if (max != Integer.MAX_VALUE) n = Math.min(n, MAX_ELEMENTS);
        return n == 0 ? List.of() : array.getValues(0, n);
    }

    /** Enum constant as its name, e.g. {@code Color.RED} -> type Color, value RED. */
    private static Map<String, Object> enumConstant(ObjectReference obj) {
        ClassType type = (ClassType) obj.referenceType();
        // A constant with a body is an anonymous subclass of its enum.
        while (!type.superclass().name().equals("java.lang.Enum")) type = type.superclass();
        // Read Enum's own field: the user's enum may declare another "name".
        Value name = obj.getValue(type.superclass().fieldByName("name"));
        return prim(simpleName(type.name()), ((StringReference) name).value());
    }

    private static Map<String, Object> prim(String type, Object value) {
        Map<String, Object> m = new LinkedHashMap<>(4); // sized to fit: created in bulk
        m.put("kind", "prim");
        m.put("type", type);
        m.put("value", value);
        return m;
    }

    private static String cap(String s) {
        if (s == null) return null;
        return s.length() > MAX_STRING ? s.substring(0, MAX_STRING) + "…" : s;
    }

    private static String simpleName(String binary) {
        int dot = binary.lastIndexOf('.');
        String s = dot >= 0 ? binary.substring(dot + 1) : binary;
        return s.replace('$', '.');
    }

    private static boolean isBoxed(String name) {
        return switch (name) {
            case "java.lang.Integer", "java.lang.Long", "java.lang.Short",
                 "java.lang.Byte", "java.lang.Double", "java.lang.Float",
                 "java.lang.Boolean", "java.lang.Character" -> true;
            default -> false;
        };
    }
}
