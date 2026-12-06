import asyncio
import logging
import secrets
import time
from collections import deque
from contextlib import asynccontextmanager, suppress
from datetime import datetime, timedelta
from time import perf_counter

import httpx
from fastapi import FastAPI, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse, Response
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .audio import MAX_CLIP_BYTES, voice_request
from .stream_audio import stream_transcription
from starlette.requests import ClientDisconnect

from .protocol import APP_VIDEO_TOOLSETS, DAILY_TOOLSETS, ROUTINE_TOOLSETS, VOICE_ROUTINE_TOOLSETS, Decision, DecisionRequest, family_toolset
from .provider import ChatProvider, GatewayError, Settings


MAX_REQUEST_BODY = 1_500_000
MAX_PARALLEL_REQUESTS = 2
MAX_REQUESTS_PER_MINUTE = 90
LOGGER = logging.getLogger("uvicorn.error")


def create_app(settings: Settings | None = None, transport: httpx.AsyncBaseTransport | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.settings = settings if settings is not None else Settings.from_environment()
        app.state.inflight = 0
        app.state.requests = deque()
        timeout = httpx.Timeout(25.0, connect=5.0, pool=3.0)
        async with httpx.AsyncClient(timeout=timeout, transport=transport, trust_env=False) as client:
            app.state.provider = ChatProvider(app.state.settings, client)
            yield

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(GatewayError)
    async def handle_error(_request: Request, error: GatewayError):
        if error.status >= 500:
            LOGGER.warning("Model decision failed (%s)", error.code)
        return JSONResponse(
            {"error": {"code": error.code, "message": error.message}},
            status_code=error.status,
            headers={"Cache-Control": "no-store"},
        )

    @app.get("/health")
    async def health(request: Request):
        profile = request.app.state.settings
        headers = {"X-Yaren-Speech": "gateway" if profile.speech_model and not profile.is_openrouter else "android", "Cache-Control": "no-store"}
        if profile.stream_model and not profile.is_openrouter:
            headers["X-Yaren-Speech-Stream"] = "pcm24"
        return JSONResponse({"status": "ok"}, headers=headers)

    @app.post("/v1/decide", response_model=Decision)
    async def decide(request: Request):
        started = perf_counter()
        state = request.app.state
        if not _authorized(request, state.settings.gateway_token):
            raise GatewayError(401, "unauthorized", "Ağ geçidi oturum anahtarını kontrol edin.")
        if state.inflight >= MAX_PARALLEL_REQUESTS or not _claim_request(state.requests):
            raise GatewayError(429, "rate_limited", "Ağ geçidi meşgul. Biraz sonra tekrar deneyin.")

        state.inflight += 1
        try:
            data = await _read_request(request)
            decision, upstream_ms = await _with_disconnect(request, state.provider, data)
            response = JSONResponse(decision.model_dump(), headers={"Cache-Control": "no-store"})
            gateway_ms = (perf_counter() - started) * 1000
            response.headers["Server-Timing"] = f"gateway;dur={gateway_ms:.3f}, upstream;dur={upstream_ms:.3f}"
            return response
        finally:
            state.inflight -= 1

    @app.websocket("/v1/speech/stream")
    async def speech_stream(websocket: WebSocket):
        state = websocket.app.state
        if not _authorized(websocket, state.settings.gateway_token):
            await websocket.close(code=1008)
            return
        if (state.settings.is_openrouter or not state.settings.stream_model or
                state.inflight >= MAX_PARALLEL_REQUESTS or not _claim_request(state.requests)):
            await websocket.close(code=1008)
            return
        state.inflight += 1
        try:
            await websocket.accept()
            await stream_transcription(websocket, state.settings.api_key, state.settings.base_url, state.settings.stream_model)
        except WebSocketDisconnect:
            pass
        except asyncio.CancelledError:
            raise
        except Exception:
            try:
                await websocket.send_json({"type": "error"})
            except Exception:
                pass
        finally:
            state.inflight -= 1
            try:
                await websocket.close()
            except Exception:
                pass
    @app.post("/v1/voice/{action}")
    async def voice(action: str, request: Request):
        state = request.app.state
        if not _authorized(request, state.settings.gateway_token):
            raise GatewayError(401, "unauthorized", "Oturum kodu geçersiz.")
        if action not in {"transcribe", "speak"}:
            raise GatewayError(404, "unknown_action", "Ses işlemi bulunamadı.")
        if state.inflight >= MAX_PARALLEL_REQUESTS or not _claim_request(state.requests):
            raise GatewayError(429, "rate_limited", "Ağ geçidi meşgul.")
        state.inflight += 1
        try:
            limit = MAX_CLIP_BYTES if action == "transcribe" else 16_384
            body = await _bounded_body(request, limit)
            headers = {"Cache-Control": "no-store"}
            if action == "transcribe":
                transcript = await voice_request(state.provider, action, audio=bytes(body))
                return JSONResponse({"text": transcript}, headers=headers)
            try:
                message = SpeechText.model_validate_json(body).text
            except ValidationError:
                raise GatewayError(422, "invalid_text", "Seslendirme metni geçersiz.") from None
            clip = await voice_request(state.provider, action, text=message)
            return Response(content=clip, media_type="audio/wav", headers=headers)
        except httpx.HTTPError:
            raise GatewayError(502, "voice_network_error", "Ses hizmetine ulaşılamadı.") from None
        finally:
            state.inflight -= 1

    return app


class SpeechText(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: str = Field(min_length=1, max_length=1800)


def _authorized(request: Request, expected: str) -> bool:
    scheme, separator, token = request.headers.get("Authorization", "").partition(" ")
    return (
        bool(separator)
        and scheme.lower() == "bearer"
        and secrets.compare_digest(token.encode("utf-8"), expected.encode("utf-8"))
    )


def _claim_request(timestamps: deque) -> bool:
    now = time.monotonic()
    while timestamps and timestamps[0] <= now - 60:
        timestamps.popleft()
    if len(timestamps) >= MAX_REQUESTS_PER_MINUTE:
        return False
    timestamps.append(now)
    return True


async def _bounded_body(request: Request, limit: int) -> bytearray:
    try:
        buffer = bytearray()
        async with asyncio.timeout(10):
            async for chunk in request.stream():
                if len(buffer) + len(chunk) > limit:
                    raise GatewayError(413, "body_too_large", "Gözlem ağ geçidi sınırını aşıyor.")
                buffer.extend(chunk)
        return buffer
    except TimeoutError:
        raise GatewayError(408, "request_timeout", "Telefon isteği zamanında tamamlayamadı.") from None
    except ClientDisconnect:
        raise GatewayError(499, "cancelled", "Telefon bağlantıyı sonlandırdı.") from None


async def _read_request(request: Request) -> DecisionRequest:
    try:
        return DecisionRequest.model_validate_json(await _bounded_body(request, MAX_REQUEST_BODY))
    except (ValueError, RecursionError):
        raise GatewayError(422, "invalid_request", "Komut, eylem geçmişi veya gözlem biçimi geçersiz.") from None


async def _with_disconnect(request: Request, provider: ChatProvider, data: DecisionRequest) -> tuple[Decision, float]:
    async def watch_disconnect():
        while (await request.receive())["type"] != "http.disconnect":
            pass

    toolset = request.headers.get("X-Yaren-Toolset", "")
    if request.headers.get("X-Yaren-Daily-Actions") == "1":
        toolset = DAILY_TOOLSETS.get(toolset, toolset)
    if request.headers.get("X-Yaren-Contract") == "3" and toolset in {*DAILY_TOOLSETS.values(), "2-chat", "2-voice-chat"}:
        toolset = "3" + toolset[1:]
    if request.headers.get("X-Yaren-Routines") == "1":
        toolset = ROUTINE_TOOLSETS.get(toolset, toolset)
        toolset = family_toolset(toolset, data.routine_context, data.family_alert_available, data.family_help_available, data.routine_write_available)
    if request.headers.get("X-Yaren-App-Video") == "1":
        toolset = APP_VIDEO_TOOLSETS.get(toolset, toolset)
    if request.headers.get("X-Yaren-Routine-Voice") == "1" and toolset in VOICE_ROUTINE_TOOLSETS:
        if data.routine_role == "guardian" and data.routine_write_available:
            toolset = "3" + ("-voice" if "-voice" in toolset else "") + "-guardian-routines-write"
        else:
            toolset = VOICE_ROUTINE_TOOLSETS[toolset]
    clock = _device_clock(request.headers.get("X-Yaren-Device-Clock", ""))
    inference = asyncio.create_task(provider.decide(data, toolset=toolset, device_clock=clock,
                                                  screen_access=request.headers.get("X-Yaren-Screen-Access")))
    disconnect = asyncio.create_task(watch_disconnect())
    try:
        done, _ = await asyncio.wait((inference, disconnect), return_when=asyncio.FIRST_COMPLETED)
        if inference not in done:
            raise GatewayError(499, "cancelled", "Telefon bağlantıyı sonlandırdı.")
        decision, elapsed = inference.result()
        if request.headers.get("X-Yaren-Local-Decisions") != "1":
            if decision.name == "routine_write" and data.routine_role != "guardian":
                decision = Decision(name=decision.name, arguments={k: v for k, v in decision.arguments.items() if k != "healthRelated"})
            if decision.name == "propose_action" and "calendar_name" in decision.arguments:
                # An older client cannot preserve a specifically named destination.
                return Decision(name="reply", arguments={"text": "Bu takvimi adıyla seçebilmek için Yaren’i güncellemen gerekiyor."}), elapsed
        return decision, elapsed
    finally:
        for task in (inference, disconnect):
            if not task.done():
                task.cancel()
                with suppress(asyncio.CancelledError):
                    await task


def _device_clock(value: str) -> str | None:
    if len(value) > 40:
        return None
    try:
        stamp = datetime.fromisoformat(value)
    except ValueError:
        return None
    offset = stamp.utcoffset()
    if offset is None or abs(offset) > timedelta(hours=14) or offset % timedelta(minutes=1):
        return None
    return stamp.isoformat(timespec="seconds")


app = create_app()
