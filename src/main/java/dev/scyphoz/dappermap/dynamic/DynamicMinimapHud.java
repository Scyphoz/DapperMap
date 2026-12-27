package dev.scyphoz.dappermap.dynamic;

import com.hypixel.hytale.protocol.packets.interface_.CustomHud;
import com.hypixel.hytale.protocol.packets.interface_.CustomUICommand;
import com.hypixel.hytale.protocol.packets.interface_.CustomUICommandType;
import com.hypixel.hytale.server.core.entity.entities.player.hud.CustomUIHud;
import com.hypixel.hytale.server.core.ui.Anchor;
import com.hypixel.hytale.server.core.ui.Value;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import dev.scyphoz.dappermap.util.DapperMapUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static dev.scyphoz.dappermap.dynamic.DynamicMinimapColours.Key.*;

/**
 * Owns the client-side HUD tree and applies small UI updates without rebuilding the
 * complete minimap whenever terrain, markers, readouts or layout values change.
 */
public final class DynamicMinimapHud extends CustomUIHud {
    public static final String KEY = "DapperMapDynamicMinimapHud";
    /** In-map markers (creature dots/icons and players): up to 64 creatures plus 32 players. */
    public static final int MAP_MARKER_SLOTS = 96;
    /** Edge-tracked icons (world-map, BetterMap waypoint and death markers). */
    public static final int EDGE_MARKER_SLOTS = 64;
    /**
     * Hostile and attacking creatures, drawn above the other in-map markers so they stay visible
     * in crowds. Any beyond this many fall back to the normal in-map layer (which has room for
     * every in-map marker), so none are lost.
     */
    public static final int THREAT_MARKER_SLOTS = 32;
    /**
     * Other players (head icons or dots), drawn above every creature marker. Any beyond this
     * many fall back to the threat, then the normal in-map layer, so none are lost.
     */
    public static final int PLAYER_MARKER_SLOTS = 16;
    /** Markers one projection can place (in-map + edge); the threat layer takes some in-map ones. */
    public static final int MARKER_SLOTS = MAP_MARKER_SLOTS + EDGE_MARKER_SLOTS;
    /** Largest in-map marker movement (logical px) that does not trigger an Anchor update. */
    private static final int MARKER_DEADBAND = 1;

    /**
     * Client-side state of one marker layer. Each layer has its own compact slot indices,
     * so dots and edge icons never reserve an element in each other's layer.
     */
    private static final class MarkerLayer {
        final boolean edgeTracked;
        final String elementPrefix;
        final String[] selectors;
        /** Property selectors built once, so marker updates don't concatenate strings. */
        final String[] anchorSelectors, assetSelectors, visibleSelectors;
        final String[] path;
        final boolean[] visible;
        final int[] left, top, size;
        int active;

        /** Builds the layer's element names once, as they are used on every update. */
        MarkerLayer(boolean edgeTracked, int capacity, String elementPrefix, String selectorPrefix) {
            this.edgeTracked = edgeTracked;
            this.elementPrefix = elementPrefix;
            this.selectors = new String[capacity];
            this.anchorSelectors = new String[capacity];
            this.assetSelectors = new String[capacity];
            this.visibleSelectors = new String[capacity];
            for (int i = 0; i < capacity; i++) {
                this.selectors[i] = selectorPrefix + elementPrefix + i;
                this.anchorSelectors[i] = this.selectors[i] + ".Anchor";
                this.assetSelectors[i] = this.selectors[i] + ".AssetPath";
                this.visibleSelectors[i] = this.selectors[i] + ".Visible";
            }
            this.path = new String[capacity];
            this.visible = new boolean[capacity];
            this.left = new int[capacity];
            this.top = new int[capacity];
            this.size = new int[capacity];
        }

        /** Forget what the client shows so the next update rebinds every used slot. */
        void forget() {
            Arrays.fill(this.path, null);
            Arrays.fill(this.visible, false);
        }
    }

    private final MarkerLayer mapLayer = new MarkerLayer(false, MAP_MARKER_SLOTS,
            "WayfinderMmMk", "#WayfinderMmRoot #WayfinderMmClip #WayfinderMmMarkers #");
    private final MarkerLayer edgeLayer = new MarkerLayer(true, EDGE_MARKER_SLOTS,
            "WayfinderMmEdge", "#WayfinderMmRoot #WayfinderMmEdges #");
    /** Emitted after mapLayer in the same group, so its markers draw on top. */
    private final MarkerLayer threatLayer = new MarkerLayer(false, THREAT_MARKER_SLOTS,
            "WayfinderMmThr", "#WayfinderMmRoot #WayfinderMmClip #WayfinderMmMarkers #");
    /** Emitted after threatLayer, so other players draw above every creature. */
    private final MarkerLayer playerLayer = new MarkerLayer(false, PLAYER_MARKER_SLOTS,
            "WayfinderMmPly", "#WayfinderMmRoot #WayfinderMmClip #WayfinderMmMarkers #");
    /** Every marker layer, in snapshot order. */
    private final MarkerLayer[] layers = {this.mapLayer, this.threatLayer, this.playerLayer, this.edgeLayer};

    // All constants below are logical HUD units. They are converted to display units
    // only when markup/Anchor values are produced.
    private static final int HUD_MARGIN = 10;
    // The map/panel geometry (panel size, gaps, rows) lives in DynamicMinimapRenderer.HudLayout.

    private record InitialOverlayKey(int size, int shape, int resolution, boolean panel, int position,
                                     boolean coords, boolean compass, boolean clock, boolean biome,
                                     boolean localTime, DynamicMinimapColours colours, int markings,
                                     int panelText) {}
    /** First overlay per HUD set-up; least recently used dropped beyond 32 (was cleared wholesale at 16). */
    private static final Map<InitialOverlayKey, DynamicMinimapRenderer.NativeHudParts> INITIAL_OVERLAYS =
            DapperMapUtil.lruMap(32, true);

    /** The settings that change the first overlay's images; players who share them share the images. */
    private static InitialOverlayKey initialOverlayKey(DynamicMinimapSetting settings) {
        return new InitialOverlayKey(settings.sizePixels, settings.shape,
                // Text alignment isn't here: the panel image has no text in it.
                settings.textureResolution, settings.infoPanelShown(), settings.infoPanelPosition,
                settings.showCoordinates, settings.showCompass,
                settings.showClock, settings.showBiome, settings.showLocalTime, settings.colours, settings.compassMarkings(),
                settings.panelTextKey()); // Font Size changes the panel's size.
    }

    /** The first overlay for these settings, rendered on a miss. Render pool (or a rare fallback). */
    private static DynamicMinimapRenderer.NativeHudParts initialOverlay(DynamicMinimapSetting settings) {
        InitialOverlayKey key = initialOverlayKey(settings);
        var ready = INITIAL_OVERLAYS.get(key);
        if (ready != null) return ready;
        var parts = DynamicMinimapRenderer.renderNativeHudParts(settings, settings.sizePixels, 0.0D);
        if (parts != null) INITIAL_OVERLAYS.put(key, parts);
        return parts;
    }

    /** True when a new HUD with these settings can be shown without drawing on the world thread. */
    public static boolean initialOverlayReady(DynamicMinimapSetting settings) {
        DynamicMinimapSetting normalized = settings.copy();
        normalized.normalize(); // Same key as prepareInitialOverlay and the HUD constructor use.
        return INITIAL_OVERLAYS.containsKey(initialOverlayKey(normalized));
    }

    /** Renders the first overlay for these settings into the cache. Render pool only. */
    public static void prepareInitialOverlay(DynamicMinimapSetting settings) {
        DynamicMinimapSetting normalized = settings.copy();
        normalized.normalize();
        var overlay = initialOverlay(normalized);
        rememberParts(overlay);
    }

    private final PlayerRef ownerRef;
    private final Consumer<Runnable> worldExecute;
    private final BooleanSupplier renderingAllowed;
    private volatile boolean overlayRenderQueued;
    private volatile boolean overlayDirty;
    private long overlayGeneration;
    private long lastOverlaySubmitMs;
    private String displayedOverlayPath;
    private String displayedFramePath;
    private String framePath;
    /** Heading of the compass frame the client shows; the N/E/S/W labels are placed for it. */
    private double displayedFrameAngle = 0.0D;
    /** True when the client's markup has the N/E/S/W labels (letters on at the last rebuild). */
    private boolean cardinalLabelsInMarkup;
    /** Heading bucket the N/E/S/W labels were last placed at (-1: none). */
    private int cardinalBucketShown = -1;
    /** Fixed bezel under the compass ring: sent once per shape/size/resolution/colours. */
    private String bezelPath;
    private String displayedBezelPath;


    // Unslotted: player-up compass frame paths end in their heading bucket, not a slot number.
    private final DynamicAssetPublisher.ImagePublicationCache framePublications = new DynamicAssetPublisher.ImagePublicationCache(false);
    private final DynamicAssetPublisher.ImagePublicationCache bezelPublications = new DynamicAssetPublisher.ImagePublicationCache();
    private final DynamicAssetPublisher.ImagePublicationCache overlayPublications = new DynamicAssetPublisher.ImagePublicationCache();

    private final HudCommandBatch pendingCommands = new HudCommandBatch();

    /** Coalesce normal property updates, while tree changes keep their exact ordering. */
    @Override public void update(boolean clear, UICommandBuilder builder) {
        var commands = builder.getCommands();
        boolean structural = clear;
        for (var command : commands)
            structural |= command.type != CustomUICommandType.Set;
        if (structural) {
            if (clear) pendingCommands.clear(); else flushPendingCommands();
            super.update(clear, builder);
        } else {
            pendingCommands.add(commands);
            if (pendingCommands.size() >= 2048) flushPendingCommands();
        }
    }

    /** Sends every queued HUD change to the player in one packet. World thread. */
    void flushPendingCommands() {
        if (pendingCommands.size() == 0) return;
        var commands = pendingCommands.drain();
        if (commands.length > 0) this.getPlayerRef().getPacketHandler().writeNoCache(
                new CustomHud(
                        this.getKey(), this.getZOrder(), false, commands));
    }

