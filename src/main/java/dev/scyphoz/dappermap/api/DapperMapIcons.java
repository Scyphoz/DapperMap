package dev.scyphoz.dappermap.api;

import com.hypixel.hytale.protocol.PlayerSkin;
import com.hypixel.hytale.server.core.asset.type.model.config.Model;
import dev.scyphoz.dappermap.dynamic.DynamicCreatureIcons;

/**
 * Creature and player faces for other mods, so they needn't draw their own. DapperSight uses it.
 *
 * <p>Other mods find this class by name through DapperMap's class loader, so treat it as fixed:
 * don't rename or move it, or change these methods' names or parameters. Parameters are only Java
 * and Hytale types, which every mod shares.
 *
 * <p>Each method returns a 128 pixel square PNG with a thin dark edge, a transparent margin and no
 * threat colour. When a face can't be drawn it is the creature's portrait or a badge with its
 * initials; null when no image could be made, or while the game's files for it are loading slowly
 * (so an icon that lacks parts is never handed out). Images come from the same memory and disk
 * caches as the minimap's icons. The first request for a face may take up to a few seconds, so
 * never call these on a world thread.
 */
public final class DapperMapIcons {
    private DapperMapIcons() {
    }

    /** A creature's face. {@code role}: its NPC role name, or null; {@code model}: its current model. */
    public static byte[] creatureFace(String role, Model model) {
        return DynamicCreatureIcons.creatureFace(role, model);
    }

    /** A player's head. {@code helmetItemId}: the helmet to show on it, or null for none. */
    public static byte[] playerFace(String username, PlayerSkin skin, String helmetItemId) {
        return DynamicCreatureIcons.playerFace(username, skin, helmetItemId);
    }
}
