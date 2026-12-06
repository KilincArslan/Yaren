"""One bounded, transcription-only stream; no audio or text is logged or stored."""
import asyncio
import base64
import json
from urllib.parse import urlsplit

import websockets
from fastapi import WebSocket, WebSocketDisconnect

MAX_STREAM_BYTES = 1_500_000
MAX_CHUNK_BYTES = 19_200
MAX_TEXT = 1000


async def stream_transcription(client: WebSocket, api_key: str, base_url: str, model: str) -> None:
    endpoint = urlsplit(base_url)
    upstream_url = endpoint._replace(scheme="wss" if endpoint.scheme == "https" else "ws",
                                     path=endpoint.path.rstrip("/") + "/realtime",
                                     query="intent=transcription").geturl()
    async with asyncio.timeout(55):
        async with websockets.connect(
            upstream_url,
            additional_headers={"Authorization": f"Bearer {api_key}"},
            open_timeout=8, close_timeout=2, max_size=64_000, proxy=None,
        ) as upstream:
            await upstream.send(json.dumps({"type": "session.update", "session": {
                "type": "transcription", "audio": {"input": {
                    "format": {"type": "audio/pcm", "rate": 24000},
                    "transcription": {"model": model}, "turn_detection": None,
                }},
            }}))
            async with asyncio.timeout(8):
                while True:
                    event = json.loads(await upstream.recv())
                    if event.get("type") == "error":
                        raise ValueError("upstream session rejected")
                    if event.get("type") == "session.updated":
                        config = event.get("session", {}).get("audio", {}).get("input", {})
                        if config.get("transcription", {}).get("model") != model:
                            raise ValueError("unexpected transcription model")
                        break
            await client.send_json({"type": "ready"})
            committed = asyncio.Event()
            done = asyncio.Event()
            state = {"item": None, "partial_item": None, "text": "", "pending": {}}

            async def receive_upstream():
                while True:
                    event = json.loads(await upstream.recv())
                    kind = event.get("type")
                    if kind in {"error", "conversation.item.input_audio_transcription.failed"}:
                        raise ValueError("upstream transcription failed")
                    if kind == "input_audio_buffer.committed":
                        item = event.get("item_id")
                        if not isinstance(item, str) or not item or state["item"] is not None:
                            raise ValueError("invalid commit")
                        if state["partial_item"] not in (None, item):
                            raise ValueError("mismatched audio item")
                        state["item"] = item
                        committed.set()
                        pending = state["pending"].pop(item, None)
                        if pending is not None:
                            await finish(pending)
                            return
                    elif kind == "conversation.item.input_audio_transcription.delta":
                        item, delta = event.get("item_id"), event.get("delta")
                        if not isinstance(item, str) or not isinstance(delta, str):
                            raise ValueError("invalid delta")
                        if state["item"] not in (None, item) or state["partial_item"] not in (None, item):
                            raise ValueError("mismatched audio item")
                        state["partial_item"] = item
                        state["text"] += delta
                        if len(state["text"]) > MAX_TEXT:
                            raise ValueError("transcript too long")
                        await client.send_json({"type": "partial", "text": state["text"]})
                    elif kind == "conversation.item.input_audio_transcription.completed":
                        item, text = event.get("item_id"), event.get("transcript")
                        if not isinstance(item, str) or not isinstance(text, str):
                            raise ValueError("invalid final")
                        if state["item"] is None:
                            if state["pending"]: raise ValueError("multiple finals")
                            state["pending"][item] = text
                        elif item == state["item"]:
                            await finish(text)
                            return
                        else:
                            raise ValueError("mismatched final")

            async def finish(text: str):
                text = text.strip()
                if not text or len(text) > MAX_TEXT:
                    raise ValueError("invalid transcript")
                await client.send_json({"type": "final", "text": text})
                done.set()

            async def send_audio():
                total = 0
                while True:
                    message = await client.receive()
                    if message["type"] == "websocket.disconnect":
                        raise WebSocketDisconnect()
                    chunk = message.get("bytes")
                    if chunk is not None:
                        if not chunk or len(chunk) > MAX_CHUNK_BYTES or len(chunk) % 2 or total + len(chunk) > MAX_STREAM_BYTES:
                            raise ValueError("invalid audio frame")
                        total += len(chunk)
                        await upstream.send(json.dumps({"type": "input_audio_buffer.append", "audio": base64.b64encode(chunk).decode("ascii")}))
                    else:
                        raw = message.get("text")
                        if not isinstance(raw, str) or len(raw) > 128:
                            raise ValueError("invalid control")
                        command = json.loads(raw)
                        if command == {"type": "cancel"}:
                            return
                        if command != {"type": "finish"} or total < 4800:
                            raise ValueError("invalid finish")
                        await upstream.send(json.dumps({"type": "input_audio_buffer.commit"}))
                        await done.wait()
                        return

            reader = asyncio.create_task(receive_upstream())
            writer = asyncio.create_task(send_audio())
            try:
                completed, _ = await asyncio.wait({reader, writer}, return_when=asyncio.FIRST_COMPLETED)
                for task in completed:
                    task.result()
            finally:
                for task in (reader, writer): task.cancel()
                await asyncio.gather(reader, writer, return_exceptions=True)