    static final class HudCommandBatch {
        private final LinkedHashMap<String, CustomUICommand> latest
                = new LinkedHashMap<>();
        void add(CustomUICommand[] commands) {
            for (var command : commands) latest.put(command.selector, command);
        }
        int size() { return latest.size(); }
        void clear() { latest.clear(); }
        /** Takes every queued command, leaving the queue empty. */
        CustomUICommand[] drain() {
            var result = latest.values().toArray(CustomUICommand[]::new);
            clear();
            return result;
        }
    }

    /** Called on normal world ticks so throttled changes eventually publish the latest state. */
    public void flushPendingVisuals(int updateSpeed) {
        this.settings.updateSpeed = updateSpeed;
        this.applyPendingLayout();
        this.queueOverlayRender();
        this.flushPendingCommands();
    }

    /**
     * Forgets which images the client shows (new world, or its images were dropped), so they are all
     * delivered again.
     */
    public void invalidateVisualAssets() {
        ++this.overlayGeneration;
        this.displayedOverlayPath = null;
        this.displayedFramePath = null;
        this.displayedBezelPath = null;
        this.terrainShown = false;
        this.overlayPublications.clear();
        this.framePublications.clear();
        this.bezelPublications.clear();
        this.lastOverlaySubmitMs = 0L;
        this.overlayDirty = true;
    }

    private final UUID uuid;
    private final DynamicMinimapSetting settings;
    /** Base logical UI size. World/pan/marker math remains in this coordinate space. */
    private int logicalUiSize;
    /** Logical terrain-buffer size. Kept compatible with DynamicMinimapSession. */
    private int bufferPixels;
    /** Base logical size of the self arrow. */
    private int selfSize;
    private final String slug;
    private String maskFile;
    private final String blankPath;
    private String overlayPath;
    private int overlayRevision = 0;
    private double frameAngle = 0.0D;
    private String selfPath;
    private String terrainPath;
    /** Logical side of the terrain image (the buffer, or a cropped player-up frame). */
    private int terrainPixels;
    private volatile boolean built = false;
    private boolean terrainShown = false;
    private int panLeft = 0;
    private int panTop = 0;
    // Readout texts before the first tick; publishOverlayAsset recognises this initial state.
    private static final String INITIAL_COORDS = "X: ?  Y: ?  Z: ?", INITIAL_COMPASS = "N 0 deg",
            INITIAL_CLOCK = "Sun 06:00", INITIAL_BIOME = "Biome: unknown";
    private String coordsText = INITIAL_COORDS;
    private String compassText = INITIAL_COMPASS;
    private String clockText = INITIAL_CLOCK;
    private String biomeText = INITIAL_BIOME;
    /** Local Time value; empty until the first tick (the text is a native label, not part of any image). */
    private String localTimeText = "";

    /** Headings and compass letters in the player's language (replaced by setText on a language change). */
    private DynamicMinimapRenderer.HudText text;

    /** The client path of one player's locator arrow, for one heading and colour. */
    static String selfArrowPath(String playerSlug, DynamicMinimapColours colours, int bucket) {
        return "UI/DapperMap/self-" + playerSlug + "-" + colours.arrowKey() + "-" + bucket + ".png";
    }

    /** Prepares a HUD for one player without sending anything; {@link #show} puts it on screen. */
    public DynamicMinimapHud(PlayerRef playerRef, DynamicMinimapSetting settings,
                             Consumer<Runnable> worldExecute, BooleanSupplier renderingAllowed) {
        super(playerRef, KEY);
        this.text = DynamicMinimapRenderer.HudText.of(DapperMapUtil.Lang.of(playerRef));
        this.ownerRef = playerRef;
        this.worldExecute = worldExecute;
        this.renderingAllowed = renderingAllowed;
        this.uuid = playerRef.getUuid();
        this.settings = settings.copy();
        this.settings.normalize();
        this.logicalUiSize = this.settings.sizePixels;
        this.bufferPixels = DynamicMinimapRenderer.bufferPixels(this.settings);
        this.terrainPixels = this.bufferPixels;
        this.selfSize = this.settings.selfArrowSize(this.logicalUiSize);
        this.slug = DapperMapUtil.playerSlug(this.uuid);
        this.blankPath = "UI/DapperMap/blank-" + this.slug + ".png";
        this.selfPath = selfArrowPath(this.slug, this.settings.colours, 0);
        this.terrainPath = this.blankPath;
        this.updateStaticAssetPaths();
    }

    /** Logical terrain-buffer size expected by the existing session/world calculations. */
    public int bufferPixels() {
        return this.bufferPixels;
    }

    /**
     * The mounted HUD's state for the settings preview: terrain, pan, headings and readouts. The
     * session adds its markers (DynamicMinimapSession.livePreviewSnapshot).
     */
    public DynamicMinimapRenderer.LiveSnapshot snapshot(byte[] terrain, double selfAngle) {
        if (!this.built || !this.terrainShown || terrain == null) return null;
        // The preview draws the terrain image into its own box (cropped player-up frames are inset).
        int inset = this.terrainInset();
        // The displayed terrain PNG is shared and never modified, so it needs no copy.
        return new DynamicMinimapRenderer.LiveSnapshot(terrain, this.logicalUiSize,
                this.terrainPixels, this.panLeft + inset, this.panTop + inset, selfAngle, this.frameAngle,
                this.coordsText, this.compassText, this.clockText, this.biomeText, this.localTimeText,
                List.of(), this.text, null, null);
    }

    /** Current terrain pan {left, top} in HUD map units: where buffer position 0,0 sits on the map. World thread. */
    int[] panOffset() {
        return new int[]{this.panLeft, this.panTop};
    }

    public boolean isShown() {
        return this.built;
    }

    /** Populate the renderer's shared mask cache before the first world-thread HUD tick. */
    public static void prepareStaticAssets(DynamicMinimapSetting settings) {
        forEachMask(settings, candidate -> rememberHash(DynamicMinimapRenderer.renderShapeMask(candidate)));
        rememberHash(DynamicMinimapRenderer.renderBlank());
        DynamicMinimapSetting normalized = settings.copy();
        normalized.normalize();
        // Pre-render every locator heading so the first turn needs no render round trip.
        byte[][] arrows = DynamicMinimapRenderer.selfArrows(normalized.colours);
        rememberArrowHashes(arrows); // Every heading, so locator deliveries never hash on the world thread.
        var overlay = initialOverlay(normalized); // Includes frame/font setup and PNG encoding off the world thread.
        rememberParts(overlay);
    }

    /** Hashes a cached image here (render pool) so the world thread's delivery finds its hash ready. */
    private static void rememberHash(byte[] png) {
        if (png != null && png.length > 0) DynamicAssetPublisher.rememberedHash(png);
    }

    /** {@link #rememberHash} for each overlay part (null parts are skipped). */
    private static void rememberParts(DynamicMinimapRenderer.NativeHudParts parts) {
        if (parts == null) return;
        rememberHash(parts.readout());
        rememberHash(parts.frame());
        rememberHash(parts.bezel());
    }

    /**
     * Settings for every clip mask the client may be asked to show (each texture resolution in
     * both shapes), based on {@code settings}. Shape and resolution changes then never need a
     * new common asset (see deliverStaticAssets).
     */
    private static void forEachMask(DynamicMinimapSetting settings, Consumer<DynamicMinimapSetting> action) {
        for (int resolution : DynamicMinimapSetting.TEXTURE_RESOLUTIONS) {
            for (int shape : new int[]{DynamicMinimapSetting.SHAPE_SQUARE, DynamicMinimapSetting.SHAPE_CIRCLE}) {
                DynamicMinimapSetting candidate = settings.copy();
                candidate.textureResolution = resolution;
                candidate.shape = shape;
                candidate.normalize();
                action.accept(candidate);
            }
        }
    }

    /** Hashes all locator headings of one colour set (render pool; already-hashed arrays are a map hit). */
    static void rememberArrowHashes(byte[][] arrows) {
        if (arrows != null) for (byte[] png : arrows) rememberHash(png);
    }

    /**
     * Sends the images the HUD needs before it can be shown: a blank image, the frame and panel, the
     * locator arrow and every clip mask. World thread, once per HUD.
     */
    public void deliverStaticAssets() {
        byte[] blank = DynamicMinimapRenderer.renderBlank();
        if (blank != null) {
            DynamicAssetPublisher.deliverShared(this.ownerRef, this.blankPath, blank);
        }

        // Before the HUD is shown its markup must name a valid overlay, so a (rare) cache miss
        // is drawn here; the session prepares the initial overlay off-thread beforehand.
        this.publishOverlayAsset(false, true);

        // Heading 0 of the pre-rendered set (same image as angle 0.0): drawing it again here put
        // a render, encode and hash on the world thread, as the single-arrow cache had dropped it.
        byte[][] arrows = DynamicMinimapRenderer.cachedSelfArrows(this.settings.colours);
        byte[] self = arrows != null ? arrows[0] : DynamicMinimapRenderer.renderSelfArrow(0.0D, this.settings.colours);
        if (self != null) {
            DynamicAssetPublisher.deliverShared(this.ownerRef, this.selfPath, self);
        }

        // MaskTexturePath is resolved from Hytale's common UI asset set, unlike
        // ordinary AssetImage paths.  Publishing a previously unseen mask therefore
        // requires RequestCommonAssetsRebuild.  Doing that while an InteractiveCustomUIPage
        // (such as DapperMap's settings page) is open can cause the client to rebuild that
        // page mid-update, producing malformed/discoloured controls.
        //
        // Register every selectable shape/resolution combination before the one
        // initial common-assets rebuild. Future shape and texture-resolution
        // changes can then swap paths without rebuilding an open settings page.
        forEachMask(this.settings, maskSettings -> {
            // The current mask is sent last, with the one common-assets rebuild.
            if (maskSettings.textureResolution == this.settings.textureResolution
                    && maskSettings.shape == this.settings.shape) return;
            byte[] candidate = DynamicMinimapRenderer.renderShapeMask(maskSettings);
            if (candidate != null) {
                DynamicAssetPublisher.deliverShared( // Cached mask bytes: remembered hash.
                        this.ownerRef, "UI/Custom/" + maskFileFor(maskSettings), candidate);
            }
        });

        byte[] mask = DynamicMinimapRenderer.renderShapeMask(this.settings);
        if (mask != null) {
            DynamicAssetPublisher.deliverSharedWithRebuild(
                    this.ownerRef,
                    "UI/Custom/" + this.maskFile,
                    mask
            );
        }
    }

