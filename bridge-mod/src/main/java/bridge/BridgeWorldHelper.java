package bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Shared stateless helpers for querying players, scanning mobs, checking melee reach,
 * and serializing Minecraft entities into JSON payloads.
 */
public final class BridgeWorldHelper {
	public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private BridgeWorldHelper() {
	}

	/**
	 * Resolve an online player by username or UUID, falling back to the first online player
	 * when no identifier is provided (useful for singleplayer or single-bot sessions).
	 */
	public static ServerPlayer findTargetPlayer(MinecraftServer server, String playerIdentifier) {
		List<ServerPlayer> players = server.getPlayerList().getPlayers();
		if (players.isEmpty()) {
			return null;
		}
		if (playerIdentifier == null || playerIdentifier.isBlank()) {
			return players.get(0);
		}

		for (ServerPlayer player : players) {
			if (player.getGameProfile().getName().equalsIgnoreCase(playerIdentifier)
					|| player.getStringUUID().equalsIgnoreCase(playerIdentifier)) {
				return player;
			}
		}
		return null;
	}

	/**
	 * Parse a JSON array of entity type IDs into normalized lowercase resource names.
	 * Short names without a namespace default to "minecraft:" (e.g. "zombie" -> "minecraft:zombie").
	 */
	public static Set<String> parseEntityTypeFilter(JsonArray array) {
		if (array == null || array.isEmpty()) {
			return Collections.emptySet();
		}
		Set<String> types = new HashSet<>();
		for (JsonElement element : array) {
			if (element.isJsonPrimitive()) {
				String raw = element.getAsString().trim().toLowerCase(Locale.ROOT);
				if (!raw.isEmpty()) {
					types.add(raw.contains(":") ? raw : "minecraft:" + raw);
				}
			}
		}
		return types;
	}

	/**
	 * Return the registry ID string of an entity's type (e.g. "minecraft:zombie").
	 */
	public static String getEntityTypeId(Entity entity) {
		ResourceLocation key = EntityType.getKey(entity.getType());
		return key != null ? key.toString() : "unknown";
	}

	/**
	 * Scan living mobs within a spherical radius around the player, optionally filtered
	 * by entity type IDs, sorted from nearest to farthest and capped at {@code maxCount}.
	 */
	public static List<Mob> scanNearbyMobs(ServerPlayer player, double radius, Set<String> typeFilter, int maxCount) {
		ServerLevel level = player.serverLevel();
		Vec3 origin = player.position();
		AABB searchBox = player.getBoundingBox().inflate(radius);
		double maxDistSqr = radius * radius;

		List<Mob> mobs = level.getEntitiesOfClass(Mob.class, searchBox, mob -> {
			if (!mob.isAlive()) {
				return false;
			}
			// AABB queries return a cube; enforce true spherical distance.
			if (mob.distanceToSqr(origin) > maxDistSqr) {
				return false;
			}
			if (typeFilter != null && !typeFilter.isEmpty()) {
				return typeFilter.contains(getEntityTypeId(mob));
			}
			return true;
		});

		mobs.sort(Comparator.comparingDouble(mob -> mob.distanceToSqr(origin)));
		if (mobs.size() > maxCount) {
			return mobs.subList(0, maxCount);
		}
		return mobs;
	}

	/**
	 * Check whether the target's hitbox is within the player's melee interaction reach.
	 * Measuring from eye position to the target's AABB avoids underestimating reach on large mobs.
	 */
	public static boolean isWithinAttackReach(ServerPlayer player, Entity target) {
		if (target.level() != player.serverLevel()) {
			return false;
		}
		double reach = player.entityInteractionRange();
		return target.getBoundingBox().distanceToSqr(player.getEyePosition()) <= reach * reach;
	}

	/**
	 * Safely look up an entity by UUID string, returning null if the UUID format is invalid.
	 */
	public static Entity findEntityByUuid(ServerLevel level, String rawUuid) {
		try {
			UUID uuid = UUID.fromString(rawUuid);
			return level.getEntity(uuid);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * Serialize player state fields needed for agent combat and survival decisions.
	 */
	public static JsonObject serializePlayer(ServerPlayer player) {
		JsonObject obj = new JsonObject();
		obj.addProperty("uuid", player.getStringUUID());
		obj.addProperty("name", player.getGameProfile().getName());
		obj.addProperty("hp", round2(player.getHealth()));
		obj.addProperty("maxHp", round2(player.getMaxHealth()));
		obj.addProperty("food", player.getFoodData().getFoodLevel());
		obj.addProperty("attackCooldown", round2(player.getAttackStrengthScale(0.5F)));
		obj.addProperty("interactionRange", round2(player.entityInteractionRange()));
		BridgeControlBridge clientBridge = BridgeMod.getClientBridge();
		obj.addProperty("isMoving", clientBridge != null && clientBridge.isMoving());
		obj.addProperty("dimension", player.serverLevel().dimension().location().toString());
		obj.add("pos", serializePos(player.position()));
		return obj;
	}

	/**
	 * Serialize a mob's identity, health, distance, reachability, and world coordinates.
	 */
	public static JsonObject serializeMob(ServerPlayer viewer, Mob mob) {
		JsonObject obj = new JsonObject();
		obj.addProperty("uuid", mob.getStringUUID());
		obj.addProperty("type", getEntityTypeId(mob));
		obj.addProperty("name", mob.getName().getString());
		obj.addProperty("hp", round2(mob.getHealth()));
		obj.addProperty("maxHp", round2(mob.getMaxHealth()));
		obj.addProperty("distance", round2(mob.distanceTo(viewer)));
		obj.addProperty("inReach", isWithinAttackReach(viewer, mob));
		obj.add("pos", serializePos(mob.position()));
		return obj;
	}

	/**
	 * Serialize a 3D world vector rounded to 2 decimal places to keep payloads compact.
	 */
	public static JsonObject serializePos(Vec3 pos) {
		JsonObject obj = new JsonObject();
		obj.addProperty("x", round2(pos.x));
		obj.addProperty("y", round2(pos.y));
		obj.addProperty("z", round2(pos.z));
		return obj;
	}

	/**
	 * Round floating-point telemetry values to 2 decimal places.
	 */
	public static double round2(double value) {
		return Math.round(value * 100.0) / 100.0;
	}
}
