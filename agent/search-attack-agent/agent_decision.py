"""Gemini-powered search-and-attack decision agent and main execution loop."""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
from typing import Any

from command_builder import AgentAction, CommandBuilder
from perception import PerceptionModule, WorldObservation
from ws_client import BridgeCommandError, BridgeWSClient

SYSTEM_PROMPT = """You are a tactical Minecraft combat agent controlling a player via a local bridge mod.
Your job is to inspect the player's telemetry, recent events, and nearby mobs, then output ONE JSON action.

Rules:
1. Only choose targets whose "type" matches one of the allowed targetTypes (unless a recent chat event explicitly instructs otherwise).
2. Prefer attacking mobs with "inReach": true first, choosing the nearest or lowest-HP valid target.
3. If player.hp <= 6.0, prioritize safety: return "stop_move" if player.isMoving is true, otherwise "idle".
4. If valid target mobs exist in nearbyMobs with "inReach": false, return "approach" with the nearest valid target_uuid to walk smoothly toward it.
5. If player.isMoving is true and no valid target mobs remain nearby, return "stop_move" to halt movement.
6. If a recent chat event updates the target mob types, call "set_targets" with the updated target_types list.
7. Respond with ONLY valid JSON matching this schema (no markdown fences, no extra prose):
{
  "action": "attack" | "approach" | "look_at" | "stop_move" | "scan" | "set_targets" | "idle",
  "target_uuid": "<uuid or null>",
  "target_types": ["minecraft:zombie"] | null,
  "radius": null,
  "stop_distance": 2.4,
  "sprint": true,
  "require_full_cooldown": true,
  "reason": "short reason"
}
"""

GEMINI_OPENAI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai/"


class GeminiDecisionEngine:
    """Decision wrapper using the Gemini API (native google-genai SDK or OpenAI-compatible endpoint)."""

    def __init__(
        self,
        model: str = "gemini-3.8-flash",
        api_key: str | None = None,
        thinking: str = "auto",
    ) -> None:
        self.model = model
        self.thinking_effort = self._resolve_thinking_effort(model, thinking)
        self.api_key = api_key or os.getenv("GEMINI_API_KEY") or os.getenv("GOOGLE_API_KEY")
        if not self.api_key:
            raise EnvironmentError(
                "Missing Gemini API key. Set GEMINI_API_KEY (or GOOGLE_API_KEY) before running."
            )

        self._genai_client: Any = None
        self._openai_client: Any = None
        self._init_backend()

    @staticmethod
    def _resolve_thinking_effort(model: str, requested: str) -> str:
        """Pick the lowest valid thinking tier supported by the chosen Gemini model."""
        normalized = requested.strip().lower()
        if normalized != "auto":
            return normalized

        lower_model = model.lower()
        # Only Gemini 2.5 Flash variants support completely disabling thinking ("none").
        if "2.5-flash" in lower_model:
            return "none"
        # Gemini 3.8 Flash rejects "none" and "minimal"; "low" is its lowest supported tier.
        return "low"

    def _init_backend(self) -> None:
        # Prefer the official google-genai SDK when installed; otherwise reuse the installed openai SDK.
        try:
            from google import genai  # type: ignore[import-not-found]

            self._genai_client = genai.Client(api_key=self.api_key)
            return
        except ImportError:
            pass

        from openai import AsyncOpenAI

        self._openai_client = AsyncOpenAI(
            api_key=self.api_key,
            base_url=GEMINI_OPENAI_BASE_URL,
        )

    async def decide(
        self,
        observation: WorldObservation,
        events: list[dict[str, Any]],
        target_types: list[str],
    ) -> AgentAction:
        """Query Gemini with the current world state and parse a validated AgentAction."""
        user_prompt = (
            "Decide the next action from this Minecraft state:\n"
            + PerceptionModule.format_for_prompt(observation, events, target_types)
        )

        if self._genai_client is not None:
            raw_text = await self._call_google_genai(user_prompt)
        else:
            raw_text = await self._call_openai_compat(user_prompt)

        return self._parse_action(raw_text)

    async def _call_google_genai(self, user_prompt: str) -> str:
        from google.genai import types  # type: ignore[import-not-found]

        def _invoke() -> str:
            if self.thinking_effort == "none":
                thinking_cfg = types.ThinkingConfig(thinking_budget=0)
            else:
                thinking_cfg = types.ThinkingConfig(thinking_level=self.thinking_effort.upper())

            response = self._genai_client.models.generate_content(
                model=self.model,
                contents=user_prompt,
                config=types.GenerateContentConfig(
                    system_instruction=SYSTEM_PROMPT,
                    response_mime_type="application/json",
                    temperature=0.1,
                    thinking_config=thinking_cfg,
                ),
            )
            return response.text or "{}"

        return await asyncio.to_thread(_invoke)

    async def _call_openai_compat(self, user_prompt: str) -> str:
        response = await self._openai_client.chat.completions.create(
            model=self.model,
            messages=[
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": user_prompt},
            ],
            response_format={"type": "json_object"},
            temperature=0.1,
            reasoning_effort=self.thinking_effort,  # type: ignore[arg-type]
        )
        return response.choices[0].message.content or "{}"

    @staticmethod
    def _parse_action(raw_text: str) -> AgentAction:
        cleaned = raw_text.strip()
        # Strip accidental markdown code fences if the model ignores formatting instructions.
        fence_match = re.search(r"\{.*\}", cleaned, flags=re.DOTALL)
        if fence_match:
            cleaned = fence_match.group(0)
        data = json.loads(cleaned)
        return AgentAction.model_validate(data)


