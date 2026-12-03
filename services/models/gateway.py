"""Serve DeskDiary's model API using a local MOSS worker and an OpenAI-compatible chat service."""

import asyncio
import hmac
import json
import logging
import os
import sqlite3
import sys
from contextlib import asynccontextmanager
from pathlib import Path

import httpx
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import Response, StreamingResponse
from starlette.background import BackgroundTask

from office_audio import MODEL as SPEECH_MODEL, capture_body
from office_lexicon import enrich_group


ROOT = Path(__file__).resolve().parent
CHAT_MODEL = "qwen3.8-27b-8bit-mtp"
CHAT_FIELDS = {
    "messages", "temperature", "max_tokens", "store", "stream",
    "stream_options", "chat_template_kwargs",
}
LOG = logging.getLogger("deskdiary.models")


@asynccontextmanager
async def lifespan(app):
    token = os.environ.get("DESKDIARY_ACCESS_TOKEN", "")
    base = os.environ.get("QWEN_BASE_URL", "").rstrip("/")
    speech_path = os.environ.get("MOSS_MODEL_DIR", "")
    if not token or not base.startswith(("http://", "https://")) or not speech_path:
        raise RuntimeError("Set DESKDIARY_ACCESS_TOKEN, QWEN_BASE_URL and MOSS_MODEL_DIR")
    app.state.access_token = token
    app.state.speech_model = Path(speech_path).expanduser()
    app.state.speech_python = os.environ.get("MOSS_PYTHON") or sys.executable
    app.state.chat_model = os.environ.get("QWEN_UPSTREAM_MODEL", CHAT_MODEL)
    app.state.lock = asyncio.Lock()
    upstream_token = os.environ.get("QWEN_UPSTREAM_TOKEN", "")
    headers = {"Authorization": "Bearer " + upstream_token} if upstream_token else {}
    async with httpx.AsyncClient(
        base_url=base + "/", headers=headers, timeout=httpx.Timeout(450, connect=5),
        follow_redirects=False, trust_env=False,
    ) as client:
        app.state.chat = client
        yield


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.middleware("http")
async def check_access(request, call_next):
    header = request.headers.get("Authorization", "")
    expected = "Bearer " + app.state.access_token
    if not hmac.compare_digest(header.encode(), expected.encode()):
        return Response(status_code=401)
    return await call_next(request)


@app.get("/health/liveliness")
async def health():
    if not app.state.speech_model.is_dir():
        raise HTTPException(503, "MOSS model directory is unavailable")
    try:
        check = await app.state.chat.get("models", timeout=5)
        if not check.is_success:
            raise HTTPException(503, "Qwen service is unavailable")
    except httpx.HTTPError:
        raise HTTPException(503, "Qwen service is unavailable") from None
    return {"status": "ok"}


@app.post("/v1/audio/transcriptions")
async def transcriptions(request: Request):
    if request.headers.get("X-Model") != SPEECH_MODEL:
        raise HTTPException(400, "Unsupported transcription model")
    raw = await capture_body(request)
    async with app.state.lock:
        if not app.state.speech_model.is_dir():
            raise HTTPException(503, "MOSS model directory is unavailable")
        try:
            worker = await asyncio.create_subprocess_exec(
                app.state.speech_python, str(ROOT / "office_asr_worker.py"), str(app.state.speech_model),
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL,
                env={**os.environ, "HF_HUB_OFFLINE": "1"},
            )
        except OSError:
            raise HTTPException(503, "MOSS worker could not start") from None
        try:
            output, _ = await asyncio.wait_for(worker.communicate(raw), timeout=150)
        except BaseException as error:
            if worker.returncode is None:
                worker.kill()
                await asyncio.shield(worker.wait())
            if isinstance(error, TimeoutError):
                raise HTTPException(504, "MOSS did not finish in time") from None
            raise
        if worker.returncode == 2:
            raise HTTPException(400, "Invalid stereo WAV")
        if worker.returncode != 0:
            raise HTTPException(502, "MOSS transcription failed")
        try:
            result = json.loads(output)
        except ValueError:
            raise HTTPException(502, "MOSS produced invalid JSON") from None
        return result


@app.post("/v1/chat/completions")
async def chat(request: Request):
    try:
        body = json.loads(await read_json_body(request))
    except ValueError:
        raise HTTPException(400, "Expected a JSON request") from None
    if not isinstance(body, dict) or body.get("model") != CHAT_MODEL:
        raise HTTPException(400, "Unsupported chat model")
    payload = {k: v for k, v in body.items() if k in CHAT_FIELDS}
    if not isinstance(payload.get("messages"), list):
        raise HTTPException(400, "Expected chat messages")
    try:
        payload = await asyncio.to_thread(enrich_group, payload)
    except (OSError, ValueError, sqlite3.Error):
        LOG.info("Glossary unavailable; using original prompt")
    payload["model"] = app.state.chat_model
    client = app.state.chat
    lock = app.state.lock
    await lock.acquire()
    try:
        upstream = await client.send(client.build_request("POST", "chat/completions", json=payload), stream=True)
    except BaseException as error:
        lock.release()
        if isinstance(error, httpx.HTTPError):
            raise HTTPException(502, "Qwen service is unavailable") from None
        raise

    released = False

    async def release():
        nonlocal released
        if released:
            return
        released = True
        try:
            await upstream.aclose()
        finally:
            lock.release()

    content_type = upstream.headers.get("content-type", "application/json")
    if "text/event-stream" in content_type:
        async def stream():
            try:
                async for part in upstream.aiter_bytes():
                    yield part
            finally:
                await asyncio.shield(release())

        return StreamingResponse(stream(), status_code=upstream.status_code, media_type=content_type,
                                 background=BackgroundTask(release))
    try:
        return Response(await upstream.aread(), status_code=upstream.status_code, media_type=content_type)
    finally:
        await release()


async def read_json_body(request):
    body = bytearray()
    async for part in request.stream():
        if len(body) + len(part) > 2_000_000:
            raise HTTPException(413, "Chat request is too large")
        body.extend(part)
    return body
