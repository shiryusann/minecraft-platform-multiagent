package bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Set;

/**
 * Routes incoming JSON requests from Python clients to main-thread Minecraft actions.
 * Every method in this class is invoked on the Minecraft server thread via {@code server.execute}.
 */
public class BridgeCommandHandler {
	private final BridgeEventPusher eventPusher;

	public BridgeCommandHandler(BridgeEventPusher eventPusher) {
		this.eventPusher = eventPusher;
	}

	/**
	 * Parse a raw JSON request envelope, dispatch it by {@code action},
	 * and return a standardized JSON response string.
	 */
	public String handle(MinecraftServer server, String rawMessage) {
		String requestId = null;
		String action = null;
		try {
			JsonElement parsed = JsonParser.parseString(rawMessage);
			if (!parsed.isJsonObject()) {
				return errorResponse(null, null, "request must be a JSON object");
			}

			JsonObject req = parsed.getAsJsonObject();
			if (req.has("id") && !req.get("id").isJsonNull()) {
				requestId = req.get("id").getAsString();
			}
			if (!req.has("action") || req.get("action").isJsonNull()) {
				return errorResponse(requestId, null, "missing 'action' field");
			}

			action = req.get("action").getAsString();
			JsonObject params = req.has("params") && req.get("params").isJsonObject()
					? req.getAsJsonObject("params")
					: new JsonObject();

			JsonObject data = switch (action) {
				case "status" -> handleStatus(server);
				case "scan_mobs" -> handleScanMobs(server, params);
				case "look_at" -> handleLookAt(server, params);
				case "approach_entity" -> handleApproachEntity(server, params);
				case "stop_move" -> handleStopMove();
				case "attack_entity" -> handleAttackEntity(server, params);
				case "set_push_config" -> handleSetPushConfig(params);
				default -> throw new IllegalArgumentException("unknown action: " + action);
			};

			return successResponse(requestId, action, data);
		} catch (JsonSyntaxException e) {
			return errorResponse(requestId, action, "invalid JSON: " + e.getMessage());
		} catch (IllegalArgumentException | IllegalStateException e) {
			return errorResponse(requestId, action, e.getMessage());
		}
	}

	/**
	 * Return high-level server state, active push settings, and primary player telemetry.
	 */
	private JsonObject handleStatus(MinecraftServer server) {
		JsonObject data = new JsonObject();
		data.addProperty("players", server.getPlayerCount());
		data.addProperty("gameTime", server.overworld().getGameTime());
		data.addProperty("snapshotIntervalTicks", eventPusher.getSnapshotIntervalTicks());
		data.addProperty("scanRadius", eventPusher.getScanRadius());

		JsonArray watched = new JsonArray();
		for (String type : eventPusher.getWatchedEntityTypes()) {
			watched.add(type);
		}
		data.add("watchedTypes", watched);

		ServerPlayer player = BridgeWorldHelper.findTargetPlayer(server, null);
		if (player != null) {
			data.add("player", BridgeWorldHelper.serializePlayer(player));
		}
		return data;
	}

	/**
	 * Perform an on-demand nearby mob scan with optional radius, type filter, and result limit.
	 */
	private JsonObject handleScanMobs(MinecraftServer server, JsonObject params) {
		ServerPlayer player = requirePlayer(server, getStringOrNull(params, "player"));
		double radius = params.has("radius") ? params.get("radius").getAsDouble() : eventPusher.getScanRadius();
		radius = Math.max(1.0, Math.min(64.0, radius));
		int limit = params.has("limit") ? Math.max(1, Math.min(128, params.get("limit").getAsInt())) : 32;

		Set<String> types = params.has("types") && params.get("types").isJsonArray()
				? BridgeWorldHelper.parseEntityTypeFilter(params.getAsJsonArray("types"))
				: eventPusher.getWatchedEntityTypes();

		List<Mob> mobs = BridgeWorldHelper.scanNearbyMobs(player, radius, types, limit);
		JsonArray mobArray = new JsonArray();
		for (Mob mob : mobs) {
			mobArray.add(BridgeWorldHelper.serializeMob(player, mob));
		}

		JsonObject data = new JsonObject();
		data.add("player", BridgeWorldHelper.serializePlayer(player));
		data.add("mobs", mobArray);
		return data;
	}