    /** Hide-the-map command, built once (immutable after creation, shared by every send). */
    private static volatile CustomUICommand[] hideCommands;

    /**
     * Hides the whole minimap on the client with one small packet (~60 bytes). Used when the
     * player leaves a world: since Update 8 the client draws server UI during world transitions,
     * so the old world's map would otherwise stay on screen. Touches no HUD state, so any thread
     * may call it. The HUD rebuilt on the next world join (show(), clear=true) is visible again.
     * Only call while the HUD is shown, so the root element exists on the client.
     */
    static void hideOnClient(PlayerRef playerRef) {
        var commands = hideCommands;
        if (commands == null) hideCommands = commands = new UICommandBuilder().set("#WayfinderMmRoot.Visible", false).getCommands();
        var handler = playerRef.getPacketHandler();
        if (handler != null) handler.writeNoCache(new CustomHud(
                KEY, 0, false, commands)); // zOrder 0: DapperMap never changes it.
    }

    /** Puts the HUD on the player's screen, replacing DapperMap's previous one. */
    public void show() {
        UICommandBuilder builder = new UICommandBuilder();
        builder.appendInline((String)null, this.buildMarkup());
        this.update(true, builder);
        this.built = true;
    }

    protected void build(UICommandBuilder builder) {
        builder.appendInline((String)null, this.buildMarkup());
    }

    /**
     * left/top are logical minimap coordinates supplied by DynamicMinimapSession; imagePixels is
     * the logical side of the terrain image, centred in the pan group (smaller than the buffer
     * for cropped player-up frames). Markers keep using buffer coordinates either way.
     */
    public void setTerrain(String assetPath, int left, int top, int imagePixels) {
        if (this.built && assetPath != null) {
            int size = Math.max(1, Math.min(this.bufferPixels, imagePixels));
            if (this.terrainShown && assetPath.equals(this.terrainPath) && size == this.terrainPixels) {
                this.pan(left, top);
                return;
            }
            this.terrainPath = assetPath;
            // Only send the pan and Visible flag when they change (a new frame usually keeps both).
            boolean panChanged = !this.terrainShown || left != this.panLeft || top != this.panTop;
            this.panLeft = left;
            this.panTop = top;
            UICommandBuilder builder = new AnchorCommandBuilder();
            builder.set("#WayfinderMmRoot #WayfinderMmClip #WayfinderMmTerrain.AssetPath", assetPath);
            if (size != this.terrainPixels) {
                // Only when switching between full and cropped images (mode or size change).
                this.terrainPixels = size;
                int inset = this.terrainInset();
                builder.setObject("#WayfinderMmRoot #WayfinderMmClip #WayfinderMmTerrain.Anchor", anchor(
                        this.displayCoordinate(inset), this.displayCoordinate(inset),
                        this.displaySize(size), this.displaySize(size)));
            }
            // Terrain and markers share one pan group: one Anchor update moves both.
            if (panChanged) this.setPanAnchor(builder, left, top);
            if (!this.terrainShown) builder.set("#WayfinderMmRoot #WayfinderMmClip #WayfinderMmTerrain.Visible", true);
            this.terrainShown = true;
            this.update(false, builder);
        }
    }

    /** Slides terrain and markers together so the player stays centred between terrain redraws. */
    public void pan(int left, int top) {
        if (this.built && this.terrainShown && (left != this.panLeft || top != this.panTop)) {
            this.panLeft = left;
            this.panTop = top;
            UICommandBuilder builder = new AnchorCommandBuilder();
            // Terrain and markers share one pan group: one Anchor update moves both.
            this.setPanAnchor(builder, left, top);
            this.update(false, builder);
        }
    }

    /** Shows another locator arrow image (each heading has its own). */
    public void setSelf(String assetPath) {
        if (this.built && assetPath != null && !assetPath.equals(this.selfPath)) {
            this.selfPath = assetPath;
            UICommandBuilder builder = new UICommandBuilder();
            builder.set("#WayfinderMmRoot #WayfinderMmSelf.AssetPath", assetPath);
            this.update(false, builder);
        }
    }

    /**
     * Publishes a pre-rendered compass frame in the same command batch as its accepted terrain,
     * so player-up rotation swaps only the frame asset without rebuilding the HUD.
     */
    public boolean acceptTerrainFrame(double angle, DynamicAssetPublisher.PreparedAsset prepared) {
        if (!this.overlayWorkAllowed() || prepared == null) return false;
        String path = this.publishPart(this.framePublications, prepared);
        if (path == null) return false;
        this.frameAngle = angle;
        if (this.overlayRenderQueued) this.overlayDirty = true;
        ++this.overlayGeneration; // Reject a delayed independent overlay at an older heading.
        this.framePath = path;
        UICommandBuilder builder = new AnchorCommandBuilder();
        boolean changed = !path.equals(this.displayedFramePath);
        if (changed) builder.set("#WayfinderMmRoot #WayfinderMmFrame.AssetPath", path);
        // N/E/S/W labels move with the ring, in the same batch as its new image.
        changed |= this.cardinalFrameShown(builder, angle);
        if (changed) this.update(false, builder);
        this.displayedFramePath = path;
        return true;
    }

    /** Turns the compass ring (player-up maps). */
    public void setFrameAngle(double angle) {
        if (this.built && Double.compare(angle, this.frameAngle) != 0) {
            this.frameAngle = angle;
            this.publishOverlayAsset(true);
        }
    }

    /**
     * Switches between the circular and square minimap presentation in-place.
     *
     * Do not tear down/recreate the CustomUIHud here: doing so while an
     * InteractiveCustomUIPage is open can corrupt that page's client-side UI tree.
     * Both mask variants are pre-published by deliverStaticAssets(), so changing
     * shape only needs to point the existing clip at the other mask and replace
     * the frame image.
     */
    public void setShape(int shape) {
        int normalized = shape == DynamicMinimapSetting.SHAPE_CIRCLE
                ? DynamicMinimapSetting.SHAPE_CIRCLE
                : DynamicMinimapSetting.SHAPE_SQUARE;

        if (this.settings.shape == normalized) {
            return;
        }

        this.settings.shape = normalized;
        this.settings.normalize();
        this.updateStaticAssetPaths();

        if (!this.built) {
            return;
        }

        // The frame is a normal dynamic AssetImage, so it can be delivered and swapped without
        // rebuilding the common UI asset registry. Published with the layout by
        // applyPendingLayout(), drawn off the world thread when not cached.
        this.overlayPublishPending = true;
        this.rebuildPositionLayout();
    }

    /**
     * Changes raster resolution without recreating the Custom HUD or rebuilding
     * common assets. All supported mask paths are registered during initial load.
     */
    public void setTextureResolution(int resolution) {
        int normalized = DapperMapUtil.clamp(resolution, DynamicMinimapSetting.RESOLUTION_MIN, DynamicMinimapSetting.RESOLUTION_MAX);
        if (this.settings.textureResolution == normalized) {
            return;
        }

        this.settings.textureResolution = normalized;
        this.settings.normalize();
        this.updateStaticAssetPaths();

        if (!this.built) {
            return;
        }

        this.publishOverlayAsset(true);
        UICommandBuilder builder = new UICommandBuilder();
        builder.set("#WayfinderMmRoot #WayfinderMmClip.MaskTexturePath", this.maskFile);
        this.update(false, builder);
    }

    /** Force the next marker update to rebind client asset paths after teleportation. */
    public void invalidateMarkerSlots() {
        for (MarkerLayer layer : this.layers) layer.forget();
    }

    /**
     * Slot coordinates and sizes are logical minimap values, converted here for display.
     * Edge icons fill their layer from index 0. In-map markers keep the element that already
     * shows the same image (see arrangeMapSlots), so only changed elements receive commands.
     */
    public void setMarkers(Slot[] slots) {
        if (!this.built) return;
        // Scratch arrays reused on every update (world thread only), cleared at the end.
        Slot[] map = this.scratchMap;
        Slot[] threat = this.scratchThreat;
        Slot[] players = this.scratchPlayers;
        Slot[] edge = this.scratchEdge;
        int mapCount = 0, threatCount = 0, playerCount = 0, edgeCount = 0;
        if (slots != null) {
            for (Slot slot : slots) {
                if (slot == null || slot.path == null) continue;
                if (slot.edgeTracked) { if (edgeCount < edge.length) edge[edgeCount++] = slot; }
                // Other players use the topmost layer while it has room.
                else if (slot.player && playerCount < players.length) players[playerCount++] = slot;
                    // Hostile/attacking creatures (and any overflow players) use the threat layer.
                else if ((slot.threat || slot.player) && threatCount < threat.length) threat[threatCount++] = slot;
                else if (mapCount < map.length) map[mapCount++] = slot;
            }
        }
        UICommandBuilder builder = new AnchorCommandBuilder();
        boolean changed = this.applyArranged(builder, this.mapLayer, map, mapCount);
        changed |= this.applyArranged(builder, this.threatLayer, threat, threatCount);
        changed |= this.applyArranged(builder, this.playerLayer, players, playerCount);
        changed |= this.applyLayer(builder, this.edgeLayer, edge, edgeCount);
        if (changed) this.update(false, builder);
        Arrays.fill(map, null);
        Arrays.fill(threat, null);
        Arrays.fill(players, null);
        Arrays.fill(edge, null);
    }

    /** Arranges an in-map layer's markers onto its existing elements, then emits the changes. */
    private boolean applyArranged(UICommandBuilder builder, MarkerLayer layer, Slot[] slots, int count) {
        Slot[] arranged = arrangeMapSlots(layer, slots, count, this.scratchPlaced, this.scratchTaken, this.scratchHashes);
        int arrangedCount = 0;
        int capacity = layer.path.length;
        for (int i = 0; i < capacity; i++) if (arranged[i] != null) arrangedCount = i + 1;
        boolean changed = this.applyLayer(builder, layer, arranged, arrangedCount);
        Arrays.fill(arranged, null);
        return changed;
    }

