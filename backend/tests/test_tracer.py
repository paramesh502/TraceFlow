"""Integration tests for the Java execution tracer.

These require a JDK (java + javac) on PATH. Run from backend/:
    PYTHONPATH=. pytest tests/test_tracer.py
"""

from __future__ import annotations

import json
import threading

import pytest

from app.core import tracer_runner

TWO_SUM = """
import java.util.*;
public class TwoSum {
    public static int[] twoSum(int[] nums, int target) {
        HashMap<Integer, Integer> map = new HashMap<>();
        for (int i = 0; i < nums.length; i++) {
            int complement = target - nums[i];
            if (map.containsKey(complement)) {
                return new int[]{map.get(complement), i};
            }
            map.put(nums[i], i);
        }
        return new int[]{-1, -1};
    }
    public static void main(String[] args) {
        int[] nums = {2, 7, 11, 15};
        System.out.println(twoSum(nums, 9)[1]);
    }
}
"""

RECURSION = """
public class Rec {
    static int fib(int n) {
        if (n < 2) return n;
        return fib(n - 1) + fib(n - 2);
    }
    public static void main(String[] args) {
        System.out.println(fib(4));
    }
}
"""

COMPILE_ERROR = """
public class Broken {
    public static void main(String[] args) {
        int x = ;
    }
}
"""


NOISY = """
public class Noisy {
    public static void main(String[] args) {
        for (int i = 0; i < 200000; i++) System.out.println("line " + i);
    }
}
"""

HUNGRY = """
public class Hungry {
    public static void main(String[] args) {
        long[] big = new long[100_000_000];
        System.out.println(big.length);
    }
}
"""


GRID = """
public class Grid {
    public static void main(String[] args) {
        int n = %d;
        int[][] d = new int[n][n];
        for (int i = 0; i < n; i++)
            for (int j = 0; j < n; j++)
                d[i][j] = i * j;
    }
}
"""

OUT_OF_BOUNDS = """
public class Bounds {
    public static void main(String[] args) {
        int[] a = {1, 2};
        int i = 5;
        System.out.println(a[i]);
    }
}
"""

NULL_POINTER = """
public class Npe {
    public static void main(String[] args) {
        String s = null;
        System.out.println(s.length());
    }
}
"""

CAUGHT = """
public class Caught {
    public static void main(String[] args) {
        try {
            Integer.parseInt("x");
        } catch (NumberFormatException e) {
            System.out.println("handled");
        }
    }
}
"""

UNREACHABLE = """
public class Unreachable {
    public static void main(String[] args) {
        int[] a = {42};
        a = null;
        int x = 1;
    }
}
"""


def full_steps(res: dict) -> list[dict]:
    """Rebuild complete steps from the compact format, like frontend/lib/trace.ts."""
    heap: dict = {}
    frames: list = []
    statics: list = []
    steps = []
    for s in res["steps"]:
        heap = {**heap, **s["heapChanged"]}
        for obj_id in s.get("heapRemoved", []):
            del heap[obj_id]
        kept = s["framesKept"]
        frames = s["frames"] + frames[len(frames) - kept:]
        statics = s.get("statics", statics)
        steps.append({
            "line": s["line"],
            "frames": frames,
            "statics": statics,
            "heap": heap,
            "stdout": res["stdout"][: s["stdoutLength"]],
        })
    return steps


def main_program(body: str, members: str = "") -> str:
    """A Main class with one statement per line, starting at line 4."""
    return (
        f"import java.util.*;\npublic class Main {{ {members}\n"
        f"public static void main(String[] args) {{\n{body}\n}}\n}}"
    )


def plain(value: dict, heap: dict):
    """Turn a traced value into the equivalent Python value."""
    if value["kind"] == "prim":
        return value["value"]
    obj = heap[str(value["id"])]
    if obj["kind"] == "prim":
        return obj["value"]
    if obj["kind"] == "map":
        return [(plain(k, heap), plain(v, heap)) for k, v in obj["entries"]]
    if obj["kind"] == "object":
        return {name: plain(v, heap) for name, v in obj["fields"].items()}
    return [plain(e, heap) for e in obj["elements"]]


def final_locals(code: str) -> dict:
    """Trace the code and return main's variables at the last step."""
    res = tracer_runner.run_trace(code)
    assert res["ok"] is True, res
    last = full_steps(res)[-1]
    return {name: plain(v, last["heap"]) for name, v in last["frames"][-1]["locals"].items()}


