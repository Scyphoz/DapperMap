package dev.scyphoz.dappermap.dynamic;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.protocol.Color;
import com.hypixel.hytale.protocol.ShaderType;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.asset.type.fluid.Fluid;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockChunk;
import com.hypixel.hytale.server.core.universe.world.chunk.heightmap.HeightmapColumn;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.FluidSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import dev.scyphoz.dappermap.integration.BetterMapIntegration;
import dev.scyphoz.dappermap.util.DapperMapUtil;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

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
 * reference height moves in steps of two even blocks, so walking over uneven floor doesn't
 * redraw the map at every block and players at about the same height share images. Built on
 * the render pool; underground detection runs on the world thread.
 */
public final class DynamicCaveRenderer {
    private DynamicCaveRenderer() {
    }

    /** Blocks below and above the reference height searched for a floor. */
    private static final int SCAN_DOWN = 12, SCAN_UP = 8;
    /**
     * The reference height follows the player's feet only once they are this many blocks away, and
     * is always a multiple of it, so players a block apart in height share the same images.
     */
    private static final int REFERENCE_STEP = 2;
    /**
     * Cave Map start depth: blocks the player's head must be below the ground level around them
     * (see undergroundReading) before the cave view starts. Deep enough that basements and covered
     * rooms in bases stay on the surface map. Server config CaveMapDepth.
     */
    public static final int DEFAULT_CAVE_DEPTH = 10, MIN_CAVE_DEPTH = 4, MAX_CAVE_DEPTH = 64;
    private static volatile int caveDepth = DEFAULT_CAVE_DEPTH;
    /** Cached chunk images with fluid in them are rebuilt at least this often (fluids have no change counter). */
    private static final long TILE_MAX_AGE_MS = 10_000L;
    /**
     * Cached chunk images kept per world (about 4 KB each, so 35 MB at most); the least recently
     * used go first. One player's view needs 68 of them at the default zoom and 322 at the widest.
     */
    private static final int TILE_CACHE_LIMIT = 8192;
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
        public View update(World world, double x, double y, double z, DynamicMinimapSetting settings, boolean useBetterMapPalette) {
            int blockX = (int) Math.floor(x), feetY = (int) Math.floor(y), blockZ = (int) Math.floor(z);
            int reading = undergroundReading(world, blockX, feetY, blockZ, this.underground);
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
                    && Math.abs(feetY - previous.referenceY()) < REFERENCE_STEP ? previous.referenceY()
                    : Math.floorDiv(feetY, REFERENCE_STEP) * REFERENCE_STEP;
            this.view = viewFor(world, reference, settings, useBetterMapPalette);
            return this.view;
        }