    private final Slot[] scratchMap = new Slot[MAP_MARKER_SLOTS];
    private final Slot[] scratchThreat = new Slot[THREAT_MARKER_SLOTS];
    private final Slot[] scratchPlayers = new Slot[PLAYER_MARKER_SLOTS];
    private final Slot[] scratchEdge = new Slot[EDGE_MARKER_SLOTS];
    private final Slot[] scratchPlaced = new Slot[MAP_MARKER_SLOTS];
    private final boolean[] scratchTaken = new boolean[MAP_MARKER_SLOTS];
    /** Path hash of each new slot (per HUD, world thread only: HUDs live on different world threads). */
    private final int[] scratchHashes = new int[MAP_MARKER_SLOTS];

    /**
     * Places in-map markers so each one reuses the HUD element already showing the same
     * image nearest to it. Creatures are listed nearest-first, so their order changes as
     * they move; without this, swapped neighbours would each need a new AssetPath (most
     * noticeable with creature icons, where every creature type has its own image).
     * Unmatched markers take the lowest free elements. At most a few 96 x 96 cheap comparisons.
     */
    private static Slot[] arrangeMapSlots(MarkerLayer layer, Slot[] slots, int count,
                                          Slot[] placed, boolean[] taken, int[] hashes) {
        Arrays.fill(placed, null);
        Arrays.fill(taken, 0, count, false);
        // String caches its hash, so this is one field read per slot.
        for (int j = 0; j < count; j++) hashes[j] = slots[j].path.hashCode();
        for (int i = 0; i < layer.active; i++) {
            String path = layer.path[i];
            if (!layer.visible[i] || path == null) continue;
            int hash = path.hashCode();
            int best = -1, bestDistance = Integer.MAX_VALUE;
            for (int j = 0; j < count; j++) {
                // An int compare rejects other images; equals only runs for a probable match.
                if (taken[j] || hashes[j] != hash || !path.equals(slots[j].path)) continue;
                int distance = Math.abs(slots[j].left - layer.left[i]) + Math.abs(slots[j].top - layer.top[i]);
                if (distance < bestDistance) { best = j; bestDistance = distance; }
            }
            if (best >= 0) { placed[i] = slots[best]; taken[best] = true; }
        }
        // Markers whose image changed (e.g. a creature's threat colour or attack pulse) take the
        // nearest element left over from the last update, so only its AssetPath changes.
        for (int j = 0; j < count; j++) {
            if (taken[j]) continue;
            int best = -1, bestDistance = Integer.MAX_VALUE;
            for (int i = 0; i < layer.active; i++) {
                if (placed[i] != null || !layer.visible[i] || layer.path[i] == null) continue;
                int distance = Math.abs(slots[j].left - layer.left[i]) + Math.abs(slots[j].top - layer.top[i]);
                if (distance < bestDistance) { best = i; bestDistance = distance; }
            }
            if (best >= 0 && bestDistance <= 2 * slots[j].size) { placed[best] = slots[j]; taken[j] = true; }
        }
        int free = 0, capacity = layer.path.length; // placed[] is sized for the largest layer.
        for (int j = 0; j < count; j++) {
            if (taken[j]) continue;
            while (free < capacity && placed[free] != null) free++;
            if (free == capacity) break;
            placed[free++] = slots[j];
        }
        return placed;
    }

    /** Emits commands for one layer's changed slots; returns true when any were added. */
    private boolean applyLayer(UICommandBuilder builder, MarkerLayer layer, Slot[] slots, int count) {
        boolean changed = false;
        for (int i = 0; i < Math.max(count, layer.active); ++i) {
            Slot slot = i < count ? slots[i] : null;
            String path = slot != null ? slot.path : null;
            boolean visible = path != null;
            int left = visible ? slot.left : 0;
            int top = visible ? slot.top : 0;
            int size = visible ? slot.size : 0;
            // Dead-band: an in-map icon that moved by only 1 logical px keeps its last sent
            // position. Error stays within 1 px while moving creatures stop generating an
            // Anchor update on almost every scan. Edge icons have their own EdgeTracker.
            if (!layer.edgeTracked && visible && layer.visible[i]
                    && size == layer.size[i] && Objects.equals(path, layer.path[i])
                    && Math.abs(left - layer.left[i]) <= MARKER_DEADBAND
                    && Math.abs(top - layer.top[i]) <= MARKER_DEADBAND) continue;
            if (Objects.equals(path, layer.path[i]) && visible == layer.visible[i] && (!visible
                    || (left == layer.left[i] && top == layer.top[i] && size == layer.size[i]))) continue;
            if (appendMarkerDelta(builder, layer, i, this.settings, this.blankPath,
                    layer.path[i], layer.visible[i], layer.left[i], layer.top[i], layer.size[i],
                    path, visible, left, top, size)) {
                layer.path[i] = path;
                layer.visible[i] = visible;
                layer.left[i] = left;
                layer.top[i] = top;
                layer.size[i] = size;
                changed = true;
            }
        }
        layer.active = count;
        return changed;
    }

    /** Moving an existing icon must not rebind its texture or visibility. */
    static boolean appendMarkerDelta(UICommandBuilder builder, MarkerLayer layer, int slot,
                                     DynamicMinimapSetting settings, String blankPath,
                                     String oldPath, boolean oldVisible, int oldLeft, int oldTop, int oldSize,
                                     String path, boolean visible, int left, int top, int size) {
        boolean imageChanged = !Objects.equals(oldPath, path);
        boolean visibilityChanged = oldVisible != visible;
        boolean anchorChanged = visible && (!oldVisible || oldLeft != left || oldTop != top || oldSize != size);
        if (anchorChanged) setAnchor(builder, layer.anchorSelectors[slot],
                settings.displayCoordinate(left), settings.displayCoordinate(top),
                settings.displaySize(size), settings.displaySize(size));
        if (imageChanged) builder.set(layer.assetSelectors[slot], visible ? path : blankPath);
        if (visibilityChanged) builder.set(layer.visibleSelectors[slot], visible);
        return anchorChanged || imageChanged || visibilityChanged;
    }

    /** Applies new colours: redraws the frame, rebuilds the labels and re-sends the markers. */
    public void setColours(DynamicMinimapColours colours) {
        this.settings.colours = colours;
        if (this.built) {
            this.overlayRevision++;
            this.overlayPublishPending = true;
            this.rebuildPositionLayout();
            this.invalidateMarkerSlots();
        }
    }

    /**
     * Shows or hides the compass ring's N/E/S/W letters, small edge dashes and large cardinal
     * dashes. The ring image is redrawn and the layout rebuilt once (the letters are labels).
     */
    public void setCompassMarkings(boolean letters, boolean edgeDashes, boolean cardinalDashes, int letterSize) {
        if (this.settings.showCompassLetters == letters && this.settings.showCompassDashes == edgeDashes
                && this.settings.showCardinalDashes == cardinalDashes && this.settings.fontCompass == letterSize) return;
        this.settings.showCompassLetters = letters;
        this.settings.showCompassDashes = edgeDashes;
        this.settings.showCardinalDashes = cardinalDashes;
        this.settings.fontCompass = letterSize; // Font Size: Compass Letters (the ring's badges grow too).
        if (this.built) {
            this.overlayRevision++;
            this.overlayPublishPending = true;
            this.rebuildPositionLayout();
        }
    }

    /** Shows or hides the whole Info Panel. */
    public void setInfoPanelEnabled(boolean enabled) {
        if (this.settings.infoPanelEnabled == enabled) return;
        this.settings.infoPanelEnabled = enabled;
        if (this.built) {
            this.overlayPublishPending = true;
            this.rebuildPositionLayout();
        }
    }

    /**
     * Updates which optional information components are present in the readout. The readout subtree
     * is rebuilt only when visibility actually changes, so disabled rows disappear and the remaining
     * rows reclaim their space.
     */
    public void setInfoVisibility(boolean showCoordinates, boolean showCompass, boolean showClock, boolean showBiome,
                                  boolean showLocalTime) {
        if (this.settings.showCoordinates == showCoordinates
                && this.settings.showCompass == showCompass
                && this.settings.showClock == showClock
                && this.settings.showBiome == showBiome
                && this.settings.showLocalTime == showLocalTime) {
            return;
        }

        this.settings.showCoordinates = showCoordinates;
        this.settings.showCompass = showCompass;
        this.settings.showClock = showClock;
        this.settings.showBiome = showBiome;
        this.settings.showLocalTime = showLocalTime;

        if (this.built) {
            this.overlayPublishPending = true;
            this.rebuildPositionLayout();
        }
    }

    /**
     * Font Size for the Info Panel title, headings and values. The panel grows or shrinks with
     * its text, so its image is redrawn and the layout rebuilt once (only when a size changed).
     */
    public void setPanelFontSizes(int title, int headings, int values) {
        if (this.settings.fontTitle == title && this.settings.fontHeadings == headings && this.settings.fontValues == values) return;
        this.settings.fontTitle = title;
        this.settings.fontHeadings = headings;
        this.settings.fontValues = values;
        if (this.built) {
            this.overlayPublishPending = true;
            this.rebuildPositionLayout();
        }
    }

    /** Marker Size: Your Arrow. The locator is resized by one layout rebuild (its image is unchanged). */
    public void setArrowSize(int percent) {
        if (this.settings.markerArrow == percent) return;
        this.settings.markerArrow = percent;
        this.selfSize = this.settings.selfArrowSize(this.logicalUiSize);
        if (this.built) this.rebuildPositionLayout();
    }

    /** Aligns the Info Panel text left, centre or right. */
    public void setInfoTextAlignment(int alignment) {
        int normalized = DapperMapUtil.clamp(alignment, DynamicMinimapSetting.INFO_ALIGN_LEFT, DynamicMinimapSetting.INFO_ALIGN_RIGHT);

        if (this.settings.infoPanelTextAlignment == normalized) return;
        this.settings.infoPanelTextAlignment = normalized;
        if (this.built) {
            // Brand, headings and values are all native labels; the panel image is
            // unaffected by alignment, so only the layout markup is rebuilt.
            this.rebuildPositionLayout();
        }
    }

