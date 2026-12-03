package bridge.client;

import bridge.BridgeMod;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

/**
 * Client-side Fabric entrypoint that registers smooth camera and movement control.
 */
public class BridgeModClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		BridgeClientController controller = new BridgeClientController();
		BridgeMod.registerClientBridge(controller);
		ClientTickEvents.END_CLIENT_TICK.register(controller::onClientTick);
	}
}