        /**
         * The current view redone for the player's settings, between underground checks. A zoom,
         * shape, rotation or resolution change then draws the right area on its first render
         * instead of the old area first. No world reads, and it doesn't count as a check. Null on
         * the surface. World thread.
         */
        public View refresh(DynamicMinimapSetting settings) {
            View current = this.view;
            if (current == null) return null;
            View updated = viewFor(current.world(), current.referenceY(), settings, current.betterMapPalette());
            if (!updated.equals(current)) this.view = updated; // Unchanged: keep the same object.
            return this.view;
        }
    }

    /**
     * Builds a view for the HUD's current settings: the visible radius is the zoom radius
     * (times 1.42 for a square map that turns, whose corners reach further), plus a margin of
     * a third of the zoom (16 to 48 blocks) so the map can pan a little before it is redrawn.
     */
    static View viewFor(World world, int referenceY, DynamicMinimapSetting settings, boolean useBetterMapPalette) {
        int zoom = Math.max(DynamicMinimapSetting.ZOOM_MIN, settings.zoomBlocks);
        boolean rotating = settings.isPlayerUp();
        double visible = settings.isCircle() || !rotating ? zoom : zoom * 1.42D;
        int margin = DapperMapUtil.clamp(zoom / 3, 16, 48);
        int extent = (int) Math.ceil(visible) + margin;
        // Texture pixels per block: at wide zooms one pixel covers several blocks, so sample fewer.
        double worldSize = DynamicMinimapRenderer.bufferPixels(settings) / DynamicMinimapRenderer.pixelsPerBlock(settings);
        double texturePerBlock = DynamicMinimapRenderer.textureBufferPixels(settings) / Math.max(1.0D, worldSize);
        int step = texturePerBlock >= 0.75D ? 1 : texturePerBlock >= 0.375D ? 2 : 4;
        return new View(world, referenceY, extent, margin, settings.isCircle() || rotating, useBetterMapPalette, step);
    }

    // ---------------------------------------------------------------------------------
    // Underground detection
    // ---------------------------------------------------------------------------------

    /** Ground sample grid: 5 x 5 columns, 8 blocks apart (a 33-block square centred on the player). */
    private static final int GROUND_GRID = 5, GROUND_SPACING = 8;
    /** At least this many sampled columns must be loaded for a reading. */
    private static final int GROUND_MIN_SAMPLES = 13;

    /**
     * 1 underground, 0 in the open, -1 unknown (too little of the area loaded). Uses only Hytale's
     * heightmap (the highest block of each column), read for a grid of columns around the player,
     * with no light or block scans:
     * <ul>
     * <li><b>Ground level</b> is the lower quarter (25th percentile) of the grid's heights. Open
     *     ground between trees and buildings sets it, so tree canopies and roofs don't raise it,
     *     and one hole or pillar doesn't move it.</li>
     * <li>Underground means the player's head is at least the start depth ({@link #setCaveDepth},
     *     default 10) below that ground level <i>and</i> something is above the player's own
     *     column (open pits and ravines count as open sky).</li>
     * <li>Once underground, the view stays until the head is within 4 blocks of the start depth,
     *     so it doesn't flicker at the line.</li>
     * </ul>
     * The area's heights barely change as the player moves, so readings are steady in caverns,
     * dungeons and basements alike. 25 heightmap reads (no block reads), every 500 ms at most.
     */
    static int undergroundReading(World world, int blockX, int feetY, int blockZ, boolean wasUnderground) {
        if (world == null) return -1;
        try {
            ChunkStore chunks = world.getChunkStore();
            int head = feetY + 1;
            // The player's own column: nothing above the head means open sky.
            int playerColumnHeight = heightAt(chunks, blockX, blockZ);
            if (playerColumnHeight == HeightmapColumn.NO_HEIGHT) return -1;
            if (playerColumnHeight <= head) return 0;
            // Heights of the sample grid (the player's column included), unloaded columns skipped.
            int[] heights = new int[GROUND_GRID * GROUND_GRID];
            int count = 0, half = GROUND_GRID / 2;
            for (int gridZ = -half; gridZ <= half; gridZ++) {
                for (int gridX = -half; gridX <= half; gridX++) {
                    int height = gridX == 0 && gridZ == 0 ? playerColumnHeight : heightAt(chunks, blockX + gridX * GROUND_SPACING, blockZ + gridZ * GROUND_SPACING);
                    if (height != HeightmapColumn.NO_HEIGHT) heights[count++] = height;
                }
            }
            if (count < GROUND_MIN_SAMPLES) return -1;
            Arrays.sort(heights, 0, count);
            int ground = heights[count / 4]; // Lower quarter: the ground, not canopies or roofs.
            int depth = ground - head;
            int startDepth = caveDepth;
            // On at the start depth, off once 4 blocks shallower (no flicker at the line).
            return depth >= (wasUnderground ? Math.max(1, startDepth - 4) : startDepth) ? 1 : 0;
        } catch (RuntimeException | LinkageError unavailable) {
            return -1;
        }
    }

    /** Hytale's heightmap height of a block column (its highest block), or NO_HEIGHT when not loaded. */
    private static int heightAt(ChunkStore chunks, int blockX, int blockZ) {
        Ref<ChunkStore> chunk = chunks.getChunkReference(ChunkUtil.indexChunkFromBlock(blockX, blockZ));
        if (chunk == null || !chunk.isValid()) return HeightmapColumn.NO_HEIGHT;
        HeightmapColumn heightmap = chunk.getStore().getComponentConcurrent(chunk, HeightmapColumn.getComponentType());
        return heightmap == null ? HeightmapColumn.NO_HEIGHT : heightmap.getHeight(blockX & 31, blockZ & 31);
    }

    /** Sets the Cave Map start depth (server config CaveMapDepth); takes effect on the next check. */
    public static void setCaveDepth(int blocks) {
        caveDepth = DapperMapUtil.clamp(blocks, MIN_CAVE_DEPTH, MAX_CAVE_DEPTH);
    }

    // ---------------------------------------------------------------------------------
    // Chunk images (tiles)
    // ---------------------------------------------------------------------------------

    /**
     * One chunk's cave image: {@code size} x {@code size} ARGB pixels (never changed once built),
     * content hash, the sections it read, when it was built, and whether fluid was in reach (only
     * those images also expire).
     */
    public record Tile(int[] pixels, int size, long hash, long signature, long builtMs, boolean fluid) { }

    /** Tiles are shared by every player at the same reference height, palette and step. */
    private record TileKey(long chunk, int referenceY, boolean palette, int step) { }

    /**
     * Cached tiles per world. Weakly keyed: Hytale announces a world's removal before it stops the
     * world, so a render still running can store a tile after {@link #clearWorld}. A strong key
     * would then keep the removed world in memory.
     */
    private static final Map<World, Map<TileKey, Tile>> TILES =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * The cave image of chunk (chunkX, chunkZ) for a view, or null when the chunk isn't loaded. A cached
     * image is reused while the sections it read are unchanged (Hytale's change counters) and it
     * is younger than {@link #TILE_MAX_AGE_MS}; otherwise it is rebuilt. Render pool only.
     */
    public static Tile tile(View view, int chunkX, int chunkZ) {
        Tile cached = null;
        try {
            ChunkStore chunks = view.world().getChunkStore();
            Ref<ChunkStore> chunk = chunks.getChunkReference(ChunkUtil.indexChunk(chunkX, chunkZ));
            if (chunk == null || !chunk.isValid()) return null;
            int reference = view.referenceY();
            // Sections the scan window touches (feet search plus the two blocks of headroom).
            int firstSection = Math.max(0, ChunkUtil.indexSection(reference - SCAN_DOWN - 1));
            int lastSection = Math.min(SECTIONS - 1, ChunkUtil.indexSection(reference + SCAN_UP + 2));
            BlockSection[] blocks = new BlockSection[SECTIONS];
            FluidSection[] fluids = new FluidSection[SECTIONS];
            // One set of block data for the whole image, even if assets reload while it is built.
            AssetTables tables = assetTables;
            // Signature: the block data used, which section objects were read and their change counters.
            long signature = tables.generation;
            boolean fluid = false;
            for (int sectionY = firstSection; sectionY <= lastSection; sectionY++) {
                Ref<ChunkStore> section = chunks.getChunkSectionReference(chunkX, sectionY, chunkZ);
                if (section == null || !section.isValid()) { signature = signature * 31L + 7L; continue; }
                Store<ChunkStore> store = section.getStore();
                BlockSection blockSection = store.getComponentConcurrent(section, BlockSection.getComponentType());
                FluidSection fluidSection = store.getComponentConcurrent(section, FluidSection.getComponentType());
                blocks[sectionY] = blockSection;
                fluids[sectionY] = fluidSection != null && !fluidSection.isEmpty() ? fluidSection : null;
                fluid |= fluids[sectionY] != null;
                signature = signature * 31L + System.identityHashCode(blockSection);
                // Every block change raises the local counter. The global counter also rises for light
                // changes, in all nine chunks around an edit, and light isn't drawn: it is left out.
                if (blockSection != null) signature = signature * 31L + (blockSection.getLocalChangeCounter() & 0xFFFFL);
                signature = signature * 31L + System.identityHashCode(fluids[sectionY]);
            }
            TileKey key = new TileKey(ChunkUtil.indexChunk(chunkX, chunkZ), reference,
                    view.betterMapPalette(), view.step());
            long now = System.currentTimeMillis();
            Map<TileKey, Tile> worldTiles =
                    TILES.computeIfAbsent(view.world(), ignored -> DapperMapUtil.lruMap(TILE_CACHE_LIMIT, true));
            cached = worldTiles.get(key);
            // Unchanged sections: reuse (images with fluid also expire, as fluids flow without a counter).
            if (cached != null && cached.signature() == signature
                    && (!cached.fluid() || now - cached.builtMs() < TILE_MAX_AGE_MS)) return cached;
            BlockChunk tints = chunk.getStore().getComponentConcurrent(chunk, BlockChunk.getComponentType());
            int[] palette = view.betterMapPalette()
                    ? BetterMapIntegration.cavePalette() : null;
            Tile built = build(tables, blocks, fluids, tints, reference, view.step(), palette, signature, now, fluid);
            worldTiles.put(key, built);
            return built;
        } catch (RuntimeException | LinkageError unreadable) {
            // Blocks changing while they were read: keep the last image rather than leave a hole.
            // Its signature is out of date, so the next terrain check builds it again.
            return cached;
        }
    }

    /** Hash of a chunk's current cave image (building it if needed), or 0 when unavailable. Render pool. */
    public static long tileHash(View view, int chunkX, int chunkZ) {
        Tile tile = tile(view, chunkX, chunkZ);
        return tile == null ? 0L : tile.hash();
    }

    /** Drops cached images of a removed world. */
    public static void clearWorld(World world) {
        if (world != null) TILES.remove(world);
    }

    /**
     * Block or fluid assets were loaded or reloaded, or the plugin is shutting down: forget every
     * cached image and all block data. The next terrain check rebuilds what players can see. Any thread.
     */
    public static void clear() {
        assetTables = new AssetTables(); // First, so an image started from here on uses the new data.
        TILES.clear();
    }

    /** Builds one chunk's image: one pixel per {@code step} blocks (32 / step pixels square). */
    private static Tile build(AssetTables tables, BlockSection[] blocks, FluidSection[] fluids, BlockChunk tints, int reference,
                              int step, int[] palette, long signature, long now, boolean fluid) {
        int size = ChunkUtil.SIZE / step;
        int[] argb = new int[size * size];
        // Standing height per pixel (Integer.MIN_VALUE = no floor), for the relief shading.
        int[] standingY = new int[size * size];
        // The scan window (one block more below and above) as bits: bit 0 is height `low`. Each
        // column's solid blocks are one number, so its floor is found with a few bit operations.
        int windowBottomY = reference - SCAN_DOWN - 1, windowBlocks = SCAN_DOWN + SCAN_UP + 3;
        long window = (1L << windowBlocks) - 1L;
        // Below the world counts as solid and above it as open; both are known.
        long belowWorld = windowBottomY < 0 ? (1L << Math.min(windowBlocks, -windowBottomY)) - 1L : 0L;
        long known = belowWorld | (windowBottomY + windowBlocks > WORLD_HEIGHT ? window & (-1L << Math.max(0, WORLD_HEIGHT - windowBottomY)) : 0L);
        // Solid blocks of the loaded sections in the window (two at most: it is under 32 blocks high).
        int firstSection = Math.max(0, ChunkUtil.indexSection(windowBottomY)), lastSection = Math.min(SECTIONS - 1, ChunkUtil.indexSection(windowBottomY + windowBlocks - 1));
        int[] lowerSolid = null, upperSolid = null;
        int lowerShift = 0, upperShift = 0;
        for (int sectionY = firstSection; sectionY <= lastSection; sectionY++) {
            if (blocks[sectionY] == null) continue; // Not loaded: its bits stay unknown.
            int shift = (sectionY << 5) - windowBottomY; // Window bit of the section's lowest block (negative: below the window).
            known |= shiftBits(0xFFFFFFFFL, shift) & window;
            int[] solid = solidColumns(tables, blocks[sectionY], Math.max(0, -shift), Math.min(31, windowBlocks - 1 - shift), step);
            if (lowerSolid == null) { lowerSolid = solid; lowerShift = shift; }
            else { upperSolid = solid; upperShift = shift; }
        }
        int referenceBit = reference - windowBottomY;
        for (int pixelZ = 0; pixelZ < size; pixelZ++) {
            for (int pixelX = 0; pixelX < size; pixelX++) {
                int localX = pixelX * step, localZ = pixelZ * step, i = pixelZ * size + pixelX;
                long solid = belowWorld;
                if (lowerSolid != null) solid |= shiftBits(lowerSolid[i] & 0xFFFFFFFFL, lowerShift);
                if (upperSolid != null) solid |= shiftBits(upperSolid[i] & 0xFFFFFFFFL, upperShift);
                solid &= window;
                int standingBit = nearestStanding(solid, known & ~solid, referenceBit);
                int feet = standingBit < 0 ? Integer.MIN_VALUE : windowBottomY + standingBit;
                standingY[i] = feet;
                if (feet == Integer.MIN_VALUE) {
                    argb[i] = rockOrOpen(solid, known, referenceBit, palette);
                    continue;
                }
                int floorBlock = blockAt(blocks, localX, feet - 1, localZ);
                int colour;
                int difference = feet - reference;
                if (palette != null) {
                    // BetterMap palette: floor above, level with, or below the player.
                    colour = difference >= 3 ? palette[PALETTE_FLOOR_HIGH] : difference <= -3 ? palette[PALETTE_FLOOR_LOW] : palette[PALETTE_FLOOR_MID];
                } else {
                    // Hytale block colour, brighter above the player and darker below.
                    colour = shade(blockColour(tables, floorBlock, tints, localX, localZ),
                            DapperMapUtil.clamp(100 + difference * 5, 50, 130) / 100.0F);
                }
                // Relief: a floor below its west or north neighbour is shaded, one above it lit.
                int west = pixelX > 0 ? standingY[i - 1] : Integer.MIN_VALUE, north = pixelZ > 0 ? standingY[i - size] : Integer.MIN_VALUE;
                float relief = 1.0F;
                if (west != Integer.MIN_VALUE) relief *= west > feet ? 0.86F : west < feet ? 1.08F : 1.0F;
                if (north != Integer.MIN_VALUE) relief *= north > feet ? 0.9F : north < feet ? 1.05F : 1.0F;
                if (relief != 1.0F) colour = shade(colour, relief);
                // Water or lava over the floor: tint with the fluid, more for deeper fluid.
                int fluidId = fluidAt(fluids, localX, feet, localZ);
                if (fluidId != 0) {
                    int depth = 1;
                    while (depth < 6 && fluidAt(fluids, localX, feet + depth, localZ) == fluidId) depth++;
                    colour = fluidColour(tables, colour, fluidId, depth, palette);
                }
                argb[i] = colour;
            }
        }
        // FNV-1a over the pixels: what the probe compares to spot a changed chunk.
        long hash = DapperMapUtil.FNV64_OFFSET;
        for (int pixel : argb) hash = (hash ^ pixel) * 0x100000001B3L;
        return new Tile(argb, size, hash == 0L ? 1L : hash, signature, now, fluid);
    }

    /** {@code bits} moved up by {@code shift}, or down when it is negative (within 64 either way). */
    private static long shiftBits(long bits, int shift) {
        return shift >= 0 ? bits << shift : bits >>> -shift;
    }

    /**
     * Bit the player would stand at (an open block with a solid one below it and an open one above)
     * nearest {@code reference}, the lower one when two are equally near; -1 when there is none.
     * {@code solid} and {@code open}: one column's blocks, one bit per height. Unknown blocks are
     * in neither, so nothing stands on or in them.
     */
    private static int nearestStanding(long solid, long open, int reference) {
        long standing = solid << 1 & open & open >>> 1;
        long atOrBelow = standing & (2L << reference) - 1L, above = standing >>> reference + 1;
        // The highest bit at or below the reference, and the lowest bit above it.
        int below = atOrBelow == 0L ? -1 : 63 - Long.numberOfLeadingZeros(atOrBelow);
        if (above == 0L) return below;
        int higher = reference + 1 + Long.numberOfTrailingZeros(above);
        return below >= 0 && reference - below <= higher - reference ? below : higher;
    }

    /** Rock (solid at the reference or head height), open space, or empty when unknown. Bits as above. */
    private static int rockOrOpen(long solid, long known, int reference, int[] palette) {
        if ((known >>> reference & 3L) == 0L) return 0; // Not loaded: left empty.
        boolean rock = (solid >>> reference & 3L) != 0L;
        if (palette != null) return rock ? palette[PALETTE_WALL] : palette[PALETTE_OPEN];
        return rock ? ROCK : OPEN;
    }

    /**
     * Heights of a section needed before it is read in bulk. Hytale's bulk read always covers the
     * whole section, so a thinner slice, or a sparse sample at wide zooms, is faster block by block.
     */
    private static final int BULK_READ_HEIGHTS = 6;

    /**
     * Which blocks of a section collide: one number per pixel's column, bit = height in the
     * section. Only heights {@code from..to} are needed; other bits may be set or not.
     */
    private static int[] solidColumns(AssetTables tables, BlockSection section, int from, int to, int step) {
        int size = ChunkUtil.SIZE / step;
        int[] solid = new int[size * size];
        if (step == 1 && to - from + 1 >= BULK_READ_HEIGHTS) {
            // One pass under one lock (columns come in pixel order); Hytale builds its own map
            // images this way. The second output, opaque blocks, isn't used.
            section.columnOccupancy(block -> blockClass(tables, block), solid, new int[solid.length]);
            return solid;
        }
        for (int i = 0; i < solid.length; i++) {
            int x = i % size * step, z = i / size * step, bits = 0;
            for (int y = from; y <= to; y++)
                if ((blockClass(tables, section.get(x, y, z)) & HeightmapColumn.CLASS_COLLIDES) != 0) bits |= 1 << y;
            solid[i] = bits;
        }
        return solid;
    }

    /** Block id at a local position, or -1 when its section isn't loaded. */
    private static int blockAt(BlockSection[] blocks, int localX, int y, int localZ) {
        if (y < 0 || y >= WORLD_HEIGHT) return -1;
        BlockSection section = blocks[ChunkUtil.indexSection(y)];
        return section == null ? -1 : section.get(localX, y & 31, localZ);
    }

    /** Fluid id at a local position (0 = none or unknown). */
    private static int fluidAt(FluidSection[] fluids, int localX, int y, int localZ) {
        if (y < 0 || y >= WORLD_HEIGHT) return 0;
        FluidSection section = fluids[ChunkUtil.indexSection(y)];
        return section == null ? 0 : section.getFluidId(localX, y & 31, localZ);
    }

    // ---------------------------------------------------------------------------------
    // Block classes and colours (cached; Hytale's own data)
    // ---------------------------------------------------------------------------------

    /**
     * Block and fluid data looked up from Hytale's assets, filled in as blocks are first seen.
     * Replaced as a whole when assets reload, so an image still being built with the old data can
     * neither put it back nor leave a stale image behind (the generation is part of its signature).
     * The tables are shared between render threads: two filling one at once only repeat a lookup.
     */
    private static final class AssetTables {
        private static final AtomicLong GENERATIONS = new AtomicLong();
        /** Different for every set of tables. */
        final long generation = GENERATIONS.incrementAndGet();
        /** Hytale's block class flags by block id, stored +1 (0 = not looked up yet). */
        volatile int[] blockClasses = new int[0];
        /**
         * Colour per block id (ARGB; 0 = not looked up yet, {@link #TINTED} = depends on the biome
         * tint, see {@link #tintedColours}). Most cave blocks aren't tinted, so a pixel's colour is
         * usually one array read.
         */
        volatile int[] blockColours = new int[0];
        /** Colours of biome-tinted blocks by (block id, tint). */
        final ConcurrentHashMap<Long, Integer> tintedColours = new ConcurrentHashMap<>();
        /** Fluid colour and lava flag by fluid id: {ARGB, 1 for lava}. */
        final ConcurrentHashMap<Integer, int[]> fluidColours = new ConcurrentHashMap<>();
    }

    /** The block data in use; replaced by {@link #clear}. */
    private static volatile AssetTables assetTables = new AssetTables();

    /** Hytale's collides/opaque flags for a block id (HeightmapColumn.BLOCK_CLASS), cached. */
    private static int blockClass(AssetTables tables, int block) {
        if (block <= 0) return 0; // Empty.
        int[] classes = tables.blockClasses;
        if (block < classes.length && classes[block] != 0) return classes[block] - 1;
        int flags;
        try {
            flags = HeightmapColumn.BLOCK_CLASS.applyAsInt(block);
        } catch (RuntimeException unknown) {
            flags = 0;
        }
        if (block < 1 << 16) { // Ids are small; grow the table on demand.
            if (block >= classes.length) classes = Arrays.copyOf(classes, Math.max(block + 1, classes.length * 2));
            classes[block] = flags + 1;
            tables.blockClasses = classes;
        }
        return flags;
    }

    /** Marks a biome-tinted block in {@link AssetTables#blockColours} (never a real colour: alpha is 0). */
    private static final int TINTED = 1;

    /** A block's map colour, as Hytale's surface map colours it (biome tint included where it applies). */
    private static int blockColour(AssetTables tables, int block, BlockChunk tints, int localX, int localZ) {
        if (block <= 0) return FALLBACK_BLOCK;
        int[] colours = tables.blockColours;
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
                if (block >= colours.length) colours = Arrays.copyOf(colours, Math.max(block + 1, colours.length * 2));
                colours[block] = known;
                tables.blockColours = colours;
            }
            if (!tinted) return known;
        }
        int tint = 0;
        try {
            if (tints != null) tint = tints.getTint(localX, localZ);
        } catch (RuntimeException | LinkageError ignored) {
            // No tint data: the untinted colour.
        }
        long key = (long) block << 32 | (tint & 0xFFFFFFFFL);
        Integer colour = tables.tintedColours.get(key);
        if (colour == null) {
            BlockType type = null;
            try { type = BlockType.getAssetMap().getAsset(block); } catch (RuntimeException | LinkageError ignored) { }
            colour = colourOf(block, tint, type);
            DapperMapUtil.putBounded(tables.tintedColours, key, colour, 8192);
        }
        return colour;
    }

    /** Hytale's surface-map colour for a block and tint, else its particle colour, else grey. */
    private static int colourOf(int block, int tint, BlockType type) {
        if (type == null) return FALLBACK_BLOCK; // Hytale colours an unknown block black.
        int colour = hytaleBlockColour(block, tint);
        return colour != 0 ? colour : particleColour(type);
    }

    // Hytale's own map colour function (ImageBuilder.getBlockColor, package-private), for exact
    // surface-map colours. Looked up once; the particle colour is the fallback if it moves.
    private static final Method GET_BLOCK_COLOR;
    private static final Constructor<?> NEW_COLOR;
    private static final Field COLOR_R, COLOR_G, COLOR_B;
    static {
        Method method = null;
        Constructor<?> constructor = null;
        Field r = null, g = null, b = null;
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
            Color colour = type == null ? null : type.getParticleColor();
            if (colour == null) return FALLBACK_BLOCK;
            return 0xFF000000 | DapperMapUtil.rgb(colour);
        } catch (RuntimeException | LinkageError unavailable) {
            return FALLBACK_BLOCK;
        }
    }

    /**
     * A floor colour seen through {@code depth} blocks of fluid: Hytale's fluid colour (or the
     * BetterMap palette's water and lava colours) laid over it, stronger for deeper fluid.
     */
    private static int fluidColour(AssetTables tables, int floor, int fluidId, int depth, int[] palette) {
        int[] fluid = tables.fluidColours.computeIfAbsent(fluidId, DynamicCaveRenderer::lookupFluid);
        boolean lava = fluid[1] == 1;
        if (palette != null) return lava ? palette[PALETTE_LAVA] : depth <= 2 ? palette[PALETTE_WATER_SHALLOW] : palette[PALETTE_WATER_DEEP];
        if (lava) return fluid[0]; // Lava hides the floor.
        return mix(floor, fluid[0], Math.min(0.85F, 0.45F + 0.07F * depth));
    }

    /** Reads a fluid's colour from Hytale's assets, with water blue or lava orange when it has none. */
    private static int[] lookupFluid(int fluidId) {
        try {
            Fluid fluid = Fluid.getAssetMap().getAsset(fluidId);
            if (fluid == null) return new int[]{0xFF3A6EA5, 0};
            boolean lava = fluid.hasEffect(ShaderType.Lava);
            Color colour = fluid.getParticleColor();
            int argb = colour == null ? (lava ? 0xFFE0661A : 0xFF3A6EA5)
                    : 0xFF000000 | DapperMapUtil.rgb(colour);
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
    public static final int PALETTE_FLOOR_HIGH = 0, PALETTE_FLOOR_MID = 1, PALETTE_FLOOR_LOW = 2, PALETTE_WALL = 3, PALETTE_OPEN = 4,
            PALETTE_LAVA = 5, PALETTE_WATER_SHALLOW = 6, PALETTE_WATER_DEEP = 7;
}
