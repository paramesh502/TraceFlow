package com.traceflow;

import com.sun.jdi.*;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.event.*;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.StepRequest;

import javax.tools.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TraceFlow execution tracer.
 *
 * Reads Java source on stdin, compiles it with debug symbols, runs it under the
 * Java Debug Interface single-stepping every line, and emits a JSON trace of the
 * full program state (call stack + locals + heap) at each step to stdout.
 *
 * Output shape:
 * {
 *   "ok": true,
 *   "className": "TwoSum",
 *   "steps": [
 *     { "line": 12, "method": "twoSum", "stdoutLength": 0,
 *       "frames": [ { "method","className","line","locals": {name: value} } ],
 *       "framesKept": 1,
 *       "heapChanged": { "<id>": <object> } }
 *   ],
 *   "stdout": "full program output",
 *   "truncated": false,            // true adds "truncatedReason": steps|time|size
 *   "exception": { "type", "message", "line" }   // only if one ended the program
 * }
 * Steps hold only what changed since the previous one; see {@link StepRecorder}.
 * On failure: { "ok": false, "error": "...", "stage": "compile|run" }
 */
public class Tracer {

    private static final int MAX_STEPS = 1500;
    private static final long DEADLINE_MS = 12_000;

    /**
     * JVM flags for the program being traced: a small heap so a runaway allocation
     * fails fast with OutOfMemoryError instead of exhausting the host.
     */
    private static final String DEBUGGEE_JVM_OPTS = "-Xmx128m -XX:+UseSerialGC";

    /**
     * Program output kept per trace, so an unbounded print loop can't grow the
     * response without limit.
     */
    private static final int MAX_STDOUT_CHARS = 10_000;
    private static final String STDOUT_TRUNCATED = "\n[output truncated]\n";

    private static final List<String> LIBRARY_PREFIXES = List.of(
            "java.", "javax.", "jdk.", "sun.", "com.sun.", "module ");

    public static void main(String[] args) {
        try {
            String source = readStdin();
            if (source.isBlank()) {
                emitError("No source code provided.", "input");
                return;
            }
            run(source);
        } catch (OutOfMemoryError e) {
            emitError("This program's state is too large to trace. "
                    + "Try a smaller input.", "limit");
        } catch (Throwable t) {
            emitError("Tracer failure: " + t, "internal");
        }
    }

    private static void run(String source) throws Exception {
        Prepared prepared = prepareSource(source);

        Path workDir = Files.createTempDirectory("traceflow-trace");
        try {
            Path javaFile = workDir.resolve(prepared.className + ".java");
            Files.writeString(javaFile, prepared.source, StandardCharsets.UTF_8);

            String compileError = compile(javaFile, workDir);
            if (compileError != null) {
                emitError(compileError, "compile");
                return;
            }
            trace(prepared.className, workDir);
        } finally {
            deleteRecursively(workDir);
        }
    }

    // ---- Source preparation ----

    private record Prepared(String className, String source) {}

    private static final Pattern PUBLIC_CLASS =
            Pattern.compile("public\\s+(?:final\\s+|abstract\\s+)?class\\s+(\\w+)");
    private static final Pattern ANY_CLASS =
            Pattern.compile("\\bclass\\s+(\\w+)");

    private static Prepared prepareSource(String source) {
        Matcher pub = PUBLIC_CLASS.matcher(source);
        if (pub.find()) {
            return new Prepared(pub.group(1), source);
        }
        Matcher any = ANY_CLASS.matcher(source);
        if (any.find()) {
            return new Prepared(any.group(1), source);
        }
        // No class at all: wrap the snippet in a Main class with a main method.
        String wrapped = "public class Main {\n"
                + "    public static void main(String[] args) {\n"
                + source + "\n"
                + "    }\n}\n";
        return new Prepared("Main", wrapped);
    }

    // ---- Compilation ----

    private static String compile(Path javaFile, Path outDir) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return "No Java compiler available on the server.";
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units =
                    fm.getJavaFileObjectsFromFiles(List.of(javaFile.toFile()));
            List<String> options = List.of("-g", "-d", outDir.toString());
            StringWriter err = new StringWriter();
            boolean ok = compiler.getTask(err, fm, diagnostics, options, null, units).call();
            if (ok) return null;

