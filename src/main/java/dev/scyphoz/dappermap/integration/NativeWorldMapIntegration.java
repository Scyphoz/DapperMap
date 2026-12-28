package dev.scyphoz.dappermap.integration;

import com.hypixel.hytale.protocol.packets.worldmap.CompassAlertComponent;
import com.hypixel.hytale.protocol.packets.worldmap.MapMarker;
import com.hypixel.hytale.protocol.packets.worldmap.MapMarkerComponent;
import com.hypixel.hytale.protocol.packets.worldmap.MapMarkerIconSize;
import com.hypixel.hytale.protocol.packets.worldmap.TintComponent;
import com.hypixel.hytale.server.core.asset.common.CommonAssetRegistry;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.WorldMapTracker;
import com.hypixel.hytale.server.core.universe.world.worldmap.WorldMapManager;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MapMarkerOverride;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MapMarkerTracker;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MarkersCollector;
import dev.scyphoz.dappermap.dynamic.DynamicAssetPublisher;
import dev.scyphoz.dappermap.dynamic.DynamicMinimapMarker;
import dev.scyphoz.dappermap.util.DapperMapUtil;

import java.awt.Color;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Collects the world-map markers visible to the current player in one pass over the world's
 * marker providers. This is also the single source of BetterMap waypoints: BetterMap
 * replaces Hytale's "personal"/"shared" providers with its own, so routing that one
 * provider here means every waypoint appears exactly once and BetterMap's hide settings apply.
 */
public final class NativeWorldMapIntegration {
    // Built-in systems also register "portals", "warps", "objectives" and
    // "prefabs". Keep their markers (and future providers), excluding only
    // marker types rendered separately by the minimap ("death" is handled by its own
    // Death Marker switch below). "BetterMapPlayerRadar" is
    // BetterMap's own player-position provider: DapperMap draws players itself
    // (honouring the Other Players toggle), so radar icons would only duplicate them.
    // "players" is a second player-marker key BetterMap's privacy code also handles.
    private static final Set<String> EXCLUDED = Set.of(
            "playerIcons", "players", "BetterMapPlayerRadar");
    /** Player-marker provider keys: Hytale's own, and the alternative BetterMap also treats as one. */
    private static final String PLAYERS_PROVIDER = "playerIcons", PLAYERS_PROVIDER_ALT = "players";
    /** BetterMap's player radar provider, and its marker ids ("PlayerRadar-" + the player's UUID). */
    private static final String RADAR_PROVIDER = "BetterMapPlayerRadar", RADAR_MARKER_PREFIX = "PlayerRadar-";
    /** Hytale's death-marker provider key (BetterMap wraps it under the same key). */
    public static final String DEATH_PROVIDER = "death";
    /** BetterMap swaps Hytale's "personal"/"shared" waypoint providers for this one. */
    public static final String BETTERMAP_WAYPOINT_PROVIDER = "bettermap_usermarkers";
    /** A single filename, or a forward-slash relative path without "..", ending in .png. */
    private static final Pattern ICON_PATH = Pattern.compile("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*\\.png");
    /** Path and cache prefix of Hytale world-map icons (BetterMap's own use "bettermap-"). */
    private static final String WORLD_MAP_KIND = "worldmap-";
    private static final String ICON_PREFIX = "UI/WorldMap/MapMarkers/";
    private static final int MARKER_SIZE = 18;
    /** Markers Hytale flags as Major (block and objective markers with IconSize Major) are drawn a little larger. */
    private static final int MAJOR_MARKER_SIZE = 24;
    private static final int BETTERMAP_MARKER_SIZE = 20;
    private static final Map<String, byte[]> ICON_BYTES = new ConcurrentHashMap<>();
    /** Tinted icons shared by every player; the least recently used is dropped (render pool only). */
    private static final Map<String, byte[]> TINTED_ICON_BYTES = DapperMapUtil.lruMap(256, true);
    /** Longest wait for a common asset's bytes to load; render pool only, never the world thread. */
    private static final long ICON_LOAD_TIMEOUT_MS = 2000L;
    private static volatile Map<String, String> filenameIndex;
    private static volatile long filenameIndexBuiltMs;
    /** Common asset entry count when the filename index was last built. */
    private static volatile int filenameIndexAssetCount = -1;
    private NativeWorldMapIntegration() { }