async def run_agent(
    uri: str,
    target_types: list[str],
    radius: float,
    interval: float,
    model: str,
    thinking: str,
) -> None:
    """Run the perception -> Gemini decision -> Java command execution loop."""
    engine = GeminiDecisionEngine(model=model, thinking=thinking)

    async with BridgeWSClient(uri=uri) as client:
        perception = PerceptionModule(client)
        await perception.configure_push(interval_ticks=5, radius=radius, types=target_types)
        print(
            f"Connected to {uri}. Watching targets={target_types}, radius={radius}, "
            f"model={model}, thinking={engine.thinking_effort}"
        )

        while True:
            obs = await perception.observe(radius=radius, types=target_types, prefer_push=True)
            events = perception.drain_recent_events()

            # Skip LLM calls when idle with no target mobs or critical events to save quota.
            is_moving = obs.player is not None and obs.player.isMoving
            if not obs.mobs and not events and not is_moving:
                await asyncio.sleep(interval)
                continue

            try:
                decision = await engine.decide(obs, events, target_types)
                if decision.action == "set_targets" and decision.target_types:
                    target_types = decision.target_types
                result = await CommandBuilder.execute(client, decision, obs)
                print(f"[Agent] {decision.action} ({decision.reason}) -> {result.summary}")
            except (BridgeCommandError, ValueError, json.JSONDecodeError) as exc:
                print(f"[Agent] Skipped or failed step: {exc}")

            await asyncio.sleep(interval)


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Minecraft search-and-attack Gemini agent")
    parser.add_argument("--uri", default="ws://127.0.0.1:8765", help="Bridge WebSocket server URI")
    parser.add_argument(
        "--targets",
        nargs="+",
        default=["minecraft:zombie", "minecraft:skeleton", "minecraft:cat"],
        help="Target mob entity types",
    )
    parser.add_argument("--radius", type=float, default=32.0, help="Mob scan radius in blocks")
    parser.add_argument("--interval", type=float, default=1.0, help="Decision loop sleep interval (s)")
    parser.add_argument("--model", default=os.getenv("GEMINI_MODEL", "gemini-3.8-flash"), help="Gemini model name")
    parser.add_argument(
        "--thinking",
        default=os.getenv("GEMINI_THINKING", "auto"),
        choices=["auto", "none", "minimal", "low", "medium", "high"],
        help="Thinking effort ('auto' picks the lowest tier supported by the model)",
    )
    return parser.parse_args()


if __name__ == "__main__":
    args = parse_args()
    try:
        asyncio.run(
            run_agent(
                uri=args.uri,
                target_types=args.targets,
                radius=args.radius,
                interval=args.interval,
                model=args.model,
                thinking=args.thinking,
            )
        )
    except KeyboardInterrupt:
        print("Agent stopped by user.")
