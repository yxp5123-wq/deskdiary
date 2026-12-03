"""Transcribe both channels and retain any channel that needs review."""
import io
import json
import re
import sys
import wave
from contextlib import closing, redirect_stdout
from pathlib import Path

import numpy as np
from mlx_audio.stt import load


SAMPLE_RATE = 16000
TOKEN_LIMIT = 4096
SPEAKER_ONLY_PROMPT = "转录为文本，使用 [S01] [S02] [S03]等说话人标签。"
SEGMENT = re.compile(
    r"\[(\d+(?:\.\d+)?)\]\[(S\d+)\](.*?)\[(\d+(?:\.\d+)?)\]",
    re.DOTALL,
)
TAGS = re.compile(r"\[(?:S\d+|\d+(?:\.\d+)?)\]")


def has_words(text):
    return any(character.isalnum() for character in TAGS.sub("", text))


def decode_with_timestamps(model, samples):
    """Detect a sequence of empty speaker segments before it exhausts the budget."""
    tokens = []
    has_timed_text = False
    reason = ""
    with closing(model.stream_generate(samples, max_tokens=TOKEN_LIMIT)) as output:
        for token, _ in output:
            tokens.append(int(token))
            if not has_timed_text and len(tokens) % 64 == 0:
                text = model._tokenizer.decode(tokens, skip_special_tokens=True)
                segments = list(SEGMENT.finditer(text))
                has_timed_text = any(has_words(segment[3]) for segment in segments)
                if len(segments) >= 8 and not has_timed_text:
                    reason = "empty_tag_loop"
                    break
    if not reason and len(tokens) >= TOKEN_LIMIT:
        reason = "token_limit"
    return model._tokenizer.decode(tokens, skip_special_tokens=True).strip(), reason


def timed_segments(text, duration):
    segments = []
    has_invalid_timestamps = False
    for match in SEGMENT.finditer(text):
        begin, speaker, body, end = match.groups()
        body = body.strip()
        if not has_words(body):
            continue
        start, finish = float(begin), float(end)
        # Leave room for timestamp rounding near the end of a clip.
        if finish < start or start >= duration or finish > duration + 0.25:
            has_invalid_timestamps = True
            continue
        segments.append({"start": start, "end": min(finish, duration), "speaker": speaker, "text": body})
    return segments, has_invalid_timestamps


def transcribe_channel(model, pcm, index):
    track = {"channel": index + 1, "segments": []}
    if not np.any(pcm):
        return track
    samples = pcm.astype(np.float32) / 32768.0
    raw, reason = decode_with_timestamps(model, samples)
    segments, invalid_time = timed_segments(raw, len(samples) / SAMPLE_RATE)
    track["segments"] = segments
    if not reason and invalid_time:
        reason = "invalid_timestamps"
    if not reason and not segments:
        reason = "no_timed_text"
    if not reason:
        return track

    fallback = model.generate(samples, temperature=0.0, max_tokens=TOKEN_LIMIT, prompt=SPEAKER_ONLY_PROMPT)
    track["needs_review"] = True
    track["review_reason"] = reason
    # Untimed fallback text is review material. The daily report uses validated segments.
    if fallback.generation_tokens < TOKEN_LIMIT and has_words(fallback.text):
        track["review_text"] = fallback.text.strip()
    elif reason in ("invalid_timestamps", "no_timed_text") and has_words(raw):
        track["review_text"] = raw
    return track


def transcribe(raw, model_path):
    with wave.open(io.BytesIO(raw), "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (2, 2, SAMPLE_RATE):
            raise ValueError("Expected 16 kHz stereo PCM16 WAV")
        frames = audio.getnframes()
        if not 0 < frames <= SAMPLE_RATE * 100:
            raise ValueError("Audio segments must be at most 100 seconds")
        pcm = np.frombuffer(audio.readframes(frames), dtype="<i2")
        if pcm.size != frames * 2:
            raise ValueError("Audio body is truncated")
    pcm = pcm.reshape((-1, 2))
    model = load(model_path) if np.any(pcm) else None
    tracks = [transcribe_channel(model, pcm[:, index], index) for index in range(2)]
    return {"model": "moss-transcribe-diarize-0.9b", "tracks": tracks}


if __name__ == "__main__":
    try:
        with redirect_stdout(sys.stderr):
            output = transcribe(sys.stdin.buffer.read(), Path(sys.argv[1]))
        print(json.dumps(output, ensure_ascii=False, allow_nan=False))
    except Exception as error:
        print(type(error).__name__, file=sys.stderr)
        sys.exit(2 if isinstance(error, (ValueError, wave.Error, EOFError)) else 1)
