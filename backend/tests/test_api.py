"""HTTP-level tests for the FastAPI app.

The tracer is stubbed out here, so these run without a JDK. End-to-end tracing
is covered by test_tracer.py.
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from app import main
from app.core import tracer_runner
from app.models.schemas import MAX_CODE_CHARS

client = TestClient(main.app)

VALID = "public class A { public static void main(String[] a) {} }"


def test_health():
    assert client.get("/health").json() == {"status": "ok"}


def test_rejects_non_java():
    res = client.post("/api/trace", json={"code": "print(1)", "language": "python"})
    assert res.status_code == 400


def test_rejects_empty_code():
    assert client.post("/api/trace", json={"code": ""}).status_code == 422


def test_rejects_oversized_code():
    res = client.post("/api/trace", json={"code": "x" * (MAX_CODE_CHARS + 1)})
    assert res.status_code == 422


def test_successful_trace_is_forwarded(monkeypatch: pytest.MonkeyPatch):
    fake = {"ok": True, "className": "A", "steps": [], "stdout": "hi\n", "stepCount": 0}
    monkeypatch.setattr(tracer_runner, "run_trace", lambda code: fake)
    res = client.post("/api/trace", json={"code": VALID})
    assert res.status_code == 200
    assert res.json()["stdout"] == "hi\n"


def test_exception_and_truncation_reason_are_forwarded(monkeypatch: pytest.MonkeyPatch):
    exc = {"type": "ArithmeticException", "message": "/ by zero", "line": 3}
    fake = {"ok": True, "truncated": True, "truncatedReason": "time", "exception": exc}
    monkeypatch.setattr(tracer_runner, "run_trace", lambda code: fake)
    body = client.post("/api/trace", json={"code": VALID}).json()
    assert body["exception"] == exc
    assert body["truncatedReason"] == "time"


def test_large_responses_are_compressed(monkeypatch: pytest.MonkeyPatch):
    fake = {"ok": True, "stdout": "x" * 5_000}
    monkeypatch.setattr(tracer_runner, "run_trace", lambda code: fake)
    res = client.post("/api/trace", json={"code": VALID}, headers={"Accept-Encoding": "gzip"})
    assert res.headers["content-encoding"] == "gzip"
    assert res.json()["stdout"] == "x" * 5_000


def test_busy_tracer_returns_429(monkeypatch: pytest.MonkeyPatch):
    def busy(code: str):
        raise tracer_runner.TracerBusyError("busy")

    monkeypatch.setattr(tracer_runner, "run_trace", busy)
    res = client.post("/api/trace", json={"code": VALID})
    assert res.status_code == 429
    assert res.headers["retry-after"] == "5"


def test_toolchain_failure_returns_503(monkeypatch: pytest.MonkeyPatch):
    def broken(code: str):
        raise tracer_runner.TracerError("'javac' was not found on PATH.")

    monkeypatch.setattr(tracer_runner, "run_trace", broken)
    res = client.post("/api/trace", json={"code": VALID})
    assert res.status_code == 503
