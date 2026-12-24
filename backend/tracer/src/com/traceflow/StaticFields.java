package com.traceflow;

import com.sun.jdi.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Reads the static fields of the user's classes at each step. */
final class StaticFields {

    private final VirtualMachine vm;
    /** Every compiled class, mapped to null until the JVM loads it. */
    private final Map<String, ReferenceType> classes = new TreeMap<>();
    private final Map<ReferenceType, List<Field>> fields = new LinkedHashMap<>();

    StaticFields(VirtualMachine vm, Path classesDir) throws IOException {
        this.vm = vm;
        try (Stream<Path> files = Files.walk(classesDir)) {
            files.map(f -> classesDir.relativize(f).toString())
                    .filter(f -> f.endsWith(".class"))
                    .forEach(f -> classes.put(
                            f.substring(0, f.length() - ".class".length())
                                    .replace(java.io.File.separatorChar, '.'), null));
        }
    }

    /** One {className, fields} entry per class that has static fields to show. */
    List<Object> read(Serializer ser, ThreadReference thread) throws IncompatibleThreadStateException {
        List<Object> out = new ArrayList<>();
        Set<ReferenceType> initializing = null;
        for (Map.Entry<String, ReferenceType> e : classes.entrySet()) {
            ReferenceType type = e.getValue();
            if (type == null) {
                List<ReferenceType> loaded = vm.classesByName(e.getKey());
                if (loaded.isEmpty() || !loaded.get(0).isPrepared()) continue;
                type = loaded.get(0);
                e.setValue(type);
                fields.put(type, visibleFields(type));
            }
            List<Field> shown = fields.get(type);
            if (shown.isEmpty()) continue;
            if (!type.isInitialized()) {
                // Until its initializer runs, a class only has meaningless defaults.
                if (initializing == null) initializing = initializingTypes(thread);
                if (!initializing.contains(type)) continue;
            }
            Map<Field, Value> values = type.getValues(shown);
            Map<String, Object> json = new LinkedHashMap<>();
            for (Field f : shown) json.put(f.name(), ser.value(values.get(f)));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("className", Tracer.simpleName(type.name()));
            entry.put("fields", json);
            out.add(entry);
        }
        return out;
    }

    private static List<Field> visibleFields(ReferenceType type) {
        return type.fields().stream()
                .filter(f -> f.isStatic() && !f.isSynthetic() && !f.isEnumConstant()
                        && !f.name().equals("serialVersionUID"))
                .toList();
    }

    private static Set<ReferenceType> initializingTypes(ThreadReference thread)
            throws IncompatibleThreadStateException {
        Set<ReferenceType> out = new HashSet<>();
        for (StackFrame frame : thread.frames()) {
            if (frame.location().method().isStaticInitializer()) out.add(frame.location().declaringType());
        }
        return out;
    }
}
