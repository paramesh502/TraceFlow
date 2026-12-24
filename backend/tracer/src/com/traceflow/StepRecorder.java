package com.traceflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Accumulates trace steps, storing only what changed since the previous one.
 *
 * A line of code usually touches one object, so copying the whole heap and call
 * stack into every step made traces grow with (steps x program state). Instead:
 *
 *   heapChanged   objects that are new or different, keyed by id
 *   heapRemoved   ids that are no longer reachable (omitted when empty)
 *   frames        frames that differ from the previous step, top frame first
 *   framesKept    number of bottom frames carried over unchanged
 *   statics       static fields per class, only when they differ (then in full)
 *   stdoutLength  how much of the trace-level stdout had been printed
 *
 * {@code frontend/lib/trace.ts} rebuilds full steps from this.
 */
final class StepRecorder {

    /**
     * Bound on the values kept across all steps, so a trace that still changes a
     * lot per step ends early instead of exhausting the tracer's heap.
     */
    private static final int MAX_TRACE_VALUES = 300_000;

    private final List<Object> steps = new ArrayList<>();
    private Map<String, Object> prevHeap = Map.of();
    private List<Object> prevFrames = List.of();
    private List<Object> prevStatics = List.of();
    private int storedValues = 0;

    void add(int line, String method, List<Object> frames, List<Object> statics,
             Map<String, Object> heap, int stdoutLength) {
        Map<String, Object> changed = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : heap.entrySet()) {
            if (!e.getValue().equals(prevHeap.get(e.getKey()))) {
                changed.put(e.getKey(), e.getValue());
            }
        }
        List<Object> removed = new ArrayList<>();
        for (String id : prevHeap.keySet()) {
            if (!heap.containsKey(id)) removed.add(id);
        }
        int kept = commonBottomFrames(frames);
        List<Object> newFrames = new ArrayList<>(frames.subList(0, frames.size() - kept));

        Map<String, Object> step = new LinkedHashMap<>();
        step.put("line", line);
        step.put("method", method);
        step.put("frames", newFrames);
        step.put("framesKept", kept);
        step.put("heapChanged", changed);
        if (!removed.isEmpty()) step.put("heapRemoved", removed);
        if (!statics.equals(prevStatics)) {
            step.put("statics", statics);
            storedValues += countMaps(statics);
        }
        step.put("stdoutLength", stdoutLength);
        steps.add(step);

        storedValues += countMaps(newFrames) + countMaps(changed) + removed.size();
        prevHeap = heap;
        prevFrames = frames;
        prevStatics = statics;
    }

    List<Object> steps() {
        return steps;
    }

    int size() {
        return steps.size();
    }

    boolean isFull() {
        return storedValues >= MAX_TRACE_VALUES;
    }

    private int commonBottomFrames(List<Object> frames) {
        int max = Math.min(frames.size(), prevFrames.size());
        int n = 0;
        while (n < max && frames.get(frames.size() - 1 - n)
                .equals(prevFrames.get(prevFrames.size() - 1 - n))) {
            n++;
        }
        return n;
    }

    /** Every value, object and frame is one Map, so this approximates memory held. */
    private static int countMaps(Object node) {
        int n = 0;
        if (node instanceof Map<?, ?> map) {
            n = 1;
            for (Object v : map.values()) n += countMaps(v);
        } else if (node instanceof List<?> list) {
            for (Object v : list) n += countMaps(v);
        }
        return n;
    }
}