    /** Text selectors of the readout values, indexed like the rows (coordinates, bearing, time, region, local time). */
    private static final String[] READOUT_TEXT = {"#WayfinderMmRoot #WayfinderMmReadout0.Text",
            "#WayfinderMmRoot #WayfinderMmReadout1.Text", "#WayfinderMmRoot #WayfinderMmReadout2.Text",
            "#WayfinderMmRoot #WayfinderMmReadout3.Text", "#WayfinderMmRoot #WayfinderMmReadout4.Text"};

    /** Updates the readout values; only changed ones whose label is on the client are sent. */
    public void setStatus(String coords, String compass, String clock, String biome, String localTime) {
        String[] values = {coords, compass, clock, biome, localTime};
        String[] current = {this.coordsText, this.compassText, this.clockText, this.biomeText, this.localTimeText};
        UICommandBuilder builder = null;
        for (int row = 0; row < READOUT_TEXT.length; row++) {
            if (values[row] == null || values[row].equals(current[row])) continue;
            current[row] = values[row];
            if (this.built && (this.shownReadouts & (1 << row)) != 0) {
                if (builder == null) builder = new UICommandBuilder();
                builder.set(READOUT_TEXT[row], values[row]);
            }
        }
        this.coordsText = current[0];
        this.compassText = current[1];
        this.clockText = current[2];
        this.biomeText = current[3];
        this.localTimeText = current[4];
        if (builder != null) this.update(false, builder);
    }

    /**
     * New headings and compass letters (the game language changed). They live in the layout
     * markup, so one layout rebuild sends them; nothing else is redrawn. World thread.
     */
    public void setText(DynamicMinimapRenderer.HudText text) {
        if (text == null || (Arrays.equals(text.headings(), this.text.headings())
                && Arrays.equals(text.cardinals(), this.text.cardinals()))) return;
        this.text = text;
        this.rebuildPositionLayout();
    }

    /** Invalidate detached HUD work without sending updates to a previous world. */
    public void detach() {
        this.pendingCommands.clear();
        this.built = false;
        this.overlayGeneration++;
        this.overlayDirty = false;
    }

    /** Takes the HUD off the player's screen and forgets what it showed. */
    public void removeFromClient() {
        if (this.built) {
            UICommandBuilder builder = new UICommandBuilder();
            builder.remove("#WayfinderMmRoot");
            this.update(false, builder);
            this.built = false;
            this.cardinalLabelsInMarkup = false; // Removed with the root.
            this.overlayGeneration++;
            this.overlayDirty = false;
            this.terrainShown = false;

            this.invalidateMarkerSlots();
            for (MarkerLayer layer : this.layers) layer.active = 0;
        }
    }

    /**
     * Moves the complete minimap widget and/or relocates the information panel.
     * The Custom HUD root remains mounted; only the positioning subtree is
     * replaced, matching the flicker-free strategy used elsewhere.
     */
    public void setLayoutPosition(
            int xPercent,
            int yPercent,
            int panelPosition
    ) {
        int x = DapperMapUtil.clamp(xPercent, DynamicMinimapSetting.POSITION_MIN, DynamicMinimapSetting.POSITION_MAX);
        int y = DapperMapUtil.clamp(yPercent, DynamicMinimapSetting.POSITION_MIN, DynamicMinimapSetting.POSITION_MAX);
        int panel = DapperMapUtil.clamp(panelPosition, DynamicMinimapSetting.INFO_BELOW, DynamicMinimapSetting.INFO_RIGHT);
        if (x == this.settings.hudPositionX && y == this.settings.hudPositionY
                && panel == this.settings.infoPanelPosition) return;

        boolean panelMoved = panel != this.settings.infoPanelPosition;
        this.settings.hudPositionX = x;
        this.settings.hudPositionY = y;
        this.settings.infoPanelPosition = panel;

        if (this.built) {
            if (panelMoved) this.overlayPublishPending = true; // The overlay depends on the panel side, not X/Y.
            this.rebuildPositionLayout();
        }
    }

    /**
     * Changes the logical minimap size without recreating the CustomUIHud root.
     *
     * Size affects map/world coordinate space and buffer dimensions, so the
     * map subtree is replaced atomically while the root HUD remains mounted.
     * Static mask/frame assets are reused at every size. Terrain is intentionally
     * reset to blank until
     * the session delivers a freshly rendered buffer for the new logical size.
     */
    public void setMapSize(int newSize) {
        int normalized = DapperMapUtil.clamp(newSize, DynamicMinimapSetting.SIZE_MIN, DynamicMinimapSetting.SIZE_MAX);
        if (normalized == this.logicalUiSize) {
            return;
        }

        this.settings.sizePixels = normalized;
        this.settings.normalize();

        this.logicalUiSize = this.settings.sizePixels;
        this.bufferPixels = DynamicMinimapRenderer.bufferPixels(this.settings);
        this.terrainPixels = this.bufferPixels; // Blank until the next terrain sets its size.
        this.selfSize = this.settings.selfArrowSize(this.logicalUiSize);

        // Frame and mask are reused across logical map sizes. Only terrain and
        // layout geometry depend on size at runtime.
        this.panLeft = 0;
        this.panTop = 0;
        this.terrainPath = this.blankPath;
        this.terrainShown = false;
        this.updateStaticAssetPaths();

        if (!this.built) {
            return;
        }

        this.overlayPublishPending = true;
        this.rebuildPositionLayout();
    }

    /**
     * Applies a presentation-scale change to the existing HUD tree.
     *
     * This intentionally avoids removeFromClient(), appendInline(), update(true),
     * and static-asset rebuilds. World/map coordinates remain logical and are
     * converted only when Anchor values are emitted.
     */
    public void setInterfaceScale(int percent) {
        int normalized = DapperMapUtil.clamp(percent, DynamicMinimapSetting.SCALE_MIN, DynamicMinimapSetting.SCALE_MAX);
        if (normalized == this.settings.interfaceScalePercent) {
            return;
        }

        // Marker deltas and rebuilt markup both read this presentation scale.
        this.settings.interfaceScalePercent = normalized;

        if (this.built) {
            this.rebuildPositionLayout();
        }
    }

    /**
     * The complete HUD in Hytale's CustomUI text format, sent once by {@link #show}. One invalid
     * property stops the client loading it: only use property values that already work elsewhere.
     */
    private String buildMarkup() {
        StringBuilder out = new StringBuilder(6200);
        out.append("Group #WayfinderMmRoot { ")
                .append("Anchor: (Full: 0); ")
                .append("Padding: (Full: ").append(this.displaySize(HUD_MARGIN)).append("); ")
                .append("LayoutMode: Full; ");

        out.append(this.buildPositionLayoutMarkup());
        out.append("}");
        return out.toString();
    }

    /**
     * Creates a resolution-independent positioning layout.
     *
     * The fixed-size widget consumes its own width/height. Flex spacers divide
     * only the remaining screen space, so X/Y percentages naturally describe
     * the widget's position while keeping it fully on screen.
     */
    private String buildPositionLayoutMarkup() {
        int widgetWidth = this.widgetWidth();
        int widgetHeight = this.widgetHeight();

        StringBuilder out = new StringBuilder(5600);
        out.append("Group #WayfinderMmPositionLayout { Anchor: (Full: 0); LayoutMode: Top; ");

        if (this.settings.hudPositionY > 0) {
            out.append("Group #WayfinderMmTopSpacer { FlexWeight: ")
                    .append(this.settings.hudPositionY)
                    .append("; } ");
        }

        out.append("Group #WayfinderMmPositionRow { Anchor: (Height: ")
                .append(widgetHeight)
                .append("); LayoutMode: Left; ");

        if (this.settings.hudPositionX > 0) {
            out.append("Group #WayfinderMmLeftSpacer { FlexWeight: ")
                    .append(this.settings.hudPositionX)
                    .append("; } ");
        }

        out.append("Group #WayfinderMmWidget { Anchor: (Width: ")
                .append(widgetWidth)
                .append(", Height: ").append(widgetHeight)
                .append("); LayoutMode: Full; ");

        out.append(this.buildMapMarkup());
        // Bezel first, then the compass ring over it (UI elements draw in markup order).
        out.append("AssetImage #WayfinderMmBezel { Anchor: (Left: ").append(this.mapOriginX())
                .append(", Top: ").append(this.mapOriginY()).append(", Width: ").append(this.displaySize(this.logicalUiSize))
                .append(", Height: ").append(this.displaySize(this.logicalUiSize)).append("); AssetPath: \"")
                .append(this.displayedBezelPath != null ? this.displayedBezelPath : this.bezelPath)
                .append("\"; Visible: true; } ");
        out.append("AssetImage #WayfinderMmFrame { Anchor: (Left: ").append(this.mapOriginX())
                .append(", Top: ").append(this.mapOriginY()).append(", Width: ").append(this.displaySize(this.logicalUiSize))
                .append(", Height: ").append(this.displaySize(this.logicalUiSize)).append("); AssetPath: \"")
                .append(this.displayedFramePath != null ? this.displayedFramePath : this.framePath)
                .append("\"; Visible: true; } ");
        this.appendCardinalLabels(out); // Over the ring's badges, under edge markers and the locator.
        this.appendEdgeLayer(out);
        // Locator goes after the frame and edge-marker layer: UI elements draw in markup
        // order, so this keeps it above any marker at the player's position.
        this.appendSelf(out);
        // Rebuilds use the image the client already has. overlayPath/framePath may already name
        // a newer image that is still being rendered; pointing at it showed the missing-image
        // cross until something else re-sent the overlay (e.g. reset to defaults, then a teleport).
        out.append("AssetImage #WayfinderMmOverlay { Anchor: (Full: 0); AssetPath: \"")
                .append(this.displayedOverlayPath != null ? this.displayedOverlayPath : this.overlayPath)
                .append("\"; Visible: true; } ");
        this.appendReadoutLabels(out);
        out.append("} ");

        if (this.settings.hudPositionX < DynamicMinimapSetting.POSITION_MAX) {
            out.append("Group #WayfinderMmRightSpacer { FlexWeight: ")
                    .append(DynamicMinimapSetting.POSITION_MAX - this.settings.hudPositionX)
                    .append("; } ");
        }

        out.append("} ");

        if (this.settings.hudPositionY < DynamicMinimapSetting.POSITION_MAX) {
            out.append("Group #WayfinderMmBottomSpacer { FlexWeight: ")
                    .append(DynamicMinimapSetting.POSITION_MAX - this.settings.hudPositionY)
                    .append("; } ");
        }

        out.append("} ");
        return out.toString();
    }

