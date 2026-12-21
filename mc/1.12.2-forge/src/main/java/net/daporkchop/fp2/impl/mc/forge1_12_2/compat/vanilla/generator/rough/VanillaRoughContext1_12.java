/*
 * Adapted from The MIT License (MIT)
 *
 * Copyright (c) 2020-2024 DaPorkchop_
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy,
 * modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software
 * is furnished to do so, subject to the following conditions:
 *
 * Any persons and/or organizations using this software must include the above copyright notice and this permission notice,
 * provide sufficient credit to the original authors of the project (IE: DaPorkchop_), as well as provide a link to the original project.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS
 * BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough;

import lombok.NonNull;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.api.world.registry.FExtendedStateRegistryData;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.biome.ATBiomeProvider1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.gen.layer.ATGenLayer1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRRoughStructures1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRTerrainAccess1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCRoughStructures1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.biome.BiomeHelper;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.biome.IBiomeProvider;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.biome.weight.BiomeWeightHelper;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.biome.weight.VanillaBiomeWeightHelper;
import net.minecraft.init.Biomes;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.gen.ChunkGeneratorSettings;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import net.minecraft.world.gen.layer.GenLayer;
import net.minecraft.world.gen.layer.GenLayerVoronoiZoom;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static java.lang.Math.*;
import static net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.VanillaTerrainGenConstants1_12.*;
import static net.daporkchop.lib.common.math.PMath.*;
import static net.daporkchop.lib.common.util.PValidation.*;

/**
 * Holds the initialized state for a vanilla {@code ChunkGeneratorOverworld} emulation context,
 * including procedural biome-aware trees, far-LOD forest canopy, and vanilla surface/visible structure silhouettes.
 * <p>
 * Not thread-safe (owned by a thread-local in {@link VanillaRoughGenerator1_12}).
 *
 * @author DaPorkchop_
 */
public class VanillaRoughContext1_12 implements CQRTerrainAccess1_12 {
    public final int size;
    public final int[] biomes; //fp2 biome ids
    public final int[] vanillaBiomes; //raw vanilla biome ids

    protected final FGameRegistry registry;
    protected final FExtendedStateRegistryData extStateData;
    protected final VanillaRoughStates1_12 states;
    protected final VanillaMesaSurface1_12 mesaSurface;
    protected final VanillaRoughStructures1_12 structures;
    protected final CQRRoughStructures1_12 cqrStructures;
    protected final RCWorldSnapshot1_12 rcSnapshot;
    protected final RCRoughStructures1_12 rcStructures;
    private final RCRoughStructures1_12.TreeExclusionPredicate nonRcTreeExclusion = this::excludesTreesNonRC;
    protected final VanillaRoughTrees1_12 trees;

    protected final IBiomeProvider biomeProvider;
    protected final BiomeWeightHelper weightHelper;
    private final boolean voronoiExact;
    private final long voronoiSeed;

    //32x32 (1:4 scale = 128x128 blocks = 8x8 chunks) tiled genBiomes cache (8x8 toroidal = 64x64 chunks conflict-free)
    private static final int GEN_TILE_SHIFT = 5;
    private static final int GEN_TILE_SIZE = 1 << GEN_TILE_SHIFT; //32
    private static final int GEN_TILE_MASK = GEN_TILE_SIZE - 1;
    private static final int GEN_TILE_AREA = GEN_TILE_SIZE * GEN_TILE_SIZE;
    private static final int GEN_CACHE_SIDE = 8;
    private static final int GEN_CACHE_SIDE_MASK = GEN_CACHE_SIDE - 1;
    private static final int GEN_CACHE_SLOTS = GEN_CACHE_SIDE * GEN_CACHE_SIDE;
    private final long[] genTileKeys = new long[GEN_CACHE_SLOTS];
    private final int[][] genTileData = new int[GEN_CACHE_SLOTS][];
    private int[] genGridScratch = new int[0];

    //16x16 (1:4 scale = 64x64 blocks = 4x4 chunks = 1 L2 tile) cached node-density blocks (L0..L2):
    //  4x4 per-thread L1 (256x256 blocks) backed by optional 16x16 shared lock-free L2 (1024x1024 blocks across all worker threads).
    public static final int DENS_L2_SIDE = 16;
    public static final int DENS_L2_MASK = DENS_L2_SIDE - 1;
    public static final int DENS_L2_SLOTS = DENS_L2_SIDE * DENS_L2_SIDE;
    private static final int DENS_BLOCK_SHIFT = 4;
    private static final int DENS_BLOCK_SIZE = 1 << DENS_BLOCK_SHIFT; //16
    private static final int DENS_BLOCK_MASK = DENS_BLOCK_SIZE - 1;
    private static final int DENS_BLOCK_AREA = DENS_BLOCK_SIZE * DENS_BLOCK_SIZE; //256
    private static final int DENS_L1_SIDE = 4;
    private static final int DENS_L1_MASK = DENS_L1_SIDE - 1;
    private static final int DENS_L1_SLOTS = DENS_L1_SIDE * DENS_L1_SIDE;
    private final DensityBlock[] densL1 = new DensityBlock[DENS_L1_SLOTS];
    private final AtomicReferenceArray<DensityBlock> sharedDensL2;
    private final double[] blockHeightsScratch = new double[DENS_BLOCK_AREA];
    private final double[] blockVarsScratch = new double[DENS_BLOCK_AREA];
    private final double[] blockDepthScratch = new double[DENS_BLOCK_AREA];
    private final double[] blockMinScratch = new double[DENS_BLOCK_AREA * COLUMN_NODES];
    private final double[] blockMaxScratch = new double[DENS_BLOCK_AREA * COLUMN_NODES];
    private final double[] blockMainScratch = new double[DENS_BLOCK_AREA * COLUMN_NODES];

    protected final ChunkGeneratorSettings settings;

    protected final FastOctaveNoise1_12 minLimitNoise;
    protected final FastOctaveNoise1_12 maxLimitNoise;
    protected final FastOctaveNoise1_12 mainNoise;
    protected final NoiseGeneratorPerlin surfaceNoise;
    protected final NoiseGeneratorOctaves depthNoise;

    protected double[] heights; //weighted raw biome heights (settings-space)
    protected double[] variations; //weighted raw biome variations (settings-space)
    protected double[] depthShaped; //shaped depth contribution (d7) per column

    //vanilla's y lattice has 33 nodes (y indices 0..32)
    protected static final int COLUMN_NODES = 33;

    //lowest detail level for which the raw density field is replaced by a signed height field.
    protected static final int HEIGHT_FIELD_LEVEL = 4;

    //reusable bulk noise regions (grid space)
    protected double[] minRegion = new double[0];
    protected double[] maxRegion = new double[0];
    protected double[] mainRegion = new double[0];
    protected double[] depthRawScratch = new double[0];
    protected double[] regionDensity = new double[0];
    protected double[] regionNodeHeights = new double[0];
    private int regionMaxSolidNodeY;
    private int regionMinAirNodeY;
    private double hfMinH;
    private double hfMaxH;
    protected int regionNX;
    protected int regionNY;
    protected int regionNZ;
    protected int regionGX0;
    protected int regionGZ0;
    protected int regionHStride; //column spacing in vanilla lattice units (1, or step/4 for level >= GTH_SHIFT)
    protected final double[] colBuf = new double[COLUMN_NODES]; //scratch for a single column of octave noise
    protected double[] columnHeights; //per-column surface heights (size * size)
    protected int[] nodeBiomes = new int[0];
    private final int[] nz0Buf;
    private final double[] tzBuf;
    private final int[] vanillaToFp2BiomeId = new int[256];
    private final int fallbackFp2BiomeId;

    //Per-lattice-point block state overrides for trees & structures (size^3)
    protected final int[] stateOverride;
    protected boolean hasStateOverrides;
    protected boolean hasSeaLanterns;

    //Coarse-LOD (level >= 3) forest canopy height & leaf state per column (size * size)
    protected final double[] canopyHeights;
    protected final int[] canopyStates;
    protected boolean hasCanopy;
    private int canopyMinY;
    private int canopyMaxY;

