package bridge;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main Fabric mod entrypoint that wires the local WebSocket bridge and
 * active server-side event pusher to Minecraft's server lifecycle.
 */
public class BridgeMod implements ModInitializer {
	public static final String MOD_ID = "bridge-mod";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	// Allow overriding the listening port via JVM argument: -Dbridge.ws.port=<port>
	private static final int DEFAULT_WS_PORT = Integer.getInteger("bridge.ws.port", 8765);
	private static volatile BridgeWebSocketServer wsServer;
	private static volatile BridgeControlBridge clientBridge;

	/**
	 * Register the client-side motion and camera controller during client initialization.
	 */
	public static void registerClientBridge(BridgeControlBridge bridge) {
		clientBridge = bridge;
	}

	/**
	 * Return the active client motion bridge, or null when running on a dedicated server.
	 */
	public static BridgeControlBridge getClientBridge() {
		return clientBridge;
	}

	/**
	 * Register server lifecycle, tick, combat, and chat hooks during mod initialization.
	 */
	@Override
	public void onInitialize() {
		BridgeEventPusher eventPusher = new BridgeEventPusher(() -> wsServer);
		BridgeCommandHandler commandHandler = new BridgeCommandHandler(eventPusher);

		// Create a fresh WebSocketServer instance per world session since stopped instances cannot be restarted.
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			stopWebSocketServer();
			BridgeWebSocketServer instance = new BridgeWebSocketServer(server, DEFAULT_WS_PORT, commandHandler);
			wsServer = instance;
			instance.start();
		});

		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			BridgeControlBridge client = clientBridge;
			if (client != null) {
				client.stopMotion();
			}
			stopWebSocketServer();
		});

		// All callbacks below execute on the Minecraft server main thread.
		ServerTickEvents.END_SERVER_TICK.register(eventPusher::onServerTick);
		ServerLivingEntityEvents.AFTER_DAMAGE.register(eventPusher::onLivingDamage);
		ServerLivingEntityEvents.AFTER_DEATH.register(eventPusher::onLivingDeath);
		ServerMessageEvents.CHAT_MESSAGE.register(eventPusher::onChatMessage);

		LOGGER.info("Hello Fabric world! The Bridge Mod is initialized.");
	}

	/**
	 * Gracefully stop the active WebSocket server and release the bound port.
	 * Synchronized to guard against overlapping lifecycle or shutdown calls.
	 */
	private static synchronized void stopWebSocketServer() {
		BridgeWebSocketServer current = wsServer;
		if (current == null) {
			return;
		}
		wsServer = null;
		current.markStopping();
		try {
			current.stop(1000);
			LOGGER.info("WebSocket server stopped.");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOGGER.warn("Interrupted while stopping WebSocket server", e);
		}
	}

	/**
	 * Build a namespaced {@link ResourceLocation} under this mod's ID.
	 */
	public static ResourceLocation id(String path) {
		return ResourceLocation.fromNamespaceAndPath(MOD_ID, path);
	}
}
