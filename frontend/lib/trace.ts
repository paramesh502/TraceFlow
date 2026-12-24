/**
 * Rebuilds full trace steps from the backend's compact format.
 *
 * On the wire each step holds only what changed since the previous one (see
 * `StepRecorder.java`). The UI needs random access for scrubbing, so the full
 * state is rebuilt once on arrival. Unchanged objects are shared between steps,
 * not copied.
 */

import type { ClassStatics, Frame, HeapObject, Step, TraceResponse } from "./types";

interface CompactStep {
  line: number;
  method: string;
  frames: Frame[];
  framesKept: number;
  statics?: ClassStatics[]; // only when different from the previous step
  heapChanged: Record<string, HeapObject>;
  heapRemoved?: string[];
  stdoutLength: number;
}

/** Backends deployed before the compact format send complete steps. */
type WireStep = CompactStep | Step;

export type WireTrace = Omit<TraceResponse, "steps"> & { steps: WireStep[] };

export function expandTrace(wire: WireTrace): TraceResponse {
  const steps: Step[] = [];
  let heap: Record<string, HeapObject> = {};
  let frames: Frame[] = [];
  let statics: ClassStatics[] = [];

  for (const s of wire.steps) {
    if (!("heapChanged" in s)) {
      steps.push(s);
      continue;
    }
    const removed = s.heapRemoved ?? [];
    if (removed.length > 0 || Object.keys(s.heapChanged).length > 0) {
      heap = { ...heap, ...s.heapChanged };
      for (const id of removed) delete heap[id];
    }
    frames = [...s.frames, ...frames.slice(frames.length - s.framesKept)];
    statics = s.statics ?? statics;
    steps.push({
      line: s.line,
      method: s.method,
      frames,
      statics,
      heap,
      stdout: wire.stdout.slice(0, s.stdoutLength),
    });
  }
  return { ...wire, steps };
}

/** Turn a FastAPI error `detail` (a string, or a list of field errors) into text. */
export function errorDetail(detail: unknown): string | null {
  if (typeof detail === "string") return detail || null;
  if (!Array.isArray(detail)) return null;

  const messages = detail.flatMap((e) => {
    if (typeof e?.msg !== "string") return [];
    if (e.type === "string_too_long" && e.loc?.includes("code")) {
      const max = Number(e.ctx?.max_length);
      return [`Your program is too long${max ? ` (the limit is ${max.toLocaleString("en-US")} characters)` : ""}.`];
    }
    return [e.msg];
  });
  return messages.length > 0 ? messages.join(" ") : null;
}