    //Single-column scratch & 64x64 conflict-free 2D spatial cache (256x256 blocks) for exact surfaceY queries
    private static final int SURF_CACHE_SIDE = 64;
    private static final int SURF_CACHE_SIDE_MASK = SURF_CACHE_SIDE - 1;
    private static final int SURF_CACHE_SIZE = SURF_CACHE_SIDE * SURF_CACHE_SIDE;
    private final long[] surfCacheKeys = new long[SURF_CACHE_SIZE];
    private final boolean[] surfCacheValid = new boolean[SURF_CACHE_SIZE];
    private final double[] surfCacheVals = new double[SURF_CACHE_SIZE];
    private final int[] singleBiomeScratch = new int[1];
    private final int[] singleSmoothBiomes;
    private final double[] singleHeightScratch = new double[1];
    private final double[] singleVarScratch = new double[1];
    private final double[] singleDepthScratch = new double[1];
    private final double[] singleMinBuf = new double[COLUMN_NODES];
    private final double[] singleMaxBuf = new double[COLUMN_NODES];
    private final double[] singleMainBuf = new double[COLUMN_NODES];
    private final double[] singleSurfaceNoise = new double[1];

    //current initialization position (block space, includes CACHE_MIN padding)
    protected int baseX;
    protected int baseY;
    protected int baseZ;
    protected int level = -1;

