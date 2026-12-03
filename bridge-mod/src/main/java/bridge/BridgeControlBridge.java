package bridge;

import net.minecraft.world.phys.Vec3;

/**
 * Server-safe abstraction allowing main-sourceSet command handlers to delegate
 * smooth camera rotation and movement control to the client sourceSet when present.
 */
public interface BridgeControlBridge {
	/**
	 * Smoothly rotate the client camera toward the specified entity (or fallback coordinates).
	 */
	void lookAtSmooth(int entityId, Vec3 fallbackPos, float maxStepDegrees);

	/**
	 * Smoothly face and walk/sprint toward a target entity until within {@code stopDistance}.
	 */
	void approachEntity(int entityId, Vec3 fallbackPos, double stopDistance, boolean sprint, long timeoutMs);

	/**
	 * Release any simulated movement inputs and cancel active approach/look tasks.
	 */
	void stopMotion();

	/**
	 * Return true while an approach task is actively driving player movement.
	 */
	boolean isMoving();
}
