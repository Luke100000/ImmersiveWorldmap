package net.conczin.immersive_worldmap.screen;

import com.mojang.blaze3d.platform.InputConstants;
import net.conczin.immersive_worldmap.config.Config;
import net.minecraft.network.chat.Component;

import java.util.Locale;

public enum MapKeybind {
    PAN_DRAG(InputConstants.Type.MOUSE, InputConstants.MOUSE_BUTTON_LEFT),
    ORBIT_DRAG(InputConstants.Type.MOUSE, InputConstants.MOUSE_BUTTON_RIGHT),
    PAN_FORWARD(InputConstants.Type.KEYBOARD, InputConstants.KEY_W),
    PAN_BACKWARD(InputConstants.Type.KEYBOARD, InputConstants.KEY_S),
    PAN_LEFT(InputConstants.Type.KEYBOARD, InputConstants.KEY_A),
    PAN_RIGHT(InputConstants.Type.KEYBOARD, InputConstants.KEY_D),
    ROTATE_LEFT(InputConstants.Type.KEYBOARD, InputConstants.KEY_Q),
    ROTATE_RIGHT(InputConstants.Type.KEYBOARD, InputConstants.KEY_E),
    PITCH_UP(InputConstants.Type.KEYBOARD, InputConstants.KEY_R),
    PITCH_DOWN(InputConstants.Type.KEYBOARD, InputConstants.KEY_F),
    ALIGN_VIEW(InputConstants.Type.KEYBOARD, InputConstants.KEY_SPACE),
    TOGGLE_CAVE_VIEW(InputConstants.Type.KEYBOARD, InputConstants.KEY_C);

    private final String id = name().toLowerCase(Locale.ROOT);
    private final InputConstants.Key defaultKey;

    MapKeybind(InputConstants.Type type, int code) {
        this.defaultKey = type.getOrCreate(code);
    }

    public String translationKey() {
        return "screen.immersive_worldmap.keybinds." + id;
    }

    /**
     * Drag actions are bound to mouse buttons, everything else to keyboard keys.
     */
    public boolean isDrag() {
        return defaultKey.getType() == InputConstants.Type.MOUSE;
    }

    public boolean isEnabled() {
        return this != TOGGLE_CAVE_VIEW || Config.getInstance().isCaveViewEnabled();
    }

    public InputConstants.Key getKey() {
        String name = Config.getInstance().keybinds.get(id);
        if (name == null) {
            return defaultKey;
        }
        try {
            InputConstants.Key key = InputConstants.getKey(name);
            return key.equals(InputConstants.UNKNOWN) || key.getType() == defaultKey.getType() ? key : defaultKey;
        } catch (IllegalArgumentException e) {
            return defaultKey;
        }
    }

    public void setKey(InputConstants.Key key) {
        Config.getInstance().keybinds.put(id, key.getName());
        Config.getInstance().save();
    }

    public void reset() {
        Config.getInstance().keybinds.remove(id);
        Config.getInstance().save();
    }

    public static void resetAll() {
        Config.getInstance().keybinds.clear();
        Config.getInstance().save();
    }

    public boolean isDefault() {
        return getKey().equals(defaultKey);
    }

    public boolean isUnbound() {
        return getKey().equals(InputConstants.UNKNOWN);
    }

    public boolean matches(InputConstants.Key key) {
        return !isUnbound() && getKey().equals(key);
    }

    public Component getDisplayName() {
        return getKey().getDisplayName();
    }

    public boolean hasConflict() {
        if (isUnbound()) {
            return false;
        }
        for (MapKeybind other : values()) {
            if (other != this && other.isEnabled() && other.getKey().equals(getKey())) {
                return true;
            }
        }
        return false;
    }
}
