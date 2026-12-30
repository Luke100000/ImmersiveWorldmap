package net.conczin.immersive_worldmap.screen;

import com.mojang.blaze3d.platform.InputConstants;
import net.conczin.immersive_worldmap.config.Config;
import net.minecraft.util.Mth;

import java.util.HashSet;
import java.util.Set;

public class Camera3D {
    private static final float SMOOTH_HALF_LIFE = 0.025f;
    private static final float DECAY_HALF_LIFE = 0.05f;
    private static final float VELOCITY_EPSILON = 0.001f;
    private static final float REFERENCE_FPS = 60f;

    private static final float ZOOM_MIN = 96f;
    private static final float ZOOM_MAX = 10000f;
    private static final float PITCH_MIN = -89.9f;
    private static final float PITCH_MAX = -25f;

    // desired state
    private float targetX, targetY, targetZ;
    private float targetYaw = 45f;
    private float targetPitch = -45f;
    private float targetZoom = 100f;

    // rendered (lerped) state
    private float smoothX, smoothY, smoothZ, smoothYaw, smoothPitch, smoothZoom;

    // Carry-on velocities measured per frame.
    private float velX, velZ, velYaw, velPitch;

    private MapKeybind drag;
    private int lastMouseX, lastMouseY;

    private static final float WASD_SPEED = 0.01f; // fraction of zoom
    private static final float KEY_ROTATION_SPEED = 150f; // degrees per second
    private static final float KEY_PITCH_SPEED = 90f; // degrees per second

    private static final MapKeybind[] KEY_ACTIONS = {
            MapKeybind.PAN_FORWARD, MapKeybind.PAN_BACKWARD, MapKeybind.PAN_LEFT, MapKeybind.PAN_RIGHT,
            MapKeybind.ROTATE_LEFT, MapKeybind.ROTATE_RIGHT, MapKeybind.PITCH_UP, MapKeybind.PITCH_DOWN
    };