	/**
	 * Smoothly rotate the player's camera toward a target entity's eyes or an explicit 3D coordinate.
	 */
	private JsonObject handleLookAt(MinecraftServer server, JsonObject params) {
		ServerPlayer player = requirePlayer(server, getStringOrNull(params, "player"));
		Vec3 targetPos;
		int targetEntityId = -1;

		String uuid = getStringOrNull(params, "uuid");
		if (uuid != null) {
			Entity target = BridgeWorldHelper.findEntityByUuid(player.serverLevel(), uuid);
			if (target == null || !target.isAlive()) {
				throw new IllegalStateException("target entity not found or not alive: " + uuid);
			}
			targetEntityId = target.getId();
			targetPos = target.getEyePosition();
		} else if (params.has("x") && params.has("y") && params.has("z")) {
			targetPos = new Vec3(
					params.get("x").getAsDouble(),
					params.get("y").getAsDouble(),
					params.get("z").getAsDouble()
			);
		} else {
			throw new IllegalArgumentException("look_at requires either 'uuid' or 'x','y','z'");
		}

		float maxStep = params.has("maxStepDegrees")
				? (float) Math.max(1.0, Math.min(90.0, params.get("maxStepDegrees").getAsDouble()))
				: 12.0F;

		BridgeControlBridge clientBridge = BridgeMod.getClientBridge();
		if (clientBridge != null) {
			clientBridge.lookAtSmooth(targetEntityId, targetPos, maxStep);
		} else {
			player.lookAt(EntityAnchorArgument.Anchor.EYES, targetPos);
		}

		JsonObject data = new JsonObject();
		data.add("lookedAt", BridgeWorldHelper.serializePos(targetPos));
		data.addProperty("smooth", clientBridge != null);
		return data;
	}

	/**
	 * Start moving the local client player smoothly toward a target entity until within melee distance.
	 */
	private JsonObject handleApproachEntity(MinecraftServer server, JsonObject params) {
		ServerPlayer player = requirePlayer(server, getStringOrNull(params, "player"));
		String uuid = getStringOrNull(params, "uuid");
		if (uuid == null) {
			throw new IllegalArgumentException("approach_entity requires 'uuid'");
		}

		Entity target = BridgeWorldHelper.findEntityByUuid(player.serverLevel(), uuid);
		if (!(target instanceof LivingEntity livingTarget) || !livingTarget.isAlive()) {
			throw new IllegalStateException("target living entity not found or already dead: " + uuid);
		}

		BridgeControlBridge clientBridge = BridgeMod.getClientBridge();
		if (clientBridge == null) {
			throw new IllegalStateException("client motion controller unavailable on dedicated server");
		}

		double defaultStop = Math.max(1.5, player.entityInteractionRange() - 0.6);
		double stopDistance = params.has("stopDistance")
				? Math.max(1.0, Math.min(8.0, params.get("stopDistance").getAsDouble()))
				: defaultStop;
		boolean sprint = !params.has("sprint") || params.get("sprint").getAsBoolean();
		long timeoutMs = params.has("timeoutMs")
				? Math.max(500L, Math.min(15000L, params.get("timeoutMs").getAsLong()))
				: 4000L;

		double distance = livingTarget.distanceTo(player);
		boolean inReach = BridgeWorldHelper.isWithinAttackReach(player, livingTarget);
		if (inReach && distance <= stopDistance) {
			clientBridge.stopMotion();
			clientBridge.lookAtSmooth(livingTarget.getId(), livingTarget.getEyePosition(), 14.0F);
			JsonObject data = new JsonObject();
			data.addProperty("uuid", uuid);
			data.addProperty("moving", false);
			data.addProperty("arrived", true);
			data.addProperty("inReach", true);
			data.addProperty("distance", BridgeWorldHelper.round2(distance));
			return data;
		}

		clientBridge.approachEntity(
				livingTarget.getId(),
				livingTarget.getEyePosition(),
				stopDistance,
				sprint,
				timeoutMs
		);

		JsonObject data = new JsonObject();
		data.addProperty("uuid", uuid);
		data.addProperty("type", BridgeWorldHelper.getEntityTypeId(livingTarget));
		data.addProperty("moving", true);
		data.addProperty("arrived", false);
		data.addProperty("inReach", inReach);
		data.addProperty("distance", BridgeWorldHelper.round2(distance));
		data.addProperty("stopDistance", BridgeWorldHelper.round2(stopDistance));
		return data;
	}

	/**
	 * Halt any active client-side walking or smooth camera tracking.
	 */
	private JsonObject handleStopMove() {
		BridgeControlBridge clientBridge = BridgeMod.getClientBridge();
		if (clientBridge != null) {
			clientBridge.stopMotion();
		}
		JsonObject data = new JsonObject();
		data.addProperty("stopped", true);
		return data;
	}