    /** One marker pass in flight: the world it reads and the markers it will produce. */
    public record Pass(World world, long startedMs, CompletableFuture<List<DynamicMinimapMarker>> future) { }

    /**
     * Starts one marker pass on DapperMap's marker thread and returns at once; the session
     * picks the result up on a later tick. Hytale itself runs every provider on the world
     * map's own thread, so none of them needs the world thread. Colours are resolved by the
     * caller (world thread), so the pass never reads the player's live settings.
     * Returns null when the marker thread's queue is full (try again on a later scan).
     */
    public static Pass requestMarkers(World world, Player player, UUID viewer,
                                      Color neutral, Color deathTint,
                                      boolean includeNative, boolean betterMapWaypoints, boolean includeDeaths) {
        try {
            return new Pass(world, System.currentTimeMillis(), CompletableFuture.supplyAsync(
                    () -> getMarkers(world, player, viewer, neutral, deathTint,
                            includeNative, betterMapWaypoints, includeDeaths), PASS_EXECUTOR));
        } catch (RejectedExecutionException busy) {
            return null;
        }
    }

    /**
     * One pass over the world's marker providers. Marker thread (see requestMarkers).
     *
     * @param includeNative       Hytale world-map markers enabled (POIs, spawn, warps, ...).
     * @param betterMapWaypoints  BetterMap integration and its waypoint markers enabled; its
     *                            waypoints then use BetterMap styling. When false they are
     *                            still shown as ordinary world-map markers if includeNative.
     * @param includeDeaths       Death Marker switch: Hytale's (or BetterMap's) death markers,
     *                            independent of includeNative and tinted with the Death colour.
     * @param viewer              the player's UUID (keys the blocking-provider results).
     * @param neutral             colour of markers whose image can't be used (drawn as dots).
     */
    static List<DynamicMinimapMarker> getMarkers(World world, Player player, UUID viewer,
                                                 Color neutral, Color deathTint,
                                                 boolean includeNative, boolean betterMapWaypoints,
                                                 boolean includeDeaths) {
        List<DynamicMinimapMarker> result = new ArrayList<>();
        if (!world.isAlive()) return result; // World shut down while the pass was queued.
        // World marker overrides (icon swaps from /worldmap markers override and world events),
        // applied the same way Hytale's own collector applies them. Usually empty: no lookups then.
        Map<String, MapMarkerOverride> overrides = markerOverrides(world);
        // A marker's image after any override, normalised (null when unusable).
        Function<MapMarker, String> imageOf = marker -> markerImage(overriddenImage(marker, overrides));
        MarkersCollector nativeCollector = collector(marker -> {
            double markerX = marker.transform.position.x, markerZ = marker.transform.position.z;
            String image = imageOf.apply(marker);
            if (image == null) {
                result.add(DynamicMinimapMarker.dot(markerX, markerZ, neutral, 9));
                return;
            }
            result.add(withAlert(DynamicMinimapMarker.nativeWorldMap(markerX, markerZ, image, markerTint(marker),
                    marker.iconSize == MapMarkerIconSize.Major ? MAJOR_MARKER_SIZE : MARKER_SIZE), marker));
        });
        MarkersCollector betterMapCollector = collector(marker -> {
            String image = imageOf.apply(marker);
            if (image == null) return;
            result.add(withAlert(DynamicMinimapMarker.betterMap(marker.transform.position.x,
                    marker.transform.position.z, image, markerTint(marker), BETTERMAP_MARKER_SIZE), marker));
        });
        MarkersCollector deathCollector = collector(marker -> {
            String image = imageOf.apply(marker);
            if (image == null) return;
            result.add(DynamicMinimapMarker.nativeWorldMap(marker.transform.position.x,
                    marker.transform.position.z, image, deathTint, MARKER_SIZE));
        });
        world.getWorldMapManager().getMarkerProviders().forEach((key, provider) -> {
            if (EXCLUDED.contains(key)) return;
            boolean waypoints = BETTERMAP_WAYPOINT_PROVIDER.equals(key);
            MarkersCollector target = DEATH_PROVIDER.equals(key) ? (includeDeaths ? deathCollector : null)
                    : waypoints && betterMapWaypoints ? betterMapCollector
                    : includeNative ? nativeCollector : null;
            if (target == null) return;
            // Providers that block (Hytale's spawn provider, and BetterMap's spawn privacy wrapper
            // registered under the same key) run on their own thread, so a slow spawn lookup never
            // holds up the other markers; the pass replays their last finished result.
            if (BLOCKING_PROVIDERS.contains(key)) {
                for (MapMarker marker : offThreadMarkers(viewer, key, provider, world, player)) target.add(marker);
                return;
            }
            try {
                provider.update(world, player, target);
            } catch (RuntimeException | LinkageError ignored) {
                // One faulty (often third-party) provider must not hide every other marker.
            }
        });
        return result;
    }

