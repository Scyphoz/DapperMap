package dev.scyphoz.dappermap.service;

import dev.scyphoz.dappermap.DapperMap;
import dev.scyphoz.dappermap.config.DapperMapConfig;
import dev.scyphoz.dappermap.dynamic.DynamicAssetPublisher;
import dev.scyphoz.dappermap.dynamic.DynamicCreatureIcons;
import dev.scyphoz.dappermap.dynamic.DynamicMinimapSession;
import dev.scyphoz.dappermap.util.DapperMapUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Server-side load figures for {@code /dappermap admin stats} and the optional adaptive load
 * shedding that steps live minimaps down one update-speed profile while the server is busy.
 *
 * <p>Hot paths only add to lock-free counters (one {@code LongAdder} add per published
 * image, two and a peak check per timed job). Once a second the DapperMap heartbeat folds them into a 60-second window,
 * which is also where the load-shedding decision is made, so there is no extra thread and no
 * per-tick allocation.
 */
public final class DapperMapServerLoad {
    private static final int WINDOW = 60;
    /** Load must stay below the thresholds this long before full speed is restored. */
    private static final long RECOVERY_MS = 60_000L;

    /** Summed counters, written from the render pool and world threads (one LongAdder each). */
    private enum Counter {
        REJECTIONS, BYTES_SENT, ASSETS_SENT,
        // Terrain image encodes (north-up renders and player-up frames), how many fit a palette, and their bytes.
        TERRAIN_ENCODED, TERRAIN_PALETTE, TERRAIN_REDUCED, TERRAIN_BYTES,
        // Warm-up redraws skipped because no chunk image had changed.
        TERRAIN_SKIPPED;
        final LongAdder adder = new LongAdder();
    }
    private static final Counter[] COUNTERS = Counter.values();

    /** Kinds of work that are timed: how often each ran, for how long in all, and the longest run. */
    public enum Timing {
        /** Render pool jobs. */
        RENDER,
        /** World thread: one player's whole HUD update, scans included. */
        UPDATE,
        /** World thread: a finished image shown to a player, or another render result handed back. */
        DELIVERY,
        /** World thread: finding and colouring the creatures and players near one player (part of UPDATE). */
        SCAN;

        private final LongAdder runs = new LongAdder(), nanos = new LongAdder();
        /** Longest run this second (a maximum, not a sum). */
        private final AtomicLong peak = new AtomicLong();
        // Per-second samples for the last minute, as WINDOWS below.
        private final long[] runWindow = new long[WINDOW], nanosWindow = new long[WINDOW], peakWindow = new long[WINDOW];

        /** Adds one run that began at {@code start} (System.nanoTime()). Any thread; no lock or allocation. */
        public void record(long start) {
            long elapsed = System.nanoTime() - start;
            this.runs.increment();
            this.nanos.add(elapsed);
            long longest;
            while (elapsed > (longest = this.peak.get()) && !this.peak.compareAndSet(longest, elapsed)) { }
        }

        /** Moves this second's figures into the window (caller holds the class lock). */
        private void fold(int second) {
            this.runWindow[second] = this.runs.sumThenReset();
            this.nanosWindow[second] = this.nanos.sumThenReset();
            this.peakWindow[second] = this.peak.getAndSet(0);
        }

        /** The last minute's figures (caller holds the class lock). */
        private Totals totals() {
            return new Totals(sum(this.runWindow), sum(this.nanosWindow), max(this.peakWindow));
        }
    }
    private static final Timing[] TIMINGS = Timing.values();

    /** One kind of work over the last minute, for the report. */
    private record Totals(long runs, long nanos, long peakNanos) {
        double averageMs() { return this.runs == 0 ? 0.0 : this.nanos / 1e6 / this.runs; }
        double peakMs() { return this.peakNanos / 1e6; }
    }

    // Per-second samples for the last minute, one row per counter (heartbeat thread only, read under the class lock).
    private static final long[][] WINDOWS = new long[COUNTERS.length][WINDOW];
    private static int slot;
    private static long startedMs;

    /** 0 = normal, 1 = live minimaps are running one speed profile slower. */
    private static volatile int sheddingLevel;
    private static long lastBusyMs;
    private static String sheddingReason = "";
    private static ScheduledFuture<?> ticker;
    private static DapperMapSessionManager sessions;

    private DapperMapServerLoad() { }

    // ------------------------------------------------------------------------------------
    // Hot-path recording (cheap, lock-free)
    // ------------------------------------------------------------------------------------

    /** Render work refused because the bounded queue was full. */
    public static void recordRejection() {
        Counter.REJECTIONS.adder.increment();
    }