    /**
     * Bit i set: label #WayfinderMmReadout{i} is in the markup the client has. setStatus only
     * updates these, since a settings toggle can change before its layout rebuild is sent.
     */
    private int shownReadouts;

    /** Adds the Info Panel's title, headings and values as native game labels. */
    private void appendReadoutLabels(StringBuilder out) {
        this.shownReadouts = 0;
        String[] values = {this.coordsText, this.compassText, this.clockText, this.biomeText, this.localTimeText};
        String alignment = DapperMapUtil.alignmentName(this.settings.infoPanelTextAlignment);
        // Brand, then per shown row a heading (static text, only sent with layout rebuilds) and its
        // value (updated by setStatus with Text sets only). The boxes are shared with the preview.
        for (DynamicMinimapRenderer.PanelLabel label : this.layout().panelLabels(this.settings)) {
            int row = label.row();
            String id, text;
            DynamicMinimapColours.Key colour;
            if (row < 0) { id = "WayfinderMmBrand"; text = "DapperMap"; colour = BRAND_TEXT; }
            else if (!label.value()) { id = "WayfinderMmHeading" + row; text = this.text.headings()[row]; colour = INFO_HEADERS; }
            else {
                id = "WayfinderMmReadout" + row;
                text = values[row];
                colour = DynamicMinimapRenderer.READOUT_COLOURS[row];
                this.shownReadouts |= 1 << row;
            }
            this.appendPanelLabel(out, id, text, label.x(), label.width(), label.y(), label.y() + label.height(),
                    label.fontSize(), (float) label.letterSpacing(), label.bold(), this.settings.colours.hex(colour), alignment);
        }
    }

    /**
     * N/E/S/W as native labels (Hytale's font) over the compass ring's badges, placed for the
     * heading of the frame the client shows. Player-up turns move them with Anchor sets only.
     */
    private void appendCardinalLabels(StringBuilder out) {
        this.cardinalLabelsInMarkup = this.settings.showCompassLetters;
        this.cardinalBucketShown = -1;
        if (!this.cardinalLabelsInMarkup) return;
        double angle = this.displayedFrameAngle;
        this.cardinalBucketShown = DynamicMinimapRenderer.rotationBucket(angle);
        int font = this.displaySize((int)Math.round(DynamicMinimapRenderer.CARDINAL_FONT_SIZE * this.settings.compassLetterScale()
                * this.logicalUiSize / (double)DynamicMinimapRenderer.STATIC_ASSET_LOGICAL_SIZE));
        String colour = this.settings.colours.hex(CARDINAL_TEXT);
        for (int i = 0; i < 4; i++) {
            int[] box = this.cardinalBox(i, angle); // Already in display units.
            String letter = this.text.cardinals()[i];
            DapperMapUtil.appendLabel(out, "WayfinderMmCardinal" + i, box[0], box[1], box[2], box[2], letter,
                    Math.max(1, (int)Math.round(font * DynamicMinimapRenderer.HudText.cardinalFontScale(letter))),
                    colour, true, 0.0D, "Center");
        }
    }

    /** Display-space {left, top, side} of cardinal label {@code index} at a frame heading. */
    private int[] cardinalBox(int index, double angle) {
        boolean dashes = this.settings.showCardinalDashes;
        double scale = this.settings.compassLetterScale();
        double[] centre = DynamicMinimapRenderer.cardinalLetterCentre(index, angle, this.settings.isCircle(), dashes, scale);
        int side = (int)Math.round(DynamicMinimapRenderer.CARDINAL_BADGE_SIZE * scale * this.logicalUiSize
                / (double)DynamicMinimapRenderer.STATIC_ASSET_LOGICAL_SIZE);
        int left = (int)Math.round(centre[0] * this.logicalUiSize - side / 2.0D);
        int top = (int)Math.round(centre[1] * this.logicalUiSize - side / 2.0D);
        return new int[]{this.mapOriginX() + this.displayCoordinate(left),
                this.mapOriginY() + this.displayCoordinate(top), this.displaySize(side)};
    }

    /**
     * Records the heading of the compass frame now shown and, when the labels are on the client
     * and the heading bucket changed, adds their four Anchor sets to {@code builder}. Returns
     * true when anything was added. North-up maps never change bucket, so they never send any.
     */
    private boolean cardinalFrameShown(UICommandBuilder builder, double angle) {
        this.displayedFrameAngle = angle;
        if (builder == null || !this.built || !this.cardinalLabelsInMarkup) return false;
        int bucket = DynamicMinimapRenderer.rotationBucket(angle);
        if (bucket == this.cardinalBucketShown) return false;
        this.cardinalBucketShown = bucket;
        for (int i = 0; i < 4; i++) {
            int[] box = this.cardinalBox(i, angle);
            setAnchor(builder, "#WayfinderMmRoot #WayfinderMmCardinal" + i + ".Anchor", box[0], box[1], box[2], box[2]);
        }
        return true;
    }

    /**
     * Appends one static native label to the info panel (brand or heading). Logical
     * coordinates are converted to display space; letter spacing scales with the UI.
     */
    private void appendPanelLabel(StringBuilder out, String id, String text, int left, int width,
                                  int top, int bottom, int fontSize, float letterSpacing, boolean bold,
                                  String colourHex, String alignment) {
        // Letter spacing scales with the UI, rounded to 0.1 (tenths, so double and float print alike).
        int tenths = Math.round(letterSpacing * this.settings.interfaceScalePercent / 10.0F);
        DapperMapUtil.appendLabel(out, id, this.displayCoordinate(left), this.displayCoordinate(top),
                this.displaySize(width), this.displayCoordinate(bottom) - this.displayCoordinate(top),
                text, this.displaySize(fontSize), colourHex, bold, tenths / 10.0D, alignment);
    }

    /** Builds the map subtree at the origin determined by the selected information-panel side. */
    private String buildMapMarkup() {
        int displayUiSize = this.displaySize(this.logicalUiSize);
        int displayBuffer = this.displaySize(this.bufferPixels);
        int mapLeft = this.mapOriginX();
        int mapTop = this.mapOriginY();
        StringBuilder out = new StringBuilder(3200);
        out.append("Group #WayfinderMmClip { ")
                .append("Anchor: (Left: ").append(mapLeft)
                .append(", Top: ").append(mapTop)
                .append(", Width: ").append(displayUiSize)
                .append(", Height: ").append(displayUiSize).append("); ")
                .append("MaskTexturePath: \"").append(this.maskFile).append("\"; ")
                .append("Background: ").append("#0B0D18").append("(0.94); ");

        // Pan group: terrain and in-map markers move together with a single Anchor update.
        out.append("Group #WayfinderMmPan { ")
                .append("Anchor: (Left: ").append(this.displayCoordinate(this.panLeft))
                .append(", Top: ").append(this.displayCoordinate(this.panTop))
                .append(", Width: ").append(displayBuffer)
                .append(", Height: ").append(displayBuffer).append("); ");

        int terrainInset = this.displayCoordinate(this.terrainInset());
        int displayTerrain = this.displaySize(this.terrainPixels);
        out.append("AssetImage #WayfinderMmTerrain { ")
                .append("Anchor: (Left: ").append(terrainInset).append(", Top: ").append(terrainInset)
                .append(", Width: ").append(displayTerrain)
                .append(", Height: ").append(displayTerrain)
                .append("); AssetPath: \"").append(this.terrainPath)
                .append("\"; Visible: ").append(this.terrainShown).append("; } ");

        out.append("Group #WayfinderMmMarkers { ")
                .append("Anchor: (Left: 0, Top: 0, Width: ").append(displayBuffer)
                .append(", Height: ").append(displayBuffer).append("); ");

        appendMarkerLayer(out, this.mapLayer);
        appendMarkerLayer(out, this.threatLayer); // After the map layer: hostiles draw on top.
        appendMarkerLayer(out, this.playerLayer); // Last: other players draw above every creature.
        out.append("} "); // Markers
        out.append("} "); // Pan
        out.append("} "); // Clip

        return out.toString();
    }

    /** Player locator, centred on the map; emitted last among map layers so it draws on top. */
    private void appendSelf(StringBuilder out) {
        int selfInset = this.displayCoordinate((this.logicalUiSize - this.selfSize) / 2);
        int displaySelfSize = this.displaySize(this.selfSize);
        out.append("AssetImage #WayfinderMmSelf { Anchor: (Left: ")
                .append(this.mapOriginX() + selfInset)
                .append(", Top: ").append(this.mapOriginY() + selfInset)
                .append(", Width: ").append(displaySelfSize)
                .append(", Height: ").append(displaySelfSize)
                .append("); AssetPath: \"").append(this.selfPath)
                .append("\"; Visible: true; } ");
    }

    /** Edge icons sit above the bezel and outside the terrain aperture mask. */
    private void appendEdgeLayer(StringBuilder out) {
        int mapLeft = this.mapOriginX(), mapTop = this.mapOriginY();
        int displayUiSize = this.displaySize(this.logicalUiSize);
        out.append("Group #WayfinderMmEdges { Anchor: (Left: ").append(mapLeft)
                .append(", Top: ").append(mapTop).append(", Width: ").append(displayUiSize)
                .append(", Height: ").append(displayUiSize).append("); ");
        appendMarkerLayer(out, this.edgeLayer);
        out.append("} ");
    }

