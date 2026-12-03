"""WebSocket client for communicating with the Minecraft bridge-mod Java server."""

from __future__ import annotations

import asyncio
import json
import uuid
from collections import deque
from typing import Any

import websockets
from websockets.exceptions import ConnectionClosed


class BridgeCommandError(RuntimeError):
    """Raised when the Java server rejects a request or returns ok=false."""


class BridgeWSClient:
    """Async WebSocket client supporting ID-matched requests and server-pushed events."""

    def __init__(self, uri: str = "ws://127.0.0.1:8765", max_events: int = 100) -> None:
        self.uri = uri
        self._ws: Any = None
        self._recv_task: asyncio.Task[None] | None = None
        self._pending: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self._latest_snapshot: dict[str, Any] | None = None
        self._snapshot_seq: int = 0
        self._events: deque[dict[str, Any]] = deque(maxlen=max_events)
        self._closed_error: Exception | None = None

    async def __aenter__(self) -> BridgeWSClient:
        await self.connect()
        return self

    async def __aexit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        await self.close()

    @property
    def is_connected(self) -> bool:
        return self._ws is not None and self._recv_task is not None and not self._recv_task.done()

    async def connect(self) -> None:
        """Open the WebSocket connection and start the background receiver task."""
        if self.is_connected:
            return
        self._closed_error = None
        self._ws = await websockets.connect(self.uri)
        self._recv_task = asyncio.create_task(self._receive_loop())

    async def close(self) -> None:
        """Close the WebSocket connection and fail any pending requests cleanly."""
        if self._recv_task is not None:
            self._recv_task.cancel()
            try:
                await self._recv_task
            except asyncio.CancelledError:
                pass
            self._recv_task = None

        if self._ws is not None:
            await self._ws.close()
            self._ws = None

        self._fail_all_pending(RuntimeError("WebSocket client closed"))

    async def request(
        self,
        action: str,
        params: dict[str, Any] | None = None,
        timeout: float = 5.0,
    ) -> dict[str, Any]:
        """Send a JSON request envelope and await its ID-matched response payload."""
        if not self.is_connected:
            raise ConnectionError(f"Not connected to {self.uri}")

        req_id = uuid.uuid4().hex[:12]
        loop = asyncio.get_running_loop()
        future: asyncio.Future[dict[str, Any]] = loop.create_future()
        self._pending[req_id] = future

        payload = {
            "type": "request",
            "id": req_id,
            "action": action,
            "params": params or {},
        }
        try:
            await self._ws.send(json.dumps(payload))
            response = await asyncio.wait_for(future, timeout=timeout)
        except Exception:
            self._pending.pop(req_id, None)
            raise

        if not response.get("ok", False):
            raise BridgeCommandError(response.get("error", f"action '{action}' failed"))
        return response.get("data", {})

    def get_latest_snapshot(self) -> tuple[int, dict[str, Any] | None]:
        """Return the latest pushed world_snapshot along with its monotonic sequence number."""
        return self._snapshot_seq, self._latest_snapshot

    def drain_events(self, limit: int = 20) -> list[dict[str, Any]]:
        """Pop up to `limit` discrete events pushed by the Java server."""
        drained: list[dict[str, Any]] = []
        while self._events and len(drained) < limit:
            drained.append(self._events.popleft())
        return drained

    async def _receive_loop(self) -> None:
        """Continuously read incoming WebSocket frames and route responses vs. push events."""
        try:
            async for raw in self._ws:
                try:
                    msg = json.loads(raw)
                except json.JSONDecodeError:
                    continue

                msg_type = msg.get("type")
                if msg_type == "response":
                    req_id = msg.get("id")
                    if req_id and req_id in self._pending:
                        fut = self._pending.pop(req_id)
                        if not fut.done():
                            fut.set_result(msg)
                elif msg_type == "event":
                    self._handle_event(msg)
        except ConnectionClosed as exc:
            self._closed_error = exc
            self._fail_all_pending(exc)
        except Exception as exc:
            self._closed_error = exc
            self._fail_all_pending(exc)

    def _handle_event(self, msg: dict[str, Any]) -> None:
        event_name = msg.get("event")
        data = msg.get("data")
        if event_name == "world_snapshot" and isinstance(data, dict):
            # Keep only the newest snapshot so slow LLM decisions never read stale tick queues.
            self._latest_snapshot = data
            self._snapshot_seq += 1
        else:
            self._events.append(msg)

    def _fail_all_pending(self, exc: Exception) -> None:
        for req_id, fut in list(self._pending.items()):
            if not fut.done():
                fut.set_exception(exc)
            self._pending.pop(req_id, None)