    // ---------------------------------------------------------------------------------
    // Compass alerts (Hytale 0.7 CompassAlertComponent)
    // ---------------------------------------------------------------------------------

    /** Longest alert Hytale allows (MapMarkerAlert.MAX_DURATION_S). */
    private static final int MAX_ALERT_MS = 30_000;

    /**
     * Copies a marker's compass alert onto the minimap marker: the alert icon (relative to
     * UI/WorldMap/MapMarkers, null = keep the marker icon), its tint (null = keep the marker
     * tint) and how long it lasts. The id lets the session start each alert once, when the
     * marker appears, as Hytale's compass does when the client adds a marker.
     */
    private static DynamicMinimapMarker withAlert(DynamicMinimapMarker minimap, MapMarker marker) {
        if (marker.components == null) return minimap;
        for (MapMarkerComponent component : marker.components) {
            if (!(component instanceof CompassAlertComponent alert)) continue;
            int durationMs = (int) Math.min(MAX_ALERT_MS, Math.max(0f, alert.durationSeconds) * 1000f);
            if (durationMs <= 0) return minimap;
            // Markers without an id (rare) are told apart by image and block position.
            String id = marker.id != null ? marker.id
                    : minimap.assetPath + "@" + Math.floor(minimap.x) + "," + Math.floor(minimap.z);
            Color tint = alert.tint == null ? null : new Color(DapperMapUtil.rgb(alert.tint));
            return minimap.withAlert(id, markerImage(alert.image), tint, durationMs);
        }
        return minimap;
    }

    // ---------------------------------------------------------------------------------
    // World marker overrides
    // ---------------------------------------------------------------------------------

    /**
     * WorldMapManager.markerOverrides: a ConcurrentHashMap, so it can be read from the
     * marker thread. The public getMarkerOverridesView() only works on the world map's own thread, so
     * the private field is read instead; null (no overrides applied) if it is ever renamed.
     */
    private static final Field OVERRIDES_FIELD = privateField(WorldMapManager.class, "markerOverrides", Map.class);

