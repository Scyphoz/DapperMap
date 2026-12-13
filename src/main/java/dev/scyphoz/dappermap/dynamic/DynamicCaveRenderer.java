package dev.scyphoz.dappermap.dynamic;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.asset.type.fluid.Fluid;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockChunk;
import com.hypixel.hytale.server.core.universe.world.chunk.heightmap.HeightmapColumn;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.ChunkLightData;
import com.hypixel.hytale.server.core.universe.world.chunk.section.FluidSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import dev.scyphoz.dappermap.util.DapperMapUtil;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.awt.image.DirectColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DapperMap's own cave map (the Cave Map setting). While a player is underground, the minimap
 * shows the caves around them, built here from the world's loaded block data, instead of
 * Hytale's surface map. Only DapperMap's HUD uses it; Hytale's (or BetterMap's) large map is
 * unchanged.
 *
 * <p>How a cave image is made: for every block column, the walkable floor nearest the player's
 * height is found (a block that collides with air above it for two blocks), searching a short
 * window above and below the player. Floors are drawn in Hytale's own block colours, brighter
 * when above the player and darker when below, with a little relief where the floor steps.
 * Columns with no floor in the window are drawn as rock (solid at head height) or open space,
 * water and lava are tinted with their fluid colour, and unloaded blocks are left empty. When
 * the BetterMap integration is on and BetterMap is installed, the same categories use the
 * colour palette BetterMap's cave map uses (read from BetterMap at runtime).
 *
 * <p>Cost control: only loaded chunks and sections are read (nothing is ever loaded or
 * generated); only chunks the HUD can show (plus a margin) are drawn; each chunk's image is
 * cached per reference height and reused until Hytale's change counters say one of the
 * sections it read changed (or {@link #TILE_MAX_AGE_MS} passes, for flowing fluids); the
 * reference height moves in steps, so walking over uneven floor doesn't redraw the map at
 * every block. Built on the render pool; underground detection runs on the world thread.
 */
public final class DynamicCaveRenderer {
    private DynamicCaveRenderer() {
    }

    /** Blocks below and above the reference height searched for a floor. */
    private static final int SCAN_DOWN = 12, SCAN_UP = 8;
    /** The reference height follows the player's feet only once they are this many blocks away. */
    private static final int REFERENCE_STEP = 2;
    /**
     * Cave Map start depth: blocks the player's head must be below Hytale's surface height (its
     * heightmap, which includes player-built roofs) before the cave view starts. Deep enough that
     * basements and covered rooms in bases stay on the surface map. Server config CaveMapDepth.
     */
    public static final int DEFAULT_CAVE_DEPTH = 10, MIN_CAVE_DEPTH = 4, MAX_CAVE_DEPTH = 64;
    private static volatile int caveDepth = DEFAULT_CAVE_DEPTH;
    /** Cached chunk images with fluid in them are rebuilt at least this often (fluids have no change counter). */
    private static final long TILE_MAX_AGE_MS = 10_000L;
    /** Cached chunk images kept (about 4 KB each); the cache is emptied when it fills. */
    private static final int TILE_CACHE_LIMIT = 2048;
    /** World height in blocks and in sections (Hytale 0.8: 10 sections of 32). */
    private static final int WORLD_HEIGHT = ChunkUtil.HEIGHT, SECTIONS = ChunkUtil.HEIGHT_SECTIONS;

    // Default cave colours (ARGB) for rock, open space and fallback blocks.
    private static final int ROCK = 0xFF24242B, OPEN = 0xFF0E0E14, FALLBACK_BLOCK = 0xFF7A7A7A;

    // ---------------------------------------------------------------------------------
    // View: what one player's cave map shows
    // ---------------------------------------------------------------------------------

    /**
     * One player's cave map: the world, the reference height floors are found around, how far
     * from the map centre chunks are drawn ({@code extentBlocks}, the visible radius plus
     * {@code marginBlocks}), whether that area is a circle (round or rotating maps) or a square,
     * the palette and the sampling step (blocks per pixel at very wide zooms). A change to any of
     * these redraws the map (the session compares views).
     */
    public record View(World world, int referenceY, int extentBlocks, int marginBlocks, boolean circle,
                       boolean betterMapPalette, int step) {
        /** True when any block of chunk (cx, cz) is inside the drawn area around (centerX, centerZ). */
        public boolean draws(int chunkX, int chunkZ, double centerX, double centerZ) {
            double minX = (double) chunkX * ChunkUtil.SIZE, minZ = (double) chunkZ * ChunkUtil.SIZE;
            // Distance from the centre to the chunk's nearest point (0 inside it).
            double dx = Math.max(0.0D, Math.max(minX - centerX, centerX - (minX + ChunkUtil.SIZE)));
            double dz = Math.max(0.0D, Math.max(minZ - centerZ, centerZ - (minZ + ChunkUtil.SIZE)));
            return this.circle ? dx * dx + dz * dz <= (double) this.extentBlocks * this.extentBlocks
                    : dx <= this.extentBlocks && dz <= this.extentBlocks;
        }
    }

    /**
     * Per-session underground state, with hysteresis: switching between the surface and the cave
     * map needs two matching checks in a row (about a second), so cave mouths don't flicker.
     * World thread only (one per session).
     */
    public static final class Tracker {
        private boolean underground;
        /** Consecutive checks that disagreed with {@link #underground}. */
        private int disagreements;
        private View view;

        /** Forgets everything (Cave Map off, world change): the next check starts on the surface. */
        public void reset() {
            this.underground = false;
            this.disagreements = 0;
            this.view = null;
        }

        /**
         * The cave map view for a player at (x, y, z), or null on the surface. {@code palette}:
         * use BetterMap's cave palette. World thread; a few component reads per call.
         */
        public View update(World world, double x, double y, double z, DynamicMinimapSetting settings, boolean palette) {
            int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
            int reading = undergroundReading(world, bx, by, bz, this.underground);
            // Unknown (chunk not ready): keep the current state.
            if (reading >= 0 && (reading == 1) != this.underground) {
                if (++this.disagreements >= 2) {
                    this.underground = reading == 1;
                    this.disagreements = 0;
                }
            } else {
                this.disagreements = 0;
            }
            if (!this.underground || world == null) {
                this.view = null;
                return null;
            }
            View previous = this.view;
            // The reference height follows the feet in steps, so uneven floors don't redraw constantly.
            int reference = previous != null && previous.world() == world
                    && Math.abs(by - previous.referenceY()) < REFERENCE_STEP ? previous.referenceY() : by;
            this.view = viewFor(world, reference, settings, palette);
            return this.view;
        }
    }

    /**
     * Builds a view for the HUD's current settings: the visible radius is the zoom radius
     * (times 1.42 for a square map that turns, whose corners reach further), plus a margin of
     * a third of the zoom (16 to 48 blocks) so the map can pan a little before it is redrawn.
     */
    static View viewFor(World world, int referenceY, DynamicMinimapSetting settings, boolean palette) {
        int zoom = Math.max(DynamicMinimapSetting.ZOOM_MIN, settings.zoomBlocks);
        boolean rotating = settings.rotationMode == DynamicMinimapSetting.ROTATION_PLAYER_UP;
        double visible = settings.isCircle() || !rotating ? zoom : zoom * 1.42D;
        int margin = DapperMapUtil.clamp(zoom / 3, 16, 48);
        int extent = (int) Math.ceil(visible) + margin;
        // Texture pixels per block: at wide zooms one pixel covers several blocks, so sample fewer.
        double worldSize = DynamicMinimapRenderer.bufferPixels(settings) / DynamicMinimapRenderer.pixelsPerBlock(settings);
        double texturePerBlock = DynamicMinimapRenderer.textureBufferPixels(settings) / Math.max(1.0D, worldSize);
        int step = texturePerBlock >= 0.75D ? 1 : texturePerBlock >= 0.375D ? 2 : 4;
        return new View(world, referenceY, extent, margin, settings.isCircle() || rotating, palette, step);
    }

    // ---------------------------------------------------------------------------------
    // Underground detection
    // ---------------------------------------------------------------------------------

    /**
     * 1 underground, 0 in the open, -1 unknown (chunk or heightmap not loaded). Three tests, cheapest
     * first: the player's head is at least the start depth ({@link #setCaveDepth}, default 10) below
     * Hytale's surface height (its heightmap); it is dark to the sky; and the blocks right above
     * are mostly solid ground ({@link #groundAbove}). The heightmap also counts roofs, trees and
     * leaves, so the last test is what keeps covered rooms and basements under trees on the
     * surface map: their cover is a thin roof with air or leaves above it, not solid rock.
     * Leaving needs a clearly open, shallow or thinly covered reading (hysteresis).
     */
    static int undergroundReading(World world, int bx, int by, int bz, boolean wasUnderground) {
        if (world == null) return -1;
        try {
            ChunkStore chunks = world.getChunkStore();
            Ref<ChunkStore> chunk = chunks.getChunkReference(ChunkUtil.indexChunk(bx >> 5, bz >> 5));
            if (chunk == null || !chunk.isValid()) return -1;
            Store<ChunkStore> store = chunk.getStore();
            HeightmapColumn heightmap = store.getComponentConcurrent(chunk, HeightmapColumn.getComponentType());
            int surface = heightmap == null ? HeightmapColumn.NO_HEIGHT : heightmap.getHeight(bx & 31, bz & 31);
            if (surface == HeightmapColumn.NO_HEIGHT) return -1;
            int head = by + 1;
            int depth = surface - head;
            int enter = caveDepth;
            // Stay underground until a few blocks shallower than the start depth (no flicker at the line).
            int stay = Math.max(2, enter - 4);
            if (depth < (wasUnderground ? stay : enter)) return 0; // Too shallow: no light read needed.
            int sky = skyLight(chunks, bx, head, bz);
            if (!wasUnderground) {
                // Enter: dark to the sky (4 blocks deeper again when light is unknown) ...
                if (!(sky >= 0 ? sky <= 4 : depth >= enter + 4)) return 0;
                // ... and at least 70% solid ground in the start depth above the head.
                return groundAbove(chunks, bx, head, surface, bz, enter, (enter * 7 + 9) / 10);
            }
            // Stay until clearly lit by the sky, or the cover above thins to under half of the stay depth.
            if (sky >= 0 && sky > 9) return 0;
            int reading = groundAbove(chunks, bx, head, surface, bz, stay, (stay + 1) / 2);
            return reading < 0 ? 1 : reading; // Unknown cover: keep the cave view.
        } catch (RuntimeException | LinkageError unavailable) {
            return -1;
        }
    }

    /** Columns tested for ground cover: the player's and four around it, 2 blocks away. */
    private static final int[] COVER_X = {0, 2, -2, 0, 0}, COVER_Z = {0, 0, 0, 2, -2};

    /**
     * 1 when at least 3 of the 5 test columns have {@code need} or more solid ground blocks (ones
     * that collide and are opaque, so leaves, glass and plants don't count) in the {@code span}
     * blocks from the ceiling up; 0 when they don't; -1 when the sections can't be read. Counting
     * starts at the ceiling, so tall caverns count their rock roof, not the air under it. Several
     * columns, so a ladder shaft or one thick wall beside the player doesn't decide it. At most a
     * few hundred block reads (cached flags, one section lookup per 32 blocks), every 500 ms and
     * only while the depth and darkness tests pass.
     */
    private static int groundAbove(ChunkStore chunks, int bx, int head, int surface, int bz, int span, int need) {
        int covered = 0, unknown = 0;
        for (int c = 0; c < COVER_X.length; c++) {
            int solid = solidAbove(chunks, bx + COVER_X[c], head, surface, bz + COVER_Z[c], span, need);
            if (solid < 0) unknown++;
            else if (solid >= need) covered++;
            if (covered >= 3) return 1;                          // Majority reached: stop early.
            if (COVER_X.length - c - 1 + covered < 3 && unknown == 0) return 0; // Can't reach it.
        }
        return unknown >= 3 ? -1 : covered >= 3 ? 1 : 0;
    }

    /** Blocks above the head searched for a ceiling before a column counts as open. */
    private static final int CEILING_SEARCH = 32;

    /**
     * Solid ground blocks (collide and opaque) in one column, in the {@code span} blocks from its
     * ceiling (the first solid block above {@code head}, searched up to the surface height or
     * {@link #CEILING_SEARCH} blocks) upward; counting stops once {@code need} is reached. 0 for
     * an open column, -1 when a section isn't loaded.
     */
    private static int solidAbove(ChunkStore chunks, int bx, int head, int surface, int bz, int span, int need) {
        int solid = 0;
        int sectionY = Integer.MIN_VALUE;
        BlockSection blocks = null;
        int ceilingLimit = Math.min(WORLD_HEIGHT - 1, Math.min(surface, head + CEILING_SEARCH));
        int top = ceilingLimit; // Until the ceiling is found; then ceiling + span - 1.
        boolean ceiling = false;
        for (int y = head + 1; y <= top && solid < need; y++) {
            if (y >> 5 != sectionY) { // Next 32-block section: one lookup per section, not per block.
                sectionY = y >> 5;
                Ref<ChunkStore> section = chunks.getChunkSectionReference(bx >> 5, sectionY, bz >> 5);
                if (section == null || !section.isValid()) return -1;
                blocks = section.getStore().getComponentConcurrent(section, BlockSection.getComponentType());
                if (blocks == null) return -1;
            }
            int flags = blockClass(blocks.get(bx & 31, y & 31, bz & 31));
            if ((flags & HeightmapColumn.CLASS_COLLIDES) != 0 && (flags & HeightmapColumn.CLASS_OPAQUE) != 0) {
                if (!ceiling) { // First solid block: count the span from here up.
                    ceiling = true;
                    top = Math.min(WORLD_HEIGHT - 1, y + span - 1);
                }
                solid++;
            }
        }
        return solid;
    }

    /** Sets the Cave Map start depth (server config CaveMapDepth); takes effect on the next check. */
    public static void setCaveDepth(int blocks) {
        caveDepth = DapperMapUtil.clamp(blocks, MIN_CAVE_DEPTH, MAX_CAVE_DEPTH);
    }

    /** Sky light (0..15) at a block, or -1 when its section or light isn't available. */
    private static int skyLight(ChunkStore chunks, int bx, int by, int bz) {
        if (by < 0 || by >= WORLD_HEIGHT) return -1;
        Ref<ChunkStore> section = chunks.getChunkSectionReference(bx >> 5, by >> 5, bz >> 5);
        if (section == null || !section.isValid()) return -1;
        BlockSection blocks = section.getStore().getComponentConcurrent(section, BlockSection.getComponentType());
        if (blocks == null || blocks.hasNeverBeenLit()) return -1;
        ChunkLightData light = blocks.getGlobalLight();
        return light == null ? -1 : light.getSkyLight(bx & 31, by & 31, bz & 31) & 0x0F;
    }

    // ---------------------------------------------------------------------------------
    // Chunk images (tiles)
    // ---------------------------------------------------------------------------------

    /**
     * One chunk's cave image: pixels (also backing {@code image}), content hash, the sections it
     * read, when it was built, and whether fluid was in reach (only those images also expire).
     */
    public record Tile(BufferedImage image, long hash, long signature, long builtMs, boolean fluid) { }

    /** Tiles are shared by every player at the same reference height, palette and step. */
    private record TileKey(World world, long chunk, int referenceY, boolean palette, int step) { }

    private static final ConcurrentHashMap<TileKey, Tile> TILES = new ConcurrentHashMap<>();

    /**
     * The cave image of chunk (cx, cz) for a view, or null when the chunk isn't loaded. A cached
     * image is reused while the sections it read are unchanged (Hytale's change counters) and it
     * is younger than {@link #TILE_MAX_AGE_MS}; otherwise it is rebuilt. Render pool only.
     */
    public static Tile tile(View view, int chunkX, int chunkZ) {
        try {
            ChunkStore chunks = view.world().getChunkStore();
            Ref<ChunkStore> chunk = chunks.getChunkReference(ChunkUtil.indexChunk(chunkX, chunkZ));
            if (chunk == null || !chunk.isValid()) return null;
            int reference = view.referenceY();
            // Sections the scan window touches (feet search plus the two blocks of headroom).
            int firstSection = Math.max(0, (reference - SCAN_DOWN - 1) >> 5);
            int lastSection = Math.min(SECTIONS - 1, (reference + SCAN_UP + 2) >> 5);
            BlockSection[] blocks = new BlockSection[SECTIONS];
            FluidSection[] fluids = new FluidSection[SECTIONS];
            // Signature: which section objects were read and their change counters.
            long signature = 1L;
            boolean fluid = false;
            for (int sy = firstSection; sy <= lastSection; sy++) {
                Ref<ChunkStore> section = chunks.getChunkSectionReference(chunkX, sy, chunkZ);
                if (section == null || !section.isValid()) { signature = signature * 31L + 7L; continue; }
                Store<ChunkStore> store = section.getStore();
                BlockSection blockSection = store.getComponentConcurrent(section, BlockSection.getComponentType());
                FluidSection fluidSection = store.getComponentConcurrent(section, FluidSection.getComponentType());
                blocks[sy] = blockSection;
                fluids[sy] = fluidSection != null && !fluidSection.isEmpty() ? fluidSection : null;
                fluid |= fluids[sy] != null;
                signature = signature * 31L + System.identityHashCode(blockSection);
                if (blockSection != null) signature = signature * 31L
                        + ((blockSection.getLocalChangeCounter() & 0xFFFFL) << 16 | (blockSection.getGlobalChangeCounter() & 0xFFFFL));
                signature = signature * 31L + System.identityHashCode(fluids[sy]);
            }
            TileKey key = new TileKey(view.world(), ChunkUtil.indexChunk(chunkX, chunkZ), reference,
                    view.betterMapPalette(), view.step());
            long now = System.currentTimeMillis();
            Tile cached = TILES.get(key);
            // Unchanged sections: reuse (images with fluid also expire, as fluids flow without a counter).
            if (cached != null && cached.signature() == signature
                    && (!cached.fluid() || now - cached.builtMs() < TILE_MAX_AGE_MS)) return cached;
            BlockChunk tints = chunk.getStore().getComponentConcurrent(chunk, BlockChunk.getComponentType());
            int[] palette = view.betterMapPalette()
                    ? dev.scyphoz.dappermap.integration.BetterMapIntegration.cavePalette() : null;
            Tile built = build(blocks, fluids, tints, reference, view.step(), palette, signature, now, fluid);
            DapperMapUtil.putBounded(TILES, key, built, TILE_CACHE_LIMIT);
            return built;
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    /** Hash of a chunk's current cave image (building it if needed), or 0 when unavailable. Render pool. */
    public static long tileHash(View view, int chunkX, int chunkZ) {
        Tile tile = tile(view, chunkX, chunkZ);
        return tile == null ? 0L : tile.hash();
    }

    /** Drops cached images of a removed world. */
    public static void clearWorld(World world) {
        if (world != null) TILES.keySet().removeIf(key -> key.world() == world);
    }

    /** Plugin shutdown or asset reload: forget every cached image and colour. */
    public static void clear() {
        TILES.clear();
        TINTED_COLOURS.clear();
        FLUID_COLOURS.clear();
        blockClasses = new int[0];
        blockColours = new int[0];
    }

    /** Builds one chunk's image: one pixel per {@code step} blocks (32 / step pixels square). */
    private static Tile build(BlockSection[] blocks, FluidSection[] fluids, BlockChunk tints, int reference,
                              int step, int[] palette, long signature, long now, boolean fluid) {
        int size = ChunkUtil.SIZE / step;
        int[] argb = new int[size * size];
        // Standing height per pixel (Integer.MIN_VALUE = no floor), for the relief shading.
        int[] stand = new int[size * size];
        // One column's collision flags over the scan window (+1 below and above), read once per
        // column: each block is read a single time instead of once per candidate height.
        int low = reference - SCAN_DOWN - 1;
        byte[] column = new byte[SCAN_DOWN + SCAN_UP + 3];
        for (int pz = 0; pz < size; pz++) {
            for (int px = 0; px < size; px++) {
                int lx = px * step, lz = pz * step, i = pz * size + px;
                for (int k = 0; k < column.length; k++) column[k] = (byte) collides(blocks, lx, low + k, lz);
                int feet = findStanding(column, reference - low);
                if (feet != Integer.MIN_VALUE) feet += low;
                stand[i] = feet;
                if (feet == Integer.MIN_VALUE) {
                    argb[i] = rockOrOpen(column, reference - low, palette);
                    continue;
                }
                int floorBlock = blockAt(blocks, lx, feet - 1, lz);
                int colour;
                int difference = feet - reference;
                if (palette != null) {
                    // BetterMap palette: floor above, level with, or below the player.
                    colour = difference >= 3 ? palette[P_FLOOR_HIGH] : difference <= -3 ? palette[P_FLOOR_LOW] : palette[P_FLOOR_MID];
                } else {
                    // Hytale block colour, brighter above the player and darker below.
                    colour = shade(blockColour(floorBlock, tints, lx, lz),
                            DapperMapUtil.clamp(100 + difference * 5, 50, 130) / 100.0F);
                }
                // Relief: a floor below its west or north neighbour is shaded, one above it lit.
                int west = px > 0 ? stand[i - 1] : Integer.MIN_VALUE, north = pz > 0 ? stand[i - size] : Integer.MIN_VALUE;
                float relief = 1.0F;
                if (west != Integer.MIN_VALUE) relief *= west > feet ? 0.86F : west < feet ? 1.08F : 1.0F;
                if (north != Integer.MIN_VALUE) relief *= north > feet ? 0.9F : north < feet ? 1.05F : 1.0F;
                if (relief != 1.0F) colour = shade(colour, relief);
                // Water or lava over the floor: tint with the fluid, more for deeper fluid.
                int fluidId = fluidAt(fluids, lx, feet, lz);
                if (fluidId != 0) {
                    int depth = 1;
                    while (depth < 6 && fluidAt(fluids, lx, feet + depth, lz) == fluidId) depth++;
                    colour = fluidColour(colour, fluidId, depth, palette);
                }
                argb[i] = colour;
            }
        }
        // FNV-1a over the pixels: what the probe compares to spot a changed chunk.
        long hash = 0xCBF29CE484222325L;
        for (int pixel : argb) hash = (hash ^ pixel) * 0x100000001B3L;
        return new Tile(image(argb, size), hash == 0L ? 1L : hash, signature, now, fluid);
    }

    /** An ARGB image backed directly by {@code argb} (no copy). */
    private static BufferedImage image(int[] argb, int size) {
        DirectColorModel model = (DirectColorModel) java.awt.image.ColorModel.getRGBdefault();
        WritableRaster raster = Raster.createPackedRaster(new DataBufferInt(argb, argb.length), size, size, size,
                model.getMasks(), null);
        return new BufferedImage(model, raster, false, null);
    }

    /**
     * Index in {@code column} the player would stand at (the air block above a floor, with two
     * blocks of headroom) nearest {@code reference}: the reference first, then one block further
     * below and above each time. Integer.MIN_VALUE when there is none in the window (or the
     * blocks there aren't loaded). {@code column}: collision flags (1, 0, -1 unknown) from the
     * window's bottom.
     */
    private static int findStanding(byte[] column, int reference) {
        for (int d = 0; d <= Math.max(SCAN_DOWN, SCAN_UP); d++) {
            if (d <= SCAN_DOWN && standable(column, reference - d)) return reference - d;
            if (d > 0 && d <= SCAN_UP && standable(column, reference + d)) return reference + d;
        }
        return Integer.MIN_VALUE;
    }

    /** A colliding block below {@code feet}, and no colliding block at feet or head height. */
    private static boolean standable(byte[] column, int feet) {
        return column[feet - 1] == 1 && column[feet] == 0 && column[feet + 1] == 0;
    }

    /** Rock (solid at the reference or head height), open space, or empty when unknown. */
    private static int rockOrOpen(byte[] column, int reference, int[] palette) {
        int feet = column[reference], head = column[reference + 1];
        if (feet < 0 && head < 0) return 0; // Not loaded: left empty.
        boolean rock = feet == 1 || head == 1;
        if (palette != null) return rock ? palette[P_WALL] : palette[P_OPEN];
        return rock ? ROCK : OPEN;
    }

    /** 1 collides, 0 doesn't, -1 unknown (section not loaded). Below the world counts as solid. */
    private static int collides(BlockSection[] blocks, int lx, int y, int lz) {
        if (y < 0) return 1;
        if (y >= WORLD_HEIGHT) return 0;
        int block = blockAt(blocks, lx, y, lz);
        return block < 0 ? -1 : (blockClass(block) & HeightmapColumn.CLASS_COLLIDES) != 0 ? 1 : 0;
    }

    /** Block id at a local position, or -1 when its section isn't loaded. */
    private static int blockAt(BlockSection[] blocks, int lx, int y, int lz) {
        if (y < 0 || y >= WORLD_HEIGHT) return -1;
        BlockSection section = blocks[y >> 5];
        return section == null ? -1 : section.get(lx, y & 31, lz);
    }

    /** Fluid id at a local position (0 = none or unknown). */
    private static int fluidAt(FluidSection[] fluids, int lx, int y, int lz) {
        if (y < 0 || y >= WORLD_HEIGHT) return 0;
        FluidSection section = fluids[y >> 5];
        return section == null ? 0 : section.getFluidId(lx, y & 31, lz);
    }

    // ---------------------------------------------------------------------------------
    // Block classes and colours (cached; Hytale's own data)
    // ---------------------------------------------------------------------------------

    /** Hytale's block class flags by block id, stored +1 (0 = not looked up yet). Benign races. */
    private static volatile int[] blockClasses = new int[0];

    /** Hytale's collides/opaque flags for a block id (HeightmapColumn.BLOCK_CLASS), cached. */
    private static int blockClass(int block) {
        if (block <= 0) return 0; // Empty.
        int[] classes = blockClasses;
        if (block < classes.length && classes[block] != 0) return classes[block] - 1;
        int flags;
        try {
            flags = HeightmapColumn.BLOCK_CLASS.applyAsInt(block);
        } catch (RuntimeException unknown) {
            flags = 0;
        }
        if (block < 1 << 16) { // Ids are small; grow the table on demand.
            if (block >= classes.length) classes = java.util.Arrays.copyOf(classes, Math.max(block + 1, classes.length * 2));
            classes[block] = flags + 1;
            blockClasses = classes;
        }
        return flags;
    }

    /**
     * Colour per block id (ARGB; 0 = not looked up yet, {@link #TINTED} = depends on the biome
     * tint, see {@link #TINTED_COLOURS}). Most cave blocks aren't tinted, so a pixel's colour is
     * usually one array read. Benign races, as for {@link #blockClasses}.
     */
    private static volatile int[] blockColours = new int[0];
    /** Marks a biome-tinted block in {@link #blockColours} (never a real colour: alpha is 0). */
    private static final int TINTED = 1;
    /** Colours of biome-tinted blocks by (block id, tint). */
    private static final ConcurrentHashMap<Long, Integer> TINTED_COLOURS = new ConcurrentHashMap<>();

    /** A block's map colour, as Hytale's surface map colours it (biome tint included where it applies). */
    private static int blockColour(int block, BlockChunk tints, int lx, int lz) {
        if (block <= 0) return FALLBACK_BLOCK;
        int[] colours = blockColours;
        int known = block < colours.length ? colours[block] : 0;
        if (known != 0 && known != TINTED) return known;
        if (known == 0) {
            // First time this block is seen: its plain colour, or the tinted marker.
            BlockType type = null;
            boolean tinted = false;
            try {
                type = BlockType.getAssetMap().getAsset(block);
                tinted = type != null && type.getBiomeTintUp() != 0;
            } catch (RuntimeException | LinkageError ignored) {
                // Unknown block type: a plain colour.
            }
            known = tinted ? TINTED : colourOf(block, 0, type);
            if (block < 1 << 16) {
                if (block >= colours.length) colours = java.util.Arrays.copyOf(colours, Math.max(block + 1, colours.length * 2));
                colours[block] = known;
                blockColours = colours;
            }
            if (!tinted) return known;
        }
        int tint = 0;
        try {
            if (tints != null) tint = tints.getTint(lx, lz);
        } catch (RuntimeException | LinkageError ignored) {
            // No tint data: the untinted colour.
        }
        long key = (long) block << 32 | (tint & 0xFFFFFFFFL);
        Integer colour = TINTED_COLOURS.get(key);
        if (colour == null) {
            BlockType type = null;
            try { type = BlockType.getAssetMap().getAsset(block); } catch (RuntimeException | LinkageError ignored) { }
            colour = colourOf(block, tint, type);
            DapperMapUtil.putBounded(TINTED_COLOURS, key, colour, 8192);
        }
        return colour;
    }

    /** Hytale's surface-map colour for a block and tint, else its particle colour, else grey. */
    private static int colourOf(int block, int tint, BlockType type) {
        int colour = hytaleBlockColour(block, tint);
        return colour != 0 ? colour : particleColour(type);
    }

    // Hytale's own map colour function (ImageBuilder.getBlockColor, package-private), for exact
    // surface-map colours. Looked up once; the particle colour is the fallback if it moves.
    private static final java.lang.reflect.Method GET_BLOCK_COLOR;
    private static final java.lang.reflect.Constructor<?> NEW_COLOR;
    private static final java.lang.reflect.Field COLOR_R, COLOR_G, COLOR_B;
    static {
        java.lang.reflect.Method method = null;
        java.lang.reflect.Constructor<?> constructor = null;
        java.lang.reflect.Field r = null, g = null, b = null;
        try {
            Class<?> builder = Class.forName("com.hypixel.hytale.server.core.universe.world.worldmap.provider.chunk.ImageBuilder");
            Class<?> color = Class.forName(builder.getName() + "$Color");
            method = builder.getDeclaredMethod("getBlockColor", int.class, int.class, color);
            method.setAccessible(true);
            constructor = color.getDeclaredConstructor();
            constructor.setAccessible(true);
            r = color.getField("r");
            g = color.getField("g");
            b = color.getField("b");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            method = null;
        }
        GET_BLOCK_COLOR = method;
        NEW_COLOR = constructor;
        COLOR_R = r;
        COLOR_G = g;
        COLOR_B = b;
    }

    /** Hytale's surface-map colour for a block (0 when unavailable). */
    private static int hytaleBlockColour(int block, int tint) {
        if (GET_BLOCK_COLOR == null) return 0;
        try {
            Object colour = NEW_COLOR.newInstance();
            GET_BLOCK_COLOR.invoke(null, block, tint, colour);
            return 0xFF000000 | (COLOR_R.getInt(colour) & 0xFF) << 16 | (COLOR_G.getInt(colour) & 0xFF) << 8
                    | (COLOR_B.getInt(colour) & 0xFF);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return 0;
        }
    }

    /** A block type's particle colour (grey when it has none). */
    private static int particleColour(BlockType type) {
        try {
            com.hypixel.hytale.protocol.Color colour = type == null ? null : type.getParticleColor();
            if (colour == null) return FALLBACK_BLOCK;
            return 0xFF000000 | (colour.red & 0xFF) << 16 | (colour.green & 0xFF) << 8 | (colour.blue & 0xFF);
        } catch (RuntimeException | LinkageError unavailable) {
            return FALLBACK_BLOCK;
        }
    }

    /** Fluid colour and lava flag by fluid id: {ARGB, 1 for lava}. */
    private static final ConcurrentHashMap<Integer, int[]> FLUID_COLOURS = new ConcurrentHashMap<>();

    /**
     * A floor colour seen through {@code depth} blocks of fluid: Hytale's fluid colour (or the
     * BetterMap palette's water and lava colours) laid over it, stronger for deeper fluid.
     */
    private static int fluidColour(int floor, int fluidId, int depth, int[] palette) {
        int[] fluid = FLUID_COLOURS.computeIfAbsent(fluidId, DynamicCaveRenderer::lookupFluid);
        boolean lava = fluid[1] == 1;
        if (palette != null) return lava ? palette[P_LAVA] : depth <= 2 ? palette[P_WATER_SHALLOW] : palette[P_WATER_DEEP];
        if (lava) return fluid[0]; // Lava hides the floor.
        return mix(floor, fluid[0], Math.min(0.85F, 0.45F + 0.07F * depth));
    }

    private static int[] lookupFluid(int fluidId) {
        try {
            Fluid fluid = Fluid.getAssetMap().getAsset(fluidId);
            if (fluid == null) return new int[]{0xFF3A6EA5, 0};
            boolean lava = fluid.hasEffect(com.hypixel.hytale.protocol.ShaderType.Lava);
            com.hypixel.hytale.protocol.Color colour = fluid.getParticleColor();
            int argb = colour == null ? (lava ? 0xFFE0661A : 0xFF3A6EA5)
                    : 0xFF000000 | (colour.red & 0xFF) << 16 | (colour.green & 0xFF) << 8 | (colour.blue & 0xFF);
            return new int[]{argb, lava ? 1 : 0};
        } catch (RuntimeException | LinkageError unavailable) {
            return new int[]{0xFF3A6EA5, 0};
        }
    }

    /** Multiplies a colour's channels by {@code factor} (clamped), keeping it opaque. */
    private static int shade(int argb, float factor) {
        int r = Math.min(255, (int) (((argb >> 16) & 0xFF) * factor));
        int g = Math.min(255, (int) (((argb >> 8) & 0xFF) * factor));
        int b = Math.min(255, (int) ((argb & 0xFF) * factor));
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    /** {@code over} laid on {@code under} with opacity {@code amount}. */
    private static int mix(int under, int over, float amount) {
        float keep = 1.0F - amount;
        int r = (int) (((under >> 16) & 0xFF) * keep + ((over >> 16) & 0xFF) * amount);
        int g = (int) (((under >> 8) & 0xFF) * keep + ((over >> 8) & 0xFF) * amount);
        int b = (int) ((under & 0xFF) * keep + (over & 0xFF) * amount);
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    /** Indexes into BetterMapIntegration.cavePalette(). */
    public static final int P_FLOOR_HIGH = 0, P_FLOOR_MID = 1, P_FLOOR_LOW = 2, P_WALL = 3, P_OPEN = 4,
            P_LAVA = 5, P_WATER_SHALLOW = 6, P_WATER_DEEP = 7, PALETTE_SIZE = 8;
}