    // The arrow keys always pan in addition to the configurable keys.
    private static final InputConstants.Key ARROW_UP = InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_UP);
    private static final InputConstants.Key ARROW_DOWN = InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_DOWN);
    private static final InputConstants.Key ARROW_LEFT = InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_LEFT);
    private static final InputConstants.Key ARROW_RIGHT = InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_RIGHT);

    private final Set<InputConstants.Key> heldKeys = new HashSet<>();
    private long lastTickNanos = 0;

    public Camera3D() {
        smoothX = targetX;
        smoothY = targetY;
        smoothZ = targetZ;
        smoothYaw = targetYaw;
        smoothPitch = targetPitch;
        smoothZoom = targetZoom;
    }

    public void tick() {
        long now = System.nanoTime();
        float dt = lastTickNanos == 0 ? 0f : (now - lastTickNanos) / 1_000_000_000f;
        dt = Math.min(dt, 0.1f);
        lastTickNanos = now;

        float decay = (float) Math.pow(0.5, dt / DECAY_HALF_LIFE);
        float lerp = (dt == 0f) ? 0f : 1f - (float) Math.pow(0.5, dt / SMOOTH_HALF_LIFE);
        float inertiaStep = dt == 0f ? 0f : (float) (REFERENCE_FPS * DECAY_HALF_LIFE / Math.log(2) * (1 - decay));

        // WASD pan relative to camera yaw. Matches the view basis:
        // screen-forward = (sin yaw, cos yaw), screen-right = f x up = (-cos yaw, sin yaw).
        boolean moveForward = isHeld(MapKeybind.PAN_FORWARD) || heldKeys.contains(ARROW_UP);
        boolean moveBackward = isHeld(MapKeybind.PAN_BACKWARD) || heldKeys.contains(ARROW_DOWN);
        boolean moveLeft = isHeld(MapKeybind.PAN_LEFT) || heldKeys.contains(ARROW_LEFT);
        boolean moveRight = isHeld(MapKeybind.PAN_RIGHT) || heldKeys.contains(ARROW_RIGHT);
        if (moveForward || moveLeft || moveBackward || moveRight) {
            float yr = (float) Math.toRadians(smoothYaw);
            float fwdX = (float) Math.sin(yr);
            float fwdZ = (float) Math.cos(yr);
            float rigX = -(float) Math.cos(yr);
            float rigZ = (float) Math.sin(yr);
            float speed = WASD_SPEED * smoothZoom * REFERENCE_FPS * dt;

            if (moveForward) {
                targetX += fwdX * speed;
                targetZ += fwdZ * speed;
            }
            if (moveBackward) {
                targetX -= fwdX * speed;
                targetZ -= fwdZ * speed;
            }
            if (moveLeft) {
                targetX -= rigX * speed;
                targetZ -= rigZ * speed;
            }
            if (moveRight) {
                targetX += rigX * speed;
                targetZ += rigZ * speed;
            }
        }

        targetX += velX * inertiaStep;
        targetZ += velZ * inertiaStep;
        targetYaw += ((isHeld(MapKeybind.ROTATE_LEFT) ? 1 : 0) - (isHeld(MapKeybind.ROTATE_RIGHT) ? 1 : 0)) * KEY_ROTATION_SPEED * dt;
        targetYaw += velYaw * inertiaStep;
        targetPitch += ((isHeld(MapKeybind.PITCH_UP) ? 1 : 0) - (isHeld(MapKeybind.PITCH_DOWN) ? 1 : 0)) * KEY_PITCH_SPEED * dt;
        targetPitch += velPitch * inertiaStep;

        targetPitch = Math.clamp(targetPitch, PITCH_MIN, PITCH_MAX);
        targetZoom = Math.clamp(targetZoom, ZOOM_MIN, ZOOM_MAX);

        velX *= decay;
        velZ *= decay;
        velYaw *= decay;
        velPitch *= decay;

        if (Math.abs(velX) < VELOCITY_EPSILON) velX = 0;
        if (Math.abs(velZ) < VELOCITY_EPSILON) velZ = 0;
        if (Math.abs(velYaw) < VELOCITY_EPSILON) velYaw = 0;
        if (Math.abs(velPitch) < VELOCITY_EPSILON) velPitch = 0;

        smoothX += (targetX - smoothX) * lerp;
        smoothY += (targetY - smoothY) * lerp;
        smoothZ += (targetZ - smoothZ) * lerp;
        smoothYaw += (targetYaw - smoothYaw) * lerp;
        smoothPitch += (targetPitch - smoothPitch) * lerp;
        smoothZoom += (targetZoom - smoothZoom) * lerp;
    }

    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        InputConstants.Key key = InputConstants.Type.MOUSE.getOrCreate(button);
        if (MapKeybind.ORBIT_DRAG.matches(key)) {
            drag = MapKeybind.ORBIT_DRAG;
        } else if (MapKeybind.PAN_DRAG.matches(key)) {
            drag = MapKeybind.PAN_DRAG;
        } else {
            return false;
        }
        lastMouseX = (int) mouseX;
        lastMouseY = (int) mouseY;
        return true;
    }

    public boolean mouseReleased(int button) {
        if (drag != null && drag.matches(InputConstants.Type.MOUSE.getOrCreate(button))) {
            drag = null;
            return true;
        }
        return false;
    }

    public boolean mouseDragged(double mouseX, double mouseY, int button, int screenW, int screenH) {
        int mx = (int) mouseX, my = (int) mouseY;
        int dx = mx - lastMouseX, dy = my - lastMouseY;
        lastMouseX = mx;
        lastMouseY = my;

        if (drag == null || !drag.matches(InputConstants.Type.MOUSE.getOrCreate(button))) {
            return false;
        }
        if (drag == MapKeybind.ORBIT_DRAG) {
            float dYaw = dx * Config.getInstance().rotationSensitivity;
            float dPitch = dy * Config.getInstance().rotationSensitivity;
            targetYaw -= dYaw;
            targetPitch = Math.clamp(targetPitch - dPitch, PITCH_MIN, PITCH_MAX);
            velYaw = -dYaw;
            velPitch = -dPitch;
        } else {
            applyPan(dx, dy, screenW, screenH);
        }
        return true;
    }

    public boolean mouseScrolled(double scrollY) {
        if (scrollY == 0) return false;
        float factor = (scrollY > 0) ? (1f / 1.12f) : 1.12f;
        targetZoom = Math.clamp(targetZoom * factor, ZOOM_MIN, ZOOM_MAX);
        return true;
    }

    public boolean keyPressed(InputConstants.Key key) {
        if (!isCameraKey(key)) return false;
        heldKeys.add(key);
        return true;
    }

    public boolean keyReleased(InputConstants.Key key) {
        return heldKeys.remove(key);
    }

    public void clearInputs() {
        heldKeys.clear();
        drag = null;
    }

    private static boolean isCameraKey(InputConstants.Key key) {
        if (key.equals(ARROW_UP) || key.equals(ARROW_DOWN) || key.equals(ARROW_LEFT) || key.equals(ARROW_RIGHT)) {
            return true;
        }
        for (MapKeybind action : KEY_ACTIONS) {
            if (action.matches(key)) return true;
        }
        return false;
    }

    private boolean isHeld(MapKeybind action) {
        return !action.isUnbound() && heldKeys.contains(action.getKey());
    }

    public float getSmoothTargetX() {
        return smoothX;
    }

    public float getSmoothTargetY() {
        return smoothY;
    }

    public float getSmoothTargetZ() {
        return smoothZ;
    }

    public float getSmoothYaw() {
        return smoothYaw;
    }

    public float getSmoothPitch() {
        return smoothPitch;
    }

    public float getSmoothZoom() {
        return smoothZoom;
    }

    public void setTarget(float x, float y, float z) {
        targetX = smoothX = x;
        targetY = smoothY = y;
        targetZ = smoothZ = z;
        velX = velZ = 0f;
    }

    public void setZoom(float zoom) {
        targetZoom = smoothZoom = Math.clamp(zoom, ZOOM_MIN, ZOOM_MAX);
    }

    public void setRotation(float yaw, float pitch) {
        targetYaw = smoothYaw + Mth.wrapDegrees(yaw - smoothYaw);
        targetPitch = smoothPitch = Math.clamp(pitch, PITCH_MIN, PITCH_MAX);
        velYaw = velPitch = 0f;
    }

    public void snapRotation(float yaw, float pitch) {
        setRotation(yaw, pitch);
        smoothYaw = targetYaw;
    }

    private void applyPan(float dx, float dy, int screenW, int screenH) {
        float yr = (float) Math.toRadians(smoothYaw);
        float cosY = (float) Math.cos(yr);
        float sinY = (float) Math.sin(yr);
        float scale = smoothZoom / (Math.min(screenW, screenH));

        float worldDX = (dx * cosY + dy * sinY) * scale;
        float worldDZ = (-dx * sinY + dy * cosY) * scale;

        targetX += worldDX;
        targetZ += worldDZ;
        velX = worldDX;
        velZ = worldDZ;
    }
}
