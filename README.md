# TraceFlow

[![CI](https://github.com/paramesh502/TraceFlow/actions/workflows/ci.yml/badge.svg)](https://github.com/paramesh502/TraceFlow/actions/workflows/ci.yml)

**▶ Live demo: https://trace-flow-olive.vercel.app**

![TraceFlow tracing Two Sum step by step](docs/screenshot.png)

**Understand any algorithm by watching it run.** TraceFlow executes Java code and
visualizes the *entire program state* — call stack, every variable, and every
data structure (arrays, HashMaps, linked lists, trees, recursion) — one line at
a time. Built for students who can read code but struggle to *see* how an
algorithm actually works.

This is real execution tracing (in the spirit of [Python Tutor](https://pythontutor.com)),
not pattern guessing: the code is compiled, run under a debugger, and every step
of its execution is captured.

```
┌──────────────────────────────────────────────────────────┐
│  TraceFlow                                                 │
├───────────────────────────┬──────────────────────────────┤
│  Java editor              │  Program State                │
│  (current line highlit)   │   Call stack & variables:     │
│                           │     twoSum()  nums=[2,7,11,15]│
│  [ Run & Trace ]          │       map={2→0}  i=0          │
│                           │   Output: 0, 1                │
├───────────────────────────┴──────────────────────────────┤
│  Timeline ──────●─────  ⟲ ⏮ ▶ ⏭   0.5× 1× 2×             │
└──────────────────────────────────────────────────────────┘
```

---

## What it shows

Paste a full Java program with a `main` method, click **Run & Trace**, then play
/ step / scrub through execution. At every step you see:

- **The current line** highlighted in the editor.
- **The call stack** — every active method frame (recursion included), top frame
  highlighted.
- **All variables** in each frame, rendered by type:
  - primitives, `String`, `boolean`, `char`
  - **arrays** (1-D and 2-D) as indexed boxes
  - **HashMap / LinkedHashMap / TreeMap** as key→value tables, in iteration order
  - **ArrayList / LinkedList / Stack / ArrayDeque / PriorityQueue**, **HashSet /
    LinkedHashSet / TreeSet**, `List.of` and `Arrays.asList` as element rows
  - **StringBuilder** as its text, **enums** by name, **Map.Entry** as key and value
  - **custom objects** as field tables
  - **linked lists** (objects with `next`) drawn as `1 → 2 → 3 → null`
  - **binary trees** (objects with `left`/`right`) drawn as a node/edge diagram
- **Static fields** of your classes, such as memo tables and counters.
- **Program output** (stdout) as it accumulates.

You can paste a full program (the class with `main` can be anywhere in it) or just
a few statements without a class.

Bundled examples: Two Sum (HashMap), Fibonacci (recursion), Bubble Sort (array),
Linked List reverse, Binary Search Tree.

---

## Architecture

```
TraceFlow/
├── frontend/                Next.js (App Router) + TypeScript + Tailwind + Framer Motion
│   ├── app/                 layout, page, global styles
│   ├── components/
│   │   ├── CodeEditor.tsx        Monaco editor + current-line highlight
│   │   ├── ExecutionView.tsx     right pane: state + output + errors
│   │   ├── CallStackView.tsx     frames and their locals
│   │   ├── Timeline.tsx          scrubber + step label
│   │   ├── PlaybackControls.tsx  play / step / speed
│   │   └── state/ValueView.tsx   recursive value renderer (arrays/maps/lists/trees)
│   ├── hooks/usePlayback.ts
│   └── lib/                  api client, trace expansion, shared types, samples
│
└── backend/                 FastAPI (Python) + Java tracer
    ├── app/
    │   ├── main.py               POST /api/trace
    │   ├── core/tracer_runner.py compiles + runs the Java tracer as a subprocess
    │   └── models/schemas.py     request/response contract
    └── tracer/              Java JDI tracer (the engine)
        └── src/com/traceflow/
            ├── Tracer.java       compile → launch under JDI → single-step → emit JSON
            ├── SourceFile.java   finds the main class, wraps class-less snippets
            ├── StaticFields.java reads static fields of the user's classes
            ├── Serializer.java   JDI values → heap/variable JSON model
            ├── StepRecorder.java keeps only what changed at each step
            └── Json.java         tiny dependency-free JSON writer
```

**Pipeline:** the frontend POSTs code → FastAPI shells out to the Java tracer →
the tracer compiles the code with `javac` (debug symbols), launches it under the
**Java Debug Interface (JDI)**, single-steps every line, and records what
changed in the call stack + heap at each step → FastAPI returns the JSON → the frontend animates it.

> The tracer reads `java.util` collections *structurally* (via their internal
> fields) rather than by invoking methods on the debuggee, which keeps stepping
> robust. It excludes the standard library from stepping so you only see *your*
> code. Traces are bounded (≈1500 steps / 12s) to handle infinite loops safely.

---

## API Contract

### `POST /api/trace`

Request:
```json
{ "code": "public class Main { ... }", "language": "java" }
```

Success response (one step of the Two Sum sample shown):
```json
{
  "ok": true,
  "className": "TwoSum",
  "stepCount": 14,
  "truncated": false,
  "stdout": "0, 1\n",
  "steps": [
    {
      "line": 6,
      "method": "twoSum",
      "frames": [
        { "className": "TwoSum", "method": "twoSum", "line": 6,
          "locals": {
            "nums": { "kind": "ref", "id": 38 },
            "target": { "kind": "prim", "type": "int", "value": 9 },
            "map": { "kind": "ref", "id": 40 },
            "i": { "kind": "prim", "type": "int", "value": 0 }
          } }
      ],
      "framesKept": 1,
      "heapChanged": {
        "40": { "kind": "map", "type": "HashMap",
                "entries": [ [ {"kind":"prim","type":"int","value":2},
                               {"kind":"prim","type":"int","value":0} ] ] }
      },
      "stdoutLength": 0
    }
  ]
}
```

Each step holds only **what changed since the previous step**:

| Field | Meaning |
| ----- | ------- |
| `frames` | Stack frames that changed, top frame first |
| `framesKept` | How many frames at the bottom of the previous stack are unchanged |
| `heapChanged` | New or modified objects, by id |
| `statics` | Static fields per class, in full, only when they differ from the previous step |
| `heapRemoved` | Ids that are no longer reachable (omitted when empty) |
| `stdoutLength` | How much of the top-level `stdout` had been printed |

`frontend/lib/trace.ts` rebuilds full steps from this. It also accepts the older
format with a complete `heap` in every step, so the frontend and backend can be
deployed separately.

Two optional top-level fields say how the run ended:

- `exception`: `{ "type", "message", "line" }` when an uncaught exception ended the
  program. The steps up to that point are still returned.
- `truncatedReason`: `"steps"`, `"time"` or `"size"` when `truncated` is true.

Code that could not be traced (still HTTP 200 — it's the user's code, not a server error):
```json
{ "ok": false, "stage": "compile", "error": "Compilation failed:\n  line 4: ..." }
```

A `Value` is either `{"kind":"prim","type":...,"value":...}` or
`{"kind":"ref","id":<n>}` pointing to a heap object by id. Full shapes: `frontend/lib/types.ts`.

### `POST /api/explain`

Plain-English explanation of a step, grounded in the real trace state — the
differentiating AI layer.

Request: `{ "code": "...", "step": <Step>, "prevStep": <Step|null>, "question": "optional" }`
Response: `{ "explanation": "...", "provider": "gemini" }`

With a question set, it does grounded Q&A about the current step instead.

### `GET /health` → `{ "status": "ok" }`

---

## AI explanations (free)

TraceFlow can explain each step in natural language ("now we check if the
complement exists — the O(1) lookup that makes Two Sum O(n)") and answer
questions about the current state. It is **pluggable and free-tier friendly**:

| Provider | Get a free key | Env var |
| -------- | -------------- | ------- |
| Google Gemini | https://aistudio.google.com/apikey | `GEMINI_API_KEY` |
| Groq | https://console.groq.com/keys | `GROQ_API_KEY` |
| Rule-based | _none needed_ | (automatic fallback) |

Set a key in `backend/.env` (see `.env.example`) and restart — explanations
upgrade automatically. With **no** key, a deterministic rule-based explainer
describes what changed each step, so the feature still works at zero setup. The
cloud call uses only the Python standard library (no extra dependency), and any
provider error degrades gracefully to the rule-based output.

> The model is sent the *real* debugger state (values are ground truth), which
> keeps explanations grounded rather than hallucinated.

---

## Local Setup

### Prerequisites
- **JDK 17+** (`java` and `javac` on PATH) — the tracer needs the compiler and
  the Java Debug Interface. Tested on JDK 25.
- **Python 3.11+** (tested on 3.14)
- **Node.js 18+** and npm (22.18+ to run the frontend tests)

### 1. Backend
```bash
cd backend
python3 -m venv .venv
source .venv/bin/activate          # Windows: .venv\Scripts\activate
pip install -r requirements.txt
uvicorn app.main:app --reload --port 8000
```
The Java tracer is compiled automatically on first run (and recompiled when its
sources change). Interactive API docs at `http://localhost:8000/docs`.

Run the backend tests (the tracer tests need a JDK):
```bash
pip install -r requirements-dev.txt
pytest
```

### 2. Frontend
```bash
cd frontend
npm install
cp .env.local.example .env.local   # point NEXT_PUBLIC_API_BASE_URL at the backend
npm run dev                        # http://localhost:3000
```

> If port 8000 is busy, run the backend on another port (e.g. `--port 8077`) and
> set `NEXT_PUBLIC_API_BASE_URL=http://localhost:8077` in `frontend/.env.local`.

---

## Deployment

Frontend and backend deploy independently.

### Frontend → Vercel
1. Import the repo, set **Root Directory** to `frontend`.
2. Set `NEXT_PUBLIC_API_BASE_URL` to your deployed backend URL.
3. Deploy (Next.js auto-detected).

### Backend → any host with a JDK (Hugging Face Spaces / Render / Cloud Run / …)
The backend runs user Java, so the runtime image **must include a JDK** (not just
a JRE — `javac` and `jdk.jdi` are required). A ready container lives at
[`backend/Dockerfile`](backend/Dockerfile) (pre-compiles the tracer; honors
`$PORT`, defaults to 7860 for HF Spaces).

**Free, no-card path (Vercel + Hugging Face Spaces): see
[`deploy/DEPLOY.md`](deploy/DEPLOY.md)** for step-by-step instructions.

Set `TRACEFLOW_CORS_ORIGINS` to your deployed frontend URL on whichever host you use.

---

## Security model

The backend compiles and runs **arbitrary user-submitted Java**. Built-in limits:

| Limit | Value | Where |
| ----- | ----- | ----- |
| Source size | 20,000 characters (HTTP 422 above that) | `app/models/schemas.py` |
| Steps / wall clock | 1,500 steps / 12 s per trace | `Tracer.java` |
| Traced program heap | `-Xmx128m` (runaway allocation ends in `OutOfMemoryError`) | `Tracer.java` |
| Captured output | 10,000 characters, then `[output truncated]` | `Tracer.java` |
| Trace size | About 300,000 recorded values; tracing then stops early | `StepRecorder.java` |
| Tracer JVM heap | `-Xmx256m` | `tracer_runner.py` |
| Concurrent traces | 2 by default (`TRACEFLOW_MAX_CONCURRENT_TRACES`); extra requests wait up to 10 s, then get HTTP 429 | `tracer_runner.py` |

These limits contain resource exhaustion. They are **not** isolation: the traced
program can still read files and open network connections as the server user.
(The Java SecurityManager is gone as of JDK 24, so isolation has to come from
the runtime.) For a public deployment, run the backend in a container with no
outbound network, a read-only filesystem except `/tmp`, and CPU/memory limits
(for example gVisor, or a platform that offers those controls).

---

## Testing and CI

```bash
cd backend && pip install -r requirements-dev.txt && pytest   # API + tracer tests
cd frontend && npx tsc --noEmit && npm test && npm run build   # type-check, tests, build
```

`test_api.py` covers the HTTP contract (validation, 429/503 mapping) with the
tracer stubbed. `test_tracer.py` runs real Java through the JDI tracer: HashMap
state, other collections, static fields, main-class detection, recursion depth,
compile errors, uncaught exceptions, trace size, the output
cap, the heap limit and the concurrency cap. `frontend/lib/trace.test.ts` covers
rebuilding full steps and error messages. GitHub Actions runs both jobs on every push and pull request
([`.github/workflows/ci.yml`](.github/workflows/ci.yml)).

---

## Extending TraceFlow

- **A new data structure renders automatically** if it's a custom object or a
  supported `java.util` collection — no code changes needed. To special-case its
  visuals, add a branch in `frontend/components/state/ValueView.tsx`.
- **Support another collection's internals:** add a structural reader in
  `backend/tracer/src/com/traceflow/Serializer.java`.
- **Another language** (e.g. Python via `sys.settrace`): add a sibling tracer and
  branch in `tracer_runner.py`; the frontend model is language-agnostic.

---

## License

MIT.
