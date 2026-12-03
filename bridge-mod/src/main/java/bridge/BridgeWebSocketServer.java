package bridge;

import com.google.gson.JsonObject;
import net.minecraft.server.MinecraftServer;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;

/**
 * Localhost WebSocket transport layer that handles client connections, dispatches
 * incoming requests onto the Minecraft server thread, and broadcasts pushed events.
 */
public class BridgeWebSocketServer extends WebSocketServer {
	private final MinecraftServer server;
	private final BridgeCommandHandler commandHandler;
	private volatile boolean stopping = false;

	public BridgeWebSocketServer(MinecraftServer server, int port, BridgeCommandHandler commandHandler) {
		// Bind strictly to loopback so the control interface is never exposed on LAN.
		super(new InetSocketAddress("127.0.0.1", port));
		this.server = server;
		this.commandHandler = commandHandler;
		// Allow immediate port rebinding when exiting and re-entering worlds in singleplayer.
		setReuseAddr(true);
	}

	/**
	 * Signal the server to reject new requests before socket shutdown completes.
	 */
	public void markStopping() {
		this.stopping = true;
	}

	/**
	 * Return true if at least one WebSocket client is currently connected.
	 */
	public boolean hasConnections() {
		return !getConnections().isEmpty();
	}

	/**
	 * Broadcast a server-pushed event envelope to all connected WebSocket clients.
	 */
	public void broadcastEvent(String eventName, JsonObject data) {
		if (stopping || !hasConnections()) {
			return;
		}
		JsonObject envelope = new JsonObject();
		envelope.addProperty("type", "event");
		envelope.addProperty("event", eventName);
		envelope.add("data", data);
		broadcast(BridgeWorldHelper.GSON.toJson(envelope));
	}

	@Override
	public void onStart() {
		BridgeMod.LOGGER.info("WebSocket server listening on ws://127.0.0.1:{}", getPort());
	}

	@Override
	public void onOpen(WebSocket conn, ClientHandshake handshake) {
		BridgeMod.LOGGER.info("WebSocket client connected: {}", conn.getRemoteSocketAddress());
	}

	@Override
	public void onMessage(WebSocket conn, String message) {
		if (stopping || server.isStopped()) {
			if (conn.isOpen()) {
				conn.send("{\"type\":\"response\",\"ok\":false,\"error\":\"server stopping\"}");
			}
			return;
		}

		// Dispatch world reads/writes onto the main server thread without blocking the WS selector thread.
		CompletableFuture<String> future = new CompletableFuture<>();
		server.execute(() -> {
			try {
				if (stopping || server.isStopped()) {
					future.complete("{\"type\":\"response\",\"ok\":false,\"error\":\"server stopping\"}");
					return;
				}
				future.complete(commandHandler.handle(server, message));
			} catch (Exception e) {
				future.completeExceptionally(e);
			}
		});

		future.whenComplete((response, error) -> {
			if (!conn.isOpen()) {
				return;
			}
			if (error != null) {
				BridgeMod.LOGGER.error("Failed to handle WebSocket message", error);
				conn.send("{\"type\":\"response\",\"ok\":false,\"error\":\"internal error\"}");
			} else if (response != null) {
				conn.send(response);
			}
		});
	}

	@Override
	public void onClose(WebSocket conn, int code, String reason, boolean remote) {
		BridgeMod.LOGGER.info("WebSocket client closed: {} ({})", conn.getRemoteSocketAddress(), reason);
	}

	@Override
	public void onError(WebSocket conn, Exception ex) {
		BridgeMod.LOGGER.error("WebSocket error", ex);
	}
}
