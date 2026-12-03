package bridge.client;

import bridge.BridgeControlBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * Client-side motion and camera controller that interpolates yaw/pitch smoothly
 * and drives forward/sprint/jump inputs to approach target entities.
 */
public class BridgeClientController implements BridgeControlBridge {
	private static final float ROTATION_LERP_FACTOR = 0.35F;
	private static final float STOP_ANGLE_EPSILON = 0.8F;

	private boolean lookActive = false;
	private int lookTargetEntityId = -1;
	private Vec3 lookFallbackPos = Vec3.ZERO;
	private float lookMaxStep = 12.0F;
	private int lookTicksRemaining = 0;

	private volatile boolean moveActive = false;
	private int moveTargetEntityId = -1;
	private Vec3 moveFallbackPos = Vec3.ZERO;
	private double stopDistance = 2.4;
	private boolean sprint = true;
	private long moveDeadlineMs = 0L;

	// Track whether this controller currently owns movement key state to avoid overriding manual input.
	private boolean holdingKeys = false;

	@Override
	public void lookAtSmooth(int entityId, Vec3 fallbackPos, float maxStepDegrees) {
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> {
			this.lookActive = true;
			this.lookTargetEntityId = entityId;
			this.lookFallbackPos = fallbackPos;
			this.lookMaxStep = maxStepDegrees;
			this.lookTicksRemaining = 20;
		});
	}

	@Override
	public void approachEntity(int entityId, Vec3 fallbackPos, double stopDistance, boolean sprint, long timeoutMs) {
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> {
			this.moveActive = true;
			this.moveTargetEntityId = entityId;
			this.moveFallbackPos = fallbackPos;
			this.stopDistance = stopDistance;
			this.sprint = sprint;
			this.moveDeadlineMs = System.currentTimeMillis() + timeoutMs;

			// Also orient smoothly toward the movement target.
			this.lookActive = true;
			this.lookTargetEntityId = entityId;
			this.lookFallbackPos = fallbackPos;
			this.lookMaxStep = 14.0F;
			this.lookTicksRemaining = 40;
		});
	}

	@Override
	public void stopMotion() {
		this.moveActive = false;
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> {
			this.moveActive = false;
			this.lookActive = false;
			this.lookTicksRemaining = 0;
			releaseKeys(mc.options);
		});
	}

	@Override
	public boolean isMoving() {
		return moveActive;
	}

	/**
	 * Executed at the end of each client tick so {@code yRotO}/{@code xRotO} remain preserved
	 * for Minecraft's native sub-tick frame interpolation.
	 */
	public void onClientTick(Minecraft mc) {
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null) {
			if (moveActive || holdingKeys) {
				moveActive = false;
				lookActive = false;
				releaseKeys(mc.options);
			}
			return;
		}

		// Pause automated key presses whenever a GUI screen (menu, inventory, chat) is open.
		if (mc.screen != null) {
			releaseKeys(mc.options);
			return;
		}

		if (lookActive) {
			stepSmoothLook(mc, player);
		}

		if (moveActive) {
			stepApproach(mc, player);
		} else if (holdingKeys) {
			releaseKeys(mc.options);
		}
	}

	private void stepSmoothLook(Minecraft mc, LocalPlayer player) {
		Vec3 aimPoint = resolveTargetPos(mc, lookTargetEntityId, lookFallbackPos);
		if (aimPoint == null || lookTicksRemaining <= 0) {
			lookActive = false;
			return;
		}
		lookTicksRemaining--;

		float[] angles = computeYawPitch(player.getEyePosition(), aimPoint);
		float yawDiff = Mth.wrapDegrees(angles[0] - player.getYRot());
		float pitchDiff = angles[1] - player.getXRot();

		if (Math.abs(yawDiff) < STOP_ANGLE_EPSILON && Math.abs(pitchDiff) < STOP_ANGLE_EPSILON) {
			player.setYRot(angles[0]);
			player.setXRot(Mth.clamp(angles[1], -90.0F, 90.0F));
			if (!moveActive) {
				lookActive = false;
			}
			return;
		}

		float yawStep = Mth.clamp(yawDiff * ROTATION_LERP_FACTOR, -lookMaxStep, lookMaxStep);
		float pitchStep = Mth.clamp(pitchDiff * ROTATION_LERP_FACTOR, -lookMaxStep, lookMaxStep);
		player.setYRot(player.getYRot() + yawStep);
		player.setXRot(Mth.clamp(player.getXRot() + pitchStep, -90.0F, 90.0F));
	}

	private void stepApproach(Minecraft mc, LocalPlayer player) {
		if (System.currentTimeMillis() > moveDeadlineMs) {
			moveActive = false;
			releaseKeys(mc.options);
			return;
		}

		Entity target = moveTargetEntityId >= 0 ? mc.level.getEntity(moveTargetEntityId) : null;
		if (target == null || !target.isAlive()) {
			moveActive = false;
			releaseKeys(mc.options);
			return;
		}

		Vec3 targetEye = target.getEyePosition();
		// Keep camera smoothly tracking the moving target during approach.
		this.lookActive = true;
		this.lookTargetEntityId = moveTargetEntityId;
		this.lookFallbackPos = targetEye;
		this.lookTicksRemaining = 10;

		double distSqr = target.getBoundingBox().distanceToSqr(player.getEyePosition());
		double entityDist = target.distanceTo(player);
		if (distSqr <= stopDistance * stopDistance || entityDist <= stopDistance) {
			moveActive = false;
			releaseKeys(mc.options);
			return;
		}

		float[] angles = computeYawPitch(player.getEyePosition(), targetEye);
		float yawDiff = Math.abs(Mth.wrapDegrees(angles[0] - player.getYRot()));

		// Wait until facing roughly toward the target before holding forward to avoid walking sideways.
		boolean walkForward = yawDiff < 60.0F;
		boolean shouldSprint = sprint && walkForward && yawDiff < 35.0F && player.getFoodData().getFoodLevel() > 6;
		boolean shouldJump = walkForward && ((player.horizontalCollision && player.onGround()) || player.isInWater());

		mc.options.keyUp.setDown(walkForward);
		mc.options.keySprint.setDown(shouldSprint);
		mc.options.keyJump.setDown(shouldJump);
		holdingKeys = true;
	}

	private void releaseKeys(Options options) {
		if (!holdingKeys) {
			return;
		}
		options.keyUp.setDown(false);
		options.keySprint.setDown(false);
		options.keyJump.setDown(false);
		holdingKeys = false;
	}

	private static Vec3 resolveTargetPos(Minecraft mc, int entityId, Vec3 fallbackPos) {
		if (entityId >= 0 && mc.level != null) {
			Entity target = mc.level.getEntity(entityId);
			if (target != null && target.isAlive()) {
				return target.getEyePosition();
			}
		}
		return fallbackPos;
	}

	private static float[] computeYawPitch(Vec3 from, Vec3 to) {
		double dx = to.x - from.x;
		double dy = to.y - from.y;
		double dz = to.z - from.z;
		double horiz = Math.sqrt(dx * dx + dz * dz);
		float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
		float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
		return new float[] { yaw, Mth.clamp(pitch, -90.0F, 90.0F) };
	}
}