    /** Emits every element of a layer, restoring the currently shown icons on rebuilds. */
    private void appendMarkerLayer(StringBuilder out, MarkerLayer layer) {
        for (int i = 0; i < layer.path.length; ++i) {
            boolean visible = layer.visible[i] && layer.path[i] != null;
            out.append("AssetImage #").append(layer.elementPrefix).append(i)
                    .append(" { Anchor: (Left: ").append(visible ? this.displayCoordinate(layer.left[i]) : 0)
                    .append(", Top: ").append(visible ? this.displayCoordinate(layer.top[i]) : 0)
                    .append(", Width: ").append(visible ? this.displaySize(layer.size[i]) : 0)
                    .append(", Height: ").append(visible ? this.displaySize(layer.size[i]) : 0)
                    .append("); AssetPath: ").append('"').append(visible ? layer.path[i] : this.blankPath)
                    .append('"').append("; Visible: ").append(visible).append("; } ");
        }
    }

    /**
     * Static visual assets are intentionally independent of logical map size.
     *
     * Hytale stretches the mask/frame AssetImage to the current UI Anchor, so a
     * circle/square mask and nautical frame can be reused at every map size.
     * This avoids introducing a new mask resource during live map-size changes.
     */
    private void updateStaticAssetPaths() {
        String shape = this.settings.isCircle() ? "circle" : "square";
        // The clip mask depends only on shape and texture resolution.
        this.maskFile = maskFileFor(this.settings);
        this.overlayPath = "UI/DapperMap/overlay-" + this.slug + "-" + shape
                + "-r" + this.settings.textureResolution
                + "-p" + this.settings.infoPanelPosition
                + "-s" + this.logicalUiSize
                + "-h" + this.readoutHeight()
                + this.panelWidthTag() // Font Size can change the panel's width alone.
                + "-" + this.settings.colours.frameKey()
                + this.settings.colours.hex(PANEL).substring(1)
                + "-m" + this.settings.compassMarkings()
                + "-v" + (this.overlayRevision & 15) + ".png";
        this.framePath = this.overlayPath.replace("-v", "-frame-v");
        this.bezelPath = this.overlayPath.replace("-v", "-bezel-v");
    }

    /** "-w<width>" for a panel resized by Font Size; empty at the standard width (paths as in 3.2.0). */
    private String panelWidthTag() {
        int width = this.layout().panelWidth();
        return width == 0 || width == DynamicMinimapRenderer.HudLayout.PANEL_WIDTH ? "" : "-w" + width;
    }

    private void publishOverlayAsset(boolean updateClient) {
        this.publishOverlayAsset(updateClient, false);
    }

    /** An off-thread render of overlay parts that weren't cached is queued or running. */
    private volatile boolean overlayPrepareQueued;
    /** Off-thread overlay renders in a row that produced nothing (busy-pool refusals don't count). */
    private volatile int overlayPrepareFailures;
    /** After this many failures the layout change goes ahead with the images already on screen. */
    private static final int OVERLAY_PREPARE_ATTEMPTS = 2;
    /** Which layout a set of overlay parts was drawn for (the settings part matches INITIAL_OVERLAYS). */
    private record OverlayLayoutKey(InitialOverlayKey settings, boolean initial, int mapSize,
                                    int panelHeight, int gap, double angle) { }
    private record PreparedOverlay(OverlayLayoutKey key, DynamicMinimapRenderer.NativeHudParts parts) { }
    /**
     * Parts the render pool drew for a pending layout, handed straight to the next publish so a
     * shared-cache eviction in between can't cause another miss. Used once, then cleared.
     */
    private volatile PreparedOverlay preparedOverlay;

    /**
     * Publishes the overlay, compass ring and bezel for the current layout. Returns false when
     * their images weren't cached: they are then drawn on the render pool and the caller retries
     * on a later tick (applyPendingLayout keeps the layout change pending until then).
     * {@code allowInlineRender} draws a miss immediately instead (only before the HUD is shown).
     * A HUD on screen never draws here, however busy the render pool is: keeping the old overlay a
     * little longer is better than holding up the whole world for 25-80 ms.
     */
    private boolean publishOverlayAsset(boolean updateClient, boolean allowInlineRender) {
        if (updateClient && this.built) {
            this.overlayDirty = true;
            this.queueOverlayRender();
            return true;
        }

        // Structural changes need a valid asset before the HUD subtree is rebuilt.
        // Invalidate any older in-flight status image before publishing the layout.
        this.overlayGeneration++;
        this.overlayDirty = false;
        this.updateStaticAssetPaths();
        boolean initial = this.frameAngle == 0.0D
                && INITIAL_COORDS.equals(this.coordsText) && INITIAL_COMPASS.equals(this.compassText)
                && INITIAL_CLOCK.equals(this.clockText) && INITIAL_BIOME.equals(this.biomeText);
        var key = new OverlayLayoutKey(initialOverlayKey(this.settings), initial, this.logicalUiSize,
                this.readoutHeight(), this.readoutGap(), this.frameAngle);
        var handed = this.preparedOverlay;
        this.preparedOverlay = null;
        var overlay = handed != null && handed.key().equals(key) ? handed.parts()
                : initial
                ? (allowInlineRender ? initialOverlay(this.settings) : INITIAL_OVERLAYS.get(key.settings()))
                : allowInlineRender ? DynamicMinimapRenderer.renderNativeHudParts(this.settings, this.logicalUiSize, this.frameAngle)
                : DynamicMinimapRenderer.cachedNativeHudParts(this.settings, this.logicalUiSize, this.frameAngle);
        if (overlay == null) {
            if (allowInlineRender) return true; // An inline failure is not retried.
            if (this.overlayPrepareFailures >= OVERLAY_PREPARE_ATTEMPTS) {
                // It can't be drawn: let the layout change land rather than wait for ever.
                this.overlayPrepareFailures = 0;
                return true;
            }
            this.queueOverlayPrepare(key); // A busy pool is simply retried next tick.
            return false;
        }
        this.overlayPrepareFailures = 0;
        var readout = DynamicAssetPublisher.prepareShared(this.overlayPath, overlay.readout());
        var frame = DynamicAssetPublisher.prepareShared(this.framePath, overlay.frame());
        var bezel = DynamicAssetPublisher.prepareShared(this.bezelPath, overlay.bezel());
        String readoutPath = publishPart(this.overlayPublications, readout);
        String publishedFrame = publishPart(this.framePublications, frame);
        // The same bezel content is never re-sent (publishPart matches it by hash).
        String publishedBezel = publishPart(this.bezelPublications, bezel);
        if (readoutPath != null) this.displayedOverlayPath = this.overlayPath = readoutPath;
        if (publishedFrame != null) {
            this.displayedFramePath = this.framePath = publishedFrame;
            // Labels follow this frame: placed by the layout rebuild that normally follows, or
            // moved here when none is due (the sets are flushed before any later rebuild).
            UICommandBuilder labels = new AnchorCommandBuilder();
            if (this.cardinalFrameShown(this.layoutRebuildPending ? null : labels, this.frameAngle))
                this.update(false, labels);
        }
        if (publishedBezel != null) this.displayedBezelPath = this.bezelPath = publishedBezel;
        return true;
    }

    /** Draws this layout's overlay parts on the render pool (one job at a time) for the next publish. */
    private void queueOverlayPrepare(OverlayLayoutKey key) {
        if (this.overlayPrepareQueued) return;
        this.overlayPrepareQueued = true;
        DynamicMinimapSetting snapshot = this.settings.copy();
        if (!DynamicMinimapSession.renderAsync(() -> {
            boolean drawn = false;
            try {
                var parts = key.initial() ? initialOverlay(snapshot)
                        : DynamicMinimapRenderer.renderNativeHudParts(snapshot, key.mapSize(), key.angle());
                if (parts != null) {
                    // Hash the parts here, so publishOverlayAsset's prepareShared finds them remembered
                    // instead of running SHA-256 on the world thread.
                    rememberParts(parts);
                    this.preparedOverlay = new PreparedOverlay(key, parts);
                    drawn = true;
                }
            } finally {
                // Nothing drawn, or an exception. One job runs at a time, so nothing else adds to this.
                if (!drawn) this.overlayPrepareFailures++;
                this.overlayPrepareQueued = false; // The next tick's applyPendingLayout publishes it.
            }
        })) this.overlayPrepareQueued = false; // Render pool busy: retried on a later tick.
    }

    /** Sends one overlay image if the client doesn't have it yet; returns its path, or null. */
    private String publishPart(DynamicAssetPublisher.ImagePublicationCache publications,
                               DynamicAssetPublisher.PreparedAsset prepared) {
        if (prepared == null) return null;
        String path = publications.publish(this.ownerRef, prepared);
        // Every caller shows the returned path in the same world task.
        if (path != null) publications.shown(path);
        return path;
    }

