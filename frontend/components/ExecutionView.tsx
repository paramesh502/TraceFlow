"use client";

import type { TraceResponse, UncaughtException } from "@/lib/types";
import { CallStackView } from "./CallStackView";
import { ExplainPanel } from "./ExplainPanel";

interface ExecutionViewProps {
  code: string;
  result: TraceResponse | null;
  index: number;
  error: string | null;
  isLoading: boolean;
}

/**
 * Right pane. Shows the program state for the current step: the call stack with
 * all variables and data structures, plus program output. Compile/runtime
 * problems and the empty state are handled here too.
 */
export function ExecutionView({ code, result, index, error, isLoading }: ExecutionViewProps) {
  return (
    <div className="flex h-full flex-col">
      <div className="flex items-center justify-between border-b border-surface-border px-4 py-2.5">
        <h2 className="text-xs font-semibold uppercase tracking-wide text-slate-400">
          Program State
        </h2>
        {result?.ok && result.steps.length > 0 && (
          <span className="rounded-full bg-surface px-2.5 py-0.5 text-[11px] text-slate-400">
            {result.steps[index]?.frames[0]?.className ?? result.className} · line {result.steps[index]?.line}
          </span>
        )}
      </div>

      <div className="min-h-0 flex-1 overflow-auto p-4">
        {result?.ok && !error && !isLoading && result.exception && (
          <Notice>{describeException(result.exception)}</Notice>
        )}
        {result?.ok && !error && !isLoading && result.truncated && (
          <Notice>{TRUNCATED[result.truncatedReason ?? "unknown"]}</Notice>
        )}
        {result?.ok && result.steps.length > 0 && (
          <div className="mb-4">
            <ExplainPanel
              key={index}
              code={code}
              step={result.steps[index]}
              prevStep={index > 0 ? result.steps[index - 1] : null}
            />
          </div>
        )}
        <Body code={code} result={result} index={index} error={error} isLoading={isLoading} />
      </div>

      {result?.ok && (result.steps[index]?.stdout ?? result.stdout) && (
        <OutputPanel text={result.steps[index]?.stdout ?? ""} />
      )}
    </div>
  );
}

const TRUNCATED = {
  steps: "Tracing stopped at the step limit. Later steps are not shown.",
  time: "Tracing stopped at the time limit. The program may have an infinite loop or be waiting for input.",
  size: "Tracing stopped because the program's data grew too large. Try a smaller input.",
  unknown: "Tracing stopped early. Later steps are not shown.",
};

function describeException({ type, message, line }: UncaughtException): string {
  const where = line ? ` on line ${line}` : "";
  return `The program stopped with ${type}${where}${message ? `: ${message}` : "."}`;
}

function Notice({ children }: { children: React.ReactNode }) {
  return (
    <p role="status" className="mb-4 rounded-lg border border-active/30 bg-active/5 px-3 py-2 text-xs text-slate-300">
      {children}
    </p>
  );
}

function Body({ result, index, error, isLoading }: ExecutionViewProps) {
  if (error) {
    return (
      <div className="mx-auto mt-10 max-w-md text-center">
        <div className="mb-2 text-2xl">⚠️</div>
        <p className="text-sm text-slate-300">{error}</p>
      </div>
    );
  }
  if (isLoading) {
    return <p className="mt-10 animate-pulse text-center text-sm text-slate-500">Compiling &amp; tracing…</p>;
  }
  if (!result) {
    return (
      <div className="mx-auto mt-10 max-w-xs text-center text-slate-500">
        <div className="mb-3 text-3xl">▶</div>
        <p className="text-sm">
          Paste Java code and click <span className="text-accent-hover">Run &amp; Trace</span> to
          step through its execution.
        </p>
      </div>
    );
  }

  // Compile or runtime problem reported by the tracer.
  if (!result.ok) {
    return (
      <div className="mx-auto mt-6 max-w-lg">
        <div className="mb-2 text-sm font-semibold text-active">
          {result.stage === "compile" ? "Compilation error" : "Could not run"}
        </div>
        <pre className="whitespace-pre-wrap rounded-lg border border-active/30 bg-active/5 p-3 font-mono text-xs text-slate-300">
          {result.error}
        </pre>
      </div>
    );
  }

  if (result.steps.length === 0) {
    return (
      <div className="mx-auto mt-10 max-w-md text-center text-slate-400">
        <p className="text-sm">Program ran but produced no traceable steps.</p>
        {result.stdout && (
          <pre className="mt-3 whitespace-pre-wrap rounded-lg bg-surface-raised p-3 text-left font-mono text-xs">
            {result.stdout}
          </pre>
        )}
      </div>
    );
  }

  const step = result.steps[index];
  const prevStep = index > 0 ? result.steps[index - 1] : null;
  return <CallStackView step={step} prevStep={prevStep} />;
}

function OutputPanel({ text }: { text: string }) {
  return (
    <div className="border-t border-surface-border bg-surface-raised px-4 py-2">
      <div className="mb-1 text-[10px] uppercase tracking-wide text-slate-500">Output</div>
      <pre className="max-h-24 overflow-auto whitespace-pre-wrap font-mono text-xs text-emerald-300">
        {text || " "}
      </pre>
    </div>
  );
}
