package dev.scyphoz.dappermap.integration;

import com.hypixel.hytale.common.plugin.PluginIdentifier;
import com.hypixel.hytale.server.core.plugin.PluginBase;
import com.hypixel.hytale.server.core.plugin.PluginManager;
import dev.scyphoz.dappermap.dynamic.DynamicAssetPublisher;
import dev.scyphoz.dappermap.util.DapperMapUtil;

import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional BetterMap compatibility layer.
 *
 * DapperMap deliberately does not link against BetterMap at compile time. BetterMap's icons and
 * cave colours are read reflectively through its own plugin class loader, and its waypoints
 * arrive through its world-map provider, keeping DapperMap usable as a standalone mod. Cave
 * terrain is DapperMap's own (Cave Map, see DynamicCaveRenderer); BetterMap's cave mode is
 * not used.
 */
public final class BetterMapIntegration {
    private static final PluginIdentifier BETTERMAP_ID =
            new PluginIdentifier("dev.ninesliced", "BetterMap");
    private static final String ICON_RESOURCE_PREFIX = "Common/UI/Custom/Common/";

    private static volatile ClassLoader resolvedLoader;
    private static final Map<String, byte[]> ICON_BYTES = new ConcurrentHashMap<>();

    private BetterMapIntegration() {
    }

    /** How long a BetterMap availability answer is reused before the plugin is looked up again. */
    private static final long AVAILABILITY_RECHECK_MS = 1000L;
    private static volatile boolean available;
    private static volatile long availabilityCheckedMs; // 0: the first call always looks BetterMap up.

    /**
     * Returns true only when an enabled BetterMap instance is installed.
     * Called on every marker scan and cave check for every player, so the answer is reused for
     * up to a second: {@code PluginManager.getPlugin} takes a server-wide read lock on each call.
     */
    public static boolean isAvailable() {
        long now = System.currentTimeMillis();
        if (now - availabilityCheckedMs < AVAILABILITY_RECHECK_MS) return available;
        boolean result = resolve() != null;
        available = result;
        availabilityCheckedMs = now;
        return result;
    }

    /**
     * Prepares a BetterMap waypoint icon as a DapperMap dynamic asset. BetterMap's own icon
     * resources are read through its plugin class loader (no artwork is bundled with
     * DapperMap); Hytale's common marker assets are the fallback for waypoints using
     * Hytale's own icon names. Waypoints themselves are collected by
     * NativeWorldMapIntegration from BetterMap's world-map provider. Off the world thread.
     */
    public static DynamicAssetPublisher.PreparedAsset prepareIconAsset(
            String icon, Color tint, String playerSlug) {
        String image = NativeWorldMapIntegration.markerImage(icon);
        if (playerSlug == null || playerSlug.isBlank() || image == null) return null;
        String filename = NativeWorldMapIntegration.fileName(image);
        byte[] bytes = loaderIcon(filename);
        if (bytes == null) bytes = NativeWorldMapIntegration.registryIcon(image);
        if (bytes == null) { NativeWorldMapIntegration.reportMissing(image); return null; }
        return NativeWorldMapIntegration.publishTinted("bettermap-", filename, bytes, tint, playerSlug);
    }

    /** Raw bytes of one of BetterMap's bundled icons, or null when unavailable. */
    static byte[] loaderIcon(String filename) {
        if (filename == null || !isAvailable()) return null;
        ClassLoader loader = resolvedLoader;
        if (loader == null) return null;
        byte[] bytes = ICON_BYTES.get(filename);
        if (bytes != null) return bytes;
        try (InputStream stream = loader.getResourceAsStream(ICON_RESOURCE_PREFIX + filename)) {
            if (stream == null) return null;
            bytes = stream.readAllBytes();
            if (bytes.length == 0) return null;
            DapperMapUtil.putBounded(ICON_BYTES, filename, bytes, 256);
            return bytes;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * BetterMap's class loader when an enabled BetterMap is installed, else null. Only the plugin
     * itself is required: DapperMap reads waypoints through BetterMap's world-map provider and
     * needs nothing else from BetterMap at start-up, so a change to an unrelated BetterMap class
     * can't switch the whole integration off.
     */
    private static ClassLoader resolve() {
        try {
            PluginManager pluginManager = PluginManager.get();
            PluginBase plugin = pluginManager == null ? null : pluginManager.getPlugin(BETTERMAP_ID);
            if (plugin == null || !plugin.isEnabled()) {
                clearResolved();
                return null;
            }
            ClassLoader loader = plugin.getClass().getClassLoader();
            if (loader != resolvedLoader) {
                ICON_BYTES.clear(); // A reloaded BetterMap may ship different icons.
                resolvedLoader = loader;
            }
            return loader;
        } catch (RuntimeException | LinkageError ignored) {
            clearResolved();
            return null;
        }
    }

    /** Forgets what was read from BetterMap after it was unloaded or reloaded. */
    private static void clearResolved() {
        if (resolvedLoader != null) {
            ICON_BYTES.clear();
        }
        resolvedLoader = null;
    }

    // ---------------------------------------------------------------------------------
    // Cave palette for DapperMap's own Cave Map
    // ---------------------------------------------------------------------------------

    /** BetterMap's cave colour constants read for DynamicCaveRenderer's palette slots, in order. */
    private static final String[] PALETTE_FIELDS = {"COLOR_FLOOR_HIGH", "COLOR_FLOOR_MID", "COLOR_FLOOR_LOW",
            "COLOR_WALL_SOLID", "COLOR_AIR_SPACE", "COLOR_LAVA_CORE", "COLOR_WATER_SHALLOW", "COLOR_WATER_DEEP"};
    private static volatile ClassLoader paletteLoader;
    private static volatile int[] palette;

    /**
     * The colours BetterMap's cave map uses, as ARGB in DynamicCaveRenderer's palette order
     * (floor above / level / below, rock, open space, lava, shallow and deep water), or null when
     * BetterMap isn't installed or its colours can't be read. Read at runtime from the installed
     * BetterMap (nothing of BetterMap is copied into DapperMap) and cached per BetterMap load.
     */
    public static int[] cavePalette() {
        if (!isAvailable()) return null;
        ClassLoader loader = resolvedLoader;
        if (loader == null) return null;
        if (loader == paletteLoader) return palette;
        int[] colours = null;
        try {
            Class<?> builder = Class.forName("dev.ninesliced.providers.CaveModeImageBuilder", true, loader);
            colours = new int[PALETTE_FIELDS.length];
            for (int i = 0; i < PALETTE_FIELDS.length; i++) {
                Field field = builder.getDeclaredField(PALETTE_FIELDS[i]);
                field.setAccessible(true);
                int rgba = field.getInt(null);
                // Stored as RGBA (red in the top byte): converted to opaque ARGB.
                colours[i] = 0xFF000000 | (rgba >>> 8);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            colours = null; // Older or newer BetterMap: Hytale's colours are used instead.
        }
        palette = colours;
        paletteLoader = loader;
        return colours;
    }
}