    /** One generated image sent to a client. */
    public static void recordAsset(int bytes) {
        Counter.ASSETS_SENT.adder.increment();
        Counter.BYTES_SENT.adder.add(bytes);
    }

    /** One terrain image encoded: PNG size and kind (0 exact palette, 1 colour-reduced, 2 full colour). */
    public static void recordTerrainImage(int bytes, int kind) {
        Counter.TERRAIN_ENCODED.adder.increment();
        Counter.TERRAIN_BYTES.adder.add(bytes);
        if (kind == 0) Counter.TERRAIN_PALETTE.adder.increment();
        else if (kind == 1) Counter.TERRAIN_REDUCED.adder.increment();
    }

    /** One terrain redraw skipped: it would have drawn the image already shown. */
    public static void recordTerrainSkipped() {
        Counter.TERRAIN_SKIPPED.adder.increment();
    }

    /** Extra update-speed steps applied to live minimaps (0 or 1). */
    public static int sheddingLevel() {
        return sheddingLevel;
    }

    // ------------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------------

    /** Starts the once-a-second sampler on DapperMap's heartbeat thread. */
    public static synchronized void start(DapperMapSessionManager manager) {
        sessions = manager;
        startedMs = System.currentTimeMillis();
        if (ticker == null) ticker = DynamicMinimapSession.heartbeat().scheduleAtFixedRate(
                DapperMapServerLoad::tickSafe, 1L, 1L, TimeUnit.SECONDS);
    }

    /** Stops measuring (plugin shutdown) and lifts any load shedding. */
    public static synchronized void stop() {
        if (ticker != null) ticker.cancel(false);
        ticker = null;
        sheddingLevel = 0;
    }

    private static void tickSafe() {
        try { tick(); } catch (RuntimeException failure) { DapperMapUtil.logFailure("load sampler", failure); }
    }

    /** Folds the counters into this second's slot and updates the load-shedding level. */
    private static void tick() {
        long now = System.currentTimeMillis();
        int rejectedLastMinute;
        int liveMaps;
        synchronized (DapperMapServerLoad.class) {
            slot = (slot + 1) % WINDOW;
            for (Counter counter : COUNTERS) WINDOWS[counter.ordinal()][slot] = counter.adder.sumThenReset();
            for (Timing timing : TIMINGS) timing.fold(slot);
            rejectedLastMinute = (int) Math.min(Integer.MAX_VALUE, total(Counter.REJECTIONS));
        }
        DapperMapSessionManager manager = sessions;
        liveMaps = manager == null ? 0 : manager.liveSessionCount();

        DapperMapConfig config = DapperMap.config();
        int level = 0;
        String reason = "";
        if (config != null && config.isLoadShedding()) {
            boolean refused = rejectedLastMinute >= config.getLoadSheddingRejectionsPerMinute();
            boolean crowded = config.getLoadSheddingPlayers() > 0 && liveMaps > config.getLoadSheddingPlayers();
            boolean busy = refused || crowded;
            if (busy) lastBusyMs = now;
            // Step down at once; step back up only after a quiet minute (no flapping).
            level = busy || (sheddingLevel > 0 && now - lastBusyMs < RECOVERY_MS) ? 1 : 0;
            // The reason text is only built when the level changes (not every busy second).
            if (level > 0 && sheddingLevel == 0) reason = refused
                    ? rejectedLastMinute + " render jobs refused in the last minute"
                    : liveMaps + " minimaps open (limit " + config.getLoadSheddingPlayers() + ")";
        }
        if (level != sheddingLevel) {
            sheddingLevel = level;
            sheddingReason = reason;
            DapperMapUtil.logInfo(level > 0
                    ? "DapperMap: load shedding on (" + reason + "); live minimaps run one update speed slower."
                    : "DapperMap: load shedding off; live minimaps back to their own update speed.");
            if (manager != null) manager.refreshLiveSettings();
        }
    }

    /** One counter's total over the last minute (caller holds the class lock). */
    private static long total(Counter counter) {
        return sum(WINDOWS[counter.ordinal()]);
    }

    private static long sum(long[] values) {
        long total = 0;
        for (long value : values) total += value;
        return total;
    }

    /** The largest value, or 0. */
    private static long max(long[] values) {
        long best = 0;
        for (long value : values) best = Math.max(best, value);
        return best;
    }

    // ------------------------------------------------------------------------------------
    // Report
    // ------------------------------------------------------------------------------------