	/**
	 * Execute a melee attack against a living entity identified by UUID if it is within reach
	 * and satisfies the optional attack cooldown check.
	 */
	private JsonObject handleAttackEntity(MinecraftServer server, JsonObject params) {
		ServerPlayer player = requirePlayer(server, getStringOrNull(params, "player"));
		String uuid = getStringOrNull(params, "uuid");
		if (uuid == null) {
			throw new IllegalArgumentException("attack_entity requires 'uuid'");
		}

		Entity target = BridgeWorldHelper.findEntityByUuid(player.serverLevel(), uuid);
		if (!(target instanceof LivingEntity livingTarget) || !livingTarget.isAlive()) {
			throw new IllegalStateException("target living entity not found or already dead: " + uuid);
		}

		if (!BridgeWorldHelper.isWithinAttackReach(player, livingTarget)) {
			JsonObject data = new JsonObject();
			data.addProperty("uuid", uuid);
			data.addProperty("attacked", false);
			data.addProperty("reason", "out_of_reach");
			data.addProperty("distance", BridgeWorldHelper.round2(livingTarget.distanceTo(player)));
			data.addProperty("reach", BridgeWorldHelper.round2(player.entityInteractionRange()));
			return data;
		}

		// Optionally wait until melee attack strength has mostly recharged to avoid weak spam hits.
		boolean requireFullCooldown = params.has("requireFullCooldown") && params.get("requireFullCooldown").getAsBoolean();
		float cooldownScale = player.getAttackStrengthScale(0.5F);
		if (requireFullCooldown && cooldownScale < 0.9F) {
			JsonObject data = new JsonObject();
			data.addProperty("uuid", uuid);
			data.addProperty("attacked", false);
			data.addProperty("reason", "cooldown_not_ready");
			data.addProperty("attackCooldown", BridgeWorldHelper.round2(cooldownScale));
			return data;
		}

		boolean lookAtTarget = !params.has("lookAtTarget") || params.get("lookAtTarget").getAsBoolean();
		if (lookAtTarget) {
			BridgeControlBridge clientBridge = BridgeMod.getClientBridge();
			if (clientBridge != null) {
				// Use smooth client rotation instead of snapping the camera via ServerPlayer.lookAt.
				clientBridge.lookAtSmooth(livingTarget.getId(), livingTarget.getEyePosition(), 16.0F);
			} else {
				player.lookAt(EntityAnchorArgument.Anchor.EYES, livingTarget.getEyePosition());
			}
		}

		player.attack(livingTarget);
		// Pass updateSelf=true so the client player also sees their own arm swing animation.
		player.swing(InteractionHand.MAIN_HAND, true);

		JsonObject data = new JsonObject();
		data.addProperty("uuid", uuid);
		data.addProperty("type", BridgeWorldHelper.getEntityTypeId(livingTarget));
		data.addProperty("attacked", true);
		data.addProperty("targetHp", BridgeWorldHelper.round2(livingTarget.getHealth()));
		data.addProperty("targetMaxHp", BridgeWorldHelper.round2(livingTarget.getMaxHealth()));
		data.addProperty("targetAlive", livingTarget.isAlive());
		data.addProperty("attackCooldown", BridgeWorldHelper.round2(player.getAttackStrengthScale(0.5F)));
		return data;
	}

	/**
	 * Configure active push parameters such as snapshot interval, scan radius, and mob type filters.
	 */
	private JsonObject handleSetPushConfig(JsonObject params) {
		Integer interval = params.has("intervalTicks") ? params.get("intervalTicks").getAsInt() : null;
		Double radius = params.has("radius") ? params.get("radius").getAsDouble() : null;
		Set<String> types = params.has("types") && params.get("types").isJsonArray()
				? BridgeWorldHelper.parseEntityTypeFilter(params.getAsJsonArray("types"))
				: null;

		eventPusher.updateConfig(interval, radius, types);

		JsonObject data = new JsonObject();
		data.addProperty("snapshotIntervalTicks", eventPusher.getSnapshotIntervalTicks());
		data.addProperty("scanRadius", eventPusher.getScanRadius());
		JsonArray watched = new JsonArray();
		for (String type : eventPusher.getWatchedEntityTypes()) {
			watched.add(type);
		}
		data.add("watchedTypes", watched);
		return data;
	}

	private static ServerPlayer requirePlayer(MinecraftServer server, String playerIdentifier) {
		ServerPlayer player = BridgeWorldHelper.findTargetPlayer(server, playerIdentifier);
		if (player == null) {
			throw new IllegalStateException("no matching online player found");
		}
		return player;
	}

	private static String getStringOrNull(JsonObject obj, String key) {
		if (obj.has(key) && !obj.get(key).isJsonNull()) {
			String value = obj.get(key).getAsString();
			return value.isBlank() ? null : value;
		}
		return null;
	}

	private static String successResponse(String id, String action, JsonObject data) {
		JsonObject resp = new JsonObject();
		resp.addProperty("type", "response");
		if (id != null) {
			resp.addProperty("id", id);
		}
		if (action != null) {
			resp.addProperty("action", action);
		}
		resp.addProperty("ok", true);
		resp.add("data", data);
		return BridgeWorldHelper.GSON.toJson(resp);
	}

	private static String errorResponse(String id, String action, String errorMessage) {
		JsonObject resp = new JsonObject();
		resp.addProperty("type", "response");
		if (id != null) {
			resp.addProperty("id", id);
		}
		if (action != null) {
			resp.addProperty("action", action);
		}
		resp.addProperty("ok", false);
		resp.addProperty("error", errorMessage);
		return BridgeWorldHelper.GSON.toJson(resp);
	}
}
