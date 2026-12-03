"""Shared bounds and response helpers for the DeskDiary speech route."""
import struct

from fastapi import HTTPException, Request

MODEL = "moss-transcribe-diarize-0.9b"
MAX_BYTES = 44 + 16000 * 4 * 100


async def capture_body(request: Request) -> bytes:
    if request.headers.get("content-type", "").split(";")[0] != "audio/wav":
        raise HTTPException(415, "Expected audio/wav")
    if request.headers.get("x-model") != MODEL:
        raise HTTPException(404, "Unknown local transcription model")
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > MAX_BYTES:
            raise HTTPException(413, "Audio segment is too large")
        body.extend(chunk)
    if len(body) < 48 or body[:4] != b"RIFF" or body[8:12] != b"WAVE":
        raise HTTPException(400, "Invalid WAV data")
    if struct.unpack_from("<I", body, 4)[0] + 8 != len(body):
        raise HTTPException(400, "Incomplete WAV data")
    return bytes(body)