def test_two_sum_traces_with_map():
    res = tracer_runner.run_trace(TWO_SUM)
    assert res["ok"] is True
    assert res["stepCount"] > 0
    assert res["stdout"].strip() == "1"
    # Somewhere the HashMap holds the entry 2 -> 0.
    found = False
    for step in full_steps(res):
        for obj in step["heap"].values():
            if obj.get("kind") == "map":
                for k, v in obj.get("entries", []):
                    if k.get("value") == 2 and v.get("value") == 0:
                        found = True
    assert found, "expected HashMap entry 2 -> 0 in the trace"


def test_recursion_grows_call_stack():
    res = tracer_runner.run_trace(RECURSION)
    assert res["ok"] is True
    assert res["stdout"].strip() == "3"
    max_depth = max(len(s["frames"]) for s in full_steps(res))
    assert max_depth >= 3, "recursive calls should deepen the call stack"


def test_compile_error_is_reported():
    res = tracer_runner.run_trace(COMPILE_ERROR)
    assert res["ok"] is False
    assert res["stage"] == "compile"
    assert "line" in res["error"].lower()


def test_runaway_output_is_capped():
    res = tracer_runner.run_trace(NOISY)
    assert res["ok"] is True
    assert len(res["stdout"]) < 11_000
    assert res["stdout"].endswith("[output truncated]\n")
    assert all(s["stdoutLength"] <= len(res["stdout"]) for s in res["steps"])


def test_debuggee_heap_is_limited():
    # 800 MB allocation must hit the debuggee's -Xmx128m, not the host's memory.
    res = tracer_runner.run_trace(HUNGRY)
    assert res["exception"]["type"] == "OutOfMemoryError"


def test_steps_store_only_what_changed():
    res = tracer_runner.run_trace(GRID % 20)
    assert res["truncated"] is False
    # Storing the full 20x20 grid at every step made this response 15 MB.
    assert len(json.dumps(res)) < 1_500_000

    # Nothing is lost: the rebuilt final state has every cell.
    final = full_steps(res)[-1]
    grid = final["heap"][str(final["frames"][0]["locals"]["d"]["id"])]
    rows = [final["heap"][str(ref["id"])]["elements"] for ref in grid["elements"]]
    assert [[c["value"] for c in row] for row in rows] == [
        [i * j for j in range(20)] for i in range(20)
    ]


def test_large_grid_is_traced_until_the_step_limit():
    # Used to fail with "Tracer failure: java.lang.OutOfMemoryError".
    res = tracer_runner.run_trace(GRID % 40)
    assert res["ok"] is True
    assert res["truncatedReason"] == "steps"


def test_unreachable_objects_are_removed():
    steps = full_steps(tracer_runner.run_trace(UNREACHABLE))
    has_array = [any(o.get("type") == "int[]" for o in s["heap"].values()) for s in steps]
    assert True in has_array
    assert has_array[-1] is False


def test_uncaught_exception_is_reported():
    res = tracer_runner.run_trace(OUT_OF_BOUNDS)
    assert res["ok"] is True
    assert res["exception"] == {
        "type": "ArrayIndexOutOfBoundsException",
        "message": "Index 5 out of bounds for length 2",
        "line": 6,
    }


def test_null_pointer_message_is_recovered_from_output():
    # The JVM only computes this message when it prints the stack trace.
    exc = tracer_runner.run_trace(NULL_POINTER)["exception"]
    assert exc["type"] == "NullPointerException"
    assert '"s" is null' in exc["message"]
    assert exc["line"] == 5


def test_caught_exception_is_not_reported():
    res = tracer_runner.run_trace(CAUGHT)
    assert res["stdout"] == "handled\n"
    assert "exception" not in res


