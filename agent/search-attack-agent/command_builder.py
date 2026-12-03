"""Command encapsulation layer translating agent decisions into Java server requests."""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field

from perception import WorldObservation
from ws_client import BridgeWSClient


class AgentAction(BaseModel):
    """Structured action decision produced by the LLM agent."""

    action: Literal["attack", "approach", "look_at", "stop_move", "scan", "set_targets", "idle"]
    target_uuid: str | None = Field(default=None, description="Target mob UUID for attack/approach/look_at")
    target_types: list[str] | None = Field(default=None, description="Mob type IDs for scan/set_targets")
    radius: float | None = Field(default=None, description="Optional scan radius override")
    stop_distance: float = Field(default=2.4, description="Target distance at which approach stops")
    sprint: bool = Field(default=True, description="Whether to sprint while approaching")
    require_full_cooldown: bool = Field(default=True, description="Wait for full melee swing charge")
    reason: str = Field(default="", description="Brief explanation of why this action was chosen")


class CommandResult(BaseModel):
    """Normalized execution outcome returned after dispatching a command to Java."""

    action: str
    executed: bool
    summary: str
    data: dict[str, Any] = Field(default_factory=dict)


class CommandBuilder:
    """Validates AgentAction objects and maps them to BridgeCommandHandler WebSocket requests."""

    @staticmethod
    def build_request(
        decision: AgentAction,
        observation: WorldObservation | None = None,
    ) -> tuple[str, dict[str, Any]] | None:
        """Convert an AgentAction into a (java_action, params) pair, or None for idle."""
        if decision.action == "idle":
            return None

        if decision.action == "attack":
            if not decision.target_uuid:
                raise ValueError("attack action requires target_uuid")
            if observation is not None:
                # Reject stale or unknown UUIDs before hitting the Java server.
                matched = next((m for m in observation.mobs if m.uuid == decision.target_uuid), None)
                if matched is None:
                    raise ValueError(f"target_uuid {decision.target_uuid} not present in current observation")
            return (
                "attack_entity",
                {
                    "uuid": decision.target_uuid,
                    "requireFullCooldown": decision.require_full_cooldown,
                    "lookAtTarget": True,
                },
            )

        if decision.action == "approach":
            if not decision.target_uuid:
                raise ValueError("approach action requires target_uuid")
            if observation is not None:
                matched = next((m for m in observation.mobs if m.uuid == decision.target_uuid), None)
                if matched is None:
                    raise ValueError(f"target_uuid {decision.target_uuid} not present in current observation")
            return (
                "approach_entity",
                {
                    "uuid": decision.target_uuid,
                    "stopDistance": max(1.0, min(8.0, decision.stop_distance)),
                    "sprint": decision.sprint,
                },
            )

        if decision.action == "look_at":
            if not decision.target_uuid:
                raise ValueError("look_at action requires target_uuid")
            return ("look_at", {"uuid": decision.target_uuid})

        if decision.action == "stop_move":
            return ("stop_move", {})

        if decision.action == "scan":
            params: dict[str, Any] = {}
            if decision.radius is not None:
                params["radius"] = max(1.0, min(64.0, decision.radius))
            if decision.target_types is not None:
                params["types"] = decision.target_types
            return ("scan_mobs", params)

        if decision.action == "set_targets":
            params = {}
            if decision.target_types is not None:
                params["types"] = decision.target_types
            if decision.radius is not None:
                params["radius"] = max(1.0, min(64.0, decision.radius))
            return ("set_push_config", params)

        raise ValueError(f"unsupported action: {decision.action}")

    @classmethod
    async def execute(
        cls,
        client: BridgeWSClient,
        decision: AgentAction,
        observation: WorldObservation | None = None,
    ) -> CommandResult:
        """Build, send, and summarize a command against the Java WebSocket server."""
        built = cls.build_request(decision, observation)
        if built is None:
            return CommandResult(
                action="idle",
                executed=False,
                summary=decision.reason or "No action taken",
            )

        java_action, params = built
        data = await client.request(java_action, params)
        return CommandResult(
            action=java_action,
            executed=True,
            summary=f"{java_action} -> {data}",
            data=data,
        )