    public VanillaRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size) {
        this(registry, world, size, null, null);
    }

    public VanillaRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size, CQRWorldSnapshot1_12 cqrSnapshot) {
        this(registry, world, size, cqrSnapshot, null);
    }

    public VanillaRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size, CQRWorldSnapshot1_12 cqrSnapshot, RCWorldSnapshot1_12 rcSnapshot) {
        this(registry, world, size, cqrSnapshot, rcSnapshot, null);
    }

    public VanillaRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size, CQRWorldSnapshot1_12 cqrSnapshot, RCWorldSnapshot1_12 rcSnapshot, AtomicReferenceArray<DensityBlock> sharedDensL2) {
        this.size = notNegative(size, "size");
        this.sharedDensL2 = sharedDensL2;
        this.biomes = new int[this.size * this.size];
        this.vanillaBiomes = new int[this.size * this.size];
        this.columnHeights = new double[this.size * this.size];
        this.stateOverride = new int[this.size * this.size * this.size];
        this.canopyHeights = new double[this.size * this.size];
        this.canopyStates = new int[this.size * this.size];
        this.nz0Buf = new int[this.size];
        this.tzBuf = new double[this.size];
        Arrays.fill(this.genTileKeys, Long.MIN_VALUE);

        this.registry = registry;
        this.extStateData = registry.extendedStateRegistryData();
        this.fallbackFp2BiomeId = registry.biome2id(Biomes.PLAINS);
        for (int i = 0; i < this.vanillaToFp2BiomeId.length; i++) {
            Biome b = FastRegistry.getBiome(i);
            int id = b != null ? registry.biome2id(b) : -1;
            this.vanillaToFp2BiomeId[i] = id >= 0 ? id : this.fallbackFp2BiomeId;
        }
        this.states = new VanillaRoughStates1_12(registry);
        long seed = world.getSeed();
        this.mesaSurface = new VanillaMesaSurface1_12(seed, this.states);

        String generatorOptions = world.getWorldInfo().getGeneratorOptions();
        this.settings = ChunkGeneratorSettings.Factory.jsonToFactory(generatorOptions).build();

        BiomeProvider mcProvider = world.getBiomeProvider();
        this.biomeProvider = BiomeHelper.from(mcProvider);
        boolean vExact = false;
        long vSeed = 0L;
        if (!mcProvider.isFixedBiome() && mcProvider.getClass() == BiomeProvider.class) {
            GenLayer gGen = ((ATBiomeProvider1_12) mcProvider).getGenBiomes();
            GenLayer gIdx = ((ATBiomeProvider1_12) mcProvider).getBiomeIndexLayer();
            if (gIdx != null && gIdx.getClass() == GenLayerVoronoiZoom.class && ((ATGenLayer1_12) gIdx).getParent() == gGen) {
                vExact = true;
                vSeed = ((ATGenLayer1_12) gIdx).getWorldGenSeed();
            }
        }
        this.voronoiExact = vExact;
        this.voronoiSeed = vSeed;
        this.weightHelper = new VanillaBiomeWeightHelper(
                this.settings.biomeDepthOffSet, this.settings.biomeDepthWeight,
                this.settings.biomeScaleOffset, this.settings.biomeScaleWeight,
                2);
        this.singleSmoothBiomes = new int[this.weightHelper.smoothDiameter() * this.weightHelper.smoothDiameter()];

        int seaLevel = world.getSeaLevel();
        boolean mapFeatures = world.getWorldInfo().isMapFeaturesEnabled();
        this.structures = new VanillaRoughStructures1_12(
                seed, seaLevel, mapFeatures,
                this.settings.useVillages, this.settings.useTemples,
                this.settings.useMonuments, this.settings.useMansions,
                this.settings.useMineShafts,
                this.states, this.biomeProvider);
        int baseTreePad = 9;
        int structExclPad = (rcSnapshot != null && rcSnapshot.hasAnyDecoration)
                ? max(baseTreePad, max(rcSnapshot.maxDecHalfExtent + 4, baseTreePad + (rcSnapshot.maxDecHalfExtent >>> 1) + 2) + 2)
                : baseTreePad;
        this.structures.setMinExclusionSearchPad(structExclPad);
        this.cqrStructures = cqrSnapshot != null ? new CQRRoughStructures1_12(cqrSnapshot, structExclPad) : null;
        this.rcSnapshot = rcSnapshot;
        this.rcStructures = rcSnapshot != null ? new RCRoughStructures1_12(rcSnapshot, baseTreePad) : null;
        this.trees = new VanillaRoughTrees1_12(seed, seaLevel, this.states);

        //create our own noise generators with the world seed, in EXACTLY the same order as
        //  ChunkGeneratorOverworld's constructor does.
        Random rand = new Random(seed);
        this.minLimitNoise = new FastOctaveNoise1_12(rand, 16);
        this.maxLimitNoise = new FastOctaveNoise1_12(rand, 16);
        this.mainNoise = new FastOctaveNoise1_12(rand, 8);
        this.surfaceNoise = new NoiseGeneratorPerlin(rand, 4);
        new NoiseGeneratorOctaves(rand, 10); //scaleNoise
        this.depthNoise = new NoiseGeneratorOctaves(rand, 16);
        new NoiseGeneratorOctaves(rand, 8); //forestNoise

        this.heights = new double[this.size * this.size];
        this.variations = new double[this.size * this.size];
        this.depthShaped = new double[this.size * this.size];
        this.surfaceNoiseCache = new double[this.size * this.size];
        this.surfaceNoiseValid = new boolean[this.size * this.size];
    }

    private final double[] surfaceNoiseCache;
    private final boolean[] surfaceNoiseValid;

    /**
     * Initializes this context at the given position.
     *
     * @param baseX the base X coordinate (in blocks, already includes cache padding)
     * @param baseZ the base Z coordinate (in blocks, already includes cache padding)
     * @param level the detail level
     */
    public void init(int baseX, int baseZ, int level) {
        if (this.baseX == baseX && this.baseZ == baseZ && this.level == level) {
            return; //already initialized to the given position, we don't need to do anything
        }

        this.baseX = baseX;
        this.baseZ = baseZ;
        this.level = level;
        Arrays.fill(this.surfaceNoiseValid, false);

        int hStep = 1 << level;
        int spanBlocks = (this.size - 1) * hStep;

        // 1 & 2. Exact 4x4 lattice nodes + biomes & weighted heights/variations
        if (level >= GTH_SHIFT) {
            this.regionGX0 = Math.floorDiv(baseX, GTH_SIZE);
            this.regionGZ0 = Math.floorDiv(baseZ, GTH_SIZE);
            this.regionHStride = hStep >> GTH_SHIFT;
            this.regionNX = this.regionNZ = this.size;
        } else {
            this.regionGX0 = Math.floorDiv(baseX - 1, GTH_SIZE);
            this.regionGZ0 = Math.floorDiv(baseZ - 1, GTH_SIZE);
            this.regionHStride = 1;
            int maxGX = Math.floorDiv(baseX + spanBlocks - 1, GTH_SIZE);
            int maxGZ = Math.floorDiv(baseZ + spanBlocks - 1, GTH_SIZE);
            int n = Math.max(maxGX - this.regionGX0, maxGZ - this.regionGZ0) + 2;
            this.regionNX = this.regionNZ = n;
        }

        this.regionNY = COLUMN_NODES;

        if (this.regionHStride == 1) {
            //L0..L2 fast path: assemble regionDensity, regionNodeHeights, and nodeBiomes from 16x16 cached DensityBlocks
            //  (eliminating tile overlap recomputation, cross-level L2/L1/L0 duplication, and cross-thread duplication).
            int rnx = this.regionNX;
            int rnz = this.regionNZ;
            int nodeCount = rnx * rnz;
            this.nodeBiomes = ensureCapacity(this.nodeBiomes, nodeCount);
            double[] regDens = this.regionDensity = ensureCapacity(this.regionDensity, nodeCount * COLUMN_NODES);
            double[] nodeHeights = this.regionNodeHeights = ensureCapacity(this.regionNodeHeights, nodeCount);

            int maxSolidNy = -1;
            int minAirNy = COLUMN_NODES;

            int gxStart = this.regionGX0;
            int gzStart = this.regionGZ0;
            int gxEnd = gxStart + rnx - 1;
            int gzEnd = gzStart + rnz - 1;
            int bxMin = gxStart >> DENS_BLOCK_SHIFT;
            int bxMax = gxEnd >> DENS_BLOCK_SHIFT;
            int bzMin = gzStart >> DENS_BLOCK_SHIFT;
            int bzMax = gzEnd >> DENS_BLOCK_SHIFT;

            for (int bx = bxMin; bx <= bxMax; bx++) {
                int blkGx0 = bx << DENS_BLOCK_SHIFT;
                int xLo = max(gxStart, blkGx0);
                int xHi = min(gxEnd, blkGx0 + DENS_BLOCK_SIZE - 1);
                for (int bz = bzMin; bz <= bzMax; bz++) {
                    int blkGz0 = bz << DENS_BLOCK_SHIFT;
                    int zLo = max(gzStart, blkGz0);
                    int zHi = min(gzEnd, blkGz0 + DENS_BLOCK_SIZE - 1);
                    DensityBlock blk = this.getOrBuildDensityBlock(bx, bz);
                    int runZ = zHi - zLo + 1;
                    int srcZ0 = zLo - blkGz0;
                    int dstZ0 = zLo - gzStart;

                    for (int gx = xLo; gx <= xHi; gx++) {
                        int srcRow = ((gx - blkGx0) << DENS_BLOCK_SHIFT) + srcZ0;
                        int dstRow = (gx - gxStart) * rnz + dstZ0;
                        System.arraycopy(blk.density, srcRow * COLUMN_NODES, regDens, dstRow * COLUMN_NODES, runZ * COLUMN_NODES);
                        System.arraycopy(blk.heights, srcRow, nodeHeights, dstRow, runZ);
                        System.arraycopy(blk.rawBiomes, srcRow, this.nodeBiomes, dstRow, runZ);
                        for (int k = 0; k < runZ; k++) {
                            int hs = blk.maxSolidNy[srcRow + k];
                            if (hs > maxSolidNy) {
                                maxSolidNy = hs;
                            }
                            int la = blk.minAirNy[srcRow + k];
                            if (la < minAirNy) {
                                minAirNy = la;
                            }
                        }
                    }
                }
            }
            this.regionMaxSolidNodeY = maxSolidNy;
            this.regionMinAirNodeY = minAirNy;
            this.fillColumnHeightsFromNodes();

            if (level == GTH_SHIFT) {
                //L2: voxel grid coincides with 1:4 lattice nodes
                for (int i = 0, len = this.size * this.size; i < len; i++) {
                    int rawId = this.nodeBiomes[i];
                    this.vanillaBiomes[i] = rawId;
                    this.biomes[i] = this.toFp2BiomeId(rawId);
                }
            } else if (this.voronoiExact) {
                //L0..L1: exact Voronoi zoom directly over the cached 1:4 tiles (zero extra GenLayer calls)
                for (int dx = 0; dx < this.size; dx++) {
                    int wx = baseX + (dx << level);
                    int rowOff = dx * this.size;
                    for (int dz = 0; dz < this.size; dz++) {
                        int rawId = this.sampleVoronoiExactBiome(wx, baseZ + (dz << level));
                        this.vanillaBiomes[rowOff + dz] = rawId;
                        this.biomes[rowOff + dz] = this.toFp2BiomeId(rawId);
                    }
                }
            } else {
                this.biomeProvider.generateBiomes(baseX, baseZ, level, this.size, this.biomes);
                for (int i = 0, len = this.size * this.size; i < len; i++) {
                    int rawId = this.biomes[i];
                    this.vanillaBiomes[i] = rawId;
                    this.biomes[i] = this.toFp2BiomeId(rawId);
                }
            }
        } else {
            this.biomeProvider.generateBiomesAndWeightedHeightsVariations(
                    baseX, baseZ, level, this.size, this.biomes,
                    this.heights = ensureCapacity(this.heights, this.size * this.size),
                    this.variations = ensureCapacity(this.variations, this.size * this.size),
                    this.weightHelper);
            for (int i = 0, len = this.size * this.size; i < len; i++) {
                int rawId = this.biomes[i];
                this.vanillaBiomes[i] = rawId;
                this.biomes[i] = this.toFp2BiomeId(rawId);
            }

            //depthShaped at coarse lattice nodes
            int nodeCount = this.regionNX * this.regionNZ;
            this.depthShaped = ensureCapacity(this.depthShaped, nodeCount);
            this.depthRawScratch = ensureExactLength(this.depthRawScratch, nodeCount);
            int s = this.regionHStride;
            double[] depthRaw = this.depthNoise.generateNoiseOctaves(
                    this.depthRawScratch, Math.floorDiv(this.regionGX0, s), Math.floorDiv(this.regionGZ0, s), this.regionNX, this.regionNZ,
                    this.settings.depthNoiseScaleX * s, this.settings.depthNoiseScaleZ * s, this.settings.depthNoiseScaleExponent);
            for (int i = 0; i < nodeCount; i++) {
                this.depthShaped[i] = shapeDepth(depthRaw[i]);
            }

            //3D noise columns at coarse stride
            double coordScale = this.settings.coordinateScale;
            double heightScale = this.settings.heightScale;
            double mainScaleX = this.settings.coordinateScale / this.settings.mainNoiseScaleX;
            double mainScaleY = this.settings.heightScale / this.settings.mainNoiseScaleY;
            double mainScaleZ = this.settings.coordinateScale / this.settings.mainNoiseScaleZ;
            int totalNodes = nodeCount * COLUMN_NODES;
            this.minRegion = ensureCapacity(this.minRegion, totalNodes);
            this.maxRegion = ensureCapacity(this.maxRegion, totalNodes);
            this.mainRegion = ensureCapacity(this.mainRegion, totalNodes);

            for (int ix = 0; ix < this.regionNX; ix++) {
                int gx = this.regionGX0 + ix * this.regionHStride;
                for (int iz = 0; iz < this.regionNZ; iz++) {
                    int gz = this.regionGZ0 + iz * this.regionHStride;
                    int idx = (ix * this.regionNZ + iz) * COLUMN_NODES;

                    this.minLimitNoise.generate3D(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                    System.arraycopy(this.colBuf, 0, this.minRegion, idx, COLUMN_NODES);
                    this.maxLimitNoise.generate3D(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                    System.arraycopy(this.colBuf, 0, this.maxRegion, idx, COLUMN_NODES);
                    this.mainNoise.generate3D(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);
                    System.arraycopy(this.colBuf, 0, this.mainRegion, idx, COLUMN_NODES);
                }
            }

            this.computeColumnHeights(this.settings.baseSize, this.settings.stretchY, this.settings.lowerLimitScale, this.settings.upperLimitScale);
        }

        // 6. Prepare structures & trees/canopy for this tile column
        this.structures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this);
        if (this.cqrStructures != null) {
            this.cqrStructures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this);
        }
        if (this.rcStructures != null) {
            this.rcStructures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this, this.nonRcTreeExclusion);
        }

        this.hasCanopy = false;
        this.canopyMinY = Integer.MAX_VALUE;
        this.canopyMaxY = Integer.MIN_VALUE;
        this.hfMinH = Double.POSITIVE_INFINITY;
        this.hfMaxH = Double.NEGATIVE_INFINITY;
        if (level <= 2) {
            this.trees.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this, this.structures);
        } else {
            //Precompute coarse-LOD forest canopy per column
            int cMinY = Integer.MAX_VALUE;
            int cMaxY = Integer.MIN_VALUE;
            double hMin = Double.POSITIVE_INFINITY;
            double hMax = Double.NEGATIVE_INFINITY;
            for (int dx = 0; dx < this.size; dx++) {
                int wx = baseX + (dx << level);
                for (int dz = 0; dz < this.size; dz++) {
                    int wz = baseZ + (dz << level);
                    int colIdx = dx * this.size + dz;
                    double surf = this.columnHeights[colIdx];
                    double ch = 0.0d;
                    if (surf > -500.0d && !this.excludesTrees(wx, wz)) {
                        int rawBiome = this.vanillaBiomes[colIdx];
                        ch = this.trees.canopyHeight(rawBiome, wx, wz, surf);
                        this.canopyHeights[colIdx] = ch;
                        if (ch > 0.0d) {
                            this.canopyStates[colIdx] = this.trees.canopyLeafState(rawBiome, wx, wz);
                            this.hasCanopy = true;
                            int loY = (int) Math.floor(surf) - hStep;
                            int hiY = (int) Math.ceil(surf + ch) + hStep;
                            if (loY < cMinY) {
                                cMinY = loY;
                            }
                            if (hiY > cMaxY) {
                                cMaxY = hiY;
                            }
                        } else {
                            this.canopyStates[colIdx] = 0;
                        }
                    } else {
                        this.canopyHeights[colIdx] = 0.0d;
                        this.canopyStates[colIdx] = 0;
                    }
                    double effH = (surf > -500.0d) ? (surf + ch + 0.5d) : -1000.0d;
                    if (effH < hMin) {
                        hMin = effH;
                    }
                    if (effH > hMax) {
                        hMax = effH;
                    }
                }
            }
            this.canopyMinY = cMinY;
            this.canopyMaxY = cMaxY;
            this.hfMinH = hMin;
            this.hfMaxH = hMax;
        }
    }

    private boolean excludesTreesNonRC(int wx, int wz) {
        return this.structures.excludesTrees(wx, wz)
                || (this.cqrStructures != null && this.cqrStructures.excludesTrees(wx, wz));
    }

    /**
     * Returns {@code true} if {@code (wx, wz)} lies inside any active vanilla, CQR, or Recurrent Complex structure's tree-exclusion zone.
     */
    public boolean excludesTrees(int wx, int wz) {
        return this.excludesTreesNonRC(wx, wz)
                || (this.rcStructures != null && this.rcStructures.excludesTrees(wx, wz));
    }

    /**
     * Returns the fraction ({@code 0..1]) of vanilla trees or giant mushrooms left unreplaced by Recurrent Complex
     * in {@code vanillaBiomeId}.
     */
    public float rcVanillaTreeKeepFactor(int vanillaBiomeId, boolean isMushroom) {
        return this.rcSnapshot != null
                ? this.rcSnapshot.decorationVanillaKeepFactor(vanillaBiomeId, isMushroom ? RCWorldSnapshot1_12.DEC_BIG_SHROOM : RCWorldSnapshot1_12.DEC_TREE)
                : 1.0f;
    }

    private int getCachedGenBiome(int gx, int gz) {
        int tx = gx >> GEN_TILE_SHIFT;
        int tz = gz >> GEN_TILE_SHIFT;
        int slot = (tx & GEN_CACHE_SIDE_MASK) | ((tz & GEN_CACHE_SIDE_MASK) << 3);
        long key = (((long) tx) << 32) | (tz & 0xFFFFFFFFL);
        int[] tile = this.genTileData[slot];
        if (tile == null || this.genTileKeys[slot] != key) {
            if (tile == null) {
                tile = new int[GEN_TILE_AREA];
            }
            this.biomeProvider.generateBiomes(
                    tx << (GEN_TILE_SHIFT + GTH_SHIFT),
                    tz << (GEN_TILE_SHIFT + GTH_SHIFT),
                    GTH_SHIFT, GEN_TILE_SIZE, tile);
            this.genTileData[slot] = tile;
            this.genTileKeys[slot] = key;
        }
        //IBiomeProvider.generateBiomes writes X-major: [dx * size + dz]
        return tile[((gx & GEN_TILE_MASK) << GEN_TILE_SHIFT) | (gz & GEN_TILE_MASK)];
    }

    private int sampleVoronoiExactBiome(int wx, int wz) {
        int x = wx - 2;
        int z = wz - 2;
        int gx = x >> 2;
        int gz = z >> 2;

        //Uniform-biome fast path (~95% of world area): if all 4 surrounding 1:4 cells match, Voronoi always returns that biome
        int b00 = this.getCachedGenBiome(gx, gz);
        int b10 = this.getCachedGenBiome(gx + 1, gz);
        int b01 = this.getCachedGenBiome(gx, gz + 1);
        int b11 = this.getCachedGenBiome(gx + 1, gz + 1);
        if (b00 == b10 && b00 == b01 && b00 == b11) {
            return b00;
        }

        long rndX = (long) (gx << 2);
        long rndZ = (long) (gz << 2);
        long seed = this.voronoiSeed;

        long state = BiomeHelper.start(seed, rndX, rndZ);
        double rxz0 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d;
        state = BiomeHelper.update(state, seed);
        double rxz1 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d;

        state = BiomeHelper.start(seed, rndX + 4L, rndZ);
        double rXz0 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d + 4.0d;
        state = BiomeHelper.update(state, seed);
        double rXz1 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d;

        state = BiomeHelper.start(seed, rndX, rndZ + 4L);
        double rxZ0 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d;
        state = BiomeHelper.update(state, seed);
        double rxZ1 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d + 4.0d;

        state = BiomeHelper.start(seed, rndX + 4L, rndZ + 4L);
        double rXZ0 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d + 4.0d;
        state = BiomeHelper.update(state, seed);
        double rXZ1 = (BiomeHelper.nextInt(state, 1024) / 1024.0d - 0.5d) * 3.6d + 4.0d;

        double ddx = (double) (x & 3);
        double ddz = (double) (z & 3);
        double dxz = (ddz - rxz1) * (ddz - rxz1) + (ddx - rxz0) * (ddx - rxz0);
        double dXz = (ddz - rXz1) * (ddz - rXz1) + (ddx - rXz0) * (ddx - rXz0);
        double dxZ = (ddz - rxZ1) * (ddz - rxZ1) + (ddx - rxZ0) * (ddx - rxZ0);
        double dXZ = (ddz - rXZ1) * (ddz - rXZ1) + (ddx - rXZ0) * (ddx - rXZ0);

        if (dxz < dXz && dxz < dxZ && dxz < dXZ) {
            return b00;
        } else if (dXz < dxz && dXz < dxZ && dXz < dXZ) {
            return b10;
        } else if (dxZ < dxz && dxZ < dXz && dxZ < dXZ) {
            return b01;
        } else {
            return b11;
        }
    }

    @Override
    public int sampleExactBiome(int wx, int wz) {
        if (this.voronoiExact) {
            return this.sampleVoronoiExactBiome(wx, wz);
        }
        this.biomeProvider.generateBiomes(wx, wz, 0, 1, this.singleBiomeScratch);
        return this.singleBiomeScratch[0];
    }

    @Override
    public boolean isVanillaStructureInRange(int chunkX, int chunkZ, int radiusChunks, int structureMask) {
        return this.structures.isVanillaStructureInRange(chunkX, chunkZ, radiusChunks, structureMask);
    }

    /**
     * Samples the generation-layer (4-block lattice) vanilla biome ID at world position {@code (wx, wz)}.
     * Consistent across tile boundaries.
     */
    public int sampleNodeBiome(int wx, int wz) {
        int gx = Math.floorDiv(wx, GTH_SIZE);
        int gz = Math.floorDiv(wz, GTH_SIZE);
        if (this.level >= 0 && this.regionHStride == 1) {
            int nx = gx - this.regionGX0;
            int nz = gz - this.regionGZ0;
            if (nx >= 0 && nx < this.regionNX && nz >= 0 && nz < this.regionNZ) {
                return this.level == GTH_SHIFT
                        ? this.vanillaBiomes[nx * this.regionNZ + nz]
                        : this.nodeBiomes[nx * this.regionNZ + nz];
            }
        }
        return this.getCachedGenBiome(gx, gz);
    }

    /**
     * Computes the exact vanilla lattice surface height at {@code (wx, wz)} independent of the current tile bounds.
     * Uses the already-computed noise region when in-bounds, or a 64x64 conflict-free spatial cache otherwise.
     */
    public double sampleExactSurfaceY(int wx, int wz) {
        int gx = Math.floorDiv(wx, GTH_SIZE);
        int gz = Math.floorDiv(wz, GTH_SIZE);

        //Fast path: column already computed in current tile's noise region (level <= GTH_SHIFT has regionHStride == 1)
        if (this.level >= 0 && this.regionHStride == 1) {
            int nx = gx - this.regionGX0;
            int nz = gz - this.regionGZ0;
            if (nx >= 0 && nx < this.regionNX && nz >= 0 && nz < this.regionNZ) {
                return this.regionNodeHeights[nx * this.regionNZ + nz];
            }
        }

        //Check L1/L2 cached 16x16 density blocks before single-column cache (zero-cost peek)
        DensityBlock blk = this.peekDensityBlock(gx >> DENS_BLOCK_SHIFT, gz >> DENS_BLOCK_SHIFT);
        if (blk != null) {
            return blk.heights[((gx & DENS_BLOCK_MASK) << DENS_BLOCK_SHIFT) | (gz & DENS_BLOCK_MASK)];
        }

        //Check per-context 64x64 spatial cache
        long key = (((long) gx) << 32) | (gz & 0xFFFFFFFFL);
        int slot = (gx & SURF_CACHE_SIDE_MASK) | ((gz & SURF_CACHE_SIDE_MASK) << 6);
        if (this.surfCacheValid[slot] && this.surfCacheKeys[slot] == key) {
            return this.surfCacheVals[slot];
        }

        //Evaluate single vanilla lattice column (gx, gz) using cached 1:4 biome tiles
        int smoothRadius = this.weightHelper.smoothRadius();
        int smoothDiameter = this.weightHelper.smoothDiameter();
        int gx0 = gx - smoothRadius;
        int gz0 = gz - smoothRadius;
        for (int ix = 0; ix < smoothDiameter; ix++) {
            int ngx = gx0 + ix;
            int rowOff = ix * smoothDiameter;
            for (int iz = 0; iz < smoothDiameter; iz++) {
                this.singleSmoothBiomes[rowOff + iz] = this.getCachedGenBiome(ngx, gz0 + iz);
            }
        }
        this.weightHelper.compute(this.singleSmoothBiomes, 0, smoothDiameter, this.singleHeightScratch, this.singleVarScratch, 0);
        this.depthNoise.generateNoiseOctaves(
                this.singleDepthScratch, gx, gz, 1, 1,
                this.settings.depthNoiseScaleX, this.settings.depthNoiseScaleZ, this.settings.depthNoiseScaleExponent);

        double coordScale = this.settings.coordinateScale;
        double heightScale = this.settings.heightScale;
        double mainScaleX = this.settings.coordinateScale / this.settings.mainNoiseScaleX;
        double mainScaleY = this.settings.heightScale / this.settings.mainNoiseScaleY;
        double mainScaleZ = this.settings.coordinateScale / this.settings.mainNoiseScaleZ;

        this.minLimitNoise.generate3D(this.singleMinBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
        this.maxLimitNoise.generate3D(this.singleMaxBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
        this.mainNoise.generate3D(this.singleMainBuf, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);

        double variation = this.singleVarScratch[0] * 0.9d + 0.1d;
        double height = (this.singleHeightScratch[0] * 4.0d - 1.0d) / 8.0d;
        double d8 = (height + shapeDepth(this.singleDepthScratch[0]) * 0.2d) * this.settings.baseSize / 8.0d;
        double d0 = this.settings.baseSize + d8 * 4.0d;
        double stretchY = this.settings.stretchY;
        double lowerScale = this.settings.lowerLimitScale;
        double upperScale = this.settings.upperLimitScale;

        int lastNy = COLUMN_NODES - 1;
        int ny = lastNy;
        double val0 = evalNodeDensity(this.singleMinBuf[ny], this.singleMaxBuf[ny], this.singleMainBuf[ny], ny, d0, variation, stretchY, lowerScale, upperScale);
        while (val0 <= 0.0d && ny > 0) {
            ny--;
            val0 = evalNodeDensity(this.singleMinBuf[ny], this.singleMaxBuf[ny], this.singleMainBuf[ny], ny, d0, variation, stretchY, lowerScale, upperScale);
        }

        double h;
        if (val0 <= 0.0d) {
            h = -1000.0d;
        } else if (ny == lastNy) {
            h = (lastNy + 1) * GTV_SIZE;
        } else {
            double val1 = evalNodeDensity(this.singleMinBuf[ny + 1], this.singleMaxBuf[ny + 1], this.singleMainBuf[ny + 1], ny + 1, d0, variation, stretchY, lowerScale, upperScale);
            double t = val0 - val1 > 0.0d ? val0 / (val0 - val1) : 0.0d;
            h = (ny + t) * GTV_SIZE;
        }

        this.surfCacheKeys[slot] = key;
        this.surfCacheValid[slot] = true;
        this.surfCacheVals[slot] = h;
        return h;
    }

    private int toFp2BiomeId(int rawId) {
        if ((rawId & ~0xFF) == 0) {
            return this.vanillaToFp2BiomeId[rawId];
        }
        Biome biome = FastRegistry.getBiome(rawId);
        if (biome == null) {
            return this.fallbackFp2BiomeId;
        }
        int id = this.registry.biome2id(biome);
        return id >= 0 ? id : this.fallbackFp2BiomeId;
    }

    /**
     * Returns the estimated surface height for the given column in block coordinates.
     */
    public double columnHeight(int blockX, int blockZ) {
        if (this.columnHeights != null && this.columnHeights.length >= this.size * this.size) {
            int nx = clamp((blockX - this.baseX) >> this.level, 0, this.size - 1);
            int nz = clamp((blockZ - this.baseZ) >> this.level, 0, this.size - 1);
            double h = this.columnHeights[nx * this.size + nz];
            if (h > -500.0d) {
                return h;
            }
        }
        return 64.0d;
    }

    /**
     * Returns the overridden FP2 block state ID for the solid corner of the given renderable face edge,
     * or {@code 0} if no tree/structure override exists there.
     */
    public int getStateOverride(int blockX, int blockY, int blockZ, double density0, double density1, int faceEdge) {
        if (!this.hasStateOverrides) {
            return 0;
        }
        int ux = (blockX - this.baseX) >> this.level;
        int uy = (blockY - this.baseY) >> this.level;
        int uz = (blockZ - this.baseZ) >> this.level;
        boolean c1Solid = density1 > density0;

        int sx;
        int sy;
        int sz;
        if (faceEdge == 0) {
            sx = ux + (c1Solid ? 1 : 0);
            sy = uy + 1;
            sz = uz + 1;
        } else if (faceEdge == 1) {
            sx = ux + 1;
            sy = uy + (c1Solid ? 1 : 0);
            sz = uz + 1;
        } else {
            sx = ux + 1;
            sy = uy + 1;
            sz = uz + (c1Solid ? 1 : 0);
        }
        if (sx < 0 || sx >= this.size || sy < 0 || sy >= this.size || sz < 0 || sz >= this.size) {
            return 0;
        }
        return this.stateOverride[(sx * this.size + sy) * this.size + sz];
    }

    /**
     * Returns the maximum block light emission ({@code 0..15}) among the corners of the voxel at {@code (blockX, blockY, blockZ)}
     * when emissive structures (such as ocean monument sea lanterns or CQR volcano lava/glowstone) are active.
     */
    public int getBlockLightNear(int blockX, int blockY, int blockZ) {
        if (!this.hasSeaLanterns) {
            return 0;
        }
        int ux = (blockX - this.baseX) >> this.level;
        int uy = (blockY - this.baseY) >> this.level;
        int uz = (blockZ - this.baseZ) >> this.level;
        if (ux < 0 || ux + 1 >= this.size || uy < 0 || uy + 1 >= this.size || uz < 0 || uz + 1 >= this.size) {
            return 0;
        }
        int s = this.size;
        int l = max(
                this.stateEmission(this.stateOverride[((ux + 1) * s + (uy + 1)) * s + (uz + 1)]),
                this.stateEmission(this.stateOverride[(ux * s + (uy + 1)) * s + (uz + 1)]));
        l = max(l, this.stateEmission(this.stateOverride[((ux + 1) * s + uy) * s + (uz + 1)]));
        return max(l, this.stateEmission(this.stateOverride[((ux + 1) * s + (uy + 1)) * s + uz]));
    }

    private int stateEmission(int fp2StateId) {
        return fp2StateId > 0 ? BlockLevelConstants.unpackLightEmission(this.extStateData.packedLightAttrs(fp2StateId)) : 0;
    }

    /**
     * Returns the coarse-LOD forest canopy leaf state for {@code (blockX, blockZ)}, or {@code 0} if none.
     */
    public int getCanopyState(int blockX, int blockZ) {
        if (!this.hasCanopy || this.level < HEIGHT_FIELD_LEVEL) {
            return 0;
        }
        int dx = clamp((blockX - this.baseX) >> this.level, 0, this.size - 1);
        int dz = clamp((blockZ - this.baseZ) >> this.level, 0, this.size - 1);
        return this.canopyStates[dx * this.size + dz];
    }

    protected static double shapeDepth(double raw) {
        double d7 = raw / 8000.0d;
        if (d7 < 0.0d) {
            d7 = -d7 * 0.3d;
        }
        d7 = d7 * 3.0d - 2.0d;
        if (d7 < 0.0d) {
            d7 /= 2.0d;
            if (d7 < -1.0d) {
                d7 = -1.0d;
            }
            d7 /= 1.4d;
            d7 /= 2.0d;
        } else {
            if (d7 > 1.0d) {
                d7 = 1.0d;
            }
            d7 /= 8.0d;
        }
        return d7;
    }

    protected int biomeIndex(int x, int z) {
        return ((x - this.baseX) >> this.level) * this.size + ((z - this.baseZ) >> this.level);
    }

    public int getBiome(int x, int z) {
        return this.biomes[this.biomeIndex(x, z)];
    }

    /**
     * Samples vanilla's 2D surface noise at {@code (blockX, blockZ)} for mutating biome surface blocks.
     */
    public double sampleSurfaceNoise(int blockX, int blockZ) {
        int dx = blockX - this.baseX;
        int dz = blockZ - this.baseZ;
        int mask = (1 << this.level) - 1;
        if ((dx & mask) == 0 && (dz & mask) == 0) {
            int lx = dx >> this.level;
            int lz = dz >> this.level;
            if (lx >= 0 && lx < this.size && lz >= 0 && lz < this.size) {
                int idx = lx * this.size + lz;
                if (this.surfaceNoiseValid[idx]) {
                    return this.surfaceNoiseCache[idx];
                }
                this.surfaceNoise.getRegion(this.singleSurfaceNoise, blockX, blockZ, 1, 1, 0.0625d, 0.0625d, 1.0d);
                double val = this.singleSurfaceNoise[0];
                this.surfaceNoiseCache[idx] = val;
                this.surfaceNoiseValid[idx] = true;
                return val;
            }
        }
        this.surfaceNoise.getRegion(this.singleSurfaceNoise, blockX, blockZ, 1, 1, 0.0625d, 0.0625d, 1.0d);
        return this.singleSurfaceNoise[0];
    }

    /**
     * Returns {@code true} if the entire tile Y range {@code [minBlockY, maxBlockY]} is guaranteed to have uniform
     * water sign, uniform terrain sign, and zero overlapping structures/trees/canopy, so dual contouring will emit an
     * empty tile without running {@link #get3d}.
     */
    public boolean isUniformYRange(int minBlockY, int maxBlockY, int seaLevel) {
        if (minBlockY <= seaLevel && maxBlockY > seaLevel) {
            return false;
        }
        if (this.structures.overlapsY(minBlockY, maxBlockY)) {
            return false;
        }
        if (this.cqrStructures != null && this.cqrStructures.overlapsY(minBlockY, maxBlockY)) {
            return false;
        }
        if (this.rcStructures != null && this.rcStructures.overlapsY(minBlockY, maxBlockY)) {
            return false;
        }
        int level = this.level;
        if (level <= 2 && this.trees.overlapsY(minBlockY, maxBlockY)) {
            return false;
        }
        if (level >= HEIGHT_FIELD_LEVEL) {
            return (double) minBlockY >= this.hfMaxH || (double) maxBlockY < this.hfMinH;
        }
        if (level == 3 && this.hasCanopy && maxBlockY >= this.canopyMinY && minBlockY <= this.canopyMaxY) {
            return false;
        }
        int nyLo = clamp(floorI((minBlockY - 0.5d) / GTV_SIZE), 0, this.regionNY - 2);
        if (nyLo > this.regionMaxSolidNodeY) {
            return true;
        }
        int nyHi = clamp(floorI((maxBlockY - 0.5d) / GTV_SIZE), 0, this.regionNY - 2) + 1;
        return nyHi < this.regionMinAirNodeY;
    }

    /**
     * Generates a 3d grid of densities (base terrain + structures + trees/canopy).
     */
    public void get3d(@NonNull double[] out, int baseY) {
        this.baseY = baseY;
        this.hasStateOverrides = false;
        this.hasSeaLanterns = false;

        int level = this.level;
        int step = 1 << level;
        int size = this.size;
        int minBlockX = this.baseX;
        int minBlockY = baseY;
        int minBlockZ = this.baseZ;
        int maxBlockY = minBlockY + ((size - 1) << level);

        boolean heightField = level >= HEIGHT_FIELD_LEVEL;

        if (heightField) {
            this.fillHeightField(out, minBlockY, level, size);
            boolean needVanillaStructs = this.structures.overlapsY(minBlockY, maxBlockY);
            boolean needCqrStructs = this.cqrStructures != null && this.cqrStructures.overlapsY(minBlockY, maxBlockY);
            boolean needRcStructs = this.rcStructures != null && this.rcStructures.overlapsY(minBlockY, maxBlockY);
            if (needVanillaStructs || needCqrStructs || needRcStructs) {
                Arrays.fill(this.stateOverride, 0);
                this.hasStateOverrides = true;
                this.hasSeaLanterns = (needVanillaStructs && this.structures.hasSeaLanterns())
                        || (needCqrStructs && this.cqrStructures.hasEmissive())
                        || (needRcStructs && this.rcStructures.hasEmissive());
                if (needVanillaStructs) {
                    this.structures.applyStructures(out, this.stateOverride, this.columnHeights, minBlockX, minBlockY, minBlockZ, level, size);
                }
                if (needCqrStructs) {
                    this.cqrStructures.applyStructures(out, this.stateOverride, this.columnHeights, this.vanillaBiomes, minBlockX, minBlockY, minBlockZ, level, size);
                }
                if (needRcStructs) {
                    this.rcStructures.applyStructures(out, this.stateOverride, this.columnHeights, this.vanillaBiomes, minBlockX, minBlockY, minBlockZ, level, size);
                }
            }
            return;
        }

        double[] regDens = this.regionDensity;
        int rnz = this.regionNZ;
        int rny = this.regionNY;
        int[] nz0Arr = this.nz0Buf;
        double[] tzArr = this.tzBuf;
        for (int dz = 0; dz < size; dz++) {
            int nz0;
            double tz;
            if (level >= GTH_SHIFT) {
                nz0 = dz;
                tz = 0.0d;
            } else {
                int blockZ = minBlockZ + (dz << level);
                double fz = (blockZ - 0.5d) / GTH_SIZE - this.regionGZ0;
                nz0 = floorI(fz);
                tz = fz - nz0;
            }
            if (nz0 < 0) {
                nz0 = 0;
                tz = 0.0d;
            } else if (nz0 >= rnz - 1) {
                nz0 = rnz - 2;
                tz = 1.0d;
            }
            nz0Arr[dz] = nz0;
            tzArr[dz] = tz;
        }

        for (int i = 0, dx = 0; dx < size; dx++) {
            int blockX = minBlockX + (dx << level);
            int nx0;
            double tx;
            if (level >= GTH_SHIFT) {
                nx0 = dx;
                tx = 0.0d;
            } else {
                double fx = (blockX - 0.5d) / GTH_SIZE - this.regionGX0;
                nx0 = floorI(fx);
                tx = fx - nx0;
            }
            if (nx0 < 0) {
                nx0 = 0;
                tx = 0.0d;
            } else if (nx0 >= this.regionNX - 1) {
                nx0 = this.regionNX - 2;
                tx = 1.0d;
            }
            int x0Base = nx0 * rnz;
            int x1Base = (nx0 + 1) * rnz;
            for (int dy = 0; dy < size; dy++) {
                int blockY = minBlockY + (dy << level);
                double fy = (blockY - 0.5d) / GTV_SIZE;
                int ny0 = floorI(fy);
                double ty = fy - ny0;
                if (ny0 < 0) {
                    ny0 = 0;
                    ty = 0.0d;
                } else if (ny0 >= rny - 1) {
                    ny0 = rny - 2;
                    ty = 1.0d;
                }
                for (int dz = 0; dz < size; dz++, i++) {
                    int nz0 = nz0Arr[dz];
                    double tz = tzArr[dz];

                    int i00 = (x0Base + nz0) * rny + ny0;
                    int i01 = i00 + rny;
                    int i10 = (x1Base + nz0) * rny + ny0;
                    int i11 = i10 + rny;

                    double v000 = regDens[i00];
                    double v010 = regDens[i00 + 1];
                    double v001 = regDens[i01];
                    double v011 = regDens[i01 + 1];
                    double v100 = regDens[i10];
                    double v110 = regDens[i10 + 1];
                    double v101 = regDens[i11];
                    double v111 = regDens[i11 + 1];

                    double v00 = v000 + (v001 - v000) * tz;
                    double v01 = v010 + (v011 - v010) * tz;
                    double v10 = v100 + (v101 - v100) * tz;
                    double v11 = v110 + (v111 - v110) * tz;

                    double v0 = v00 + (v01 - v00) * ty;
                    double v1 = v10 + (v11 - v10) * ty;

                    out[i] = v0 + (v1 - v0) * tx;
                }
            }
        }

        //Overlay structures, individual trees (level 0..2), or forest canopy (level 3)
        boolean needStructures = this.structures.overlapsY(minBlockY, maxBlockY);
        boolean needCqrStructures = this.cqrStructures != null && this.cqrStructures.overlapsY(minBlockY, maxBlockY);
        boolean needRcStructures = this.rcStructures != null && this.rcStructures.overlapsY(minBlockY, maxBlockY);
        boolean needTrees = level <= 2 && this.trees.overlapsY(minBlockY, maxBlockY);
        boolean needCanopyL3 = level == 3 && this.hasCanopy;

        if (needStructures || needCqrStructures || needRcStructures || needTrees || needCanopyL3) {
            Arrays.fill(this.stateOverride, 0);
            this.hasStateOverrides = true;
            this.hasSeaLanterns = (needStructures && this.structures.hasSeaLanterns())
                    || (needCqrStructures && this.cqrStructures.hasEmissive())
                    || (needRcStructures && this.rcStructures.hasEmissive());

            if (needCanopyL3) {
                double invStep = 1.0d / step;
                for (int dx = 0; dx < size; dx++) {
                    for (int dz = 0; dz < size; dz++) {
                        int colIdx = dx * size + dz;
                        double ch = this.canopyHeights[colIdx];
                        if (ch <= 0.0d) {
                            continue;
                        }
                        int leafSt = this.canopyStates[colIdx];
                        double surf = this.columnHeights[colIdx];
                        double topY = surf + ch;
                        if (maxBlockY < surf - step || minBlockY > topY + step) {
                            continue;
                        }
                        int dyMin = max(0, ((int) Math.floor(surf) - minBlockY) >> level);
                        int dyMax = min(size - 1, ((int) Math.ceil(topY) - minBlockY) >> level);
                        for (int dy = dyMin; dy <= dyMax; dy++) {
                            double wy = minBlockY + (dy << level);
                            double d = (topY - wy) * invStep;
                            if (d > 0.0d) {
                                int idx = (dx * size + dy) * size + dz;
                                out[idx] = max(out[idx], min(d, 1.2d));
                                this.stateOverride[idx] = leafSt;
                            }
                        }
                    }
                }
            }

            if (needStructures) {
                this.structures.applyStructures(out, this.stateOverride, this.columnHeights, minBlockX, minBlockY, minBlockZ, level, size);
            }
            if (needCqrStructures) {
                this.cqrStructures.applyStructures(out, this.stateOverride, this.columnHeights, this.vanillaBiomes, minBlockX, minBlockY, minBlockZ, level, size);
            }
            if (needRcStructures) {
                this.rcStructures.applyStructures(out, this.stateOverride, this.columnHeights, this.vanillaBiomes, minBlockX, minBlockY, minBlockZ, level, size);
            }
            if (needTrees) {
                this.trees.applyTrees(out, this.stateOverride, minBlockX, minBlockY, minBlockZ, level, size);
            }
        }
    }

    protected void computeColumnHeights(double baseSize, double stretchY, double lowerScale, double upperScale) {
        int rnx = this.regionNX;
        int rnz = this.regionNZ;
        int rny = this.regionNY;
        int lastNy = rny - 1;
        double[] regDens = this.regionDensity = ensureCapacity(this.regionDensity, rnx * rnz * rny);
        double[] nodeHeights = this.regionNodeHeights = ensureCapacity(this.regionNodeHeights, rnx * rnz);
        int maxSolidNy = -1;
        int minAirNy = rny;

        double[] minReg = this.minRegion;
        double[] maxReg = this.maxRegion;
        double[] mainReg = this.mainRegion;
        double[] vars = this.variations;
        double[] hs = this.heights;
        double[] depths = this.depthShaped;

        for (int nx = 0; nx < rnx; nx++) {
            int rowOff = nx * rnz;
            for (int nz = 0; nz < rnz; nz++) {
                int colIdx = rowOff + nz;
                int baseIdx = colIdx * rny;
                double variation = vars[colIdx] * 0.9d + 0.1d;
                double height = (hs[colIdx] * 4.0d - 1.0d) / 8.0d;
                double d8 = (height + depths[colIdx] * 0.2d) * baseSize / 8.0d;
                double d0Val = baseSize + d8 * 4.0d;

                int highestSolid = -1;
                int lowestAir = rny;
                for (int ny = 0; ny < rny; ny++) {
                    int idx = baseIdx + ny;
                    double d = evalNodeDensity(minReg[idx], maxReg[idx], mainReg[idx], ny, d0Val, variation, stretchY, lowerScale, upperScale);
                    regDens[idx] = d;
                    if (d > 0.0d) {
                        highestSolid = ny;
                    } else if (lowestAir == rny) {
                        lowestAir = ny;
                    }
                }
                if (highestSolid > maxSolidNy) {
                    maxSolidNy = highestSolid;
                }
                if (lowestAir < minAirNy) {
                    minAirNy = lowestAir;
                }

                double h;
                if (highestSolid < 0) {
                    h = -1000.0d;
                } else if (highestSolid == lastNy) {
                    h = (lastNy + 1) * GTV_SIZE;
                } else {
                    double d0 = regDens[baseIdx + highestSolid];
                    double d1 = regDens[baseIdx + highestSolid + 1];
                    double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
                    h = (highestSolid + t) * GTV_SIZE;
                }
                nodeHeights[colIdx] = h;
            }
        }
        this.regionMaxSolidNodeY = maxSolidNy;
        this.regionMinAirNodeY = minAirNy;
        this.fillColumnHeightsFromNodes();
    }

    private void fillColumnHeightsFromNodes() {
        int rnx = this.regionNX;
        int rnz = this.regionNZ;
        double[] nodeHeights = this.regionNodeHeights;
        int size = this.size;
        int level = this.level;
        double[] heights = this.columnHeights = ensureCapacity(this.columnHeights, size * size);

        for (int dx = 0; dx < size; dx++) {
            int nx0;
            if (level >= GTH_SHIFT) {
                nx0 = dx;
            } else {
                int blockX = this.baseX + (dx << level);
                nx0 = clamp(floorI((double) blockX / GTH_SIZE - this.regionGX0), 0, rnx - 1);
            }
            int nodeRow = nx0 * rnz;
            int colRow = dx * size;
            for (int dz = 0; dz < size; dz++) {
                int nz0;
                if (level >= GTH_SHIFT) {
                    nz0 = dz;
                } else {
                    int blockZ = this.baseZ + (dz << level);
                    nz0 = clamp(floorI((double) blockZ / GTH_SIZE - this.regionGZ0), 0, rnz - 1);
                }
                heights[colRow + dz] = nodeHeights[nodeRow + nz0];
            }
        }
    }

    private DensityBlock peekDensityBlock(int bx, int bz) {
        long key = (((long) bx) << 32) | (bz & 0xFFFFFFFFL);
        int l1Slot = (bx & DENS_L1_MASK) | ((bz & DENS_L1_MASK) << 2);
        DensityBlock b = this.densL1[l1Slot];
        if (b != null && b.key == key) {
            return b;
        }
        if (this.sharedDensL2 != null) {
            b = this.sharedDensL2.get((bx & DENS_L2_MASK) | ((bz & DENS_L2_MASK) << 4));
            if (b != null && b.key == key) {
                this.densL1[l1Slot] = b;
                return b;
            }
        }
        return null;
    }

    private DensityBlock getOrBuildDensityBlock(int bx, int bz) {
        long key = (((long) bx) << 32) | (bz & 0xFFFFFFFFL);
        int l1Slot = (bx & DENS_L1_MASK) | ((bz & DENS_L1_MASK) << 2);
        DensityBlock b = this.densL1[l1Slot];
        if (b != null && b.key == key) {
            return b;
        }
        int l2Slot = (bx & DENS_L2_MASK) | ((bz & DENS_L2_MASK) << 4);
        if (this.sharedDensL2 != null) {
            b = this.sharedDensL2.get(l2Slot);
            if (b != null && b.key == key) {
                this.densL1[l1Slot] = b;
                return b;
            }
        }
        b = this.buildDensityBlock(bx, bz, key);
        this.densL1[l1Slot] = b;
        if (this.sharedDensL2 != null) {
            this.sharedDensL2.lazySet(l2Slot, b);
        }
        return b;
    }

    private DensityBlock buildDensityBlock(int bx, int bz, long key) {
        int gx0 = bx << DENS_BLOCK_SHIFT;
        int gz0 = bz << DENS_BLOCK_SHIFT;
        int smoothRadius = this.weightHelper.smoothRadius();
        int gridW = DENS_BLOCK_SIZE + (smoothRadius << 1);
        int gridArea = gridW * gridW;
        if (this.genGridScratch.length < gridArea) {
            this.genGridScratch = new int[gridArea];
        }
        int[] genGrid = this.genGridScratch;
        int g0x = gx0 - smoothRadius;
        int g0z = gz0 - smoothRadius;
        for (int ix = 0; ix < gridW; ix++) {
            int gx = g0x + ix;
            int rowOff = ix * gridW;
            for (int iz = 0; iz < gridW; iz++) {
                genGrid[rowOff + iz] = this.getCachedGenBiome(gx, g0z + iz);
            }
        }

        int[] rawBiomes = new int[DENS_BLOCK_AREA];
        double[] hs = this.blockHeightsScratch;
        double[] vars = this.blockVarsScratch;
        for (int ix = 0; ix < DENS_BLOCK_SIZE; ix++) {
            int inRow = ix * gridW;
            int centerRow = (ix + smoothRadius) * gridW + smoothRadius;
            int outRow = ix << DENS_BLOCK_SHIFT;
            for (int iz = 0; iz < DENS_BLOCK_SIZE; iz++) {
                int colIdx = outRow + iz;
                rawBiomes[colIdx] = genGrid[centerRow + iz];
                this.weightHelper.compute(genGrid, inRow + iz, gridW, hs, vars, colIdx);
            }
        }

        double[] depthRaw = this.depthNoise.generateNoiseOctaves(
                this.blockDepthScratch, gx0, gz0, DENS_BLOCK_SIZE, DENS_BLOCK_SIZE,
                this.settings.depthNoiseScaleX, this.settings.depthNoiseScaleZ, this.settings.depthNoiseScaleExponent);

        double coordScale = this.settings.coordinateScale;
        double heightScale = this.settings.heightScale;
        double mainScaleX = this.settings.coordinateScale / this.settings.mainNoiseScaleX;
        double mainScaleY = this.settings.heightScale / this.settings.mainNoiseScaleY;
        double mainScaleZ = this.settings.coordinateScale / this.settings.mainNoiseScaleZ;
        double[] minReg = this.blockMinScratch;
        double[] maxReg = this.blockMaxScratch;
        double[] mainReg = this.blockMainScratch;
        this.minLimitNoise.generate3D(minReg, gx0, 0, gz0, DENS_BLOCK_SIZE, COLUMN_NODES, DENS_BLOCK_SIZE, coordScale, heightScale, coordScale);
        this.maxLimitNoise.generate3D(maxReg, gx0, 0, gz0, DENS_BLOCK_SIZE, COLUMN_NODES, DENS_BLOCK_SIZE, coordScale, heightScale, coordScale);
        this.mainNoise.generate3D(mainReg, gx0, 0, gz0, DENS_BLOCK_SIZE, COLUMN_NODES, DENS_BLOCK_SIZE, mainScaleX, mainScaleY, mainScaleZ);

        double baseSize = this.settings.baseSize;
        double stretchY = this.settings.stretchY;
        double lowerScale = this.settings.lowerLimitScale;
        double upperScale = this.settings.upperLimitScale;

        double[] dens = new double[DENS_BLOCK_AREA * COLUMN_NODES];
        double[] nodeHeights = new double[DENS_BLOCK_AREA];
        byte[] maxSolidArr = new byte[DENS_BLOCK_AREA];
        byte[] minAirArr = new byte[DENS_BLOCK_AREA];
        int lastNy = COLUMN_NODES - 1;

        for (int colIdx = 0; colIdx < DENS_BLOCK_AREA; colIdx++) {
            int baseIdx = colIdx * COLUMN_NODES;
            double variation = vars[colIdx] * 0.9d + 0.1d;
            double height = (hs[colIdx] * 4.0d - 1.0d) / 8.0d;
            double d8 = (height + shapeDepth(depthRaw[colIdx]) * 0.2d) * baseSize / 8.0d;
            double d0Val = baseSize + d8 * 4.0d;

            int highestSolid = -1;
            int lowestAir = COLUMN_NODES;
            for (int ny = 0; ny < COLUMN_NODES; ny++) {
                int idx = baseIdx + ny;
                double d = evalNodeDensity(minReg[idx], maxReg[idx], mainReg[idx], ny, d0Val, variation, stretchY, lowerScale, upperScale);
                dens[idx] = d;
                if (d > 0.0d) {
                    highestSolid = ny;
                } else if (lowestAir == COLUMN_NODES) {
                    lowestAir = ny;
                }
            }
            maxSolidArr[colIdx] = (byte) highestSolid;
            minAirArr[colIdx] = (byte) lowestAir;

            double h;
            if (highestSolid < 0) {
                h = -1000.0d;
            } else if (highestSolid == lastNy) {
                h = (lastNy + 1) * GTV_SIZE;
            } else {
                double d0 = dens[baseIdx + highestSolid];
                double d1 = dens[baseIdx + highestSolid + 1];
                double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
                h = (highestSolid + t) * GTV_SIZE;
            }
            nodeHeights[colIdx] = h;
        }
        return new DensityBlock(key, dens, nodeHeights, rawBiomes, maxSolidArr, minAirArr);
    }

    /**
     * Immutable 16x16 (64x64 blocks) 1:4-lattice density block safely shared across FP2 worker threads and LODs L0..L2.
     */
    public static final class DensityBlock {
        final long key;
        final double[] density;
        final double[] heights;
        final int[] rawBiomes;
        final byte[] maxSolidNy;
        final byte[] minAirNy;

        DensityBlock(long key, double[] density, double[] heights, int[] rawBiomes, byte[] maxSolidNy, byte[] minAirNy) {
            this.key = key;
            this.density = density;
            this.heights = heights;
            this.rawBiomes = rawBiomes;
            this.maxSolidNy = maxSolidNy;
            this.minAirNy = minAirNy;
        }
    }

    protected void fillHeightField(@NonNull double[] out, int minBlockY, int level, int size) {
        double[] heights = this.columnHeights;
        double[] canopy = this.canopyHeights;

        for (int i = 0, dx = 0; dx < size; dx++) {
            for (int dy = 0; dy < size; dy++) {
                double blockY = minBlockY + (dy << level);
                for (int dz = 0; dz < size; dz++, i++) {
                    int colIdx = dx * size + dz;
                    double h = heights[colIdx];
                    if (h > -500.0d) {
                        h += canopy[colIdx] + 0.5d;
                    }
                    out[i] = h - blockY;
                }
            }
        }
    }

    protected double nodeDensity(int nx, int ny, int nz, double baseSize, double stretchY, double lowerScale, double upperScale) {
        int idx = (nx * this.regionNZ + nz) * this.regionNY + ny;
        int colIdx = nx * this.regionNZ + nz;

        double variation = this.variations[colIdx] * 0.9d + 0.1d;
        double height = (this.heights[colIdx] * 4.0d - 1.0d) / 8.0d;
        double d8 = (height + this.depthShaped[colIdx] * 0.2d) * baseSize / 8.0d;
        double d0 = baseSize + d8 * 4.0d;

        return evalNodeDensity(this.minRegion[idx], this.maxRegion[idx], this.mainRegion[idx], ny, d0, variation, stretchY, lowerScale, upperScale);
    }

    private static double evalNodeDensity(double minv, double maxv, double mainv, int ny, double d0, double variation, double stretchY, double lowerScale, double upperScale) {
        double d1 = ((double) ny - d0) * stretchY * 128.0d / 256.0d / variation;
        if (d1 < 0.0d) {
            d1 *= 4.0d;
        }

        double density = clamp01Lerp(minv / lowerScale, maxv / upperScale, (mainv / 10.0d + 1.0d) / 2.0d) - d1;

        if (ny > 29) {
            double t = (float) (ny - 29) / 3.0f;
            if (t > 1.0d) {
                t = 1.0d;
            }
            density = density * (1.0d - t) + -10.0d * t;
        }
        return density;
    }

    protected static double[] ensureCapacity(double[] arr, int length) {
        return arr.length >= length ? arr : new double[length];
    }

    protected static double[] ensureExactLength(double[] arr, int length) {
        return arr.length == length ? arr : new double[length];
    }

    protected static int[] ensureCapacity(int[] arr, int length) {
        return arr.length >= length ? arr : new int[length];
    }

    protected static double clamp01Lerp(double lo, double hi, double t) {
        if (t < 0.0d) {
            t = 0.0d;
        } else if (t > 1.0d) {
            t = 1.0d;
        }
        return lo + (hi - lo) * t;
    }
}
