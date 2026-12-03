"""Perception module for fetching and normalizing player and nearby-mob state."""

from __future__ import annotations

import json
from typing import Any

from pydantic import BaseModel, Field

from ws_client import BridgeWSClient


class Vec3(BaseModel):
    x: float
    y: float
    z: float


class PlayerState(BaseModel):
    uuid: str
    name: str
    hp: float
    maxHp: float
    food: int
    attackCooldown: float
    interactionRange: float
    isMoving: bool = False
    dimension: str
    pos: Vec3


class MobInfo(BaseModel):
    uuid: str
    type: str
    name: str
    hp: float
    maxHp: float
    distance: float
    inReach: bool
    pos: Vec3


class WorldObservation(BaseModel):
    gameTime: int = 0
    player: PlayerState | None = None
    mobs: list[MobInfo] = Field(default_factory=list)


class PerceptionModule:
    """Queries and parses Minecraft world telemetry via BridgeWSClient."""

    def __init__(self, client: BridgeWSClient) -> None:
        self.client = client
        self._last_consumed_seq = 0

    async def configure_push(
        self,
        interval_ticks: int = 5,
        radius: float = 16.0,
        types: list[str] | None = None,
    ) -> dict[str, Any]:
        """Configure server-side active push cadence, scan radius, and mob type filters."""
        params: dict[str, Any] = {
            "intervalTicks": interval_ticks,
            "radius": radius,
        }
        if types is not None:
            params["types"] = types
        return await self.client.request("set_push_config", params)

    async def fetch_status(self) -> dict[str, Any]:
        """Request current server status and active push configuration."""
        return await self.client.request("status")

    async def scan_mobs(
        self,
        radius: float = 16.0,
        types: list[str] | None = None,
        limit: int = 32,
        player: str | None = None,
    ) -> WorldObservation:
        """Actively request a fresh nearby-mob scan from the Java server."""
        params: dict[str, Any] = {"radius": radius, "limit": limit}
        if types:
            params["types"] = types
        if player:
            params["player"] = player

        data = await self.client.request("scan_mobs", params)
        return self._parse_observation(data)

    async def observe(
        self,
        radius: float = 16.0,
        types: list[str] | None = None,
        prefer_push: bool = True,
    ) -> WorldObservation:
        """Return the latest pushed snapshot when fresh, or fall back to an active scan."""
        if prefer_push:
            seq, snapshot = self.client.get_latest_snapshot()
            if snapshot is not None and seq > self._last_consumed_seq:
                self._last_consumed_seq = seq
                return self._parse_observation(snapshot)
        return await self.scan_mobs(radius=radius, types=types)

    def drain_recent_events(self, limit: int = 20) -> list[dict[str, Any]]:
        """Retrieve discrete combat or chat events queued since the last decision step."""
        return self.client.drain_events(limit=limit)

    @staticmethod
    def format_for_prompt(
        obs: WorldObservation,
        events: list[dict[str, Any]],
        target_types: list[str],
    ) -> str:
        """Render observation and recent events into a compact JSON block for LLM reasoning."""
        payload: dict[str, Any] = {
            "targetTypes": target_types,
            "gameTime": obs.gameTime,
            "player": obs.player.model_dump() if obs.player else None,
            "nearbyMobs": [mob.model_dump() for mob in obs.mobs],
            "recentEvents": events,
        }
        return json.dumps(payload, ensure_ascii=False, indent=2)

    @staticmethod
    def _parse_observation(data: dict[str, Any]) -> WorldObservation:
        player_raw = data.get("player")
        player = PlayerState.model_validate(player_raw) if isinstance(player_raw, dict) else None
        mobs_raw = data.get("mobs") or []
        mobs = [MobInfo.model_validate(item) for item in mobs_raw]
        return WorldObservation(
            gameTime=int(data.get("gameTime", 0)),
            player=player,
            mobs=mobs,
        )