    /** A private field of {@code owner} made readable, or null if it is missing or no longer a {@code type}. */
    private static Field privateField(Class<?> owner, String name, Class<?> type) {
        try {
            Field field = owner.getDeclaredField(name);
            if (!type.isAssignableFrom(field.getType())) return null;
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** The world's marker overrides, keyed by marker name (translation key or raw text); empty when none. */
    @SuppressWarnings("unchecked")
    private static Map<String, MapMarkerOverride> markerOverrides(World world) {
        if (OVERRIDES_FIELD == null) return Map.of();
        try {
            Object value = OVERRIDES_FIELD.get(world.getWorldMapManager());
            return value instanceof Map<?, ?> map && !map.isEmpty() ? (Map<String, MapMarkerOverride>) map : Map.of();
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return Map.of();
        }
    }

    /** The marker's image after any override, matched as Hytale does (name key, then raw text). */
    private static String overriddenImage(MapMarker marker, Map<String, MapMarkerOverride> overrides) {
        if (overrides.isEmpty() || marker.name == null) return marker.markerImage;
        String name = marker.name.messageId != null ? marker.name.messageId : marker.name.rawText;
        MapMarkerOverride override = name == null ? null : overrides.get(name);
        return override != null && override.icon() != null ? override.icon() : marker.markerImage;
    }

    // ---------------------------------------------------------------------------------
    // World-map player rules (player privacy from Hytale, BetterMap or other mods)
    // ---------------------------------------------------------------------------------

    /**
     * Which other players the world map would show one viewer. DapperMap draws players itself,
     * so it follows the same rules Hytale's player-marker provider (OtherPlayersMarkerProvider)
     * and BetterMap's radar apply, whether or not BetterMap is installed or its integration is on:
     * <ul>
     *   <li>{@code none}: the world has no player-marker provider (BetterMap removes it to hide
     *       players world-wide), so no players at all;</li>
     *   <li>{@code filter}: the viewer's map player filter (true = hidden), which BetterMap sets
     *       for its global and personal Hide Players settings;</li>
     *   <li>{@code radar}: BetterMap radar mode: only the players its radar gives this viewer
     *       (range, personal and global hide, admin override).</li>
     * </ul>
     */
    public record PlayerMapRules(boolean none, Predicate<PlayerRef> filter, Set<UUID> radar) {
        /** No restriction beyond DapperMap's own checks (the usual case). */
        public static final PlayerMapRules OPEN = new PlayerMapRules(false, null, null);
        private static final PlayerMapRules NONE = new PlayerMapRules(true, null, null);

        /** True when the world map would show {@code other} to this viewer. */
        public boolean allows(PlayerRef other) {
            if (this.none) return false;
            if (this.radar != null) return this.radar.contains(other.getUuid());
            if (this.filter == null) return true;
            try {
                return !this.filter.test(other);
            } catch (RuntimeException failed) {
                return false; // A failing privacy filter hides the player (fail closed).
            }
        }
    }

    /** WorldMapTracker.markerTracker, which holds the viewer's map player filter (no public getter). */
    private static final Field MARKER_TRACKER_FIELD = privateField(
            WorldMapTracker.class, "markerTracker",
            MapMarkerTracker.class);

    /** How long a viewer's radar answer is reused (BetterMap refreshes its radar data periodically). */
    private static final long RADAR_REFRESH_MS = 1000L;
    /** A viewer's last radar answer: the world and provider asked, when, and the players it allowed. */
    private record RadarLookup(World world, Object provider, long atMs, Set<UUID> players) { }
    private static final Map<UUID, RadarLookup> RADAR = new ConcurrentHashMap<>();

    /**
     * The world-map player rules for one viewer (see {@link PlayerMapRules}). World thread: called
     * once per marker scan; the radar provider is asked at most once a second per viewer.
     */
    public static PlayerMapRules playerMapRules(World world, Player viewer, PlayerRef viewerRef) {
        if (world == null || viewerRef == null) return PlayerMapRules.OPEN;
        Map<String, WorldMapManager.MarkerProvider> providers;
        try {
            providers = world.getWorldMapManager().getMarkerProviders();
        } catch (RuntimeException unavailable) {
            return PlayerMapRules.OPEN;
        }
        // Player markers still provided: only the viewer's own map filter can hide players.
        if (providers.containsKey(PLAYERS_PROVIDER) || providers.containsKey(PLAYERS_PROVIDER_ALT)) {
            Predicate<PlayerRef> filter = playerMapFilter(viewerRef);
            return filter == null ? PlayerMapRules.OPEN : new PlayerMapRules(false, filter, null);
        }
        WorldMapManager.MarkerProvider radar = providers.get(RADAR_PROVIDER);
        if (radar == null || viewer == null) return PlayerMapRules.NONE; // World map shows no players.
        return new PlayerMapRules(false, null, radarPlayers(world, viewer, viewerRef.getUuid(), radar));
    }

    /** The viewer's map player filter (null = none, or unreadable on this server build). */
    private static Predicate<PlayerRef> playerMapFilter(PlayerRef viewer) {
        if (MARKER_TRACKER_FIELD == null) {
            DapperMapUtil.logInfoOnce("playerMapFilter",
                    "DapperMap: map player filter unavailable on this server; player privacy filters are not applied.");
            return null;
        }
        try {
            var tracker = viewer.getWorldMapTracker();
            Object markers = tracker == null ? null : MARKER_TRACKER_FIELD.get(tracker);
            return markers instanceof MapMarkerTracker
                    markerTracker ? markerTracker.getPlayerMapFilter() : null;
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Players BetterMap's radar shows this viewer, read from the UUIDs in its marker ids. Cached
     * for {@link #RADAR_REFRESH_MS}; an empty set (shows nobody) when the radar fails.
     */
    private static Set<UUID> radarPlayers(World world, Player viewer, UUID viewerId,
                                          WorldMapManager.MarkerProvider radar) {
        if (viewerId == null) return Set.of();
        long now = System.currentTimeMillis();
        RadarLookup last = RADAR.get(viewerId);
        if (last != null && last.world() == world && last.provider() == radar && now - last.atMs() < RADAR_REFRESH_MS) {
            return last.players();
        }
        Set<UUID> players = new HashSet<>();
        try {
            radar.update(world, viewer, collector(marker -> {
                String id = marker.id;
                if (id == null || !id.startsWith(RADAR_MARKER_PREFIX)) return;
                try {
                    players.add(UUID.fromString(id.substring(RADAR_MARKER_PREFIX.length())));
                } catch (IllegalArgumentException notAPlayer) {
                    // Some other id format: ignored.
                }
            }));
        } catch (RuntimeException | LinkageError failed) {
            players.clear(); // Fail closed: show no players until the radar answers again.
        }
        DapperMapUtil.putBounded(RADAR, viewerId, new RadarLookup(world, radar, now, players), 1024);
        return players;
    }

    // ---------------------------------------------------------------------------------
    // Blocking providers, run off the world thread
    // ---------------------------------------------------------------------------------

    /**
     * Provider keys whose update() joins a lookup that may need the world thread itself (up to
     * a 10 s timeout): Hytale's SpawnMarkerProvider and BetterMap's SpawnPrivacyProvider. Hytale
     * itself calls providers on the world map thread, so calling them off the world thread is safe.
     */
    private static final Set<String> BLOCKING_PROVIDERS = Set.of("spawn");
    /** How often a blocking provider is asked again (spawn points and privacy settings rarely change). */
    private static final long OFF_THREAD_REFRESH_MS = 10_000L;
    /** One daemon thread for blocking providers; at most one lookup per player and provider is in flight. */
    private static final ThreadPoolExecutor MARKER_EXECUTOR = markerExecutor("DapperMap-Spawn");
    /**
     * One daemon thread for marker passes (all players, one pass per player in flight). Providers
     * must already be safe off the world thread, as Hytale calls them from its world-map thread;
     * this thread adds at most one more reader. Since 0.8.0-pre.5 the block-marker provider
     * (map markers placed on blocks) reads BlockMapMarkersResource under its own lock,
     * so those markers never risk a failed read (and a skipped pass) while the world edits them.
     */
    private static final ThreadPoolExecutor PASS_EXECUTOR = markerExecutor("DapperMap-Markers");

    private record OffThreadKey(UUID viewer, String provider) { }
    /** The world and provider asked, the lookup in flight, when it started, and the last finished markers. */
    private record OffThreadLookup(World world, Object provider, CompletableFuture<List<MapMarker>> future,
                                   long startedMs, List<MapMarker> last) { }
    private static final Map<OffThreadKey, OffThreadLookup> OFF_THREAD = new ConcurrentHashMap<>();

    /** One named background thread with a queue of 256, which ends after 30 idle seconds. */
    private static ThreadPoolExecutor markerExecutor(String name) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(256),
                DapperMapUtil.daemonThreads(name),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true); // No idle thread when nobody needs these markers.
        return executor;
    }

    /**
     * The last finished markers of a blocking provider for this player, starting a fresh lookup
     * on the spawn thread when due. Never waits: the previous markers stay drawn while a
     * refresh is in flight, and a failed lookup keeps them. Marker thread (one pass per player
     * at a time, so each key has a single writer).
     */
    private static List<MapMarker> offThreadMarkers(UUID viewer, String key,
                                                    WorldMapManager.MarkerProvider provider,
                                                    World world, Player player) {
        if (viewer == null) return List.of();
        OffThreadKey id = new OffThreadKey(viewer, key);
        OffThreadLookup lookup = OFF_THREAD.get(id);
        // Another world, or BetterMap swapped the provider in or out: start afresh.
        if (lookup != null && (lookup.world() != world || lookup.provider() != provider)) lookup = null;
        List<MapMarker> last = lookup == null ? List.of() : lookup.last();
        if (lookup != null && lookup.future().isDone() && !lookup.future().isCompletedExceptionally()) {
            List<MapMarker> finished = lookup.future().getNow(null);
            if (finished != null) last = finished;
        }
        long now = System.currentTimeMillis();
        if (lookup == null || (lookup.future().isDone() && now - lookup.startedMs() >= OFF_THREAD_REFRESH_MS)) {
            try {
                CompletableFuture<List<MapMarker>> started =
                        CompletableFuture.supplyAsync(() -> {
                            // Copies of the markers only: nothing here touches DapperMap state.
                            List<MapMarker> collected = new ArrayList<>(2);
                            provider.update(world, player, collector(collected::add));
                            return collected;
                        }, MARKER_EXECUTOR);
                DapperMapUtil.putBounded(OFF_THREAD, id, new OffThreadLookup(world, provider, started, now, last), 1024);
            } catch (RejectedExecutionException busy) {
                // Queue full: keep the last markers and try again on the next scan.
                if (lookup != null && last != lookup.last()) OFF_THREAD.put(id, new OffThreadLookup(
                        world, provider, lookup.future(), lookup.startedMs(), last));
            }
        } else if (last != lookup.last()) {
            OFF_THREAD.put(id, new OffThreadLookup(world, provider, lookup.future(), lookup.startedMs(), last));
        }
        return last;
    }

    /** Drops a departed player's off-thread lookups (and the World references they hold). */
    public static void forgetPlayer(UUID uuid) {
        if (uuid != null) {
            OFF_THREAD.keySet().removeIf(key -> uuid.equals(key.viewer()));
            RADAR.remove(uuid);
        }
    }

    /** Drops off-thread lookups and radar answers for a removed world. */
    public static void clearWorld(World world) {
        OFF_THREAD.values().removeIf(lookup -> lookup.world() == world);
        RADAR.values().removeIf(lookup -> lookup.world() == world);
    }

    /** Plugin shutdown: forget every lookup and stop the marker threads. */
    public static void shutdown() {
        OFF_THREAD.clear();
        RADAR.clear();
        MARKER_EXECUTOR.shutdownNow();
        PASS_EXECUTOR.shutdownNow();
    }

    /** View distance is ignored: the minimap edge-tracks distant markers itself. */
    private static MarkersCollector collector(Consumer<MapMarker> sink) {
        return new MarkersCollector() {
            @Override public void add(MapMarker marker) { collect(marker); }
            @Override public void addIgnoreViewDistance(MapMarker marker) { collect(marker); }
            @SuppressWarnings("deprecation")
            @Override public Predicate<PlayerRef> getPlayerMapFilter() { return null; }
            @Override public boolean isInViewDistance(double markerX, double markerZ) { return true; }
            private void collect(MapMarker marker) {
                if (marker != null && marker.transform != null && marker.transform.position != null) sink.accept(marker);
            }
        };
    }

    /**
     * Publishes a tinted copy of a world-map marker image. Hytale's common assets are tried
     * first, then BetterMap's bundled icons (waypoints created through BetterMap use icon
     * names that only BetterMap ships). Off the world thread.
     */
    public static DynamicAssetPublisher.PreparedAsset prepareIconAsset(
            String image, Color tint, String playerSlug) {
        if (playerSlug == null || playerSlug.isBlank() || markerImage(image) == null) return null;
        byte[] source = iconSource(image);
        if (source == null) { reportMissing(image); return null; }
        return publishTinted(WORLD_MAP_KIND, image, source, tint, playerSlug);
    }

    /** A marker icon's original PNG: Hytale's common assets first, then BetterMap's bundled icons; null when neither has it. */
    private static byte[] iconSource(String image) {
        byte[] source = registryIcon(image);
        return source != null ? source : BetterMapIntegration.loaderIcon(fileName(image));
    }

    /**
     * An icon tinted {@code rgb} (white returns it unchanged), or null when it can't be drawn. Results are
     * shared by every player. {@code kind}: which mod's icon this is, as both may have one of the same name.
     */
    private static byte[] tintedIcon(String kind, String image, byte[] source, int rgb) {
        if (rgb == 0xFFFFFF) return source;
        String cacheKey = kind + image + "#" + DapperMapUtil.hex6(rgb);
        byte[] tinted = TINTED_ICON_BYTES.get(cacheKey);
        if (tinted != null) return tinted;
        tinted = DapperMapUtil.tintPng(source, rgb);
        if (tinted == null || tinted.length == 0) return null;
        TINTED_ICON_BYTES.put(cacheKey, tinted);
        return tinted;
    }

    /**
     * Reads an icon from Hytale's common assets. Tries the MapMarkers folder and the given
     * path first, then a filename index of every common UI image (for icons stored in other
     * folders). Runs on the render pool: CommonAsset blobs are only weakly cached and may
     * reload asynchronously, so a short bounded wait is used instead of getNow(null), which
     * would report existing icons such as Spawn.png as missing.
     */
    static byte[] registryIcon(String image) {
        String[] candidates = image.startsWith("UI/") ? new String[]{image}
                : new String[]{ICON_PREFIX + image, "UI/" + image};
        for (String path : candidates) {
            byte[] bytes = registryBytes(path);
            if (bytes != null) return bytes;
        }
        String indexed = indexedPath(fileName(image));
        return indexed == null ? null : registryBytes(indexed);
    }

    /** Bytes of one named common asset (cached), or null when absent/unreadable. */
    private static byte[] registryBytes(String path) {
        byte[] cached = ICON_BYTES.get(path);
        if (cached != null) return cached;
        byte[] bytes;
        try {
            bytes = DapperMapUtil.commonAssetBytes(path, ICON_LOAD_TIMEOUT_MS);
        } catch (TimeoutException slow) {
            return null; // Nothing is cached, so the caller's next try loads it again.
        }
        if (bytes == null) return null;
        DapperMapUtil.putBounded(ICON_BYTES, path, bytes, 256);
        return bytes;
    }

    /**
     * Full common-asset path for a lower-cased image filename. Built lazily from the
     * registry the first time a lookup misses, and rebuilt at most once a minute so asset
     * packs loaded later are picked up without rescanning on every miss.
     */
    private static String indexedPath(String filename) {
        String key = filename.toLowerCase(Locale.ROOT);
        Map<String, String> index = filenameIndex;
        long now = System.currentTimeMillis();
        if (index == null || (!index.containsKey(key) && filenameIndexRebuildDue(now))) {
            synchronized (NativeWorldMapIntegration.class) {
                if (filenameIndex == null || (!filenameIndex.containsKey(key) && filenameIndexRebuildDue(now))) {
                    filenameIndex = buildFilenameIndex();
                    filenameIndexBuiltMs = now;
                }
                index = filenameIndex;
            }
        }
        return index.get(key);
    }

    /**
     * A miss rebuilds the index at most once a minute, and only when the number of common
     * asset entries changed (an asset pack was loaded) or 10 minutes have passed. A name that is
     * simply missing therefore no longer walks the whole registry every minute.
     */
    private static boolean filenameIndexRebuildDue(long now) {
        long age = now - filenameIndexBuiltMs;
        if (age < 60_000L) return false;
        if (age >= 600_000L) return true;
        return commonAssetCount() != filenameIndexAssetCount;
    }

    /** Number of common asset entries (cheap: the registry's collection size), or -1 when unreadable. */
    private static int commonAssetCount() {
        try {
            return CommonAssetRegistry.getAllAssets().size();
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    /** Indexes every common UI .png by filename, preferring world-map marker folders. */
    private static Map<String, String> buildFilenameIndex() {
        Map<String, String> index = new HashMap<>();
        filenameIndexAssetCount = commonAssetCount();
        try {
            for (List<CommonAssetRegistry.PackAsset> assets : CommonAssetRegistry.getAllAssets()) {
                if (assets == null || assets.isEmpty()) continue;
                String name = assets.get(0).asset().getName();
                if (name == null || !name.startsWith("UI/") || !name.endsWith(".png")) continue;
                String key = fileName(name).toLowerCase(Locale.ROOT);
                String existing = index.get(key);
                if (existing == null || (!existing.contains("WorldMap") && name.contains("WorldMap"))) index.put(key, name);
            }
        } catch (RuntimeException ignored) {
            // Registry is being reloaded; the next miss after the back-off retries.
        }
        return index;
    }

    /** Tints (when needed) and prepares a per-player dynamic asset; tinted bytes are shared. */
    static DynamicAssetPublisher.PreparedAsset publishTinted(String kind, String image, byte[] source,
                                                             Color tint, String playerSlug) {
        int rgb = tint != null ? tint.getRGB() & 0xFFFFFF : 0xFFFFFF;
        String hex = DapperMapUtil.hex6(rgb);
        byte[] published = tintedIcon(kind, image, source, rgb);
        if (published == null) return null;
        String baseName = image.substring(0, image.length() - 4).replace('/', '_');
        // Source and tinted arrays are cached and never modified: hash each once, not once per player.
        return DynamicAssetPublisher.prepareShared("UI/DapperMap/" + kind + playerSlug + "-" + baseName + "-" + hex + ".png", published);
    }

    /** Spawn and death marker icons, as named by Hytale's own providers (SpawnMarkerProvider, DeathMarkerProvider). */
    public static final String SPAWN_ICON = "Spawn.png", DEATH_ICON = "Death.png";

    /**
     * PNG of a map-marker icon tinted {@code rgb} (white keeps the original), for the settings
     * preview: Hytale's common assets first, then BetterMap's bundled icons, as for live markers.
     * Null if the icon can't be loaded. Render pool only (an icon's first load may wait for the asset).
     */
    public static byte[] previewIcon(String image, int rgb) {
        if (markerImage(image) == null) return null;
        byte[] source = iconSource(image);
        if (source == null) return null;
        byte[] tinted = tintedIcon(WORLD_MAP_KIND, image, source, rgb & 0xFFFFFF); // Shared with the live map's icons.
        return tinted == null ? source : tinted;
    }

    /** Logs each unresolvable icon name once, to help identify missing marker artwork. */
    static void reportMissing(String image) {
        DapperMapUtil.logInfoOnce("marker:" + image,
                "DapperMap: no icon found for world-map marker image '%s'; it will not be drawn on the minimap.", image);
    }

    /**
     * Normalised image name per raw marker image name ("" = rejected). Marker scans run
     * this for every marker every 2 s, and only a handful of distinct names exist, so
     * the string clean-up and pattern match run once per name instead of once per marker.
     */
    private static final Map<String, String> MARKER_IMAGES = new ConcurrentHashMap<>();

    /** Normalised, safe marker image path (relative, forward slashes), or null. */
    static String markerImage(String image) {
        if (image == null) return null;
        String known = MARKER_IMAGES.get(image);
        if (known == null) {
            known = normaliseMarkerImage(image);
            DapperMapUtil.putBounded(MARKER_IMAGES, image, known, 512); // Bounded (mod packs may add many).
        }
        return known.isEmpty() ? null : known;
    }

    /** The image name cleaned and validated, or "" when it is unusable. */
    private static String normaliseMarkerImage(String image) {
        String normalized = DapperMapUtil.cleanAssetPath(image);
        return normalized != null && ICON_PATH.matcher(normalized).matches() ? normalized : "";
    }

    static String fileName(String image) {
        int slash = image.lastIndexOf('/');
        return slash >= 0 ? image.substring(slash + 1) : image;
    }

    /** Tint carried by a marker's TintComponent; white when untinted. */
    static Color markerTint(MapMarker marker) {
        if (marker.components != null) {
            for (MapMarkerComponent component : marker.components) {
                if (component instanceof TintComponent tint && tint.color != null) {
                    return new Color(DapperMapUtil.rgb(tint.color));
                }
            }
        }
        return Color.WHITE;
    }
}