    /** Lines for {@code /dappermap admin stats}. Work is done only when the command runs. */
    public static List<String> report(DapperMapSessionManager manager, DapperMapConfig config) {
        Totals renders, updates, deliveries, scans;
        long rejected, bytes, assets, terrain, terrainPalette, terrainReduced, terrainBytes, terrainSkipped;
        synchronized (DapperMapServerLoad.class) {
            renders = Timing.RENDER.totals();
            updates = Timing.UPDATE.totals();
            deliveries = Timing.DELIVERY.totals();
            scans = Timing.SCAN.totals();
            rejected = total(Counter.REJECTIONS);
            bytes = total(Counter.BYTES_SENT);
            assets = total(Counter.ASSETS_SENT);
            terrain = total(Counter.TERRAIN_ENCODED);
            terrainPalette = total(Counter.TERRAIN_PALETTE);
            terrainReduced = total(Counter.TERRAIN_REDUCED);
            terrainBytes = total(Counter.TERRAIN_BYTES);
            terrainSkipped = total(Counter.TERRAIN_SKIPPED);
        }
        long seconds = Math.max(1, Math.min(WINDOW, (System.currentTimeMillis() - startedMs) / 1000L));
        int[] pool = DynamicMinimapSession.renderPoolStatus();
        int[] speeds = manager == null ? new int[4] : manager.liveSpeedCounts();
        List<String> lines = new ArrayList<>();
        lines.add("DapperMap stats (last " + seconds + " s):");
        lines.add(String.format(Locale.ROOT, "Render pool: %d jobs, avg %.1f ms, peak %.1f ms, %d refused; now %d running, %d queued (%d threads)",
                renders.runs(), renders.averageMs(), renders.peakMs(), rejected, pool[0], pool[1], pool[2]));
        // Share of one thread's time, added up over every world (each world has its own thread).
        lines.add(String.format(Locale.ROOT, "World thread: %.2f%% busy, all worlds together; %d HUD updates, avg %.3f ms, peak %.2f ms; %d image deliveries, avg %.3f ms, peak %.2f ms",
                (updates.nanos() + deliveries.nanos()) / 1e7 / seconds, updates.runs(), updates.averageMs(), updates.peakMs(),
                deliveries.runs(), deliveries.averageMs(), deliveries.peakMs()));
        lines.add(String.format(Locale.ROOT, "Creature and player scans (part of the updates): %d, avg %.3f ms, peak %.2f ms",
                scans.runs(), scans.averageMs(), scans.peakMs()));
        lines.add(String.format(Locale.ROOT, "Images sent: %d (%.1f KB/min across all players, PNG level %d)",
                assets, bytes / 1024.0 * 60.0 / seconds, DapperMapUtil.pngCompression()));
        // Encoded (not sent): images the client already has are not sent again.
        lines.add(String.format(Locale.ROOT, "Terrain images: %d encoded (%d exact palette, %d colour-reduced, %d full colour), avg %.1f KB; %d unchanged redraws skipped",
                terrain, terrainPalette, terrainReduced, terrain - terrainPalette - terrainReduced,
                terrain == 0 ? 0.0 : terrainBytes / 1024.0 / terrain, terrainSkipped));
        lines.add("Live minimaps: " + (speeds[0] + speeds[1] + speeds[2] + speeds[3])
                + " (very-fast " + speeds[0] + ", fast " + speeds[1] + ", normal " + speeds[2] + ", slow " + speeds[3] + ")");
        if (config != null) {
            lines.add("Limits: " + (config.hasLimits() ? config.describeLimits() : "none")
                    + (manager == null ? "" : " - " + manager.limitedPlayerCount() + " player(s) currently limited")
                    + "; terrain colours " + DapperMapConfig.terrainColoursText(config.getTerrainColours())
                    + "; cave map starts " + config.getCaveMapDepth() + " blocks down");
            lines.add("Load shedding: " + (!config.isLoadShedding() ? "disabled"
                    : sheddingLevel > 0 ? "ACTIVE (" + sheddingReason + ")" : "enabled, not active")
                    + " [trigger: " + config.getLoadSheddingRejectionsPerMinute() + " refused/min"
                    + (config.getLoadSheddingPlayers() > 0 ? " or > " + config.getLoadSheddingPlayers() + " minimaps" : "") + "]");
        }
        lines.add("Caches: " + DynamicCreatureIcons.cacheSummary() + ", delivered-image records " + DynamicAssetPublisher.deliveredEntries());
        long failures = DapperMapUtil.failureCount();
        if (failures > 0) lines.add("Errors caught since start: " + failures + " (details in the server log)");
        return lines;
    }
}
