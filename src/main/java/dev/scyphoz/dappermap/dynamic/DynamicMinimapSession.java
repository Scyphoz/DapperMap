package dev.scyphoz.dappermap.dynamic;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.vector.Rotation3f;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.modules.entity.component.HeadRotation;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.time.TimeModule;
import com.hypixel.hytale.server.core.modules.time.WorldTimeResource;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.scyphoz.dappermap.dynamic.DynamicMinimapMarker.Style;
import dev.scyphoz.dappermap.integration.BetterMapIntegration;
import dev.scyphoz.dappermap.integration.NativeWorldMapIntegration;
import dev.scyphoz.dappermap.service.DapperMapServerLoad;
import dev.scyphoz.dappermap.util.DapperMapUtil;
import org.joml.Vector3d;

import java.time.LocalDateTime;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Runs one player's minimap update loop, coordinating terrain renders, marker scans,
 * dynamic-asset delivery and incremental HUD updates.
 */
public final class DynamicMinimapSession {
    private static final int SELF_BUCKETS = DynamicMinimapRenderer.SELF_ARROW_BUCKETS;
    private static final int RENDER_THREADS = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 4));
    private static final ExecutorService RENDER_POOL = new ThreadPoolExecutor(
            RENDER_THREADS, RENDER_THREADS, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), DapperMapUtil.daemonThreads("DapperMap-Render"),
            (rejectedTask, executor) -> { throw PoolSaturated.INSTANCE; });

    /**
     * Thrown when the render queue is full (or the pool is shut down). One shared instance with
     * no stack trace: under overload every session retries each tick, and AbortPolicy built a
     * new exception with a full stack trace for every refusal.
     */
    private static final class PoolSaturated extends RejectedExecutionException {
        private static final long serialVersionUID = 1L;
        static final PoolSaturated INSTANCE = new PoolSaturated();
        private PoolSaturated() { super("DapperMap render pool saturated"); }
        @Override public synchronized Throwable fillInStackTrace() { return this; }
    }

    /** False means saturation or shutdown; callers can retry on a later tick. */
    public static boolean renderAsync(Runnable work) {
        try { RENDER_POOL.execute(timed(work)); return true; }
        catch (RejectedExecutionException rejected) {
            DapperMapServerLoad.recordRejection(); // Admin stats / load shedding.
            return false;
        }
    }

    /** Wraps a render job so its run time feeds the admin stats (two nanoTime reads per job). */
    private static Runnable timed(Runnable work) {
        return () -> {
            long start = System.nanoTime();
            try { work.run(); }
            finally { DapperMapServerLoad.Timing.RENDER.record(start); }
        };
    }

    /** {running jobs, queued jobs, pool threads} for /dappermap admin stats. */
    public static int[] renderPoolStatus() {
        var pool = (ThreadPoolExecutor) RENDER_POOL;
        return new int[]{pool.getActiveCount(), pool.getQueue().size(), pool.getPoolSize()};
    }

    private final ConcurrentMap<String, AtomicBoolean> renderPending = new ConcurrentHashMap<>();
    /** One queued world task per kind and world; {@code next} holds the newest work for it. */
    private record WorldTask(World world, AtomicReference<Runnable> next) {}
    private final ConcurrentMap<String, WorldTask> worldPending = new ConcurrentHashMap<>();

    /**
     * DapperMap's own heartbeat thread. Work on it is limited to cheap checks and handing tasks
     * to world threads. Hytale 0.8.0-pre.5 replaced its single shared scheduler with per-plugin
     * TaskRegistry scheduling (virtual threads, Scheduler.MaxThreads); the heartbeat stays on
     * this one platform thread so per-player timers never compete with server tasks for those
     * workers, and the session fields marked "scheduler thread only" keep a single writer.
     */
    private static final ScheduledExecutorService HEARTBEAT =
            Executors.newSingleThreadScheduledExecutor(
                    DapperMapUtil.daemonThreads("DapperMap-Heartbeat"));

    /** Shared scheduler for DapperMap's periodic housekeeping (the server load sampler). */
    public static ScheduledExecutorService heartbeat() { return HEARTBEAT; }

    public static void shutdownRendering() {
        HEARTBEAT.shutdownNow();
        RENDER_POOL.shutdownNow();
    }

    // Coalesce each kind of work: slow PNG compression must not build an unbounded backlog.
    /** True while a render of this kind is queued or running (submitRender would drop a new one). */
    private boolean renderBusy(String kind) {
        var pending = renderPending.get(kind);
        return pending != null && pending.get();
    }

    /**
     * Runs work on the render pool, at most one job of each {@code kind} at a time. It is skipped if
     * the HUD or world changed before it starts. False when nothing was queued: try again later.
     */
    private boolean submitRender(String kind, Runnable work) {
        if (!this.canRenderHud(this.hud)) return false;
        var pending = renderPending.computeIfAbsent(kind, ignored -> new AtomicBoolean());
        if (!pending.compareAndSet(false, true)) return false;
        World sourceWorld = this.lastObservedWorld;
        DynamicMinimapHud sourceHud = this.hud;
        if (!renderAsync(() -> {
            try {
                if (this.canRenderHud(sourceHud) && sourceWorld != null
                        && sourceWorld.isAlive() && sourceWorld == currentWorld()) work.run();
            } finally { pending.set(false); }
        })) {
            pending.set(false);
            return false;
        }
        return true;
    }

    /** The world the player is in now, or null. */
    private World currentWorld() {
        UUID worldUuid = this.playerRef.getWorldUuid();
        return worldUuid == null ? null : Universe.get().getWorld(worldUuid);
    }

    /** True while this session is running and {@code expected} is still the HUD on screen. */
    private boolean canRenderHud(DynamicMinimapHud expected) {
        return this.running && this.settings.enabled && expected != null
                && expected == this.hud && expected.isShown();
    }

    /** Whether a queued world task should still run. */
    private boolean worldTaskAllowed(String kind) {
        // Tick handles disabling; overlay completion must clear its admission flag.
        return this.running && (kind.equals("tick") || kind.equals("overlay delivery")
                || this.canRenderHud(this.hud));
    }

    /**
     * Runs a delivery and sends its queued HUD commands immediately (they follow their asset on
     * the same channel). Waiting for the next tick to flush them added ~45 ms of display latency
     * and an extra world task per delivery.
     */
    private void executeDelivery(World world, String kind, Runnable work) {
        executeWorld(world, kind, () -> {
            work.run();
            DynamicMinimapHud current = this.hud;
            if (current != null) current.flushPendingCommands();
        });
    }

    /** Marks a world task of this kind as running (its work was taken). */
    private static final Runnable RUNNING = () -> { };

    /**
     * Queues work for the world thread, one task per kind. Latest wins: work arriving while a
     * task of the same kind is still queued replaces the older work (it would only be rejected
     * as stale), so a newer render is never discarded under world-thread lag. A delivery that
     * arrives while one is running is queued after it; a tick then is dropped instead (ticks
     * read live state, and stacking them would only add world-thread load under lag).
     */
    private void executeWorld(World world, String kind, Runnable work) {
        var token = worldPending.compute(kind, (ignored, old) -> old != null && old.world() == world
                ? old : new WorldTask(world, new AtomicReference<>()));
        var next = token.next();
        if (!this.worldTaskAllowed(kind) || !world.isAlive()) return;
        if (kind.equals("tick")) {
            if (!next.compareAndSet(null, work)) return; // One queued or running tick at a time.
        } else if (next.getAndSet(work) != null) {
            return; // A queued task will run this newer work (a running one re-queues for it).
        }
        this.queueWorldTask(world, kind, next);
    }

    /**
     * Hands the newest work of one kind to the world thread. See executeWorld for how newer work
     * replaces older.
     */
    private void queueWorldTask(World world, String kind, AtomicReference<Runnable> next) {
        // Timed for the admin stats: ticks are HUD updates, every other kind delivers a render's result.
        var timing = kind.equals("tick") ? DapperMapServerLoad.Timing.UPDATE : DapperMapServerLoad.Timing.DELIVERY;
        try {
            world.execute(labelled(kind, () -> {
                Runnable latest = next.getAndSet(RUNNING);
                try {
                    if (latest != null && latest != RUNNING && this.worldTaskAllowed(kind) && currentWorld() == world
                            && (kind.equals("tick") || world == lastObservedWorld)) {
                        long start = System.nanoTime();
                        try { latest.run(); }
                        finally { timing.record(start); }
                    }
                } finally {
                    // Newer work arrived while this ran: run it in a fresh task (ticks are dropped).
                    if (!next.compareAndSet(RUNNING, null)) {
                        if (kind.equals("tick")) next.set(null);
                        else this.queueWorldTask(world, kind, next);
                    }
                }
            }));
        } catch (RuntimeException failure) {
            next.set(null);
            if (!DapperMapUtil.isStoppedWorld(failure)) throw failure;
        }
    }

    private final PlayerRef playerRef;
    private final UUID uuid;
    private final String slug;
    private final DynamicMinimapSetting settings;
    private volatile ScheduledFuture<?> task;
    private volatile boolean running = false;
    private volatile CompletableFuture<Void> staticAssetsReady;
    private final AtomicBoolean staticAssetsQueued = new AtomicBoolean();

    /** Draws the clip masks and first images on the render pool, before the HUD is built. */
    private void queueStaticAssets() {
        if (!this.running || !this.settings.enabled) return;
        CompletableFuture<Void> ready = this.staticAssetsReady;
        if (ready == null || ready.isDone() || !this.staticAssetsQueued.compareAndSet(false, true)) return;
        DynamicMinimapSetting snapshot = this.settings.copy();
        if (!renderAsync(() -> {
            try {
                if (!this.running || !this.settings.enabled) return;
                DynamicMinimapHud.prepareStaticAssets(snapshot);
                ready.complete(null);
            } catch (RuntimeException failure) { ready.completeExceptionally(failure); }
            finally { this.staticAssetsQueued.set(false); }
        })) this.staticAssetsQueued.set(false);
    }
    // Initial overlay pre-render state (world thread reads/writes the plain flags).
    private final AtomicBoolean overlayPrepareQueued = new AtomicBoolean();
    private boolean overlayPrepareAttempted;
    private boolean overlayPrepareFellBack;
    private volatile DynamicMinimapHud hud;
    private int builtSize = -1;
    private int builtShape = -1;
    private int builtZoom = -1;
    // Layout values (scale, info panel, position, alignment, info rows) need no copy here: the
    // HUD setters return at once when nothing changed, so the tick calls them directly.
    private int builtTextureResolution = -1;
    /** The game language the HUD's text was built for (PlayerRef.getLanguage; world thread only). */
    private String hudLanguage;
    private int builtRotationMode = -1;
    /** Compass ring markings (DynamicMinimapSetting.compassMarkings bits) the HUD was last given. */
    private int builtCompassMarkings = -1;
    /** Creature marker style the cached markers were scanned with (dots / icons). */
    private boolean builtCreatureIcons;
    private boolean builtHostileOnly;
    /** Uncollected Memories setting the cached markers were scanned with. */
    private boolean builtMemoryHints;
    /** Critter Markers filter the cached markers were scanned with. */
    private int builtCritterFilter;
    /** Player marker style and helmet setting the cached markers were scanned with. */
    private boolean builtPlayerIcons, builtPlayerHelmets, builtDynamicCreatureSize = true;
    private int lastMapRotationBucket = -1;
    private long terrainGeneration = 0L;
    private DynamicMinimapRenderer.RotationSource rotationSource = null;
    private byte[] displayedTerrainPng = null;
    private final DynamicAssetPublisher.ImagePublicationCache terrainPublications = new DynamicAssetPublisher.ImagePublicationCache();

    /**
     * Live settings preview. While a DapperMap settings page is open its draft is the
     * session's live settings (DapperMapSessionManager.previewDraft) and the session keeps running
     * instead of pausing for the page, so its HUD state is exactly what the HUD would show with
     * the draft. After a tick, a changed state is handed to the page's listener on the world thread:
     * soon after a draft change (PREVIEW_PUSH_FAST_MS), else at most every PREVIEW_PUSH_MS while
     * creatures move or terrain changes. The HUD is hidden by the client while a page is open; the
     * session sends it the same updates it would send without a page.
     */
    private volatile Consumer<DynamicMinimapRenderer.LiveSnapshot> previewListener;
    /** When the draft last changed (ms): pushes run at the fast cadence for a short while after. */
    private volatile long previewDraftChangedMs;
    private long lastPreviewPushMs;
    private DynamicMinimapRenderer.LiveSnapshot lastPreviewSnapshot;
    /** The viewer's own head keys {bare, with helmet}, for the player sample; looked up once per preview. */
    private String[] previewHeads;
    private static final long PREVIEW_PUSH_MS = 1500L, PREVIEW_PUSH_FAST_MS = 250L, PREVIEW_FAST_WINDOW_MS = 3000L;

    /** Attaches (or with null, detaches) a settings page's live preview listener. Any thread. */
    public void setPreviewListener(Consumer<DynamicMinimapRenderer.LiveSnapshot> listener) {
        this.previewListener = listener;
        this.previewDraftChangedMs = System.currentTimeMillis();
        this.lastPreviewSnapshot = null;
        this.previewHeads = null;
        this.requestPromptTick();
    }

    /** The current listener (compared by the manager so one page never detaches another's). */
    public Consumer<DynamicMinimapRenderer.LiveSnapshot> previewListener() {
        return this.previewListener;
    }

    /** The page's draft just changed: push the next changed state quickly. */
    public void previewDraftChanged() {
        this.previewDraftChangedMs = System.currentTimeMillis();
    }

    /** Hands a changed HUD state to the page after a tick (world thread). Cheap when unchanged. */
    private void pushPreview(World world, long now) {
        var listener = this.previewListener;
        if (listener == null) return;
        long gap = now - this.previewDraftChangedMs < PREVIEW_FAST_WINDOW_MS ? PREVIEW_PUSH_FAST_MS : PREVIEW_PUSH_MS;
        if (now - this.lastPreviewPushMs < gap) return;
        this.lastPreviewPushMs = now;
        DynamicMinimapRenderer.LiveSnapshot snapshot = this.livePreviewSnapshot(world);
        if (snapshot == null || snapshot.equals(this.lastPreviewSnapshot)) return;
        this.lastPreviewSnapshot = snapshot;
        try {
            listener.accept(snapshot);
        } catch (RuntimeException failure) {
            DapperMapUtil.logFailure("settings preview", failure);
        }
    }

    /**
     * The HUD's current state for the settings preview: its terrain, pan and readouts, plus the
     * markers it holds now (creatures and players, world-map, BetterMap and death markers),
     * projected as the HUD projects them. World thread. Null until the HUD shows terrain.
     */
    public DynamicMinimapRenderer.LiveSnapshot livePreviewSnapshot(World world) {
        DynamicMinimapRenderer.LiveSnapshot snapshot = this.hud == null ? null : this.hud.snapshot(this.displayedTerrainPng,
                this.lastSelfBucket < 0 ? 0.0D : this.lastSelfBucket * (Math.PI * 2 / SELF_BUCKETS));
        if (snapshot == null) return null;
        List<DynamicMinimapRenderer.PreviewMarker> markers = new ArrayList<>(this.cachedMarkers.size() + this.cachedWorldMapMarkers.size());
        for (DynamicMinimapMarker marker : this.cachedMarkers) this.addPreviewMarker(markers, marker);
        for (DynamicMinimapMarker marker : this.cachedWorldMapMarkers) this.addPreviewMarker(markers, marker);
        if (this.previewHeads == null && world != null) {
            // The viewer's own head stands in for other players when none are near (once per preview).
            try {
                var ref = this.playerRef.getReference();
                String[] heads = ref == null || !ref.isValid() ? null : DynamicCreatureIcons.previewPlayerKeys(
                        ref, world.getEntityStore().getStore(), this.playerRef.getUsername());
                this.previewHeads = heads != null ? heads : new String[2];
            } catch (RuntimeException ignored) {
                this.previewHeads = new String[2];
            }
        }
        String[] heads = this.previewHeads == null ? new String[2] : this.previewHeads;
        return snapshot.withMarkers(List.copyOf(markers), heads[0], heads[1]);
    }

    /**
     * Projects one marker the same way as {@link #projectCachedMarkers} (map angle, buffer pan,
     * edge clamping) and adds it for the preview, centred in map units, when it is on the map.
     * World thread. Sizes stay unscaled: the preview applies Marker Size and the height shrink.
     */
    private void addPreviewMarker(List<DynamicMinimapRenderer.PreviewMarker> out, DynamicMinimapMarker marker) {
        if (this.hud == null || Double.isNaN(this.bufferCenterX)) return;
        int kind;
        if (marker.creature) kind = DynamicMinimapRenderer.MARKER_CREATURE;
        else if (marker.player) kind = DynamicMinimapRenderer.MARKER_PLAYER;
        else if (marker.style == Style.BETTERMAP) kind = DynamicMinimapRenderer.MARKER_BETTERMAP;
        else if (marker.assetPath != null && NativeWorldMapIntegration.DEATH_ICON.equalsIgnoreCase(
                marker.assetPath.substring(marker.assetPath.lastIndexOf('/') + 1))) kind = DynamicMinimapRenderer.MARKER_DEATH;
        else kind = DynamicMinimapRenderer.MARKER_MAP; // Hytale world-map icons and imageless world-map dots.
        double pixelsPerBlock = DynamicMinimapRenderer.pixelsPerBlock(this.settings);
        double angle = this.acceptedMapAngle(this.peekYaw());
        double cos = Math.cos(angle), sin = Math.sin(angle);
        int mapSize = this.settings.sizePixels;
        double x, y;
        if (marker.clampToEdge) {
            // Edge markers: viewport position around the player, held inside the map edge.
            double[] visible = this.viewportPosition(marker, pixelsPerBlock, cos, sin);
            double[] clamped = this.clampMarkerToVisibleMap(visible[0], visible[1], this.settings.scaledMarkerSize(marker.size));
            x = clamped[0];
            y = clamped[1];
        } else {
            double[] buffer = this.bufferPosition(marker, pixelsPerBlock, this.hud.bufferPixels(), cos, sin);
            int[] pan = this.hud.panOffset(); // Map markers move with the terrain pan, as on the HUD.
            x = pan[0] + buffer[0];
            y = pan[1] + buffer[1];
        }
        if (x < 0 || y < 0 || x > mapSize || y > mapSize) return; // Off the map.
        boolean icon = marker.style == Style.CREATURE || marker.style == Style.PLAYER;
        out.add(new DynamicMinimapRenderer.PreviewMarker(kind, x, y, icon ? marker.assetPath : null,
                icon ? null : marker.assetPath, marker.rgb(), marker.size, marker.heightPercent));
    }

    private double bufferCenterX = Double.NaN;
    private double bufferCenterZ = Double.NaN;
    private final AtomicInteger frameIndex = new AtomicInteger();
    private final AtomicLong renderSequence = new AtomicLong();
    private final AtomicLong rotationSequence = new AtomicLong();
    private long deliveredSequence = 0L;
    private long lastTickMs = 0L;
    /**
     * Per-chunk image hashes of the shown terrain, grid order (0 = missing); null when nothing is
     * shown. The probe compares against it on the render pool. Arrays are never mutated once stored.
     */
    private long[] shownChunkHashes;
    private long lastSignatureMs = 0L;
    private boolean signatureChangedPending = false;
    /** Cave Map view of the shown map (DynamicCaveRenderer), or null for Hytale's surface map. */
    private DynamicCaveRenderer.View lastCaveView;
    /** Underground state for the Cave Map setting (hysteresis between surface and cave). World thread. */
    private final DynamicCaveRenderer.Tracker caveTracker = new DynamicCaveRenderer.Tracker();
    private long lastCaveCheckMs = 0L;
    /** The tracker's latest view (kept while Cave Map is off too); shown only when Cave Map is on. */
    private DynamicCaveRenderer.View trackedCaveView;
    /**
     * A Cave Map change (on, off, or a new view) still waiting to be shown: kept until a terrain
     * frame for the current view is delivered, so a render that couldn't start (another render
     * busy, the gap between renders) or was dropped is tried again instead of being forgotten.
     */
    private boolean caveRedrawPending;
    private static final long CAVE_CHECK_MS = 500L;
    private long lastMarkerMs = 0L;
    private DynamicMinimapColours renderedColours;
    private List<DynamicMinimapMarker> cachedMarkers = new ArrayList<>();
    private final EdgeTracker edgeTracker = new EdgeTracker();
    /** Creature threat colours for this player's view (see DynamicEntityScanner.ThreatCache). */
    private final DynamicEntityScanner.ThreatCache threatCache = new DynamicEntityScanner.ThreatCache();
    /** Results of the slow entity scan used only while Hytale's spatial index is unavailable. */
    private final DynamicEntityScanner.FallbackScans fallbackScans = new DynamicEntityScanner.FallbackScans();
    /** Which creatures still hold a memory for this player (Uncollected Memories). */
    private final DynamicEntityScanner.PendingMemories pendingMemories = new DynamicEntityScanner.PendingMemories();
    /** Creature icon keys for this player's view (Creature Markers: Icons). */
    private final DynamicCreatureIcons.KeyCache creatureIconKeys = new DynamicCreatureIcons.KeyCache();
    /** Other players' head icon keys for this player's view (Player Markers: Icons). */
    private final DynamicCreatureIcons.PlayerKeyCache playerIconKeys = new DynamicCreatureIcons.PlayerKeyCache();
    private final MarkerOrder markerOrder = new MarkerOrder();
    private record MarkerAssetKey(Style style, String source, int rgb) {}
    /** Icons sent to this client: least recently used dropped beyond 256 (clearing all made every marker blink). */
    // Synchronized: also read on the render pool (prepareThreatColours).
    private final Map<MarkerAssetKey, String> markerAssets = DapperMapUtil.lruMap(256, true);
    private final ConcurrentMap<MarkerAssetKey, DynamicAssetPublisher.PreparedAsset> preparedMarkerAssets = new ConcurrentHashMap<>();
    private final ConcurrentMap<MarkerAssetKey, Boolean> markerAssetsPending = new ConcurrentHashMap<>();
    private volatile long markerAssetGeneration;
    /** Icons whose preparation failed, with the failure time, to avoid retry storms. */
    private final ConcurrentMap<MarkerAssetKey, Long> failedMarkerAssets = new ConcurrentHashMap<>();
    /**
     * When to ask again for an icon that may lack parts, because its files loaded too slowly. Until
     * the new one is ready {@link #creatureIconFallback} keeps showing the old one.
     */
    private final ConcurrentMap<MarkerAssetKey, Long> temporaryMarkerAssets = new ConcurrentHashMap<>();
    private static final long FAILED_ICON_RETRY_MS = 30000L;
    /** Last icon path shown per creature type, used while a new colour variant is prepared. */
    private final Map<String, String> creatureIconFallback = DapperMapUtil.lruMap(256, false);
    /** Attacking creature icons alternate between two edge colours at this interval (or slower). */
    private static final long PULSE_MS = 300L;
    private boolean pulseOn;
    private long lastPulseToggleMs;
    /** Creatures with an uncollected memory flash in the memory colour, slower than attackers. */
    private static final long MEMORY_PULSE_MS = 900L;
    private boolean memoryPulseOn;
    private long lastMemoryPulseToggleMs;

    /** Forgets every prepared marker icon, after a teleport, world or colour change. */
    private void invalidateMarkerAssets() {
        ++this.markerAssetGeneration;
        this.markerAssets.clear();
        this.preparedMarkerAssets.clear();
        this.temporaryMarkerAssets.clear();
        this.failedMarkerAssets.clear(); // New generation (teleport/colours): allow a fresh attempt.
        this.creatureIconFallback.clear(); // The client may no longer hold those images.
        // Pending jobs finish naturally; their generation check rejects stale results.
    }

    private String markerIcon(DynamicMinimapMarker marker) {
        return this.markerIcon(marker, marker.rgb());
    }

    /**
     * Creature (or player head) icon edged in its threat colour. Attacking creatures and players
     * alternate with a pale edge (a pulse: one AssetPath swap per toggle, only for those attacking
     * this player). Creatures with an uncollected memory alternate with the memory colour on the
     * slower memory pulse; an attacking creature keeps the attacking pulse. While a colour variant
     * is still being prepared, the creature type's (or player's) last shown icon is reused so it
     * never blinks out. World thread only.
     */
    private String creatureIcon(DynamicMinimapMarker marker, int attackingRgb, int memoryRgb) {
        int rgb = marker.rgb();
        String path = null;
        if (rgb == attackingRgb) {
            if (this.pulseOn) path = this.markerIcon(marker, DynamicCreatureIcons.pulseColour(rgb));
        } else if (marker.memory && this.memoryPulseOn) {
            path = this.markerIcon(marker, memoryRgb);
        }
        if (path == null) path = this.markerIcon(marker, rgb);
        if (path == null) return this.creatureIconFallback.get(marker.assetPath);
        this.creatureIconFallback.put(marker.assetPath, path);
        return path;
    }

    /** Resource loading, PNG tinting and hashing never block the entity/world tick. */
    private String markerIcon(DynamicMinimapMarker marker, int rgb) {
        if (!this.canRenderHud(this.hud)) return null;
        if (marker.style == Style.DOT && marker.color == null) return null;
        DynamicMinimapColours palette = this.settings.colours;
        MarkerAssetKey key = new MarkerAssetKey(marker.style, marker.assetPath, rgb);
        this.dropExpiredTemporary(key);
        String ready = this.markerAssets.get(key);
        if (ready != null) return ready;
        DynamicAssetPublisher.PreparedAsset prepared = this.preparedMarkerAssets.get(key);
        if (prepared != null) {
            if (!DynamicAssetPublisher.deliver(this.playerRef, prepared)) return null;
            this.markerAssets.put(key, prepared.path());
            this.preparedMarkerAssets.remove(key, prepared);
            return prepared.path();
        }
        // An icon that could not be prepared (missing or unreadable source) is not retried
        // on every projection; it is retried after a back-off or a new asset generation.
        Long failedAt = this.failedMarkerAssets.get(key);
        long nowMs = System.currentTimeMillis();
        if (failedAt != null) {
            if (nowMs - failedAt < FAILED_ICON_RETRY_MS) return null;
            this.failedMarkerAssets.remove(key, failedAt);
        }
        if (this.markerAssetsPending.size() >= 16
                || this.markerAssetsPending.putIfAbsent(key, Boolean.TRUE) != null) return null;
        long generation = this.markerAssetGeneration;
        World sourceWorld = this.lastObservedWorld;
        DynamicMinimapHud targetHud = this.hud;
        boolean pvp = marker.player && sourceWorld != null && pvpEnabled(sourceWorld);
        if (!renderAsync(() -> {
            try {
                if (!this.canRenderHud(targetHud) || generation != this.markerAssetGeneration
                        || sourceWorld == null || sourceWorld != currentWorld()) return;
                DynamicAssetPublisher.PreparedAsset asset;
                switch (marker.style) {
                    case BETTERMAP -> asset = BetterMapIntegration.prepareIconAsset(
                            marker.assetPath, marker.color, this.slug);
                    case NATIVE_WORLDMAP -> asset = NativeWorldMapIntegration.prepareIconAsset(
                            marker.assetPath, marker.color, this.slug);
                    // Creature face icons are built once per creature type and shared by all players.
                    default -> asset = this.prepareCreatureAsset(marker.style, marker.assetPath, rgb);
                }
                if (!this.canRenderHud(targetHud) || generation != this.markerAssetGeneration
                        || sourceWorld != currentWorld()) return;
                // Another player's request is building this creature's icon: retry on a later
                // projection (pending is cleared below), without the failure back-off.
                if (asset == DynamicCreatureIcons.BUSY) return;
                if (asset == null) {
                    // Remember the failure for this generation instead of re-queuing it each tick.
                    DapperMapUtil.putBounded(this.failedMarkerAssets, key, System.currentTimeMillis(), 256);
                    return;
                }
                this.putPrepared(key, asset);
                // Creature icons and dots: also prepare the threat colours now, so a creature
                // turning hostile or attacking changes colour on the very next projection.
                // Players only need theirs where PvP is on (they can't attack otherwise).
                if (marker.player ? pvp : marker.style == Style.CREATURE || marker.style == Style.DOT)
                    this.prepareThreatColours(marker, rgb, palette, generation);
            } finally { this.markerAssetsPending.remove(key); }
        })) this.markerAssetsPending.remove(key);
        return null;
    }

    /** True when the world allows PvP (then players may need their attacking colours). */
    private static boolean pvpEnabled(World world) {
        try {
            return world.getWorldConfig().isPvpEnabled();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Bound on prepared-but-unsent icons (several threat colours per creature type on screen). */
    private static final int PREPARED_LIMIT = 512;

    /** Forgets a temporary icon once it is time to ask for a better one. */
    private void dropExpiredTemporary(MarkerAssetKey key) {
        if (this.temporaryMarkerAssets.isEmpty()) return; // Nearly always.
        Long retryAt = this.temporaryMarkerAssets.get(key);
        if (retryAt == null || System.currentTimeMillis() < retryAt) return;
        this.temporaryMarkerAssets.remove(key);
        this.preparedMarkerAssets.remove(key);
        this.markerAssets.remove(key);
    }

    private void putPrepared(MarkerAssetKey key, DynamicAssetPublisher.PreparedAsset asset) {
        if (DynamicCreatureIcons.isTemporary(asset)) {
            DapperMapUtil.putBounded(this.temporaryMarkerAssets, key,
                    System.currentTimeMillis() + DynamicCreatureIcons.SLOW_RETRY_MS, PREPARED_LIMIT);
        }
        DapperMapUtil.putBounded(this.preparedMarkerAssets, key, asset, PREPARED_LIMIT);
    }

    /** Creature face icon (CREATURE), player head icon (PLAYER) or coloured dot (DOT) in {@code rgb}. Render pool only. */
    private DynamicAssetPublisher.PreparedAsset prepareCreatureAsset(Style style, String iconKey, int rgb) {
        if (style == Style.CREATURE) return DynamicCreatureIcons.prepareAsset(iconKey, this.slug, rgb);
        if (style == Style.PLAYER) return DynamicCreatureIcons.preparePlayerAsset(iconKey, this.slug, rgb);
        byte[] png = DynamicMinimapRenderer.renderDot(rgb);
        return DynamicAssetPublisher.prepare("UI/DapperMap/mk-" + this.slug + "-" + DapperMapUtil.hex6(rgb) + ".png", png);
    }

    /**
     * Prepares the hostile, attacking (and, for icons, attack-pulse) colours of a creature marker
     * on the server only. Nothing is sent to the player unless the creature actually changes to
     * that colour; then markerIcon delivers it immediately instead of waiting for a render.
     * The base icon is already built at this point, so each colour is one small tint and encode,
     * and creature icon colours are shared by every player. Render pool only.
     */
    private void prepareThreatColours(DynamicMinimapMarker marker, int shownRgb,
                                      DynamicMinimapColours palette, long generation) {
        int hostile = palette.rgb(DynamicMinimapColours.Key.HOSTILE);
        int attacking = palette.rgb(DynamicMinimapColours.Key.HOSTILE_ACTIVE);
        boolean icon = marker.style == Style.CREATURE || marker.style == Style.PLAYER;
        int count = icon ? 3 : 2;
        // A creature with an uncollected memory also gets its memory colour ready (index 3).
        int last = marker.memory ? 4 : count;
        // Players are never "hostile", only attacking: skip that colour for them.
        for (int i = marker.player ? 1 : 0; i < last; i++) {
            if (i == 2 && !icon) continue; // Dots have no attack pulse colour.
            int rgb = i == 0 ? hostile : i == 1 ? attacking : i == 2 ? DynamicCreatureIcons.pulseColour(attacking)
                    : palette.rgb(DynamicMinimapColours.Key.MEMORY);
            if (rgb == shownRgb || generation != this.markerAssetGeneration) continue;
            MarkerAssetKey key = new MarkerAssetKey(marker.style, marker.assetPath, rgb);
            if (this.markerAssets.containsKey(key) || this.preparedMarkerAssets.containsKey(key)) continue;
            DynamicAssetPublisher.PreparedAsset asset = this.prepareCreatureAsset(marker.style, marker.assetPath, rgb);
            if (asset != null && asset != DynamicCreatureIcons.BUSY && generation == this.markerAssetGeneration)
                this.putPrepared(key, asset);
        }
    }
    private List<DynamicMinimapMarker> cachedWorldMapMarkers = new ArrayList<>();
    /** World-map marker pass running on the marker thread, or null. */
    private NativeWorldMapIntegration.Pass worldMapPass;
    /** A pass older than this is abandoned (a provider that never returns), so a new one can start. */
    private static final long WORLD_MAP_PASS_TIMEOUT_MS = 30_000L;
    /** Compass alerts: marker id -> when its alert started (world thread only). */
    private final Map<String, Long> alertStarts = new HashMap<>();
    /** Alert markers grow by about a quarter of their size during the "on" half of a pulse (even, so they stay centred). */
    private static int alertGrowth(int size) { return Math.max(2, (size / 4) & ~1); }
    /** Integration switches used by the last world-map scan; a change forces a rescan. */
    private boolean scannedNative, scannedBetterMap, scannedDeaths;
    private int emptyWorldMapScans = 0;
    private long lastWorldMapScanMs = 0L;
    /** Consecutive world-map scans that found nothing new; after 3 the scan slows from 2 s to 4 s. */
    private int stableWorldMapScans = 0;
    private long lastTerrainMs = 0L;
    private boolean bufferComplete = false;
    private long warmupUntilMs = 0L;
    private int lastSelfBucket = -1;
    /** Locator images already sent to this client for the current colour (skips re-hashing). */
    private final boolean[] selfArrowDelivered = new boolean[SELF_BUCKETS];
    /** Scratch array for marker projection (world thread only). */
    private final DynamicMinimapHud.Slot[] projectionSlots = new DynamicMinimapHud.Slot[DynamicMinimapHud.MARKER_SLOTS];
    /** True once every locator image for the current colour is on the client. */
    private boolean selfArrowsComplete = false;
    /** Last locator heading change; the tick runs at the faster rotation cadence while turning. */
    private volatile long lastHeadingChangeMs = 0L;
    private static final long TURNING_WINDOW_MS = 500L;
    /** Smallest heading change (2°, below the 5° locator step) that triggers an immediate tick. */
    private static final double HEADING_EPSILON = Math.toRadians(2.0D);
    /** Yaw seen by the last dispatched tick; only touched on the scheduler thread. */
    private float lastDispatchedYaw = Float.NaN;
    /** Position seen by the last dispatched tick (scheduler thread only); used to spot idle players. */
    private double lastDispatchedX = Double.NaN, lastDispatchedZ = Double.NaN;
    /** Smallest movement (blocks) since the last dispatch that counts as moving. */
    private static final double IDLE_MOVE_EPSILON = 1.0D / 16.0D;
    /**
     * Player-up only: a rotation request or sharpen is still due, so keep the fast tick cadence.
     * Written by the world thread at the end of each tick, read by the heartbeat.
     */
    private volatile boolean rotationCatchUp;
    /** Set when HUD commands are waiting (deliveries, settings refresh): dispatch at the next poll. */
    private volatile boolean flushSoon;
    /** Set from any thread when every terrain must be drawn again (e.g. terrain colour reduction changed). */
    private volatile boolean terrainRedrawRequested;
    /** Set by PlayerReady on an existing session: rebuild the client-side HUD in place on the next tick. */
    private volatile boolean clientResyncPending;
    /** When the last map-rotation render was requested; paces rotation by request, not delivery. */
    private long lastRotationRequestMs = 0L;
    /** Once the heading has been steady this long, a reduced frame is replaced by a sharp one. */
    private static final long ROTATION_SETTLE_MS = 350L;
    /** True while the shown player-up frame is a reduced mid-turn frame (world thread only). */
    private boolean displayedRotationReduced;
    private final ReadoutCache readouts = new ReadoutCache();
    // Detect discontinuous movement even when the player stays in the same world.
    private volatile World lastObservedWorld;
    private double lastObservedX = Double.NaN;
    private double lastObservedZ = Double.NaN;
    private static final double TELEPORT_DISTANCE_SQUARED = 64.0D * 64.0D;


    public DynamicMinimapSession(PlayerRef playerRef, DynamicMinimapSetting settings) {
        this.playerRef = playerRef;
        this.uuid = playerRef.getUuid();
        this.slug = DapperMapUtil.playerSlug(this.uuid);
        this.settings = settings;
    }

    public DynamicMinimapSetting settings() {
        return this.settings;
    }

    public PlayerRef playerRef() {
        return this.playerRef;
    }

    public boolean isRunning() {
        return this.running;
    }

    /**
     * Player left a world (RemovedPlayerFromWorldEvent, on the old world's thread, where this
     * session's ticks also run): hide the minimap until the HUD is rebuilt for the next world.
     */
    public void hideForWorldChange() {
        DynamicMinimapHud current = this.hud;
        if (!this.running || current == null || !current.isShown()) return; // Nothing on screen.
        try { DynamicMinimapHud.hideOnClient(this.playerRef); }
        catch (RuntimeException ignored) { } // Connection closing (disconnect also leaves the world).
    }

    /** A custom page was open on the last tick, so the map's work was paused (world thread). */
    private boolean pausedForPage;
    /** The world the player just joined while its PlayerReady is still to come (world thread). */
    private World awaitingReadyWorld;

    /**
     * The client is (re)joining a world (PlayerReadyEvent fires on every world join, and after
     * Universe.resetPlayer, which can wipe custom UI even in the same world). Instead of a full
     * stop/start, the next tick rebuilds the HUD and re-sends client assets in place, keeping the
     * session's server-side caches. Any thread.
     */
    public void resyncClient() {
        this.clientResyncPending = true;
        this.flushSoon = true;
    }

    /** Live settings changed: run a tick at the next heartbeat poll so the change shows promptly. */
    public void requestPromptTick() {
        this.flushSoon = true;
    }

    /** Redraws the terrain on the next tick (thread-safe); used when a server-wide image option changes. */
    public void requestTerrainRedraw() {
        this.terrainRedrawRequested = true;
        this.flushSoon = true;
    }

    /**
     * Drops the current terrain buffer so the next tick renders a fresh, player-centred one, and
     * makes any render already in flight stale. Shared by teleports, world changes and setting
     * changes; each caller adds what else its change invalidates.
     */
    private void forceTerrainRender() {
        this.bufferCenterX = Double.NaN;
        this.bufferCenterZ = Double.NaN;
        this.bufferComplete = false;
        this.lastTerrainMs = 0L;
        this.lastSignatureMs = 0L; // Probe the new terrain straight away.
        ++this.terrainGeneration;
        // Rotation renders of the old terrain stop early (counters are only compared for equality).
        this.rotationSequence.incrementAndGet();
    }

    /**
     * Forgets the shown terrain image: its rotation source, chunk hashes, warm-up and the client
     * slots it was published to. Used when the raster changes (size, resolution), the HUD is
     * rebuilt (world change, new HUD) or the session stops. World thread only.
     */
    private void dropShownTerrain() {
        this.warmupUntilMs = 0L;
        this.shownChunkHashes = null;
        this.rotationSource = null;
        this.displayedTerrainPng = null;
        this.terrainPublications.clear();
    }

    /** Sends every locator heading again (new colour, or the client lost its images). */
    private void resetSelfArrows() {
        Arrays.fill(this.selfArrowDelivered, false);
        this.selfArrowsComplete = false;
    }

    /** Bumped by every start: a cleanup task posted by an earlier stop then no longer applies. */
    private final AtomicInteger lifecycle = new AtomicInteger();
    /** World-thread cleanup from stop() that has not run yet (taken exactly once; see stop). */
    private final AtomicReference<Runnable> pendingCleanup =
            new AtomicReference<>();

    /** Starts the update loop. The HUD appears a tick or two later, once its images are ready. */
    public void start() {
        if (!this.running) {
            this.lifecycle.incrementAndGet();
            // An earlier stop's cleanup still queued on a world: finish it here, before this run
            // begins (start runs on the world thread), so the late task finds nothing to do.
            this.runPendingCleanup();
            this.running = true;
            this.staticAssetsReady = new CompletableFuture<>();
            this.queueStaticAssets();
            this.scheduleNextTick(500L);
        }

    }

    /**
     * Ends the session for good (turning the map on again makes a new one). Any thread: the parts
     * only the world thread may touch are cleaned up by a task on that thread. {@code removeHud}:
     * also take the HUD off the player's screen.
     */
    public void stop(boolean removeHud) {
        this.running = false;
        if (this.task != null) {
            this.task.cancel(false);
            this.task = null;
        }

        if (removeHud && this.hud != null && this.hud.isShown()) {
            try { this.hud.removeFromClient(); }
            catch (RuntimeException failure) { if (!DapperMapUtil.isStoppedWorld(failure)) throw failure; }
        }

        // Thread-safe part, done at once from any thread: the volatile/concurrent fields that make
        // in-flight renders and world tasks see the session as stopped.
        DynamicMinimapHud oldHud = this.hud;
        this.hud = null;
        // Prefer the player's current world: just after a world switch lastObservedWorld can still
        // be the old one, while ticks already run on the new world's thread.
        World world = null;
        try { world = currentWorld(); }
        catch (RuntimeException ignored) { } // Universe already gone (shutdown).
        if (world == null) world = this.lastObservedWorld;
        this.lastObservedWorld = null;
        this.worldPending.clear();
        ++this.markerAssetGeneration; // Icon jobs still running drop their results.
        // World-thread-only state (HUD command batch, edge tracker, icon fallback, ...) is cleared
        // on the session's world thread: a disconnect calls stop on another thread while a tick or
        // delivery may still be using it. Several stops before it runs merge into one cleanup.
        Runnable cleanup = () -> this.clearWorldState(oldHud);
        this.pendingCleanup.accumulateAndGet(cleanup,
                (earlier, next) -> earlier == null ? next : () -> { earlier.run(); next.run(); });
        int generation = this.lifecycle.get();
        boolean posted = false;
        if (world != null && world.isAlive() && !world.isInThread()) {
            try {
                world.execute(labelled("stop cleanup", () -> {
                    // A restarted session took (or will take) the cleanup itself: never clobber it.
                    if (!this.running && this.lifecycle.get() == generation) this.runPendingCleanup();
                }));
                posted = true;
            } catch (RuntimeException ignored) {
                // World stopping or removed: nothing runs on it any more, so clean up here.
            }
        }
        if (!posted) this.runPendingCleanup(); // On that world's thread already, or no live world.
    }

    /** Runs the pending stop() cleanup, if any; idempotent (each cleanup is taken once). */
    private void runPendingCleanup() {
        Runnable cleanup = this.pendingCleanup.getAndSet(null);
        if (cleanup != null) cleanup.run();
    }

    /** stop()'s world-thread-only cleanup (see stop); safe to run more than once. */
    private void clearWorldState(DynamicMinimapHud oldHud) {
        if (oldHud != null) oldHud.detach();
        this.dropShownTerrain();
        this.lastCaveView = null;
        this.caveRedrawPending = false;
        this.caveTracker.reset();
        this.trackedCaveView = null;
        this.markerOrder.clear();
        this.edgeTracker.clear();
        this.invalidateMarkerAssets();
        // Delivered-image records are kept: the client still holds those images on this
        // connection, so turning the minimap off and on again re-sends nothing. They are cleared
        // on disconnect and world join (DapperMapSessionManager) and on teleport (renderTick).
        this.resetSelfArrows();
    }

    /**
     * Self-rescheduling tick: each player wakes only at their own update-speed interval,
     * which is re-read every tick so speed/rotation changes apply immediately.
     */
    private void scheduleNextTick(long delayMs) {
        if (!this.running) return;
        try {
            this.task = HEARTBEAT.schedule(this::tickSafe, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // DapperMap is shutting down; the session ends with it.
        }
    }

    /**
     * The fast rotation cadence is used only while the player is turning, or (player-up) while a
     * rotation request or reduced-to-sharp swap is still due. Otherwise the cheaper pan cadence,
     * and the marker cadence for a player who is neither moving nor turning.
     */
    private long tickIntervalMs(boolean idle) {
        boolean turning = System.currentTimeMillis() - this.lastHeadingChangeMs < TURNING_WINDOW_MS;
        if (turning || this.rotationCatchUp) {
            return Math.min(this.settings.panIntervalMs(), this.settings.rotationPollIntervalMs());
        }
        long pan = this.settings.panIntervalMs();
        return idle ? Math.max(pan, this.settings.markerIntervalMs()) : pan;
    }

    /**
     * Scheduler-thread heartbeat. It wakes at the fast rotation cadence but only queues the
     * world-thread tick when the heading has moved or the normal update interval is due.
     * The heading check is one read of PlayerRef's cached transform (refreshed by the server
     * every tick), so starting to turn is noticed within one poll at almost no idle cost.
     */
    private void tickSafe() {
        try {
            long now = System.currentTimeMillis();
            float yaw = this.peekYaw();
            boolean headingMoved = !Float.isNaN(yaw) && (Float.isNaN(this.lastDispatchedYaw)
                    || Math.abs(Math.IEEEremainder(yaw - this.lastDispatchedYaw, Math.PI * 2.0D)) >= HEADING_EPSILON);
            // Player-up: a heading move starts the turning window, so pending rotations keep the
            // fast cadence (north-up sets this from the locator bucket instead).
            if (headingMoved && this.settings.isPlayerUp()) this.lastHeadingChangeMs = now;
            // Cheap peek at the cached position: an idle player is ticked at the marker cadence.
            double playerX = Double.NaN, playerZ = Double.NaN;
            try {
                var position = this.playerRef.getTransform().getPosition();
                playerX = position.x();
                playerZ = position.z();
            } catch (RuntimeException ignored) {
                // Unavailable: treat the player as moving.
            }
            boolean idle = !Double.isNaN(playerX) && Math.abs(playerX - this.lastDispatchedX) < IDLE_MOVE_EPSILON
                    && Math.abs(playerZ - this.lastDispatchedZ) < IDLE_MOVE_EPSILON;
            boolean flush = this.flushSoon;
            if (headingMoved || flush || now - this.lastTickMs >= this.tickIntervalMs(idle)) {
                this.flushSoon = false;
                this.lastTickMs = now;
                this.lastDispatchedYaw = yaw;
                this.lastDispatchedX = playerX;
                this.lastDispatchedZ = playerZ;
                this.tick();
            }
        } catch (Throwable failure) {
            // Never let one bad tick stop the heartbeat; the next tick retries.
            DapperMapUtil.logFailure("minimap heartbeat", failure);
        } finally {
            // stop() clears running first, so a stopped session never reschedules itself.
            this.scheduleNextTick(Math.min(this.settings.panIntervalMs(), this.settings.rotationPollIntervalMs()));
        }
    }

    /** Racy but benign read of the server's cached player yaw (radians); NaN when unavailable. */
    private float peekYaw() {
        try {
            // Head (camera) yaw, matching the readout and locator; see renderTick.
            var rotation = this.playerRef.getHeadRotation();
            return rotation == null ? Float.NaN : rotation.yaw();
        } catch (RuntimeException ignored) {
            return Float.NaN;
        }
    }

    /** Give Hytale's slow-task warning an actionable name for each world callback. */
    private static Runnable labelled(String name, Runnable action) {
        return new Runnable() {
            @Override public void run() { action.run(); }
            @Override public String toString() { return "DapperMap " + name; }
        };
    }

    /** Passes one update to the thread of the world the player is in. */
    private void tick() {
        if (this.running) {
            UUID worldUuid = this.playerRef.getWorldUuid();
            World world = worldUuid == null ? null : Universe.get().getWorld(worldUuid);
            if (world != null) {
                executeWorld(world, "tick", () -> {
                    Ref<EntityStore> ref = world.getEntityRef(this.uuid);
                    if (ref != null && ref.isValid()) this.renderTick(world, ref);
                });
            }
        }

    }

    /**
     * One update of this player's minimap, and the best place to start reading. World thread, so
     * nothing slow happens here: drawing goes to the render pool and comes back later. In order:
     * read the player; notice a new world or a teleport; make sure the HUD exists; apply changed
     * settings; check whether the player is underground; turn, redraw or slide the terrain; rescan
     * and place the markers; update the Info Panel; send every change in one packet.
     */
    private void renderTick(World world, Ref<EntityStore> ref) {
        try {
            Store<EntityStore> store = world.getEntityStore().getStore();
            TransformComponent transform = store.getComponent(ref, TransformComponent.getComponentType());
            if (transform == null) {
                return;
            }

            Player player = store.getComponent(ref, Player.getComponentType());
            Vector3d position = transform.getPosition();
            double x = position.x();
            double y = position.y();
            double z = position.z();
            this.noticeMove(world, x, z);
            double yaw = headYaw(store, ref, transform);
            if (!this.settings.enabled) {
                if (this.hud != null && this.hud.isShown()) {
                    this.hud.removeFromClient();
                }

                return;
            }

            this.ensureHud(world);
            if (this.hud == null || !this.hud.isShown()) {
                return;
            }
            this.applyHudSettings();
            long now = System.currentTimeMillis();
            DynamicCaveRenderer.View caveView = this.updateCaveView(world, x, y, z, now);
            this.applyLookSettings();
            if (this.pausedForOpenPage(player)) return;

            this.applyRotationMode();
            int mapRotationBucket = this.settings.isPlayerUp()
                    ? DynamicMinimapRenderer.rotationBucketForYaw(yaw)
                    : 0;
            this.turnMap(world, yaw, mapRotationBucket, now);
            this.updateSelfArrow(yaw);
            double pixelsPerBlock = DynamicMinimapRenderer.pixelsPerBlock(this.settings);
            int bufferPixels = this.hud.bufferPixels();
            this.updateTerrain(world, x, z, yaw, caveView, pixelsPerBlock, bufferPixels, now);

            if (!Double.isNaN(this.bufferCenterX)
                    && now - this.lastMarkerMs >= this.settings.markerIntervalMs()) {
                this.lastMarkerMs = now;
                this.scanMarkers(store, ref, position, world, player);
                this.projectCachedMarkers(pixelsPerBlock, bufferPixels, yaw);
            }

            this.updateReadouts(world, x, y, z, yaw, now);
            this.hud.flushPendingVisuals(this.settings.updateSpeed);
            this.pushPreview(world, now); // Live settings preview, when a settings page is open.
            // Player-up: keep the fast cadence while a rotation or a sharpen is still due.
            this.rotationCatchUp = this.settings.isPlayerUp()
                    && (mapRotationBucket != this.lastMapRotationBucket || this.displayedRotationReduced
                    || this.renderBusy("rotation"));
        } catch (Throwable failure) {
            // A failed tick only skips this update; the next tick starts afresh.
            DapperMapUtil.logFailure("minimap tick", failure);
        }
    }

    /**
     * Compares this tick's world and position with the last one's. A new world, a teleport or a client
     * reset (PlayerReady) starts the map afresh at the new spot.
     */
    private void noticeMove(World world, double x, double z) {
        // PlayerReady on a live session (world join / resetPlayer): rebuild the client HUD in place.
        boolean resync = this.clientResyncPending;
        this.clientResyncPending = false;
        boolean worldSwitch = lastObservedWorld != null && lastObservedWorld != world;
        // The PlayerReady that belongs to a world join (it can arrive a tick before or after
        // the tick that sees the new world) keeps the client's images. Any other PlayerReady
        // is Universe.resetPlayer, which can wipe them: that one still resets everything.
        boolean joinReady = resync && (worldSwitch || world == this.awaitingReadyWorld);
        if (resync) this.awaitingReadyWorld = null;
        else if (worldSwitch) this.awaitingReadyWorld = world;
        boolean clientWiped = resync && !joinReady;
        boolean worldChanged = worldSwitch || resync;
        boolean teleported = lastObservedWorld != null
                && (worldChanged
                || (x - lastObservedX) * (x - lastObservedX) + (z - lastObservedZ) * (z - lastObservedZ)
                > TELEPORT_DISTANCE_SQUARED);
        lastObservedWorld = world;
        lastObservedX = x;
        lastObservedZ = z;
        if (teleported) {
            // Any teleport: the map recentres on the new spot (fresh terrain, edge positions
            // and marker scan). Renders still in flight for the old spot are discarded.
            this.edgeTracker.clear();
            this.forceTerrainRender();
            this.deliveredSequence = this.renderSequence.incrementAndGet();
            if (worldChanged) {
                this.leaveOldWorld(clientWiped);
            }
            this.lastMarkerMs = 0L;
            this.lastWorldMapScanMs = 0L;
            this.stableWorldMapScans = 0; // Teleports (incl. respawn) bring new markers: scan fast again.
        }
    }

    /**
     * Drops everything that belongs to the world the player left. {@code clientWiped}: the client also
     * lost its images, so they are all sent again.
     */
    private void leaveOldWorld(boolean clientWiped) {
        // The HUD is rebuilt for the new world (or after a resync). A same-world
        // teleport keeps the client's images (verified in 0.6.8 and 0.7.0), and a
        // world change is treated the same way: images already sent (masks, frames,
        // locator, marker and creature icons) are not sent again, saving ~100-250 KB
        // and a common-asset rebuild per world change. Only Universe.resetPlayer
        // (a PlayerReady without a world join) forgets them and re-sends everything.
        if (clientWiped) {
            this.invalidateMarkerAssets();
            DynamicAssetPublisher.clear(this.uuid);
            this.resetSelfArrows();
        }
        this.dropShownTerrain();
        if (this.hud != null) this.hud.invalidateVisualAssets();
        this.lastSelfBucket = -1;
        if (this.hud != null) this.hud.invalidateMarkerSlots();
        // Creature references from the old world would keep its entity store alive.
        this.threatCache.clear();
        this.fallbackScans.clear();
        this.pendingMemories.clear();
        this.creatureIconKeys.clear();
        this.playerIconKeys.clear();
        // The Cave Map image cache is shared by every player: leave it (it is bounded,
        // reused by other players, and a removed world's images are dropped) instead.
        this.worldPending.clear();
        if (this.hud != null) this.hud.detach();
        this.hud = null;
        this.lastCaveView = null;
        this.caveRedrawPending = false; // The new world's first render is forced anyway.
        this.caveTracker.reset(); // Cave Map starts on the surface in the new world.
        this.trackedCaveView = null;
        this.lastCaveCheckMs = 0L; // Check for a cave straight away in the new world.
        this.cachedMarkers = new ArrayList<>();
        this.cachedWorldMapMarkers = List.of();
        this.emptyWorldMapScans = 0;
        this.worldMapPass = null; // Its markers belong to the old world.
        this.alertStarts.clear(); // A world change shows alerts again, as Hytale's compass does.
    }

    /** The direction the player is looking, in radians; NaN when it can't be read. */
    private static double headYaw(Store<EntityStore> store, Ref<EntityStore> ref, TransformComponent transform) {
        // Use the head (camera) yaw, as Hytale's compass and world map do. The body yaw
        // only follows once the view turns ~45° past it, which made the locator start
        // late and point up to 45° away from the real view direction.
        HeadRotation head = store.getComponent(ref, HeadRotation.getComponentType());
        Rotation3f rotation = head != null ? head.getRotation() : transform.getRotation();
        return rotation == null ? Double.NaN : (double)rotation.yaw();
    }

    /**
     * Applies changed settings that alter the HUD's language, resolution, size or layout. Unchanged
     * settings cost one comparison each.
     */
    private void applyHudSettings() {
        // Hytale sends no event when a player changes the game language; it only updates
        // PlayerRef's language. One string comparison per tick (usually the same object) spots
        // it, and the HUD's headings, letters and readouts are switched in place.
        String language = this.playerRef.getLanguage();
        if (!Objects.equals(language, this.hudLanguage)) this.applyLanguage(language);

        if (this.settings.textureResolution != this.builtTextureResolution) {
            this.builtTextureResolution = this.settings.textureResolution;
            this.hud.setTextureResolution(this.settings.textureResolution);

            // Resolution changes only the raster assets. Keep the mounted
            // HUD tree and invalidate the terrain image for a clean rerender.
            // Force a genuinely fresh, player-centred terrain render. Keeping the
            // previous buffer centre can leave needsTerrain false until the next
            // signature/recenter event, making the resolution control appear inert.
            this.forceTerrainRender();
            this.dropShownTerrain();
        }

        if (this.terrainRedrawRequested) {
            // Server-wide image option changed: a fresh render picks it up (the HUD stays as is).
            this.terrainRedrawRequested = false;
            this.forceTerrainRender();
        }

        if (this.settings.sizePixels != this.builtSize) {
            this.builtSize = this.settings.sizePixels;
            this.hud.setMapSize(this.settings.sizePixels);

            // Logical size changes pixels-per-block and buffer dimensions.
            // Invalidate the old terrain buffer and let the normal render
            // path create a fresh one without recreating the Custom HUD.
            this.forceTerrainRender();
            this.dropShownTerrain();
            this.lastMarkerMs = 0L;
        }

        // Layout settings: each HUD setter returns at once when its value is unchanged, and
        // queues one layout rebuild (applyPendingLayout below) when it did change.
        DynamicMinimapSetting settings = this.settings;
        this.hud.setInterfaceScale(settings.interfaceScalePercent);
        this.hud.setInfoPanelEnabled(settings.infoPanelEnabled);
        this.hud.setLayoutPosition(settings.hudPositionX, settings.hudPositionY, settings.infoPanelPosition);
        this.hud.setInfoTextAlignment(settings.infoPanelTextAlignment);
        this.hud.setInfoVisibility(settings.showCoordinates, settings.showCompass, settings.showClock, settings.showBiome, settings.showLocalTime);
        this.hud.setPanelFontSizes(settings.fontTitle, settings.fontHeadings, settings.fontValues);
        this.hud.setArrowSize(settings.markerArrow);
    }

    /**
     * The cave view to draw now, or null for the surface map. Checks whether the player is underground,
     * and asks for a redraw when the view changed.
     */
    private DynamicCaveRenderer.View updateCaveView(World world, double x, double y, double z, long now) {
        // Cave Map (DapperMap's own cave view while underground), checked at most every
        // CAVE_CHECK_MS rather than on every tick (up to 40 times a second).
        // The underground state is tracked even while Cave Map is off (one heightmap read in the
        // open, up to 25 under cover, no block reads), so turning it on starts from where the
        // player really is instead of from the surface.
        if (now - this.lastCaveCheckMs >= CAVE_CHECK_MS) {
            this.lastCaveCheckMs = now;
            // BetterMap's cave colours when its integration is on (null if they can't be read).
            boolean useBetterMapPalette = this.settings.betterMapEnabled && BetterMapIntegration.cavePalette() != null;
            this.trackedCaveView = this.caveTracker.update(world, x, y, z, this.settings, useBetterMapPalette);
        } else if (this.settings.caveMap && this.trackedCaveView != null) {
            // Between checks: a zoom, shape, rotation or resolution change applies at once, so
            // the first redraw already covers the right area (settings only, no world reads).
            this.trackedCaveView = this.caveTracker.refresh(this.settings);
        }
        DynamicCaveRenderer.View caveView = this.settings.caveMap ? this.trackedCaveView : null;
        boolean caveChanged = !Objects.equals(caveView, this.lastCaveView);
        if (caveChanged) {
            // Surface map <-> Cave Map (not just a new reference height or zoom inside a cave).
            boolean sourceSwitched = (caveView == null) != (this.lastCaveView == null);
            this.lastCaveView = caveView;
            this.lastSignatureMs = 0L;
            this.bufferComplete = false;
            this.caveRedrawPending = true; // Redraw until a frame for this view is shown.
            if (sourceSwitched) {
                this.lastTerrainMs = 0L; // Switch now, without waiting for the render gap.
                // The new image can match one shown minutes ago (Cave Map at the same spot):
                // send it again under a fresh slot rather than point the HUD at an old one.
                this.terrainPublications.forgetSent();
                // Player-up: stop turning the old map's image (in-flight turns are dropped too).
                this.rotationSource = null;
                this.rotationSequence.incrementAndGet();
            }
        }
        return caveView;
    }

    /**
     * Applies changed compass markings, colours and marker styles, then rebuilds the layout once if any
     * setting this tick needs it.
     */
    private void applyLookSettings() {
        if (this.settings.compassMarkings() != this.builtCompassMarkings) {
            // Letters, edge dashes or cardinal dashes switched: redraw the ring once.
            this.builtCompassMarkings = this.settings.compassMarkings();
            // Edge markers keep clear of the letters only where they are: re-place them now.
            this.edgeTracker.clear();
            this.lastMarkerMs = 0L;
            this.hud.setCompassMarkings(this.settings.showCompassLetters,
                    this.settings.showCompassDashes, this.settings.showCardinalDashes, this.settings.fontCompass);
        }
        if (!this.settings.colours.equals(this.renderedColours)) {
            this.renderedColours = this.settings.colours;
            this.resetSelfArrows();
            this.invalidateMarkerAssets();
            this.lastSelfBucket = -1;
            this.lastMarkerMs = 0L;
            this.updateRotatingFrame(Math.max(0, this.lastMapRotationBucket));
            this.hud.setColours(this.renderedColours);
        }
        // One overlay publish and one layout rebuild for all of this tick's setting changes.
        this.hud.applyPendingLayout();

        // Switching creature/player dots or icons, the hostile-only filter or player helmets
        // rescans markers straight away.
        if (this.settings.creatureIcons != this.builtCreatureIcons
                || this.settings.hostileCreaturesOnly != this.builtHostileOnly
                || this.settings.memoryHints != this.builtMemoryHints
                || this.settings.critterFilter != this.builtCritterFilter
                || this.settings.playerIcons != this.builtPlayerIcons
                || this.settings.playerIconHelmets != this.builtPlayerHelmets
                || this.settings.dynamicCreatureSize != this.builtDynamicCreatureSize) {
            this.builtCreatureIcons = this.settings.creatureIcons;
            this.builtHostileOnly = this.settings.hostileCreaturesOnly;
            this.builtMemoryHints = this.settings.memoryHints;
            this.builtCritterFilter = this.settings.critterFilter;
            this.builtPlayerIcons = this.settings.playerIcons;
            this.builtPlayerHelmets = this.settings.playerIconHelmets;
            this.builtDynamicCreatureSize = this.settings.dynamicCreatureSize;
            this.lastMarkerMs = 0L;
        }
    }

    /**
     * True while another page covers the HUD, when the rest of the update is skipped. Refreshes
     * everything once the page closes.
     */
    private boolean pausedForOpenPage(Player player) {
        // The client hides every custom HUD while a page is open (DapperMap's settings,
        // other mods' pages and Hytale's own were all checked). Pause the map's work then:
        // no creature scan, marker projection, terrain or rotation render, pan or readouts.
        // Settings changes above still apply, so closing a page shows them straight away.
        // A DapperMap settings page previewing live keeps the map running (with its draft).
        if (player != null && player.getPageManager().getCustomPage() != null && this.previewListener == null) {
            this.pausedForPage = true;
            this.rotationCatchUp = false;
            this.hud.flushPendingVisuals(this.settings.updateSpeed);
            return true;
        }
        if (this.pausedForPage) {
            // Page closed: refresh markers, terrain check and heading at once.
            this.pausedForPage = false;
            this.lastMarkerMs = 0L;
            this.lastSignatureMs = 0L;
            this.lastRotationRequestMs = 0L;
        }
        return false;
    }

    /** Starts the terrain afresh after a switch between north-up and player-up. */
    private void applyRotationMode() {
        if (this.settings.rotationMode != this.builtRotationMode) {
            this.builtRotationMode = this.settings.rotationMode;
            // Changing mode also changes raster quality. Force new terrain;
            // the previous decoded source must not survive the transition.
            this.rotationSource = null;
            this.forceTerrainRender();
            this.lastMapRotationBucket = -1;
            this.lastSelfBucket = -1;
            this.lastMarkerMs = 0L;
            this.cachedMarkers = new ArrayList<>();
        }
    }

    /**
     * Turns the shown terrain to the player's heading (player-up maps): reduced frames while turning,
     * then one sharp frame when the turn ends.
     */
    private void turnMap(World world, double yaw, int mapRotationBucket, long now) {
        if (mapRotationBucket != this.lastMapRotationBucket
                && now - this.lastRotationRequestMs >= this.settings.rotationIntervalMs()) {
            // Pace from the previous request so render time is not added on top of the
            // interval; only one rotation render is ever in flight (coalesced). While turning
            // a reduced frame is sent (about 40% of the bytes); a sharp one follows once the
            // heading has been steady for ROTATION_SETTLE_MS.
            if (this.scheduleRotationOnly(world, yaw, mapRotationBucket, true)) {
                this.lastRotationRequestMs = now;
            }

            // The cached markers are projected again when the rotated terrain arrives.
        } else if (this.displayedRotationReduced && mapRotationBucket == this.lastMapRotationBucket
                && now - this.lastRotationRequestMs >= ROTATION_SETTLE_MS) {
            // The turn has ended on a reduced frame: replace it with a sharp one.
            if (this.scheduleRotationOnly(world, yaw, mapRotationBucket, false)) {
                this.lastRotationRequestMs = now;
            }
        }
    }

    /**
     * Redraws the terrain when it is needed and due: no map yet, the player is near its edge, the land
     * changed, or the cave view changed. Otherwise slides the current image so the player stays centred.
     */
    private void updateTerrain(World world, double x, double z, double yaw, DynamicCaveRenderer.View caveView,
                               double pixelsPerBlock, int bufferPixels, long now) {
        int mapCenter = this.settings.sizePixels / 2;
        double panMargin = (double)DynamicMinimapRenderer.panMarginPixels(this.settings);
        boolean signatureChanged = this.signatureChangedPending;
        // No probe while a redraw is already due or rendering: it could not add anything, and a
        // result arriving during a terrain render is discarded anyway.
        if (!Double.isNaN(this.bufferCenterX) && !signatureChanged && !this.renderBusy("terrain")
                && now - this.lastSignatureMs > this.settings.signatureIntervalMs()) {
            this.lastSignatureMs = now;
            this.scheduleSignatureCheck(world, this.bufferCenterX, this.bufferCenterZ, caveView);
        }

        boolean noBuffer = Double.isNaN(this.bufferCenterX);
        double recenterFraction = this.settings.isPlayerUp() ? 0.35D : 0.8D;
        // Cave Map draws only the area the HUD shows plus a margin: recenter before the
        // player gets three quarters of the way across that margin.
        double caveRecenter = caveView != null ? caveView.marginBlocks() * 0.75D : Double.MAX_VALUE;
        boolean needsRecenter = !noBuffer
                && (Math.abs(x - this.bufferCenterX) * pixelsPerBlock
                > panMargin * recenterFraction
                || Math.abs(z - this.bufferCenterZ) * pixelsPerBlock
                > panMargin * recenterFraction
                || Math.abs(x - this.bufferCenterX) > caveRecenter
                || Math.abs(z - this.bufferCenterZ) > caveRecenter);
        boolean warmupRetry = !this.bufferComplete && now < this.warmupUntilMs && !noBuffer && now - this.lastTerrainMs >= 1000L;
        boolean needsTerrain = noBuffer || needsRecenter || signatureChanged || warmupRetry || this.caveRedrawPending;
        // A redraw due only to changed terrain waits the longer refresh gap: Hytale 0.8 rebuilds
        // changed chunk images every second (building, farms, flowing water), and each redraw
        // resends the whole terrain image. The change stays pending until then.
        boolean refreshOnly = signatureChanged && !(noBuffer || needsRecenter || warmupRetry || this.caveRedrawPending);
        long terrainGap = refreshOnly ? this.settings.terrainRefreshIntervalMs() : this.settings.terrainIntervalMs();
        if (needsTerrain && now - this.lastTerrainMs >= terrainGap) {
            if (noBuffer || needsRecenter) {
                this.warmupUntilMs = now + 15000L;
                this.bufferComplete = false;
            }

            // A retry only waiting for missing surface images draws nothing unless one has arrived.
            boolean onlyIfChanged = warmupRetry && caveView == null
                    && !(noBuffer || needsRecenter || signatureChanged || this.caveRedrawPending);
            if (this.scheduleTerrainRender(world, x, z, yaw, caveView, onlyIfChanged)) {
                this.lastTerrainMs = now;
                this.signatureChangedPending = false;
            } else if (!this.renderBusy("terrain")) {
                // Render pool full: retry in about 250 ms rather than on every tick.
                this.lastTerrainMs = now - this.settings.terrainIntervalMs() + 250L;
            }
        } else if (!noBuffer) {
            int[] pan = panOffset(x, z, this.bufferCenterX, this.bufferCenterZ, pixelsPerBlock,
                    bufferPixels, mapCenter, this.acceptedMapAngle(yaw));
            this.hud.pan(pan[0], pan[1]);
        }
    }

    /** Updates the Info Panel's values; hidden ones are sent as empty text. */
    private void updateReadouts(World world, double x, double y, double z, double yaw, long now) {
        boolean panel = this.settings.infoPanelShown();
        String coords = panel && this.settings.showCoordinates ? this.readouts.coords(x, y, z) : "";
        String compass = panel && this.settings.showCompass ? this.readouts.compass(yaw) : "";
        String clock = panel && this.settings.showClock ? clockText(world, this.settings.clock24Hour, this.readouts) : "";
        String biome = panel && this.settings.showBiome ? this.readouts.region(this.playerRef) : "";
        // Real-world time: reformatted only when the minute (or region/format) changes.
        String localTime = panel && this.settings.showLocalTime
                ? this.readouts.localTime(now, this.settings.localTimeZone, this.settings.localClock24Hour) : "";
        this.hud.setStatus(coords, compass, clock, biome, localTime);
    }

    /**
     * Terrain paths include raster resolution so the client never resolves a
     * newly rendered PNG through one of the old-resolution rotating cache keys.
     * We still keep the bounded 16-slot rotation within each resolution.
     */
    private String terrainAssetPath(int textureResolution, int frame) {
        int resolution = DapperMapUtil.clamp(textureResolution, DynamicMinimapSetting.RESOLUTION_MIN, DynamicMinimapSetting.RESOLUTION_MAX);
        return "UI/DapperMap/terrain-" + this.slug + "-r"
                + resolution + "-" + (frame & 15) + ".png";
    }

    /**
     * Player-up compass frame path: one fixed name per heading for this frame artwork (shape,
     * size, resolution, info panel, colours). The publisher skips images the client already
     * holds under the same name, so after one full turn the frames cost no more data.
     */
    private String headingFramePath(DynamicMinimapSetting settings, int rotationBucket) {
        return "UI/DapperMap/compass-" + this.slug + "-" + (settings.isCircle() ? "c" : "s")
                + settings.sizePixels + "-r" + settings.textureResolution
                + (settings.infoPanelShown() ? "p" : "n") + "-" + settings.colours.frameKey()
                + "-m" + settings.compassMarkings() // Ring markings are part of the artwork.
                + "-" + rotationBucket + ".png";
    }

    /**
     * Compass-frame path paired with a terrain path. The rotating slot number must stay
     * at the end ("...-compass-7.png") because ImagePublicationCache rotates slots by
     * that trailing number; "...-7-compass.png" had none and could throw on reuse.
     */
    private static String compassFramePath(String terrainPath) {
        int slot = terrainPath.lastIndexOf('-');
        return terrainPath.substring(0, slot) + "-compass" + terrainPath.substring(slot);
    }

    /**
     * Builds the HUD when there is none, waiting (by returning) until its images have been drawn off
     * the world thread. For an existing HUD, applies shape and zoom changes.
     */
    private void ensureHud(World world) {
        if (this.hud != null
                && this.hud.isShown()) {
            if (this.settings.shape != this.builtShape) {
                this.builtShape = this.settings.shape;
                this.hud.setShape(this.settings.shape);
                // Shape affects edge-clamping of markers, so force a fresh marker
                // projection immediately while keeping the HUD root mounted.
                this.lastMarkerMs = 0L;
            }

            if (this.settings.zoomBlocks != this.builtZoom) {
                this.builtZoom = this.settings.zoomBlocks;
                this.bufferCenterX = Double.NaN;
                // Discard renders still in flight at the old zoom (they would show the wrong scale).
                ++this.terrainGeneration;
                this.rotationSequence.incrementAndGet();
                this.rotationSource = null;
            }
        } else {
            // Prepare PNG masks off the world thread before sending the initial HUD.
            // Waiting here would itself cause a slow world task.
            if (this.staticAssetsReady != null && !this.staticAssetsReady.isDone()) {
                this.queueStaticAssets();
                return;
            }
            if (this.hud != null && this.hud.isShown()) {
                this.hud.removeFromClient();
            }

            // One consistent snapshot builds the HUD and records what it was built with, so a
            // settings refresh landing mid-build is picked up on the next tick, never lost.
            DynamicMinimapSetting snapshot = this.settings.copy();
            // Render the frame/bezel overlay on the render pool first, so building the HUD
            // never rasterises it on the world thread. One failed/rejected attempt falls
            // through to the inline render in deliverStaticAssets rather than blocking forever.
            if (!this.overlayPrepareFellBack && !DynamicMinimapHud.initialOverlayReady(snapshot)) {
                if (this.overlayPrepareQueued.compareAndSet(false, true)) {
                    if (this.overlayPrepareAttempted) {
                        this.overlayPrepareQueued.set(false);
                        this.overlayPrepareFellBack = true;
                    } else {
                        // Only an accepted job counts as the attempt: a saturated pool is retried
                        // next tick instead of falling back to drawing on the world thread.
                        if (renderAsync(() -> {
                            try { DynamicMinimapHud.prepareInitialOverlay(snapshot); }
                            catch (RuntimeException ignored) { }
                            finally { this.overlayPrepareQueued.set(false); }
                        })) this.overlayPrepareAttempted = true;
                        else this.overlayPrepareQueued.set(false);
                        return;
                    }
                } else {
                    return;
                }
            }
            this.overlayPrepareAttempted = false;
            this.overlayPrepareFellBack = false;
            this.hud = new DynamicMinimapHud(this.playerRef, snapshot, work -> executeDelivery(world, "overlay delivery", work),
                    () -> this.running && this.settings.enabled);
            this.builtSize = snapshot.sizePixels;
            this.builtShape = snapshot.shape;
            this.builtZoom = snapshot.zoomBlocks;
            this.builtTextureResolution = snapshot.textureResolution;
            this.builtCompassMarkings = snapshot.compassMarkings();
            this.builtRotationMode = -1;
            this.lastMapRotationBucket = -1;
            this.dropShownTerrain();
            this.hud.deliverStaticAssets();
            this.hud.show();
            this.renderedColours = this.settings.colours;
            this.bufferCenterX = Double.NaN;
            this.bufferCenterZ = Double.NaN;
            this.lastTerrainMs = 0L;
            this.lastSelfBucket = -1;
            // Readouts in the player's current language, read again whenever the HUD is rebuilt.
            this.hudLanguage = this.playerRef.getLanguage();
            this.readouts.setLang(DapperMapUtil.Lang.of(this.hudLanguage));
            this.readouts.clear();
        }

    }

    /**
     * The player changed the game language: the HUD's headings and compass letters are rebuilt
     * (one layout update, as for a font change), and the readouts are recomputed so the next
     * setStatus sends them in the new language. World thread.
     */
    private void applyLanguage(String language) {
        this.hudLanguage = language;
        var lang = DapperMapUtil.Lang.of(language);
        this.readouts.setLang(lang);
        this.readouts.clear();
        this.hud.setText(DynamicMinimapRenderer.HudText.of(lang));
    }

    /** Turns the compass ring to the heading shown (north-up maps keep it at north). */
    private void updateRotatingFrame(int rotationBucket) {
        if (this.hud == null || !this.hud.isShown()) {
            return;
        }

        int bucket = this.settings.isPlayerUp() ? rotationBucket : 0;
        double angle = DynamicMinimapRenderer.bucketAngle(bucket);
        this.hud.setFrameAngle(angle);
    }

    /**
     * Points the locator at the player's heading. All headings for the current colour are
     * pre-rendered once on the render pool (shared by every player with that colour), so a
     * heading change is an immediate asset swap in the same tick: no per-heading render,
     * no world-thread round trip, and each image is uploaded to a client at most once.
     */
    private void updateSelfArrow(double yaw) {
        if (Double.isNaN(yaw) || this.hud == null) return;
        // Player-up mode: the world rotates, so the locator always points up.
        int bucket = this.settings.isPlayerUp() ? 0 : DynamicMinimapRenderer.selfArrowBucket(yaw);
        if (bucket == this.lastSelfBucket) {
            // Idle heading: trickle the remaining locator images to the client (two per tick)
            // so a first turn to a new heading never waits for an upload.
            if (!this.settings.isPlayerUp()) this.presendSelfArrows(2);
            return;
        }
        this.lastHeadingChangeMs = System.currentTimeMillis();
        DynamicMinimapColours colours = this.settings.colours;
        String path = DynamicMinimapHud.selfArrowPath(this.slug, colours, bucket);
        // The images are only needed for a heading this client doesn't hold yet.
        if (!this.selfArrowDelivered[bucket]) {
            byte[][] arrows = DynamicMinimapRenderer.cachedSelfArrows(colours);
            if (arrows == null) {
                // First use of this colour: build the set off-thread; a later tick applies it.
                // All 72 hashes are taken here too, so no locator delivery hashes on the world thread.
                submitRender("self", () -> DynamicMinimapHud.rememberArrowHashes(DynamicMinimapRenderer.selfArrows(colours)));
                return;
            }
            if (!DynamicAssetPublisher.deliverShared(this.playerRef, path, arrows[bucket])) return;
            this.selfArrowDelivered[bucket] = true;
        }
        this.lastSelfBucket = bucket;
        this.hud.setSelf(path);
    }

    /** Sends up to {@code budget} not-yet-delivered locator images for the current colour. */
    private void presendSelfArrows(int budget) {
        if (this.selfArrowsComplete) return;
        DynamicMinimapColours colours = this.settings.colours;
        byte[][] arrows = DynamicMinimapRenderer.cachedSelfArrows(colours);
        if (arrows == null) return;
        for (int bucket = 0; bucket < SELF_BUCKETS && budget > 0; bucket++) {
            if (this.selfArrowDelivered[bucket]) continue;
            String path = DynamicMinimapHud.selfArrowPath(this.slug, colours, bucket);
            if (!DynamicAssetPublisher.deliverShared(this.playerRef, path, arrows[bucket])) return;
            this.selfArrowDelivered[bucket] = true;
            budget--;
        }
        if (budget > 0) this.selfArrowsComplete = true; // Loop finished with budget left: all sent.
    }

    /** Probe map-image changes on the render pool so image lookups and hashing
     * do not hold up world ticks. Only the latest matching buffer can request a redraw. */
    private void scheduleSignatureCheck(World world, double centerX, double centerZ,
                                        DynamicCaveRenderer.View caveView) {
        if (this.renderBusy("signature")) return; // Would be dropped anyway: skip the copy.
        DynamicMinimapSetting probeSettings = this.settings.copy();
        DynamicMinimapHud probeHud = this.hud;
        long generation = this.terrainGeneration;
        long[] shown = this.shownChunkHashes; // Read here (world thread); never mutated afterwards.
        submitRender("signature", () -> {
            long[] probe;
            try {
                probe = DynamicMinimapRenderer.terrainChunkHashes(
                        world.getWorldMapManager(), centerX, centerZ, probeSettings, caveView);
            } catch (Throwable failure) {
                DapperMapUtil.logFailure("terrain change check", failure);
                return;
            }
            // Compared here on the pool: removed images are not changes, and an unchanged probe
            // (the normal case) posts no world task at all.
            if (probe == null || !DynamicMinimapRenderer.chunksChanged(shown, probe)
                    || !this.canRenderHud(probeHud)) return;
            // Baseline for later probes: the shown hashes with this probe's present images on top,
            // so the same change never requests a second redraw, and an
            // image that is removed and comes back unchanged is still no change.
            long[] baseline = shown == null || shown.length != probe.length ? probe.clone() : shown.clone();
            if (baseline != probe) for (int i = 0; i < probe.length; i++) if (probe[i] != 0L) baseline[i] = probe[i];
            executeWorld(world, "signature result", () -> {
                if (!this.canRenderHud(probeHud)
                        || generation != this.terrainGeneration
                        || this.shownChunkHashes != shown // A newer terrain was shown meanwhile.
                        || Double.compare(centerX, this.bufferCenterX) != 0
                        || Double.compare(centerZ, this.bufferCenterZ) != 0
                        || !Objects.equals(caveView, this.lastCaveView)) return;
                this.shownChunkHashes = baseline;
                this.signatureChangedPending = true;
            });
        });
    }

    /**
     * Draws new terrain on the render pool, then shows it from the world thread. The result is
     * thrown away if the player's settings, world or cave view changed meanwhile. False when a
     * render is already under way or the pool is full. {@code onlyIfChanged} (warm-up retries): the
     * drawing, encoding and sending are skipped while the images are the ones already shown.
     */
    private boolean scheduleTerrainRender(
            World world,
            double centerX,
            double centerZ,
            double yaw,
            DynamicCaveRenderer.View caveView,
            boolean onlyIfChanged
    ) {
        if (this.renderBusy("terrain")) return false; // Would be dropped anyway: skip the copy.
        long sequence = this.renderSequence.incrementAndGet();
        DynamicMinimapSetting renderSettings = this.settings.copy();
        DynamicMinimapHud renderHud = this.hud;
        int rotationBucket = renderSettings.isPlayerUp()
                ? DynamicMinimapRenderer.rotationBucketForYaw(yaw)
                : 0;
        double mapAngle = DynamicMinimapRenderer.bucketAngle(rotationBucket);
        // The terrain on screen, for onlyIfChanged. Read here (world thread); the array is never mutated.
        long[] shown = this.shownChunkHashes;
        double shownCenterX = this.bufferCenterX, shownCenterZ = this.bufferCenterZ;
        long shownGeneration = this.terrainGeneration;

        return submitRender("terrain", () -> {
            if (!this.canRenderHud(renderHud)) return;
            // Only loaded chunks may request images (no forced chunk loads).
            var chunkLoaded = DynamicMinimapRenderer.loadedChunkFilter(world);
            if (onlyIfChanged) {
                var found = DynamicMinimapRenderer.checkWarmUp(world.getWorldMapManager(), shownCenterX, shownCenterZ,
                        renderSettings, chunkLoaded, shown);
                if (found != DynamicMinimapRenderer.WarmUp.REDRAW) {
                    DapperMapServerLoad.recordTerrainSkipped();
                    // Nothing left to wait for: end the retries. The change probe carries on as usual.
                    if (found == DynamicMinimapRenderer.WarmUp.COMPLETE) executeWorld(world, "warm-up result", () -> {
                        if (this.canRenderHud(renderHud) && shownGeneration == this.terrainGeneration
                                && this.shownChunkHashes == shown && this.lastCaveView == null) this.bufferComplete = true;
                    });
                    return;
                }
            }

            boolean playerUp = renderSettings.isPlayerUp();
            // Player-up maps rotate the stitched image directly, so no north-up PNG is encoded
            // (and decoded again) unless the player is facing exactly north.
            DynamicMinimapRenderer.Terrain terrain =
                    DynamicMinimapRenderer.renderTerrain(
                            world.getWorldMapManager(),
                            centerX,
                            centerZ,
                            renderSettings,
                            caveView,
                            !playerUp,
                            chunkLoaded
                    );

            if (terrain.present() == 0) {
                return;
            }

            DynamicMinimapRenderer.RotationSource source = playerUp
                    ? DynamicMinimapRenderer.prepareRotationSource(terrain.image(), renderSettings) : null;
            byte[] displayPng = playerUp
                    ? DynamicMinimapRenderer.rotateTerrain(source, mapAngle)
                    : terrain.png();

            if (displayPng == null || displayPng.length == 0) {
                return;
            }

            if (!this.canRenderHud(renderHud)) return;
            DynamicAssetPublisher.PreparedAsset prepared = DynamicAssetPublisher.prepare(
                    this.terrainAssetPath(renderSettings.textureResolution, this.frameIndex.incrementAndGet()), displayPng);
            if (source != null) source.rememberFrame(rotationBucket, prepared); // Seed the rotation cache.
            byte[] framePng = DynamicMinimapRenderer.renderNativeHudFrame(renderSettings, renderSettings.sizePixels, mapAngle);
            if (framePng == null) return;
            DynamicAssetPublisher.PreparedAsset preparedFrame = DynamicAssetPublisher.prepareShared( // Cached frame bytes: remembered hash.
                    playerUp ? this.headingFramePath(renderSettings, rotationBucket)
                            : compassFramePath(prepared.path()), framePng);
            // Per-chunk hashes of exactly the chunk images drawn, hashed while stitching.
            long[] renderHashes = terrain.chunkHashes();
            executeDelivery(world, "terrain delivery", () -> {
                if (!this.canRenderHud(renderHud)
                        || !Objects.equals(caveView, this.lastCaveView)
                        || sequence <= this.deliveredSequence
                        || !this.frameMatches(renderSettings)) {
                    return;
                }
                String path = this.sendFrame(renderHud, prepared, mapAngle, preparedFrame);
                if (path == null) return;
                this.deliveredSequence = sequence;
                this.rotationSource = source;
                ++this.terrainGeneration;

                this.displayedTerrainPng = displayPng;
                // Chunks skipped only because they aren't loaded can't fill in on a retry, so they
                // don't hold the warm-up retries open; the probe still catches images that appear.
                this.bufferComplete = terrain.complete()
                        || (terrain.total() > 0 && terrain.present() + terrain.unloaded() >= terrain.total());
                this.bufferCenterX = centerX;
                this.bufferCenterZ = centerZ;
                this.shownChunkHashes = renderHashes;
                this.caveRedrawPending = false; // This frame is for the current view (checked above).
                this.lastMapRotationBucket = rotationBucket;
                this.displayedRotationReduced = false; // Terrain renders are always full sharpness.
                this.showFrame(world, renderHud, path, renderSettings, centerX, centerZ, mapAngle);
            });
        });
    }

    /**
     * Reuses the most recently stitched north-up terrain and rotates only the
     * bitmap when the player changes heading. This keeps follow-player rotation
     * responsive without re-fetching/re-stitching world-map chunks each turn.
     *
     * @return true when a rotation render was queued.
     */
    private boolean scheduleRotationOnly(
            World world,
            double yaw,
            int rotationBucket,
            boolean reduced
    ) {
        long rotationRequest = this.rotationSequence.get();
        if (this.rotationSource == null
                || Double.isNaN(this.bufferCenterX)
                || this.hud == null
                || !this.hud.isShown()) {
            return false;
        }

        if (this.renderBusy("rotation")) return false; // Would be dropped anyway: skip the copy.
        DynamicMinimapRenderer.RotationSource base = this.rotationSource;
        long generation = this.terrainGeneration;
        DynamicMinimapHud renderHud = this.hud;
        DynamicMinimapSetting renderSettings = this.settings.copy();
        double centerX = this.bufferCenterX;
        double centerZ = this.bufferCenterZ;
        double mapAngle = DynamicMinimapRenderer.bucketAngle(rotationBucket);

        return submitRender("rotation", () -> {
            if (rotationRequest != this.rotationSequence.get()) return;
            String framePath = this.terrainAssetPath(renderSettings.textureResolution, this.frameIndex.incrementAndGet());
            // Reuse a recent rotation of this same terrain when turning back to a heading.
            // Reduced and sharp frames of one heading are cached separately.
            // A sharp frame of this heading made moments ago is usually still on the client
            // (terrain slots), so it is shown again for free instead of a new reduced one.
            DynamicAssetPublisher.PreparedAsset sharpRecent = reduced ? base.cachedFrame(rotationBucket) : null;
            boolean useReduced = reduced && sharpRecent == null;
            int frameKey = useReduced ? rotationBucket + DynamicMinimapRenderer.ROTATION_BUCKETS : rotationBucket;
            DynamicAssetPublisher.PreparedAsset recent = sharpRecent != null ? sharpRecent : base.cachedFrame(frameKey);
            byte[] displayPng;
            DynamicAssetPublisher.PreparedAsset prepared;
            if (recent != null) {
                displayPng = recent.data();
                prepared = recent.withPath(framePath);
            } else {
                displayPng = DynamicMinimapRenderer.rotateTerrain(base, mapAngle, useReduced);
                if (displayPng == null || displayPng.length == 0) {
                    return;
                }
                prepared = DynamicAssetPublisher.prepare(framePath, displayPng);
                base.rememberFrame(frameKey, prepared);
            }

            if (!this.canRenderHud(renderHud)) return;
            byte[] framePng = DynamicMinimapRenderer.renderNativeHudFrame(renderSettings, renderSettings.sizePixels, mapAngle);
            if (framePng == null) return;
            // Rotation-only renders are player-up: one fixed frame path per heading.
            DynamicAssetPublisher.PreparedAsset preparedFrame = DynamicAssetPublisher.prepareShared( // Cached frame bytes: remembered hash.
                    this.headingFramePath(renderSettings, rotationBucket), framePng);
            executeDelivery(world, "rotation delivery", () -> {
                if (!this.canRenderHud(renderHud)
                        || generation != this.terrainGeneration
                        || rotationRequest != this.rotationSequence.get()
                        || !this.frameMatches(renderSettings)) {
                    return;
                }
                String path = this.sendFrame(renderHud, prepared, mapAngle, preparedFrame);
                if (path == null) return;
                this.displayedTerrainPng = displayPng;
                this.lastMapRotationBucket = rotationBucket;
                this.displayedRotationReduced = useReduced; // A reduced frame is sharpened once the turn ends.
                // Rotation-only updates do not rescan entities: showFrame re-projects the cached markers.
                this.showFrame(world, renderHud, path, renderSettings, centerX, centerZ, mapAngle);
            });
        });
    }

    /**
     * True while the settings a terrain or rotation frame was rendered with still match the
     * live ones that decide its look (raster, scale, shape, frame variant, ring, colours).
     * A frame that fails this is dropped. World thread.
     */
    private boolean frameMatches(DynamicMinimapSetting rendered) {
        DynamicMinimapSetting live = this.settings;
        return live.textureResolution == rendered.textureResolution
                && live.zoomBlocks == rendered.zoomBlocks
                && live.rotationMode == rendered.rotationMode
                && live.sizePixels == rendered.sizePixels
                && live.shape == rendered.shape
                && live.infoPanelShown() == rendered.infoPanelShown() // Picks the frame variant.
                && live.compassMarkings() == rendered.compassMarkings() // Ring drawn for old markings.
                && live.colours.equals(rendered.colours);
    }

    /**
     * Sends a terrain image (unless the client already holds it in a terrain slot) and hands the
     * matching compass ring to the HUD. Returns the terrain path to show, or null when either
     * could not be delivered (nothing is shown then). World thread.
     */
    private String sendFrame(DynamicMinimapHud hud, DynamicAssetPublisher.PreparedAsset terrain,
                             double mapAngle, DynamicAssetPublisher.PreparedAsset ring) {
        String path = this.terrainPublications.publish(this.playerRef, terrain);
        if (path == null || !hud.acceptTerrainFrame(mapAngle, ring)) return null;
        return path;
    }

    /**
     * Shows a sent terrain image panned to the player's current spot, then re-projects the cached
     * markers in the same orientation so terrain, ring and markers move as one. World thread.
     */
    private void showFrame(World world, DynamicMinimapHud hud, String path, DynamicMinimapSetting rendered,
                           double centerX, double centerZ, double mapAngle) {
        double pixelsPerBlock = DynamicMinimapRenderer.pixelsPerBlock(rendered);
        int bufferPixels = hud.bufferPixels();
        int[] pan = this.currentPan(world, centerX, centerZ, pixelsPerBlock, bufferPixels,
                rendered.sizePixels / 2, mapAngle);
        // Player-up frames are cropped around the buffer centre; the HUD sizes the terrain to match.
        hud.setTerrain(path, pan[0], pan[1], DynamicMinimapRenderer.terrainImagePixels(rendered));
        this.terrainPublications.shown(path); // Only after the AssetPath is set (see ImagePublicationCache).
        this.projectCachedMarkers(pixelsPerBlock, bufferPixels, Double.NaN);
    }

    /**
     * How far to slide the terrain so the player's position right now is centred: they may have
     * moved while it was drawn. Uses the image's own centre when the player can't be read.
     */
    private int[] currentPan(
            World world,
            double centerX,
            double centerZ,
            double pixelsPerBlock,
            int bufferPixels,
            int mapCenter,
            double mapAngle
    ) {
        double currentX = centerX;
        double currentZ = centerZ;

        try {
            Ref<EntityStore> ref = world.getEntityRef(this.uuid);
            if (ref != null && ref.isValid()) {
                TransformComponent transform = world.getEntityStore().getStore().getComponent(ref, TransformComponent.getComponentType());
                if (transform != null) {
                    Vector3d position = transform.getPosition();
                    currentX = position.x();
                    currentZ = position.z();
                }
            }
        } catch (Throwable ignored) {
            // Position unavailable: keep the buffer centre.
        }

        return panOffset(currentX, currentZ, centerX, centerZ, pixelsPerBlock, bufferPixels, mapCenter, mapAngle);
    }

    /**
     * Pan offset {left, top} (logical px) of a terrain buffer centred on (centerX, centerZ) that
     * puts the player at (playerX, playerZ) in the middle of the map, at the given map rotation.
     */
    private static int[] panOffset(double playerX, double playerZ, double centerX, double centerZ,
                                   double pixelsPerBlock, int bufferPixels, int mapCenter, double mapAngle) {
        double[] rotated = DynamicMinimapRenderer.rotateMapDelta(
                (playerX - centerX) * pixelsPerBlock, (playerZ - centerZ) * pixelsPerBlock, mapAngle);
        double origin = (double)mapCenter - (double)bufferPixels / 2.0D;
        return new int[]{(int)Math.round(origin - rotated[0]), (int)Math.round(origin - rotated[1])};
    }

    /**
     * Performs the comparatively expensive entity-store scan. This remains on
     * markerIntervalMs(); rotation-only frames reuse this cached world-space set.
     */
    private void scanMarkers(
            Store<EntityStore> store,
            Ref<EntityStore> playerRef,
            Vector3d playerPosition,
            World world,
            Player player
    ) {
        List<DynamicMinimapMarker> markers;
        long scanStart = System.nanoTime();
        try {
            markers = DynamicEntityScanner.scan(
                    store,
                    playerRef,
                    playerPosition,
                    (double)(this.settings.zoomBlocks + 16),
                    this.settings,
                    this.threatCache,
                    this.creatureIconKeys,
                    this.playerIconKeys,
                    this.settings.memoryHints ? this.pendingMemories : null,
                    this.fallbackScans
            );
        } catch (Throwable failure) {
            DapperMapUtil.logFailure("creature scan", failure);
            markers = new ArrayList<>();
        }
        DapperMapServerLoad.Timing.SCAN.record(scanStart); // Admin stats.

        // One provider pass serves Hytale world-map markers, BetterMap waypoints (BetterMap
        // replaces Hytale's waypoint providers with its own) and death markers (Hytale's own
        // provider, or BetterMap's privacy wrapper of it). A switch change forces an
        // immediate rescan instead of waiting for the 2 s cadence.
        boolean includeNative = this.settings.showWorldMapMarkers;
        boolean betterMapWaypoints = this.betterMapWaypointsActive();
        boolean includeDeaths = this.settings.showDeathMarker;
        if (includeNative || betterMapWaypoints || includeDeaths) {
            if (includeNative != this.scannedNative || betterMapWaypoints != this.scannedBetterMap
                    || includeDeaths != this.scannedDeaths) {
                this.scannedNative = includeNative;
                this.scannedBetterMap = betterMapWaypoints;
                this.scannedDeaths = includeDeaths;
                this.lastWorldMapScanMs = 0L;
                this.stableWorldMapScans = 0;
                this.emptyWorldMapScans = 3; // Accept the new switch state's result immediately.
                this.worldMapPass = null; // A pass still running used the old switches: ignore it.
            }
            long now = System.currentTimeMillis();
            // 1. Take a finished pass (marker thread) from this world.
            NativeWorldMapIntegration.Pass pass = this.worldMapPass;
            if (pass != null && pass.future().isDone()) {
                this.worldMapPass = null;
                if (pass.world() == world && !pass.future().isCompletedExceptionally()) {
                    List<DynamicMinimapMarker> current = pass.future().getNow(null);
                    if (current != null) this.acceptWorldMapMarkers(current, now);
                }
            } else if (pass != null && now - pass.startedMs() >= WORLD_MAP_PASS_TIMEOUT_MS) {
                // A provider that never returns must not stop this player's markers for good.
                this.worldMapPass = null;
                DapperMapUtil.logFailure("world-map marker scan",
                        new TimeoutException("marker pass still running after 30 s"));
            }
            // 2. Start the next pass when due. Providers run off the world thread (Hytale runs
            // them on its world-map thread); back off while the markers stay the same (a teleport
            // or switch change still rescans at once).
            long interval = this.stableWorldMapScans >= 3 ? 4000L : 2000L;
            if (player != null && this.worldMapPass == null && now - this.lastWorldMapScanMs >= interval) {
                this.lastWorldMapScanMs = now;
                // Colours are read here (world thread), never by the pass.
                this.worldMapPass = NativeWorldMapIntegration.requestMarkers(world, player, this.uuid,
                        this.settings.colours.awt(DynamicMinimapColours.Key.NEUTRAL, 255),
                        this.settings.colours.awt(DynamicMinimapColours.Key.DEATH, 255),
                        includeNative, betterMapWaypoints, includeDeaths);
            }
        } else {
            this.cachedWorldMapMarkers = List.of();
            this.emptyWorldMapScans = 0;
            this.lastWorldMapScanMs = 0L;
            this.scannedNative = false;
            this.scannedBetterMap = false;
            this.scannedDeaths = false;
            this.worldMapPass = null;
            this.alertStarts.clear();
        }

        if (!markers.equals(this.cachedMarkers)) this.cachedMarkers = markers;
    }

    /**
     * Applies a finished world-map pass: ignores a briefly empty result (a provider can return
     * nothing during a map refresh), keeps the fast cadence while markers change, and starts
     * the compass alert of each alert marker that has just appeared. World thread only.
     */
    private void acceptWorldMapMarkers(List<DynamicMinimapMarker> current, long now) {
        if (current.isEmpty() && !this.cachedWorldMapMarkers.isEmpty() && ++this.emptyWorldMapScans < 3) return;
        this.emptyWorldMapScans = 0;
        if (current.equals(this.cachedWorldMapMarkers)) {
            this.stableWorldMapScans++;
            return;
        }
        this.cachedWorldMapMarkers = current;
        this.stableWorldMapScans = 0; // Something changed: keep the fast cadence.
        this.updateAlerts(current, now);
    }

    /**
     * Alert start times follow Hytale's compass: an alert starts when its marker appears (join,
     * world change, a new marker such as a Goblin Breach, or one that comes back after leaving
     * the list) and runs once for its duration. Markers that are gone are forgotten, so they
     * alert again if they return. Costs one null check per marker while none has an alert.
     */
    private void updateAlerts(List<DynamicMinimapMarker> markers, long now) {
        Set<String> present = null;
        for (DynamicMinimapMarker marker : markers) {
            if (marker.alertId == null) continue;
            if (present == null) present = new HashSet<>();
            present.add(marker.alertId);
            this.alertStarts.putIfAbsent(marker.alertId, now);
        }
        if (present == null) this.alertStarts.clear();
        else this.alertStarts.keySet().retainAll(present);
    }

    /** True while this marker's compass alert is running. World thread only. */
    private boolean alerting(DynamicMinimapMarker marker, long now) {
        if (marker.alertId == null) return false;
        Long started = this.alertStarts.get(marker.alertId);
        return started != null && now - started < marker.alertMs;
    }

    /**
     * World-map marker icon; during the "on" half of an alert pulse, its alert look (alert icon
     * and/or tint), prepared and sent like any other marker icon the first time it is needed.
     * Until that icon is ready the normal icon is shown (the size still pulses).
     */
    private String alertIcon(DynamicMinimapMarker marker, boolean alertOn) {
        if (alertOn && marker.alertLook != null) {
            String alert = this.markerIcon(marker.alertLook);
            if (alert != null) return alert;
        }
        return this.markerIcon(marker);
    }

    /** True when BetterMap waypoints are drawn with BetterMap styling and icons. */
    private boolean betterMapWaypointsActive() {
        return this.settings.betterMapEnabled && this.settings.betterMapMarkersEnabled
                && BetterMapIntegration.isAvailable();
    }

    /**
     * Projects the latest scanned markers into the orientation that is actually
     * visible on screen. The accepted terrain bucket is authoritative in
     * follow-player mode so markers never lead or lag the rendered map angle.
     */
    private void projectCachedMarkers(
            double pixelsPerBlock,
            int bufferPixels,
            double yaw
    ) {
        if (this.hud == null || Double.isNaN(this.bufferCenterX)) {
            return;
        }

        double mapAngle = this.acceptedMapAngle(yaw);
        double cos = Math.cos(mapAngle), sin = Math.sin(mapAngle);
        // Reused every projection (world thread only); cleared after the HUD has read it.
        DynamicMinimapHud.Slot[] slots = this.projectionSlots;
        int slot = 0;
        // Each HUD layer has its own capacity: edge icons and map dots never crowd each other out.
        int edgeFree = DynamicMinimapHud.EDGE_MARKER_SLOTS, mapFree = DynamicMinimapHud.MAP_MARKER_SLOTS;
        long projectionTime = System.currentTimeMillis();
        // Advance the attacking-creature pulse at most every PULSE_MS (it follows projection cadence).
        if (projectionTime - this.lastPulseToggleMs >= PULSE_MS) {
            this.pulseOn = !this.pulseOn;
            this.lastPulseToggleMs = projectionTime;
        }
        // The slower memory pulse for creatures with an uncollected memory.
        if (projectionTime - this.lastMemoryPulseToggleMs >= MEMORY_PULSE_MS) {
            this.memoryPulseOn = !this.memoryPulseOn;
            this.lastMemoryPulseToggleMs = projectionTime;
        }
        int attackingRgb = this.settings.colours.rgb(DynamicMinimapColours.Key.HOSTILE_ACTIVE);
        int memoryRgb = this.settings.colours.rgb(DynamicMinimapColours.Key.MEMORY);

        // The native POI provider returns world-wide markers from a map with no
        // useful display order. Select nearby markers before the fixed HUD slots
        // are exhausted by distant POIs clamped to the edge.
        List<DynamicMinimapMarker> orderedMarkers = this.markerOrder.get(
                this.cachedMarkers, this.cachedWorldMapMarkers,
                this.bufferCenterX, this.bufferCenterZ);

        for (DynamicMinimapMarker marker : orderedMarkers) {
            if (edgeFree == 0 && mapFree == 0) break;
            if (marker.clampToEdge ? edgeFree == 0 : mapFree == 0) continue; // Layer full: skip its icon work.

            // Edge markers are placed in the viewport, all others in the terrain buffer (which pans).
            double[] position = marker.clampToEdge ? this.viewportPosition(marker, pixelsPerBlock, cos, sin)
                    : this.bufferPosition(marker, pixelsPerBlock, bufferPixels, cos, sin);
            double markerX = position[0], markerZ = position[1];

            // Creature and player icons arrive already sized for the map (markerSize); dots and
            // world-map, BetterMap and death markers are sized for 220 px and grow with the map here.
            // Marker Size then scales each group (creature and player icons and dots, world-map and
            // BetterMap markers); icon images are unchanged, only their drawn size.
            int size = DynamicMinimapSetting.scaledBy(Math.max(8, marker.style == Style.CREATURE || marker.style == Style.PLAYER
                    ? marker.size : this.settings.scaledMarkerSize(marker.size)), this.markerSizePercent(marker));
            // Dynamic Creature Marker Size: creatures far above or below drawn smaller (6 units minimum).
            size = DynamicMinimapSetting.heightScaled(size, marker.heightPercent);
            // Compass alert: during the "on" half of the pulse the marker shows its alert look and
            // grows a little about the same centre (edge clamping keeps using its normal size).
            boolean alertOn = this.pulseOn && this.alerting(marker, projectionTime);

            if (marker.clampToEdge) {
                double[] clamped = this.clampMarkerToVisibleMap(markerX, markerZ, size);
                boolean outside = Math.abs(clamped[0] - markerX) > 0.001
                        || Math.abs(clamped[1] - markerZ) > 0.001;
                double[] stable = this.edgeTracker.update(marker, clamped[0], clamped[1], outside,
                        this.settings.sizePixels, this.settings.shape, size, projectionTime);
                // Only a held (previous) position needs re-clamping; a fresh one is already clamped.
                if (outside && (stable[0] != clamped[0] || stable[1] != clamped[1]))
                    stable = this.clampMarkerToVisibleMap(stable[0], stable[1], size);
                markerX = stable[0];
                markerZ = stable[1];
            } else if (markerX < 0.0D
                    || markerX > (double)bufferPixels
                    || markerZ < 0.0D
                    || markerZ > (double)bufferPixels) {
                continue;
            }

            String path = marker.style == Style.CREATURE || marker.style == Style.PLAYER
                    ? this.creatureIcon(marker, attackingRgb, memoryRgb) : null;
            // Creature dot with an uncollected memory: the memory-coloured dot in the "on" half
            // (falls back to its own colour while that dot is still being prepared).
            if (path == null && marker.memory && this.memoryPulseOn && marker.style == Style.DOT
                    && marker.rgb() != attackingRgb) path = this.markerIcon(marker, memoryRgb);
            if (path == null && marker.style != Style.CREATURE && marker.style != Style.PLAYER)
                path = this.alertIcon(marker, alertOn);

            if (path == null || path.isBlank()) {
                continue;
            }

            int drawSize = alertOn ? size + alertGrowth(size) : size;
            int left = (int)Math.round(markerX) - drawSize / 2;
            int top = (int)Math.round(markerZ) - drawSize / 2;

            if (marker.clampToEdge) edgeFree--; else mapFree--;
            // Hostile and attacking creatures go in the HUD's threat layer, above other markers;
            // other players in the player layer, above every creature.
            slots[slot++] =
                    new DynamicMinimapHud.Slot(
                            path,
                            left,
                            top,
                            drawSize, marker.clampToEdge, marker.threat, marker.player
                    );
        }

        this.hud.setMarkers(slots);
        Arrays.fill(slots, null); // Don't hold marker objects until the next projection.
    }

    /** Marker Size percentage for a marker's group: creatures, players, or map markers (Hytale and BetterMap). */
    private int markerSizePercent(DynamicMinimapMarker marker) {
        if (marker.player) return this.settings.markerPlayers;
        if (marker.creature) return this.settings.markerCreatures;
        return this.settings.markerMap; // Hytale world-map (incl. death, spawn, imageless dots) and BetterMap markers.
    }

    /**
     * An edge marker's place on the visible map, before it is held inside the edge. Measured from the
     * player, not the terrain buffer, so its bearing ignores the buffer's whole-pixel pan and centre.
     */
    private double[] viewportPosition(DynamicMinimapMarker marker, double pixelsPerBlock, double cos, double sin) {
        return rotated(marker, Double.isNaN(this.lastObservedX) ? this.bufferCenterX : this.lastObservedX,
                Double.isNaN(this.lastObservedZ) ? this.bufferCenterZ : this.lastObservedZ,
                pixelsPerBlock, this.settings.sizePixels / 2.0D, cos, sin);
    }

    /** Any other marker's place in the terrain buffer, which it pans with. */
    private double[] bufferPosition(DynamicMinimapMarker marker, double pixelsPerBlock, int bufferPixels, double cos, double sin) {
        return rotated(marker, this.bufferCenterX, this.bufferCenterZ, pixelsPerBlock, bufferPixels / 2.0D, cos, sin);
    }

    /** A marker's position in pixels: its distance from (centreX, centreZ), turned by the map angle, around {@code half}. */
    private static double[] rotated(DynamicMinimapMarker marker, double centreX, double centreZ, double pixelsPerBlock,
                                    double half, double cos, double sin) {
        double dx = (marker.x - centreX) * pixelsPerBlock, dz = (marker.z - centreZ) * pixelsPerBlock;
        return new double[]{dx * cos - dz * sin + half, dx * sin + dz * cos + half};
    }

    /**
     * Clamp an edge-tracked marker in visible minimap coordinates. Markers that
     * are already inside remain untouched and therefore behave exactly like
     * ordinary position markers once the player gets close enough.
     */
    private double[] clampMarkerToVisibleMap(double x, double z, int markerSize) {
        return EdgeTracker.clamp(this.settings, x, z, markerSize,
                DynamicMinimapRenderer.bucketAngle(Math.max(0, this.lastMapRotationBucket)));
    }

    /**
     * Angle of the terrain/frame currently visible to the player.
     *
     * During an asynchronous heading change, keep pan and markers on the last
     * accepted bucket until the new rotated terrain has actually been delivered.
     */
    private double acceptedMapAngle(double yaw) {
        if (!this.settings.isPlayerUp()) {
            return 0.0D;
        }

        if (this.lastMapRotationBucket >= 0) {
            return DynamicMinimapRenderer.bucketAngle(
                    this.lastMapRotationBucket
            );
        }

        if (Double.isNaN(yaw)) {
            return 0.0D;
        }

        return DynamicMinimapRenderer.bucketAngle(
                DynamicMinimapRenderer.rotationBucketForYaw(yaw)
        );
    }


    private static String coordsText(double x, double y, double z) {
        return (int)Math.floor(x) + ", " + (int)Math.floor(y) + ", " + (int)Math.floor(z);
    }

    private static final String[] COMPASS_DIRECTIONS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
    /** Direction keys in dappermap.lang, in the same order (each language's own abbreviations). */
    private static final String[] COMPASS_DIRECTION_KEYS = {"hud.direction.n", "hud.direction.ne", "hud.direction.e",
            "hud.direction.se", "hud.direction.s", "hud.direction.sw", "hud.direction.w", "hud.direction.nw"};

    /**
     * Compass bearing, clockwise from north (90 = east). Hytale's yaw increases
     * anticlockwise, so raw yaw degrees showed east/west mirrored. Uses the same
     * conversion as the locator so the readout and arrow always agree.
     */
    private static int bearingDegrees(double yaw) {
        return Math.floorMod((int)Math.round(Math.toDegrees(DynamicMinimapRenderer.screenAngleForYaw(yaw))), 360);
    }

    /** "45°  NE": degrees and the nearest of eight directions. */
    private static String compassText(double yaw, String[] directions) {
        if (Double.isNaN(yaw)) {
            return "—°  ?";
        } else {
            int degrees = bearingDegrees(yaw);
            int index = (int)Math.floor((degrees + 22.5D) / 45.0D) & 7;
            return degrees + "°  " + directions[index];
        }
    }

    /** The world time readout, from Hytale's clock or, without one, from the world's tick count. */
    private static String clockText(World world, boolean twentyFourHour, ReadoutCache cache) {
        WorldTimeResource worldTime = getWorldTime(world);
        if (worldTime != null) {
            LocalDateTime gameDateTime = worldTime.getGameDateTime();
            if (gameDateTime != null) {
                int secondsOfDay = gameDateTime.getHour() * 3600 + gameDateTime.getMinute() * 60 + gameDateTime.getSecond();
                return cache.clock(gameDateTime.getHour(), gameDateTime.getMinute(), isSunlit(secondsOfDay), twentyFourHour);
            }
        }

        int daySeconds = Math.max(1, world.getDaytimeDurationSeconds());
        int nightSeconds = Math.max(1, world.getNighttimeDurationSeconds());
        long cycleTicks = Math.max(1L, (long)(daySeconds + nightSeconds) * 20L);
        long tickOfDay = Math.floorMod(world.getTick(), cycleTicks);
        double dayFraction = (double)tickOfDay / (double)cycleTicks;
        int minutes = (int)Math.floor(dayFraction * 24.0D * 60.0D);
        int hour = (minutes / 60 + 6) % 24;
        int minute = minutes % 60;
        boolean isDay = tickOfDay < (long)daySeconds * 20L;
        return cache.clock(hour, minute, isDay, twentyFourHour);
    }

    /** Hytale's clock for a world, or null. */
    private static WorldTimeResource getWorldTime(World world) {
        try {
            TimeModule timeModule = TimeModule.get();
            return timeModule == null ? null : world.getEntityStore().getStore().getResource(timeModule.getWorldTimeResourceType());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** True between Hytale's sunrise and sunset. */
    private static boolean isSunlit(int secondsOfDay) {
        int sunrise = WorldTimeResource.SUNRISE_SECONDS;
        int sunset = sunrise + WorldTimeResource.DAYTIME_SECONDS;
        return secondsOfDay >= sunrise && secondsOfDay < sunset;
    }

    /** "DAY  3:45 PM" / "NIGHT  21:10" in the readout language (keys hud.clock.*). */
    private static String formatClock(int hour, int minute, boolean isDay, boolean twentyFourHour,
                                      DapperMapUtil.Lang lang) {
        return lang.format("hud.clock.line", "{day}  {time}", "day",
                isDay ? lang.get("hud.clock.day", "DAY") : lang.get("hud.clock.night", "NIGHT"),
                "time", clockBody(hour, minute, twentyFourHour, lang));
    }

    /** "3:45 PM" / "21:10": a time of day in the player's clock format and language. */
    private static String clockBody(int hour, int minute, boolean twentyFourHour,
                                    DapperMapUtil.Lang lang) {
        String body;
        if (twentyFourHour) {
            body = twoDigits(hour) + ":" + twoDigits(minute);
        } else {
            int displayHour = hour % 12;
            if (displayHour == 0) {
                displayHour = 12;
            }
            String time = displayHour + ":" + twoDigits(minute);
            String period = hour < 12 ? lang.get("hud.clock.am", "AM") : lang.get("hud.clock.pm", "PM");
            // Order varies by language (Chinese writes 下午3:45).
            body = lang.format("hud.clock.12h", "{time} {period}", "time", time, "period", period);
        }
        return body;
    }

    /**
     * "10:56 AM" / "22:56": real-world time in a Local Time region, in the Local Time clock format.
     * The region's offset (daylight saving included) is applied but not shown.
     */
    private static String formatLocalTime(long epochMs, int zoneIndex, boolean twentyFourHour,
                                          DapperMapUtil.Lang lang) {
        int offset = DapperMapUtil.LocalTimeZones.offsetSeconds(zoneIndex, epochMs);
        // Local minute of the day from the UTC instant plus the region's current offset.
        int minuteOfDay = (int) Math.floorMod(Math.floorDiv(epochMs, 60_000L) + offset / 60, 1440L);
        return clockBody(minuteOfDay / 60, minuteOfDay % 60, twentyFourHour, lang);
    }

    private static String twoDigits(int value) { return value < 10 ? "0" + value : Integer.toString(value); }

    /** Readouts change only at displayed precision, with no periodic refresh penalty. */
    static final class ReadoutCache {
        private int x, y, z, degrees, hour, minute;
        private boolean day, twentyFourHour;
        private String coords, compass, clock, rawBiome, biome, localTime;
        /** Local Time inputs last formatted: UTC minute, region index and clock format. */
        private long localMinute = Long.MIN_VALUE;
        private int localZone = -1;
        private boolean localFormat;
        /** Region readout inputs last seen (zone, region, biome ids; compared by identity first). */
        private String lastZone, lastRegion;
        /** Readout language and its bearing abbreviations (set when the HUD is built). */
        private DapperMapUtil.Lang lang = DapperMapUtil.Lang.of((String) null);
        private String[] directions = COMPASS_DIRECTIONS;

        /** Changes the language of the direction names. */
        void setLang(DapperMapUtil.Lang lang) {
            this.lang = lang;
            String[] out = new String[COMPASS_DIRECTIONS.length];
            for (int i = 0; i < out.length; i++) out[i] = lang.get(COMPASS_DIRECTION_KEYS[i], COMPASS_DIRECTIONS[i]);
            this.directions = out;
        }
        /** Coordinates text, rebuilt only when the player enters another block. */
        String coords(double playerX, double playerY, double playerZ) {
            int blockX = (int)Math.floor(playerX), blockY = (int)Math.floor(playerY), blockZ = (int)Math.floor(playerZ);
            if (coords == null || blockX != x || blockY != y || blockZ != z) {
                x = blockX; y = blockY; z = blockZ; coords = coordsText(playerX, playerY, playerZ);
            }
            return coords;
        }
        /** Bearing text, rebuilt only when the whole degree changes. */
        String compass(double yaw) {
            int next = Double.isNaN(yaw) ? -1 : bearingDegrees(yaw);
            if (compass == null || degrees != next) { degrees = next; compass = compassText(yaw, this.directions); }
            return compass;
        }
        /** World time text, rebuilt only when the minute, day or night, or format changes. */
        String clock(int newHour, int newMinute, boolean newIsDay, boolean new24Hour) {
            if (clock == null || newHour != hour || newMinute != minute || newIsDay != day || new24Hour != twentyFourHour) {
                hour = newHour; minute = newMinute; day = newIsDay; twentyFourHour = new24Hour; clock = formatClock(newHour, newMinute, newIsDay, new24Hour, this.lang);
            }
            return clock;
        }
        /**
         * Region readout: Hytale's translated region name (as its world map and zone banners show
         * it), else the zone name, else the biome name (worlds without zones). Recomputed
         * only when the player's zone, region or biome changes.
         */
        String region(PlayerRef playerRef) {
            String zone = null, region = null, raw = null;
            try {
                // 0.8.0-pre.6 moved the world-map tracker from Player to PlayerRef.
                var tracker = playerRef == null ? null : playerRef.getWorldMapTracker();
                if (tracker != null) {
                    var current = tracker.getCurrentZone();
                    if (current != null) { zone = current.zoneName(); region = current.regionName(); }
                    raw = tracker.getCurrentBiomeName();
                }
            } catch (RuntimeException | LinkageError ignored) { } // Never let the readout stop the HUD flush.
            if (biome != null && Objects.equals(zone, lastZone) && Objects.equals(region, lastRegion)
                    && Objects.equals(raw, rawBiome)) return biome;
            lastZone = zone; lastRegion = region; rawBiome = raw;
            String label = region == null || region.isEmpty() ? null : this.lang.raw("server.map.region." + region);
            if (label == null && zone != null && !zone.isEmpty()) label = this.lang.raw("server.map.zone." + zone);
            if (label == null) label = raw == null || raw.isBlank() ? this.lang.get("hud.region.unknown", "Unknown") : prettyName(raw);
            biome = label.codePointCount(0, label.length()) <= 22 ? label
                    : label.substring(0, label.offsetByCodePoints(0, 19)) + "...";
            return biome;
        }
        /**
         * Local Time readout. Offsets are whole minutes (incl. :30 and :45 regions), so the text and
         * any daylight-saving change can only alter on a UTC minute boundary: between them this is
         * one division and three comparisons, with no timezone lookup or allocation.
         */
        String localTime(long nowMs, int zone, boolean twentyFourHour) {
            long minute = Math.floorDiv(nowMs, 60_000L);
            if (localTime == null || minute != localMinute || zone != localZone || twentyFourHour != localFormat) {
                localMinute = minute; localZone = zone; localFormat = twentyFourHour;
                localTime = formatLocalTime(nowMs, zone, twentyFourHour, this.lang);
            }
            return localTime;
        }
        void clear() { coords = compass = clock = biome = rawBiome = lastZone = lastRegion = localTime = null; }
    }

    /** "drifting_plains" to "Drifting Plains". */
    private static String prettyName(String raw) {
        if (raw != null && !raw.isBlank()) {
            String text = raw.replace('_', ' ').replace('-', ' ').trim();
            StringBuilder out = new StringBuilder(text.length());
            boolean nextUpper = true;

            for(int i = 0; i < text.length(); ++i) {
                char c = text.charAt(i);
                if (Character.isWhitespace(c)) {
                    if (!out.isEmpty() && out.charAt(out.length() - 1) != ' ') {
                        out.append(' ');
                    }

                    nextUpper = true;
                } else if (nextUpper) {
                    out.append(Character.toUpperCase(c));
                    nextUpper = false;
                } else {
                    out.append(Character.toLowerCase(c));
                }
            }

            return out.toString();
        } else {
            return "Unknown";
        }
    }

    /** Small edge movements do not need another client anchor update. */
    static final class EdgeTracker {
        private final Map<DynamicMinimapMarker, Position> positions = new HashMap<>();
        /**
         * Where to draw an edge marker. One held at the edge stays put until it has moved 2 units
         * and 0.2 s have passed, so markers don't jitter along the edge.
         */
        double[] update(DynamicMinimapMarker key, double x, double z, boolean outside,
                        int mapSize, int shape, int iconSize, long now) {
            if (!outside) {
                positions.remove(key);
                return new double[]{x, z};
            }
            Position previous = positions.get(key);
            if (previous != null && previous.mapSize == mapSize && previous.shape == shape
                    && previous.iconSize == iconSize) {
                if (now - previous.time < 200L || (x - previous.x) * (x - previous.x) + (z - previous.z) * (z - previous.z) < 4.0)
                    return new double[]{previous.x, previous.z};
            }
            DapperMapUtil.putBounded(positions, key, new Position(x, z, mapSize, shape, iconSize, now), 256);
            return new double[]{x, z};
        }
        /**
         * Pulls a marker position (visible map coordinates) in along its bearing from the map
         * centre so it sits inside the aperture edge, and stays clear of the N/E/S/W badges
         * (only when the letters are shown: inside the ring beside the large dashes, or out on
         * the rim when those dashes are hidden). With no letters, markers sit right at the edge.
         */
        static double[] clamp(DynamicMinimapSetting settings, double x, double z, int markerSize, double angle) {
            double center = settings.sizePixels / 2.0D;
            double uiScale = settings.sizePixels / 220.0D;
            double directionX = x - center, directionZ = z - center;
            double distance = Math.hypot(directionX, directionZ);
            if (distance < .0001) return new double[]{x, z};
            directionX /= distance;
            directionZ /= distance;
            // Inner edge of the frame; for a square map the edge distance depends on the bearing.
            double perimeter = Math.max(1, center - DynamicMinimapRenderer.APERTURE_INSET * uiScale - markerSize / 2.0D - 1);
            double radius = Math.min(distance, settings.isCircle() ? perimeter
                    : perimeter / Math.max(Math.abs(directionX), Math.abs(directionZ)));
            if (!settings.showCompassLetters) return new double[]{center + directionX * radius, center + directionZ * radius};
            // Intersect the bearing ray with expanded upright cardinal badge boxes.
            // Move radially inward so the marker still indicates its true direction.
            // Badge size and inset match DynamicMinimapRenderer.cardinalLetterCentre.
            boolean dashes = settings.showCardinalDashes;
            double letterScale = settings.compassLetterScale(); // Badges grow with Font Size: Compass Letters.
            double badgeInset = DynamicMinimapRenderer.cardinalBadgeInset(dashes, letterScale) * uiScale;
            double clearance = DynamicMinimapRenderer.CARDINAL_BADGE_SIZE * letterScale / 2.0D * uiScale + markerSize / 2.0D + 1;
            // Cardinal k sits at bearing -90° + k·90° + angle; its unit vector follows from one
            // cos/sin pair: (sin, -cos), (cos, sin), (-sin, cos), (-cos, -sin).
            double cos = Math.cos(angle), sin = Math.sin(angle);
            for (int cardinal = 0; cardinal < 4; cardinal++) {
                double badgeDirectionX = switch (cardinal) { case 0 -> sin; case 1 -> cos; case 2 -> -sin; default -> -cos; };
                double badgeDirectionZ = switch (cardinal) { case 0 -> -cos; case 1 -> sin; case 2 -> cos; default -> -sin; };
                double badgeRadius = (center - badgeInset)
                        / (settings.isCircle() ? 1 : Math.max(Math.abs(badgeDirectionX), Math.abs(badgeDirectionZ)));
                double badgeX = badgeDirectionX * badgeRadius, badgeZ = badgeDirectionZ * badgeRadius;
                // Ray distances where the bearing enters and leaves this badge's box (slab method).
                double enter = Double.NEGATIVE_INFINITY, exit = Double.POSITIVE_INFINITY;
                if (Math.abs(directionX) < 1e-9) {
                    if (Math.abs(badgeX) > clearance) continue;
                } else {
                    double nearSide = (badgeX - clearance) / directionX, farSide = (badgeX + clearance) / directionX;
                    enter = Math.max(enter, Math.min(nearSide, farSide));
                    exit = Math.min(exit, Math.max(nearSide, farSide));
                }
                if (Math.abs(directionZ) < 1e-9) {
                    if (Math.abs(badgeZ) > clearance) continue;
                } else {
                    double nearSide = (badgeZ - clearance) / directionZ, farSide = (badgeZ + clearance) / directionZ;
                    enter = Math.max(enter, Math.min(nearSide, farSide));
                    exit = Math.min(exit, Math.max(nearSide, farSide));
                }
                if (enter <= exit && radius >= enter && radius <= exit) radius = Math.max(0, enter - .5);
            }
            return new double[]{center + directionX * radius, center + directionZ * radius};
        }

        void clear() { positions.clear(); }
        private record Position(double x, double z, int mapSize, int shape, int iconSize, long time) {}
    }

    /** Static integration ordering is independent of frequently moving entity snapshots. */
    static final class MarkerOrder {
        private List<DynamicMinimapMarker> source;
        /** World-map markers (Hytale, BetterMap waypoints, deaths) from one provider pass. */
        private List<DynamicMinimapMarker> nativeSource;
        private List<DynamicMinimapMarker> integrations = List.of();
        private List<DynamicMinimapMarker> ordered = List.of();
        private double centerX = Double.NaN, centerZ = Double.NaN;

        /**
         * Integrations first, then other players before other in-map markers (so a crowd of
         * creatures never uses up the in-map elements before a player is placed), then nearest.
         * One flat comparator: the same order as the former comparingInt/thenComparing chain.
         */
        private static Comparator<DynamicMinimapMarker> comparator(double x, double z) {
            return (first, second) -> {
                int firstRank = rank(first), secondRank = rank(second);
                if (firstRank != secondRank) return Integer.compare(firstRank, secondRank);
                double firstX = first.x - x, firstZ = first.z - z, secondX = second.x - x, secondZ = second.z - z;
                return Double.compare(firstX * firstX + firstZ * firstZ, secondX * secondX + secondZ * secondZ);
            };
        }

        /** Style rank (integrations 1, in-map 2) doubled, plus 0 for players and 1 otherwise. */
        private static int rank(DynamicMinimapMarker marker) {
            int style = switch (marker.style) {
                case BETTERMAP, NATIVE_WORLDMAP -> 1;
                case DOT, CREATURE, PLAYER -> 2;
            };
            return style * 2 + (marker.player ? 0 : 1);
        }

        /**
         * Every marker in drawing order. Lists are sorted again only when their markers changed or
         * the map was centred elsewhere.
         */
        List<DynamicMinimapMarker> get(List<DynamicMinimapMarker> snapshot,
                                       List<DynamicMinimapMarker> nativeMarkers,
                                       double x, double z) {
            boolean recentered = Double.compare(centerX, x) != 0 || Double.compare(centerZ, z) != 0;
            boolean integrationChanged = recentered
                    || (nativeMarkers != nativeSource && !nativeMarkers.equals(nativeSource));
            boolean movingChanged = snapshot != source && !snapshot.equals(source);
            if (integrationChanged || movingChanged) {
                Comparator<DynamicMinimapMarker> compare = comparator(x, z);
                if (integrationChanged) {
                    var sorted = new ArrayList<>(nativeMarkers);
                    sorted.sort(compare);
                    integrations = sorted;
                }
                var moving = new ArrayList<>(snapshot);
                moving.sort(compare);
                // Normal local snapshots contain only in-map markers (dots or creature icons).
                // Reuse the entire immutable integration segment rather than copying every
                // waypoint whenever a creature moves. General mixed snapshots keep stable merge.
                boolean localOnly = true;
                for (int i = 0; i < moving.size(); i++)
                    localOnly &= !moving.get(i).clampToEdge;
                if (integrations.isEmpty()) ordered = moving;
                else if (localOnly) ordered = new SegmentedMarkers(moving, integrations);
                else {
                    var merged = new ArrayList<DynamicMinimapMarker>(moving.size() + integrations.size());
                    int local = 0, integration = 0;
                    while (local < moving.size() || integration < integrations.size()) {
                        if (integration >= integrations.size() || (local < moving.size()
                                && compare.compare(moving.get(local), integrations.get(integration)) <= 0))
                            merged.add(moving.get(local++));
                        else merged.add(integrations.get(integration++));
                    }
                    ordered = merged;
                }
            }
            source = snapshot;
            nativeSource = nativeMarkers;
            centerX = x;
            centerZ = z;
            return ordered;
        }

        private static final class SegmentedMarkers extends AbstractList<DynamicMinimapMarker>
                implements RandomAccess {
            private final List<DynamicMinimapMarker> moving, integrations;
            SegmentedMarkers(List<DynamicMinimapMarker> moving, List<DynamicMinimapMarker> integrations) {
                this.moving = moving; this.integrations = integrations;
            }
            @Override public int size() { return moving.size() + integrations.size(); }
            @Override public DynamicMinimapMarker get(int index) {
                Objects.checkIndex(index, size());
                if (index < integrations.size()) return integrations.get(index);
                return moving.get(index - integrations.size());
            }
        }

        void clear() {
            source = nativeSource = null;
            ordered = integrations = List.of();
            centerX = centerZ = Double.NaN;
        }
    }
}