            StringBuilder sb = new StringBuilder("Compilation failed:\n");
            for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    long line = d.getLineNumber();
                    sb.append("  line ").append(line < 0 ? "?" : line)
                      .append(": ").append(d.getMessage(null)).append('\n');
                }
            }
            return sb.toString().trim();
        } catch (IOException e) {
            return "Compilation error: " + e.getMessage();
        }
    }

    // ---- Tracing under JDI ----

    private static void trace(String className, Path classpath) throws Exception {
        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, Connector.Argument> cargs = connector.defaultArguments();
        cargs.get("main").setValue(className);
        cargs.get("options").setValue(DEBUGGEE_JVM_OPTS + " -cp " + quote(classpath.toString()));

        VirtualMachine vm = connector.launch(cargs);

        StringBuilder stdout = new StringBuilder();
        Thread outPump = pump(vm.process().getInputStream(), stdout);
        Thread errPump = pump(vm.process().getErrorStream(), stdout);

        StepRecorder recorder = new StepRecorder();
        String truncatedReason = null;
        ExceptionInfo uncaught = null;
        long deadline = System.currentTimeMillis() + DEADLINE_MS;

        EventQueue queue = vm.eventQueue();
        boolean connected = true;
        try {
            loop:
            while (connected) {
                EventSet set = queue.remove(500);
                if (set == null) {
                    if (System.currentTimeMillis() > deadline) {
                        truncatedReason = "time";
                        break;
                    }
                    continue;
                }
                for (Event event : set) {
                    if (event instanceof VMStartEvent start) {
                        installStepRequest(vm, start.thread());
                        installUncaughtExceptionRequest(vm);
                    } else if (event instanceof ExceptionEvent ex) {
                        uncaught = describe(ex);
                    } else if (event instanceof StepEvent step) {
                        record(recorder, step, length(stdout));
                        if (recorder.size() >= MAX_STEPS || recorder.isFull()) {
                            truncatedReason = recorder.isFull() ? "size" : "steps";
                            connected = false;
                            break loop;
                        }
                    } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                        connected = false;
                        break loop;
                    }
                }
                if (System.currentTimeMillis() > deadline) {
                    truncatedReason = "time";
                    break;
                }
                set.resume();
            }
        } finally {
            try { vm.exit(0); } catch (Exception ignored) {}
            joinQuietly(outPump);
            joinQuietly(errPump);
        }

        String output = read(stdout);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("className", className);
        result.put("steps", recorder.steps());
        result.put("stdout", output);
        result.put("truncated", truncatedReason != null);
        if (truncatedReason != null) {
            result.put("truncatedReason", truncatedReason);
        } else if (uncaught != null && exitedWithError(vm.process())) {
            result.put("exception", uncaught.toJson(output));
        }
        result.put("stepCount", recorder.size());
        System.out.println(Json.write(result));
    }

    private static void installStepRequest(VirtualMachine vm, ThreadReference thread) {
        StepRequest req = vm.eventRequestManager()
                .createStepRequest(thread, StepRequest.STEP_LINE, StepRequest.STEP_INTO);
        // Skip the standard library so we only step through user code.
        req.addClassExclusionFilter("java.*");
        req.addClassExclusionFilter("javax.*");
        req.addClassExclusionFilter("jdk.*");
        req.addClassExclusionFilter("sun.*");
        req.addClassExclusionFilter("com.sun.*");
        req.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        req.enable();
    }

    // ---- Uncaught exceptions ----

    private record ExceptionInfo(String typeName, String message, int line) {
        Map<String, Object> toJson(String output) {
            String text = message;
            if (text == null) {
                // The JVM computes some messages (e.g. for NullPointerException) only
                // when the stack trace is printed, so take those from the output.
                Matcher m = Pattern.compile("(?m)^Exception in thread \"[^\"]*\" "
                        + Pattern.quote(typeName) + ": (.*)$").matcher(output);
                if (m.find()) text = m.group(1).trim();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", simpleName(typeName));
            out.put("message", text);
            out.put("line", line > 0 ? line : null);
            return out;
        }
    }

    private static void installUncaughtExceptionRequest(VirtualMachine vm) {
        var req = vm.eventRequestManager().createExceptionRequest(null, false, true);
        req.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        req.enable();
    }

    private static ExceptionInfo describe(ExceptionEvent event) throws Exception {
        ObjectReference ex = event.exception();
        Field messageField = ex.referenceType().fieldByName("detailMessage");
        String message = messageField != null
                && ex.getValue(messageField) instanceof StringReference s ? s.value() : null;
        // Point at the user's line, not the library line that threw.
        int line = -1;
        for (StackFrame frame : event.thread().frames()) {
            if (!isLibrary(frame.location().declaringType().name())) {
                line = frame.location().lineNumber();
                break;
            }
        }
        return new ExceptionInfo(ex.referenceType().name(), message, line);
    }

    /**
     * JDI can report an exception as uncaught when native code handles it, so only
     * trust the event if the program really ended with a failure status.
     */
    private static boolean exitedWithError(Process process) throws InterruptedException {
        return process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() != 0;
    }

    private static void record(StepRecorder recorder, StepEvent step, int stdoutLength) throws Exception {
        Serializer ser = new Serializer();
        ThreadReference thread = step.thread();

        List<Object> frames = new ArrayList<>();
        for (StackFrame frame : thread.frames()) {
            String declType = frame.location().declaringType().name();
            if (isLibrary(declType)) continue; // only user frames

            Map<String, Object> fi = new LinkedHashMap<>();
            fi.put("className", simpleName(declType));
            fi.put("method", frame.location().method().name());
            fi.put("line", frame.location().lineNumber());

            Map<String, Object> locals = new LinkedHashMap<>();
            ObjectReference thisObj = frame.thisObject();
            if (thisObj != null) {
                locals.put("this", ser.value(thisObj));
            }
            try {
                for (LocalVariable lv : frame.visibleVariables()) {
                    locals.put(lv.name(), ser.value(frame.getValue(lv)));
                }
            } catch (AbsentInformationException ignored) {
                // Compiled without -g (shouldn't happen here) — no locals.
            }
            fi.put("locals", locals);
            frames.add(fi);
        }

        recorder.add(step.location().lineNumber(), step.location().method().name(),
                frames, ser.heapForJson(), stdoutLength);
    }

    // ---- helpers ----

    private static boolean isLibrary(String typeName) {
        for (String p : LIBRARY_PREFIXES) {
            if (typeName.startsWith(p)) return true;
        }
        return false;
    }

    private static String simpleName(String binary) {
        int dot = binary.lastIndexOf('.');
        String s = dot >= 0 ? binary.substring(dot + 1) : binary;
        return s.replace('$', '.');
    }

    private static Thread pump(InputStream in, StringBuilder sink) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                int c;
                while ((c = r.read()) != -1) {
                    synchronized (sink) {
                        // Keep draining the stream past the cap so the debuggee never
                        // blocks on a full pipe, but stop storing what it prints.
                        if (sink.length() < MAX_STDOUT_CHARS) {
                            sink.append((char) c);
                            if (sink.length() == MAX_STDOUT_CHARS) {
                                sink.append(STDOUT_TRUNCATED);
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Snapshot of captured output; the pump threads append to it concurrently. */
    private static String read(StringBuilder sink) {
        synchronized (sink) {
            return sink.toString();
        }
    }

    private static int length(StringBuilder sink) {
        synchronized (sink) {
            return sink.length();
        }
    }

    private static void joinQuietly(Thread t) {
        try { t.join(500); } catch (InterruptedException ignored) {}
    }

    private static String quote(String s) {
        return s.contains(" ") ? "\"" + s + "\"" : s;
    }

    private static String readStdin() throws IOException {
        return new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void emitError(String message, String stage) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("ok", false);
        err.put("error", message);
        err.put("stage", stage);
        System.out.println(Json.write(err));
    }

    private static void deleteRecursively(Path dir) {
        try {
            if (dir == null || !Files.exists(dir)) return;
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        } catch (IOException ignored) {
        }
    }
}
