package bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Decoupled server-side event pusher that streams throttled world snapshots
 * and immediate combat/chat events to connected Python WebSocket clients.
 */
public class BridgeEventPusher {
	// Supplier is used so the pusher always sees the latest WebSocket server across world reloads.
	private final Supplier<BridgeWebSocketServer> wsSupplier;

	private volatile int snapshotIntervalTicks = 5;
	private volatile double scanRadius = 16.0;
	private volatile int maxMobsPerSnapshot = 32;
	private volatile Set<String> watchedEntityTypes = Collections.emptySet();

	public BridgeEventPusher(Supplier<BridgeWebSocketServer> wsSupplier) {
		this.wsSupplier = wsSupplier;
	}

	/**
	 * Dynamically update snapshot cadence, scan radius, or watched entity type filters.
	 * Null parameters leave their corresponding setting unchanged.
	 */
	public void updateConfig(Integer intervalTicks, Double radius, Set<String> types) {
		if (intervalTicks != null) {
			this.snapshotIntervalTicks = Math.max(1, intervalTicks);
		}
		if (radius != null) {
			this.scanRadius = Math.max(1.0, Math.min(64.0, radius));
		}
		if (types != null) {
			// Store an immutable snapshot so concurrent reads never observe partial mutations.
			this.watchedEntityTypes = Set.copyOf(types);
		}
	}

	public int getSnapshotIntervalTicks() {
		return snapshotIntervalTicks;
	}

	public double getScanRadius() {
		return scanRadius;
	}

	public Set<String> getWatchedEntityTypes() {
		return watchedEntityTypes;
	}

	/**
	 * Executed at the end of each server tick to push throttled player and nearby-mob snapshots.
	 */
	public void onServerTick(MinecraftServer server) {
		BridgeWebSocketServer ws = activeServer();
		if (ws == null) {
			return;
		}
		if (server.getTickCount() % snapshotIntervalTicks != 0) {
			return;
		}

		ServerPlayer player = BridgeWorldHelper.findTargetPlayer(server, null);
		if (player == null) {
			return;
		}

		List<Mob> mobs = BridgeWorldHelper.scanNearbyMobs(
				player,
				scanRadius,
				watchedEntityTypes,
				maxMobsPerSnapshot
		);

		JsonArray mobArray = new JsonArray();
		for (Mob mob : mobs) {
			mobArray.add(BridgeWorldHelper.serializeMob(player, mob));
		}

		JsonObject data = new JsonObject();
		data.addProperty("gameTime", server.overworld().getGameTime());
		data.add("player", BridgeWorldHelper.serializePlayer(player));
		data.add("mobs", mobArray);
		ws.broadcastEvent("world_snapshot", data);
	}

	/**
	 * Push an immediate {@code player_hurt} event when a player receives damage.
	 */
	public void onLivingDamage(LivingEntity entity, DamageSource source, float baseDamageTaken, float damageTaken, boolean blocked) {
		BridgeWebSocketServer ws = activeServer();
		if (ws == null || !(entity instanceof ServerPlayer player)) {
			return;
		}

		JsonObject data = new JsonObject();
		data.addProperty("playerUuid", player.getStringUUID());
		data.addProperty("playerName", player.getGameProfile().getName());
		data.addProperty("damage", BridgeWorldHelper.round2(damageTaken));
		data.addProperty("remainingHp", BridgeWorldHelper.round2(player.getHealth()));
		data.addProperty("blocked", blocked);
		data.addProperty("source", source.getMsgId());

		Entity attacker = source.getEntity();
		if (attacker != null) {
			data.addProperty("attackerUuid", attacker.getStringUUID());
			data.addProperty("attackerType", BridgeWorldHelper.getEntityTypeId(attacker));
		}

		ws.broadcastEvent("player_hurt", data);
	}

	/**
	 * Push an immediate {@code player_died} or {@code mob_died} event when an entity dies.
	 * When a type filter is active, unrelated mob deaths are suppressed unless killed by a player.
	 */
	public void onLivingDeath(LivingEntity entity, DamageSource source) {
		BridgeWebSocketServer ws = activeServer();
		if (ws == null) {
			return;
		}

		if (entity instanceof ServerPlayer player) {
			JsonObject data = new JsonObject();
			data.addProperty("playerUuid", player.getStringUUID());
			data.addProperty("playerName", player.getGameProfile().getName());
			data.addProperty("source", source.getMsgId());
			ws.broadcastEvent("player_died", data);
			return;
		}

		if (entity instanceof Mob mob) {
			String typeId = BridgeWorldHelper.getEntityTypeId(mob);
			Entity killer = source.getEntity();
			boolean killedByPlayer = killer instanceof ServerPlayer;
			if (!watchedEntityTypes.isEmpty() && !watchedEntityTypes.contains(typeId) && !killedByPlayer) {
				return;
			}

			JsonObject data = new JsonObject();
			data.addProperty("uuid", mob.getStringUUID());
			data.addProperty("type", typeId);
			data.addProperty("name", mob.getName().getString());
			data.add("pos", BridgeWorldHelper.serializePos(mob.position()));
			if (killer != null) {
				data.addProperty("killerUuid", killer.getStringUUID());
				data.addProperty("killerType", BridgeWorldHelper.getEntityTypeId(killer));
			}
			ws.broadcastEvent("mob_died", data);
		}
	}

	/**
	 * Push player chat messages so Python agents can react to natural-language commands.
	 */
	public void onChatMessage(PlayerChatMessage message, ServerPlayer sender, ChatType.Bound params) {
		BridgeWebSocketServer ws = activeServer();
		if (ws == null) {
			return;
		}

		JsonObject data = new JsonObject();
		data.addProperty("sender", sender.getGameProfile().getName());
		data.addProperty("senderUuid", sender.getStringUUID());
		data.addProperty("message", message.signedContent());
		ws.broadcastEvent("chat", data);
	}

	/**
	 * Return the active WebSocket server only when at least one client is connected,
	 * skipping unnecessary world scans when nobody is listening.
	 */
	private BridgeWebSocketServer activeServer() {
		BridgeWebSocketServer ws = wsSupplier.get();
		if (ws == null || !ws.hasConnections()) {
			return null;
		}
		return ws;
	}
}
