import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { errorDetail, expandTrace, type WireTrace } from "./trace.ts";
import type { Frame, HeapObject, Value } from "./types.ts";

const int = (value: number): Value => ({ kind: "prim", type: "int", value });
const arr = (...n: number[]): HeapObject => ({
  kind: "array",
  type: "int[]",
  length: n.length,
  elements: n.map(int),
});
const frame = (method: string, line: number): Frame => ({ className: "Main", method, line, locals: {} });

const wire = (steps: WireTrace["steps"], stdout = ""): WireTrace => ({
  ok: true,
  steps,
  stdout,
  truncated: false,
  stepCount: steps.length,
});

describe("expandTrace", () => {
  const { steps } = expandTrace(
    wire(
      [
        { line: 3, method: "main", frames: [frame("main", 3)], framesKept: 0, heapChanged: { "1": arr(5, 6), "2": arr(9) }, stdoutLength: 0 },
        { line: 8, method: "f", frames: [frame("f", 8)], framesKept: 1, heapChanged: { "1": arr(7, 6) }, stdoutLength: 2 },
        { line: 4, method: "main", frames: [frame("main", 4)], framesKept: 0, heapChanged: {}, heapRemoved: ["2"], stdoutLength: 4 },
      ],
      "a\nb\n",
    ),
  );

  it("applies heap changes without altering earlier steps", () => {
    assert.deepEqual(steps.map((s) => s.heap["1"]), [arr(5, 6), arr(7, 6), arr(7, 6)]);
    assert.equal(steps[1].heap["2"], steps[0].heap["2"]); // shared, not copied
  });

  it("drops objects that became unreachable", () => {
    assert.deepEqual(steps.map((s) => "2" in s.heap), [true, true, false]);
  });

  it("restores unchanged bottom frames, including keeping none", () => {
    assert.deepEqual(steps.map((s) => s.frames.map((f) => `${f.method}:${f.line}`)), [
      ["main:3"],
      ["f:8", "main:3"],
      ["main:4"],
    ]);
  });

  it("carries static fields forward until they change", () => {
    const step = { line: 1, method: "main", frames: [], framesKept: 0, heapChanged: {}, stdoutLength: 0 };
    const count = (n: number) => [{ className: "Main", fields: { count: int(n) } }];
    const trace = expandTrace(wire([step, { ...step, statics: count(1) }, step, { ...step, statics: count(2) }]));
    assert.deepEqual(trace.steps.map((s) => s.statics), [[], count(1), count(1), count(2)]);
  });

  it("cuts output to what had been printed by each step", () => {
    assert.deepEqual(steps.map((s) => s.stdout), ["", "a\n", "a\nb\n"]);
  });

  it("passes complete steps from an older backend through unchanged", () => {
    const old = { line: 1, method: "main", frames: [frame("main", 1)], heap: { "1": arr(1) }, stdout: "x" };
    assert.deepEqual(expandTrace(wire([old], "xy")).steps, [old]);
  });
});

describe("errorDetail", () => {
  it("explains an oversized program", () => {
    const detail = [{ type: "string_too_long", loc: ["body", "code"], msg: "String should have at most 20000 characters", ctx: { max_length: 20000 } }];
    assert.equal(errorDetail(detail), "Your program is too long (the limit is 20,000 characters).");
  });

  it("falls back to the messages of other field errors", () => {
    assert.equal(errorDetail([{ type: "missing", loc: ["body", "code"], msg: "Field required" }]), "Field required");
  });

  it("passes strings through and ignores unknown shapes", () => {
    assert.equal(errorDetail("Busy"), "Busy");
    assert.equal(errorDetail(undefined), null);
    assert.equal(errorDetail([{}]), null);
  });
});