    /** Render frame changes outside the world tick; native readouts use text deltas. */
    private void queueOverlayRender() {
        if (!this.overlayDirty || this.overlayRenderQueued || !this.built || !this.renderingAllowed.getAsBoolean()) return;
        long now = System.currentTimeMillis();
        if (now - this.lastOverlaySubmitMs < this.settings.overlayIntervalMs()) return;
        this.overlayDirty = false;
        this.overlayRenderQueued = true;
        this.overlayRevision++;
        this.updateStaticAssetPaths();
        String path = this.overlayPath;
        String framePath = this.framePath;
        String bezelPath = this.bezelPath;
        long generation = ++this.overlayGeneration;
        DynamicMinimapSetting snapshot = this.settings.copy();
        int mapSize = this.logicalUiSize;
        double angle = this.frameAngle;
        if (!DynamicMinimapSession.renderAsync(() -> {
            try {
                if (!this.overlayWorkAllowed()) return;
                var image = DynamicMinimapRenderer.renderNativeHudParts(snapshot, mapSize, angle);
                var prepared = image == null ? null : DynamicAssetPublisher.prepareShared(path, image.readout());
                var preparedFrame = image == null ? null : DynamicAssetPublisher.prepareShared(framePath, image.frame());
                var preparedBezel = image == null ? null : DynamicAssetPublisher.prepareShared(bezelPath, image.bezel());
                if (!this.overlayWorkAllowed()) return;
                this.worldExecute.accept(() -> {
                    this.overlayRenderQueued = false;
                    if (!this.overlayWorkAllowed()) return;
                    // A newer change superseded this render: render again rather than stay stale.
                    if (generation != this.overlayGeneration) this.overlayDirty = true;
                    if (generation == this.overlayGeneration && prepared != null) {
                        String publishedPath = this.publishPart(this.overlayPublications, prepared);
                        String publishedFrame = this.publishPart(this.framePublications, preparedFrame);
                        String publishedBezel = this.publishPart(this.bezelPublications, preparedBezel);
                        UICommandBuilder builder = new AnchorCommandBuilder();
                        // Each published part is shown (AssetPath swapped only when it changed).
                        boolean changed = false;
                        if (publishedBezel != null) {
                            this.bezelPath = publishedBezel;
                            changed |= swapPart(builder, "#WayfinderMmRoot #WayfinderMmBezel.AssetPath", publishedBezel, this.displayedBezelPath);
                            this.displayedBezelPath = publishedBezel;
                        }
                        if (publishedPath != null) {
                            this.overlayPath = publishedPath;
                            changed |= swapPart(builder, "#WayfinderMmRoot #WayfinderMmOverlay.AssetPath", publishedPath, this.displayedOverlayPath);
                            this.displayedOverlayPath = publishedPath;
                        }
                        if (publishedFrame != null) {
                            this.framePath = publishedFrame;
                            changed |= swapPart(builder, "#WayfinderMmRoot #WayfinderMmFrame.AssetPath", publishedFrame, this.displayedFramePath);
                            this.displayedFramePath = publishedFrame;
                            changed |= this.cardinalFrameShown(builder, angle); // Labels follow the ring.
                        }
                        if (changed) this.update(false, builder);
                    }
                    // The normal tick admits the next dirty overlay after this callback exits.
                });
            } catch (RuntimeException failure) {
                this.overlayDirty = true;
                this.overlayRenderQueued = false;
                if (!DapperMapUtil.isStoppedWorld(failure)) throw failure;
            }
        })) {
            this.overlayRenderQueued = false;
            this.overlayDirty = true;
        } else {
            this.lastOverlaySubmitMs = now;
        }
    }

    /** Adds an AssetPath Set when {@code published} differs from what the client shows; true when added. */
    private static boolean swapPart(UICommandBuilder builder, String selector, String published, String displayed) {
        if (published.equals(displayed)) return false;
        builder.set(selector, published);
        return true;
    }

    /** False when the HUD is gone or off; the overlay is then marked to be redrawn later. */
    private boolean overlayWorkAllowed() {
        if (this.built && this.renderingAllowed.getAsBoolean()) return true;
        this.overlayDirty = this.built;
        this.overlayRenderQueued = false;
        return false;
    }

    /** The file name of the clip mask for a shape and resolution. */
    private String maskFileFor(DynamicMinimapSetting maskSettings) {
        String shape = maskSettings.isCircle() ? "circle" : "square";
        return "DapperMap-" + this.slug + "-" + shape
                + "-r" + maskSettings.textureResolution + "-mask.png";
    }

    /** Logical offset of the terrain image inside the pan group (0 for a full buffer). */
    private int terrainInset() {
        return (this.bufferPixels - this.terrainPixels) / 2;
    }

    /** This HUD's map and panel layout (logical units; see DynamicMinimapRenderer.HudLayout). */
    private DynamicMinimapRenderer.HudLayout layout() {
        return DynamicMinimapRenderer.HudLayout.of(this.settings, this.logicalUiSize);
    }

    /** Info panel height (0 when hidden). */
    private int readoutHeight() { return this.layout().panelHeight(); }

    /** Overlay publish requested by a layout setter; applied once by applyPendingLayout(). */
    private boolean overlayPublishPending;
    /** Layout rebuild requested; applied once by applyPendingLayout() (world thread only). */
    private boolean layoutRebuildPending;

    /** Marks the position layout for one rebuild; several setting changes in one tick share it. */
    private void rebuildPositionLayout() {
        if (this.built) this.layoutRebuildPending = true;
    }

    /**
     * Applies queued layout work once: the overlay is published first, then the layout that
     * references it is rebuilt. Called right after a tick's settings changes, and from
     * flushPendingVisuals as a safety net.
     */
    public void applyPendingLayout() {
        if (this.overlayPublishPending) {
            // Not cached yet: it is being drawn off the world thread. Keep the publish and the
            // layout rebuild pending so they still land together, on a later tick.
            if (!this.publishOverlayAsset(false, false)) return;
            this.overlayPublishPending = false;
        }
        if (this.layoutRebuildPending) {
            this.layoutRebuildPending = false;
            this.rebuildPositionLayoutNow();
        }
    }

    /**
     * Replaces the part of the HUD that depends on position, size and labels, keeping the terrain
     * and marker images already shown.
     */
    private void rebuildPositionLayoutNow() {
        if (!this.built) {
            return;
        }

        // The rebuilt markup shows the last delivered overlay; if a newer one is pending,
        // make sure it is (re)rendered and swapped in afterwards.
        if (this.overlayRenderQueued || !Objects.equals(this.overlayPath, this.displayedOverlayPath)) {
            this.overlayDirty = true;
        }
        UICommandBuilder builder = new UICommandBuilder();
        builder.remove("#WayfinderMmRoot #WayfinderMmPositionLayout");
        builder.appendInline("#WayfinderMmRoot", this.buildPositionLayoutMarkup());
        this.update(false, builder);
    }

    // Widget size and map origin in display units (the layout's offsets are never negative).
    private int widgetWidth() { return this.displaySize(this.layout().width()); }

    private int widgetHeight() { return this.displaySize(this.layout().height()); }

    private int mapOriginX() { return this.displayCoordinate(this.layout().mapX()); }

    private int mapOriginY() { return this.displayCoordinate(this.layout().mapY()); }

    /** Gap between map and panel (0 when hidden). */
    private int readoutGap() { return this.layout().gap(); }

    /** Logical HUD value in display units (the settings' own conversion, also used for marker updates). */
    private int displayCoordinate(int logicalValue) {
        return this.settings.displayCoordinate(logicalValue);
    }

    /** Positive logical size in display units (0 stays 0, anything else at least 1). */
    private int displaySize(int logicalValue) {
        return this.settings.displaySize(logicalValue);
    }

    private static final String PAN_ANCHOR = "#WayfinderMmRoot #WayfinderMmClip #WayfinderMmPan.Anchor";

    /** Sets the pan group's Anchor (terrain and markers move together). */
    private void setPanAnchor(UICommandBuilder builder, int logicalLeft, int logicalTop) {
        int size = this.displaySize(this.bufferPixels);
        setAnchor(builder, PAN_ANCHOR, this.displayCoordinate(logicalLeft), this.displayCoordinate(logicalTop), size, size);
    }

    /** Anchor Set via the hand-built fast path when the builder supports it, else the codec. */
    static void setAnchor(UICommandBuilder builder, String selector, int left, int top, int width, int height) {
        if (builder instanceof AnchorCommandBuilder fast && AnchorCommandBuilder.ENABLED) {
            fast.setAnchor(selector, left, top, width, height);
        } else {
            builder.setObject(selector, anchor(left, top, width, height));
        }
    }

    /**
     * UICommandBuilder that adds Anchor Sets as hand-built JSON (about 15x cheaper than the
     * Codec -> BSON -> JSON path; the output is byte-identical, checked once at class load).
     * Only for builders holding Set commands: the extra commands are appended after the
     * builder's own, which is order-safe because Sets on different selectors are independent.
     */
    static final class AnchorCommandBuilder extends UICommandBuilder {
        static final boolean ENABLED = selfCheck();
        private ArrayList<CustomUICommand> anchors;
        private final StringBuilder json = new StringBuilder(64);

        /** Queues one element's new position and size. */
        void setAnchor(String selector, int left, int top, int width, int height) {
            if (this.anchors == null) this.anchors = new ArrayList<>(8);
            this.anchors.add(new CustomUICommand(
                    CustomUICommandType.Set,
                    selector, anchorJson(this.json, left, top, width, height), null));
        }

        @Override public CustomUICommand[] getCommands() {
            var own = super.getCommands();
            if (this.anchors == null || this.anchors.isEmpty()) return own;
            var all = Arrays.copyOf(own, own.length + this.anchors.size());
            for (int i = 0; i < this.anchors.size(); i++) all[own.length + i] = this.anchors.get(i);
            return all;
        }

        /** Same text UICommandBuilder.setObject produces for an Anchor (field order Left, Top, Height, Width). */
        static String anchorJson(StringBuilder out, int left, int top, int width, int height) {
            out.setLength(0);
            return out.append("{\"0\": {\"Left\": ").append(left).append(", \"Top\": ").append(top)
                    .append(", \"Height\": ").append(height).append(", \"Width\": ").append(width)
                    .append("}}").toString();
        }

        /** Falls back to the codec for good if a future Hytale changes the Anchor JSON format. */
        private static boolean selfCheck() {
            try {
                UICommandBuilder reference = new UICommandBuilder();
                reference.setObject("#Check.Anchor", anchor(12, -34, 300, 301));
                return anchorJson(new StringBuilder(), 12, -34, 300, 301).equals(reference.getCommands()[0].data);
            } catch (RuntimeException failed) {
                return false;
            }
        }
    }

    /** A position and size in HUD units. */
    private static Anchor anchor(int left, int top, int width, int height) {
        Anchor anchor = new Anchor();
        anchor.setLeft(Value.of(left));
        anchor.setTop(Value.of(top));
        anchor.setWidth(Value.of(width));
        anchor.setHeight(Value.of(height));
        return anchor;
    }

    public static final class Slot {
        public final String path;
        public final int left;
        public final int top;
        public final int size;
        public final boolean edgeTracked;
        /** Hostile or attacking creature: placed in the threat marker layer. */
        public final boolean threat;
        /** Another player: placed in the player layer, above every creature. */
        public final boolean player;

        public Slot(String path, int left, int top, int size, boolean edgeTracked, boolean threat, boolean player) {
            this.path = path;
            this.left = left;
            this.top = top;
            this.size = size;
            this.edgeTracked = edgeTracked;
            this.threat = threat;
            this.player = player;
        }
    }
}