def test_full_slots_raise_busy(monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setattr(tracer_runner, "_slots", threading.BoundedSemaphore(1))
    monkeypatch.setattr(tracer_runner, "_QUEUE_WAIT_S", 0.1)
    tracer_runner._slots.acquire()  # simulate a trace already running
    with pytest.raises(tracer_runner.TracerBusyError):
        tracer_runner.run_trace(TWO_SUM)



def test_queue_and_sorted_collections():
    found = final_locals(main_program("""
ArrayDeque<Integer> q = new ArrayDeque<>();
for (int i = 0; i < 20; i++) { q.offer(i); if (i > 2) q.poll(); }
q.push(99);
TreeMap<String, Integer> sorted = new TreeMap<>(Map.of("b", 2, "c", 3, "a", 1));
TreeSet<Integer> set = new TreeSet<>(List.of(5, 1, 3));
""".strip()))
    assert found["q"] == [99, 17, 18, 19]  # wrapped around its circular buffer
    assert found["sorted"] == [("a", 1), ("b", 2), ("c", 3)]
    assert found["set"] == [1, 3, 5]


def test_linked_hash_map_keeps_insertion_order():
    found = final_locals(main_program("""
Map<String, Integer> map = new LinkedHashMap<>();
map.put("zeta", 1);
map.put("alpha", 2);
Set<String> keys = new LinkedHashSet<>(map.keySet());
""".strip()))
    assert found["map"] == [("zeta", 1), ("alpha", 2)]
    assert found["keys"] == ["zeta", "alpha"]


def test_immutable_collections():
    found = final_locals(main_program("""
List<Integer> none = List.of(), one = List.of(1), two = List.of(1, 2), three = List.of(1, 2, 3);
List<Integer> fixed = Arrays.asList(4, null);
Set<Integer> set = Set.of(7);
Map<String, Integer> map = Map.of("k", 1);
""".strip()))
    assert [found[n] for n in ("none", "one", "two", "three")] == [[], [1], [1, 2], [1, 2, 3]]
    assert found["fixed"] == [4, None]
    assert found["set"] == [7]
    assert found["map"] == [("k", 1)]


def test_builders_entries_enums_and_exceptions():
    found = final_locals(main_program("""
StringBuilder ascii = new StringBuilder("hi"), hindi = new StringBuilder("\u0928\u092e");
Map.Entry<String, Integer> entry = new HashMap<>(Map.of("a", 1)).entrySet().iterator().next();
Color color = Color.RED;
Exception error = new IllegalStateException("boom");
Scanner in = new Scanner(System.in);
""".strip(), members="enum Color { RED, BLUE }"))
    assert found["ascii"] == "hi"
    assert found["hindi"] == "\u0928\u092e"
    assert found["entry"] == {"key": "a", "value": 1}
    assert found["color"] == "RED"
    assert found["error"] == {"message": "boom"}  # no JVM internals
    assert found["in"] == {}


def test_static_fields_are_traced():
    code = main_program(
        "count = 3;\nmemo[1] = 7;\nint end = 1;",
        members="static int count = 1; static int[] memo = new int[2]; enum Color { RED }",
    )
    seen = []
    for step in full_steps(tracer_runner.run_trace(code)):
        for cls in step["statics"]:
            fields = {n: plain(v, step["heap"]) for n, v in cls["fields"].items()}
            if (cls["className"], fields) not in seen:
                seen.append((cls["className"], fields))
    # The enum's own constants are not listed as static fields.
    assert {name for name, _ in seen} == {"Main"}
    assert [f for _, f in seen][-3:] == [
        {"count": 1, "memo": [0, 0]},
        {"count": 3, "memo": [0, 0]},
        {"count": 3, "memo": [0, 7]},
    ]


def test_lambda_steps_have_real_lines():
    code = main_program("Integer[] a = {3, 1, 2};\nArrays.sort(a, (p, q) -> q - p);\nint end = 1;")
    steps = full_steps(tracer_runner.run_trace(code))
    assert all(f["line"] > 0 for s in steps for f in s["frames"])
    assert final_locals(code)["a"] == [3, 2, 1]


@pytest.mark.parametrize(
    ("code", "main_class"),
    [
        ("class Node { int v; }\nclass App { public static void main(String[] a) { int x = 1; } }", "App"),
        ("// my class demo {\nclass App { public static void main(String[] a) { int x = 1; } }", "App"),
        ("package com.demo;\npublic class App { public static void main(String[] a) { int x = 1; } }", "App"),
        ("class A { static String s = \"class B {\"; public static void main(String... a) { int x = 1; } }", "A"),
    ],
)
def test_main_class_is_found(code: str, main_class: str):
    res = tracer_runner.run_trace(code)
    assert res["ok"] is True, res
    assert res["className"] == main_class
    assert res["stepCount"] > 0


def test_missing_main_is_explained():
    res = tracer_runner.run_trace("class Solution { int f(int x) { return x; } }")
    assert res["ok"] is False
    assert "No main method found" in res["error"]


def test_snippet_without_a_class_keeps_its_line_numbers():
    res = tracer_runner.run_trace("import java.util.*;\nList<Integer> l = new ArrayList<>();\nl.add(1);")
    assert [s["line"] for s in res["steps"]][:2] == [2, 3]
    broken = tracer_runner.run_trace("int x = 1;\nint y = ;")
    assert "line 2" in broken["error"]
