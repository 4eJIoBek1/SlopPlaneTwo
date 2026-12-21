/*
 * Adapted from The MIT License (MIT)
 *
 * Copyright (c) 2020-2026 DaPorkchop_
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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.bop;

import lombok.NonNull;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.api.world.registry.FExtendedStateRegistryData;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.gen.layer.ATGenLayer1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRRoughStructures1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRTerrainAccess1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCRoughStructures1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.biome.BiomeHelper;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.FastOctaveNoise1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaMesaSurface1_12;
import net.minecraft.init.Biomes;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import net.minecraft.world.gen.layer.GenLayer;
import net.minecraft.world.gen.layer.GenLayerVoronoiZoom;
import net.minecraft.world.gen.layer.IntCache;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static java.lang.Math.*;
import static net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.VanillaTerrainGenConstants1_12.*;
import static net.daporkchop.lib.common.math.PMath.*;
import static net.daporkchop.lib.common.util.PValidation.*;

/**
 * Thread-local {@code ChunkGeneratorOverworldBOP} emulation context for coarse/rough terrain generation,
 * including procedural BOP biome-aware trees, giant redwoods/sacred oaks, giant mushrooms & flowers,
 * far-LOD forest canopy, and BOP/vanilla surface structures (including custom-block BOP villages).
 * <p>
 * Not thread-safe; one instance is allocated per worker thread.
 */
public final class BOPRoughContext1_12 implements CQRTerrainAccess1_12 {
    private static final int COLUMN_NODES = 33;
    static final int HEIGHT_FIELD_LEVEL = 4;

    private static final float[] RADIAL_FALLOFF_5X5 = new float[25];

    static {
        for (int j = -2; j <= 2; j++) {
            for (int k = -2; k <= 2; k++) {
                RADIAL_FALLOFF_5X5[j + 2 + (k + 2) * 5] = 0.064761624f / MathHelper.sqrt((float) (j * j + k * k) + 0.2f);
            }
        }
    }

    public final int size;
    public final int[] biomes; //fp2 biome IDs, X-major [dx * size + dz]
    public final int[] vanillaBiomes; //raw vanilla/BOP biome IDs, X-major [dx * size + dz]

    private final FGameRegistry registry;
    private final FExtendedStateRegistryData extStateData;
    private final BOPWorldSnapshot1_12 snapshot;
    private final int fallbackFp2BiomeId;

    private final BOPRoughStructures1_12 structures;
    private final CQRRoughStructures1_12 cqrStructures;
    private final RCRoughStructures1_12 rcStructures;
    private final RCRoughStructures1_12.TreeExclusionPredicate nonRcTreeExclusion = this::excludesTreesNonRC;
    private final BOPRoughTrees1_12 trees;

    //per-thread GenLayer instances (IntCache is also thread-local via MixinIntCache1_12)
    private final GenLayer genBiomes;       //1:4 generation scale
    private final GenLayer biomeIndexLayer; //1:1 block scale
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
    //  4x4 per-thread L1 (256x256 blocks) backed by 16x16 shared lock-free L2 (1024x1024 blocks across worker threads).
    static final int DENS_L2_SIDE = 16;
    static final int DENS_L2_MASK = DENS_L2_SIDE - 1;
    static final int DENS_L2_SLOTS = DENS_L2_SIDE * DENS_L2_SIDE;
    private static final int DENS_BLOCK_SHIFT = 4;
    private static final int DENS_BLOCK_SIZE = 1 << DENS_BLOCK_SHIFT; //16
    private static final int DENS_BLOCK_MASK = DENS_BLOCK_SIZE - 1;
    private static final int DENS_BLOCK_AREA = DENS_BLOCK_SIZE * DENS_BLOCK_SIZE; //256
    private static final int DENS_L1_SIDE = 4;
    private static final int DENS_L1_MASK = DENS_L1_SIDE - 1;
    private static final int DENS_L1_SLOTS = DENS_L1_SIDE * DENS_L1_SIDE;
    private final DensityBlock[] densL1 = new DensityBlock[DENS_L1_SLOTS];
    private final double[] blockBaseLevel = new double[DENS_BLOCK_AREA];
    private final double[] blockXyzAmp = new double[DENS_BLOCK_AREA];
    private final double[] blockMinH = new double[DENS_BLOCK_AREA];
    private final double[] blockMaxH = new double[DENS_BLOCK_AREA];
    private final double[] blockNoiseA = new double[DENS_BLOCK_AREA * COLUMN_NODES];
    private final double[] blockNoiseB = new double[DENS_BLOCK_AREA * COLUMN_NODES];
    private final double[] blockNoiseBal = new double[DENS_BLOCK_AREA * COLUMN_NODES];

    //noise generators matching ChunkGeneratorOverworldBOP constructor seed sequence
    private final FastOctaveNoise1_12 xyzNoiseGenA;
    private final FastOctaveNoise1_12 xyzNoiseGenB;
    private final FastOctaveNoise1_12 xyzBalanceNoiseGen;
    private final NoiseGeneratorPerlin surfaceNoise;
    private final BOPByteNoise1_12 byteNoiseGen;
    public final VanillaMesaSurface1_12 mesaSurface;
    private final double[] singleSurfaceNoise = new double[1];

    //per-column precomputed terrain parameters (length >= regionNX * regionNZ)
    private double[] colBaseLevel = new double[0];
    private double[] colXyzAmplitude = new double[0];
    private double[] colMinHeight = new double[0];
    private double[] colMaxHeight = new double[0];
    private int[] nodeRawBiomes = new int[0];
    private final double[] blendedOctaveWeights = new double[BOPByteNoise1_12.NUM_OCTAVES];

    //3D noise regions (node space, always 33 Y nodes)
    private double[] noiseRegionA = new double[0];
    private double[] noiseRegionB = new double[0];
    private double[] noiseRegionBalance = new double[0];
    private double[] regionDensity = new double[0];
    private double[] regionNodeHeights = new double[0];
    private int regionMaxSolidNodeY;
    private int regionMinAirNodeY;
    private double hfMinH;
    private double hfMaxH;
    private final double[] colBuf = new double[COLUMN_NODES];
    private double[] columnHeights;
    private final int[] nz0Buf;
    private final double[] tzBuf;
    private final int[] vanillaToFp2BiomeId = new int[256];

    //Per-lattice-point block state overrides for trees & structures (size^3)
    private final int[] stateOverride;
    private boolean hasStateOverrides;
    private boolean hasSeaLanterns;

    //Coarse-LOD (level >= 3) forest canopy height & leaf state per column (size * size)
    private final double[] canopyHeights;
    private final int[] canopyStates;
    private boolean hasCanopy;
    private int canopyMinY;
    private int canopyMaxY;

    //Single-column scratch & 64x64 conflict-free 2D spatial cache (256x256 blocks) for exact surfaceY queries
    private static final int SURF_CACHE_SIDE = 64;
    private static final int SURF_CACHE_SIDE_MASK = SURF_CACHE_SIDE - 1;
    private static final int SURF_CACHE_SIZE = SURF_CACHE_SIDE * SURF_CACHE_SIDE;
    private final long[] surfCacheKeys = new long[SURF_CACHE_SIZE];
    private final boolean[] surfCacheValid = new boolean[SURF_CACHE_SIZE];
    private final double[] surfCacheVals = new double[SURF_CACHE_SIZE];
    private final double[] singleNoiseA = new double[COLUMN_NODES];
    private final double[] singleNoiseB = new double[COLUMN_NODES];
    private final double[] singleNoiseBalance = new double[COLUMN_NODES];
    private final double[] singleBlendedWeights = new double[BOPByteNoise1_12.NUM_OCTAVES];
    private int[] biomeRectScratch = new int[256];

    private int regionNX;
    private int regionNY;
    private int regionNZ;
    private int regionGX0;
    private int regionGZ0;
    private int regionHStride;

    private int baseX;
    private int baseY;
    private int baseZ;
    private int level = -1;

    public BOPRoughContext1_12(@NonNull FGameRegistry registry, @NonNull BOPWorldSnapshot1_12 snapshot, int size) {
        this.size = notNegative(size, "size");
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
        this.snapshot = snapshot;
        this.fallbackFp2BiomeId = registry.biome2id(Biomes.PLAINS);
        for (int i = 0; i < this.vanillaToFp2BiomeId.length; i++) {
            Biome b = FastRegistry.getBiome(i);
            int id = b != null ? registry.biome2id(b) : -1;
            this.vanillaToFp2BiomeId[i] = id >= 0 ? id : this.fallbackFp2BiomeId;
        }

        this.structures = new BOPRoughStructures1_12(snapshot);
        int baseTreePad = BOPRoughTrees1_12.GIANT_MAX_RADIUS + 2;
        int structExclPad = (snapshot.rcSnapshot != null && snapshot.rcSnapshot.hasAnyDecoration)
                ? max(baseTreePad, max(snapshot.rcSnapshot.maxDecHalfExtent + 4, baseTreePad + (snapshot.rcSnapshot.maxDecHalfExtent >>> 1) + 2) + 2)
                : baseTreePad;
        this.structures.setMinExclusionSearchPad(structExclPad);
        this.cqrStructures = snapshot.cqrSnapshot != null
                ? new CQRRoughStructures1_12(snapshot.cqrSnapshot, structExclPad) : null;
        this.rcStructures = snapshot.rcSnapshot != null
                ? new RCRoughStructures1_12(snapshot.rcSnapshot, baseTreePad) : null;
        this.trees = new BOPRoughTrees1_12(snapshot.seed, snapshot.seaLevel, snapshot.treeProfiles);

        GenLayer[] layers = snapshot.createThreadLocalGenLayers();
        this.genBiomes = layers[0];
        this.biomeIndexLayer = layers[1];
        this.voronoiExact = (this.biomeIndexLayer != null
                && this.biomeIndexLayer.getClass() == GenLayerVoronoiZoom.class
                && ((ATGenLayer1_12) this.biomeIndexLayer).getParent() == this.genBiomes);
        this.voronoiSeed = this.voronoiExact ? ((ATGenLayer1_12) this.biomeIndexLayer).getWorldGenSeed() : 0L;

        Random rand = new Random(snapshot.seed);
        this.xyzNoiseGenA = new FastOctaveNoise1_12(rand, 16);
        this.xyzNoiseGenB = new FastOctaveNoise1_12(rand, 16);
        this.xyzBalanceNoiseGen = new FastOctaveNoise1_12(rand, 8);
        this.surfaceNoise = new NoiseGeneratorPerlin(rand, 4); //stoneNoiseGen in BOP (advances Random identically)
        this.byteNoiseGen = new BOPByteNoise1_12(rand);
        this.mesaSurface = new VanillaMesaSurface1_12(snapshot.seed, snapshot.states.vanilla);
        this.surfaceNoiseCache = new double[this.size * this.size];
        this.surfaceNoiseValid = new boolean[this.size * this.size];
    }

    private final double[] surfaceNoiseCache;
    private final boolean[] surfaceNoiseValid;

    public void init(int baseX, int baseZ, int level) {
        if (this.baseX == baseX && this.baseZ == baseZ && this.level == level) {
            return;
        }

        this.baseX = baseX;
        this.baseZ = baseZ;
        this.level = level;
        Arrays.fill(this.surfaceNoiseValid, false);

        int hStep = 1 << level;
        int spanBlocks = (this.size - 1) * hStep;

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

        int nodeCount = this.regionNX * this.regionNZ;
        if (this.nodeRawBiomes.length < nodeCount) {
            this.nodeRawBiomes = new int[nodeCount];
        }
        this.regionNY = COLUMN_NODES;
        BOPWorldSnapshot1_12 snap = this.snapshot;

        if (this.regionHStride == 1) {
            //L0..L2 fast path: assemble regionDensity, regionNodeHeights, and nodeRawBiomes from 16x16 cached DensityBlocks
            //  (skips 3D noise entirely on flat/zero-sideways blocks, clamps nyCount to maxHeight, and shares across L0/L1/L2 & threads).
            int rnx = this.regionNX;
            int rnz = this.regionNZ;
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
                        System.arraycopy(blk.rawBiomes, srcRow, this.nodeRawBiomes, dstRow, runZ);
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

            if (level >= 2) {
                for (int i = 0, len = this.size * this.size; i < len; i++) {
                    int rawId = this.nodeRawBiomes[i];
                    this.vanillaBiomes[i] = rawId;
                    this.biomes[i] = this.toFp2BiomeId(rawId);
                }
            } else if (level == 0) {
                this.sampleFineBiomes(baseX, baseZ, 1);
            } else {
                this.sampleFineBiomes(baseX, baseZ, 2);
            }
        } else {
            this.colBaseLevel = ensureCapacity(this.colBaseLevel, nodeCount);
            this.colXyzAmplitude = ensureCapacity(this.colXyzAmplitude, nodeCount);
            this.colMinHeight = ensureCapacity(this.colMinHeight, nodeCount);
            this.colMaxHeight = ensureCapacity(this.colMaxHeight, nodeCount);

            if (this.regionHStride <= 4) {
                //L3..L4: sample a single padded 1:4 grid covering all nodes plus the 5x5 radial neighborhood
                int spanG = (this.regionNX - 1) * this.regionHStride;
                int gridW = spanG + 5;
                int gridH = spanG + 5;
                try {
                    int[] genGrid = this.genBiomes.getInts(this.regionGX0 - 2, this.regionGZ0 - 2, gridW, gridH);
                    for (int ix = 0; ix < this.regionNX; ix++) {
                        int cx = ix * this.regionHStride + 2;
                        int gx = this.regionGX0 + ix * this.regionHStride;
                        for (int iz = 0; iz < this.regionNZ; iz++) {
                            int cz = iz * this.regionHStride + 2;
                            int gz = this.regionGZ0 + iz * this.regionHStride;
                            int colIdx = ix * this.regionNZ + iz;
                            int rawId = genGrid[cx + cz * gridW];
                            this.nodeRawBiomes[colIdx] = rawId;
                            this.computeColumnTerrain(colIdx, gx, gz, genGrid, cx, cz, gridW);
                            this.vanillaBiomes[ix * this.size + iz] = rawId;
                            this.biomes[ix * this.size + iz] = this.toFp2BiomeId(rawId);
                        }
                    }
                } finally {
                    IntCache.resetIntCache();
                }
            } else {
                //L5+: voxel spacing >= 32 blocks exceeds the 5x5 (20-block) blend kernel, sample center biome directly
                for (int ix = 0; ix < this.regionNX; ix++) {
                    int gx = this.regionGX0 + ix * this.regionHStride;
                    for (int iz = 0; iz < this.regionNZ; iz++) {
                        int gz = this.regionGZ0 + iz * this.regionHStride;
                        int rawId;
                        try {
                            rawId = this.genBiomes.getInts(gx, gz, 1, 1)[0];
                        } finally {
                            IntCache.resetIntCache();
                        }
                        int colIdx = ix * this.regionNZ + iz;
                        this.nodeRawBiomes[colIdx] = rawId;
                        this.computeSingleColumnTerrain(colIdx, gx, gz, rawId);
                        this.vanillaBiomes[ix * this.size + iz] = rawId;
                        this.biomes[ix * this.size + iz] = this.toFp2BiomeId(rawId);
                    }
                }
            }

            double coordScale = snap.coordinateScale;
            double heightScale = snap.heightScale;
            //match float divisions used in ChunkGeneratorOverworldBOP.populateNoiseArray
            double mainScaleX = (double) (snap.coordinateScale / snap.mainNoiseScaleX);
            double mainScaleY = (double) (snap.heightScale / snap.mainNoiseScaleY);
            double mainScaleZ = (double) (snap.coordinateScale / snap.mainNoiseScaleZ);

            int totalNodes = nodeCount * COLUMN_NODES;
            this.noiseRegionA = ensureCapacity(this.noiseRegionA, totalNodes);
            this.noiseRegionB = ensureCapacity(this.noiseRegionB, totalNodes);
            this.noiseRegionBalance = ensureCapacity(this.noiseRegionBalance, totalNodes);

            for (int ix = 0; ix < this.regionNX; ix++) {
                int gx = this.regionGX0 + ix * this.regionHStride;
                for (int iz = 0; iz < this.regionNZ; iz++) {
                    int gz = this.regionGZ0 + iz * this.regionHStride;
                    int colIdx = ix * this.regionNZ + iz;
                    int idx = colIdx * COLUMN_NODES;
                    if (abs(this.colXyzAmplitude[colIdx]) < 1.0e-12d) {
                        continue;
                    }
                    this.xyzNoiseGenA.generate3D(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                    System.arraycopy(this.colBuf, 0, this.noiseRegionA, idx, COLUMN_NODES);
                    this.xyzNoiseGenB.generate3D(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                    System.arraycopy(this.colBuf, 0, this.noiseRegionB, idx, COLUMN_NODES);
                    this.xyzBalanceNoiseGen.generate3D(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);
                    System.arraycopy(this.colBuf, 0, this.noiseRegionBalance, idx, COLUMN_NODES);
                }
            }

            this.computeColumnHeights(snap.lowerLimitScale, snap.upperLimitScale);
        }

        //Prepare structures & trees/canopy for this tile column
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

    private void sampleFineBiomes(int baseX, int baseZ, int step) {
        if (this.voronoiExact) {
            for (int dx = 0; dx < this.size; dx++) {
                int wx = baseX + dx * step;
                int rowOff = dx * this.size;
                for (int dz = 0; dz < this.size; dz++) {
                    int rawId = this.sampleVoronoiExactBiome(wx, baseZ + dz * step);
                    this.vanillaBiomes[rowOff + dz] = rawId;
                    this.biomes[rowOff + dz] = this.toFp2BiomeId(rawId);
                }
            }
            return;
        }
        int querySize = this.size * step;
        try {
            int[] indexGrid = this.biomeIndexLayer.getInts(baseX, baseZ, querySize, querySize);
            for (int dx = 0; dx < this.size; dx++) {
                int qx = dx * step;
                for (int dz = 0; dz < this.size; dz++) {
                    int qz = dz * step;
                    int rawId = indexGrid[qx + qz * querySize];
                    this.vanillaBiomes[dx * this.size + dz] = rawId;
                    this.biomes[dx * this.size + dz] = this.toFp2BiomeId(rawId);
                }
            }
        } finally {
            IntCache.resetIntCache();
        }
    }

    private int getCachedGenBiome(int gx, int gz) {
        int tx = gx >> GEN_TILE_SHIFT;
        int tz = gz >> GEN_TILE_SHIFT;
        int slot = (tx & GEN_CACHE_SIDE_MASK) | ((tz & GEN_CACHE_SIDE_MASK) << 3);
        long key = (((long) tx) << 32) | (tz & 0xFFFFFFFFL);
        int[] tile = this.genTileData[slot];
        if (tile == null || this.genTileKeys[slot] != key) {
            tile = this.loadGenBiomeTile(slot, tx, tz, key);
        }
        return tile[(gx & GEN_TILE_MASK) | ((gz & GEN_TILE_MASK) << GEN_TILE_SHIFT)];
    }

    private int[] loadGenBiomeTile(int slot, int tx, int tz, long key) {
        int[] tile = this.genTileData[slot];
        if (tile == null) {
            tile = new int[GEN_TILE_AREA];
        }
        try {
            int[] raw = this.genBiomes.getInts(tx << GEN_TILE_SHIFT, tz << GEN_TILE_SHIFT, GEN_TILE_SIZE, GEN_TILE_SIZE);
            System.arraycopy(raw, 0, tile, 0, GEN_TILE_AREA);
        } finally {
            IntCache.resetIntCache();
        }
        this.genTileData[slot] = tile;
        this.genTileKeys[slot] = key;
        return tile;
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

    private int toFp2BiomeId(int vanillaId) {
        if ((vanillaId & ~0xFF) == 0) {
            return this.vanillaToFp2BiomeId[vanillaId];
        }
        Biome biome = FastRegistry.getBiome(vanillaId);
        if (biome == null) {
            return this.fallbackFp2BiomeId;
        }
        int id = this.registry.biome2id(biome);
        return id >= 0 ? id : this.fallbackFp2BiomeId;
    }

    // ==================== BIOME & EXACT SURFACE QUERIES FOR TREES & STRUCTURES ====================

    private boolean excludesTreesNonRC(int wx, int wz) {
        return this.structures.excludesTrees(wx, wz)
                || (this.cqrStructures != null && this.cqrStructures.excludesTrees(wx, wz));
    }

    /**
     * Returns {@code true} if {@code (wx, wz)} lies inside any active BOP/vanilla, CQR, or Recurrent Complex structure's tree-exclusion zone.
     */
    public boolean excludesTrees(int wx, int wz) {
        return this.excludesTreesNonRC(wx, wz)
                || (this.rcStructures != null && this.rcStructures.excludesTrees(wx, wz));
    }

    /**
     * Returns the fraction ({@code 0..1]) of vanilla trees or giant mushrooms left unreplaced by Recurrent Complex
     * in {@code vanillaBiomeId} (always {@code 1.0f} for BOP biomes).
     */
    public float rcVanillaTreeKeepFactor(int vanillaBiomeId, boolean isMushroom) {
        return this.snapshot.rcSnapshot != null
                ? this.snapshot.rcSnapshot.decorationVanillaKeepFactor(vanillaBiomeId, isMushroom ? RCWorldSnapshot1_12.DEC_BIG_SHROOM : RCWorldSnapshot1_12.DEC_TREE)
                : 1.0f;
    }

    @Override
    public boolean isVanillaStructureInRange(int chunkX, int chunkZ, int radiusChunks, int structureMask) {
        return this.structures.isVanillaStructureInRange(chunkX, chunkZ, radiusChunks, structureMask, this);
    }

    /**
     * Samples the 1:4 generation-layer vanilla/BOP biome ID at world position {@code (wx, wz)}.
     * Uses the already-sampled tile region when in bounds.
     */
    public int sampleGenBiome(int wx, int wz) {
        int gx = Math.floorDiv(wx, GTH_SIZE);
        int gz = Math.floorDiv(wz, GTH_SIZE);
        if (this.level >= 0 && this.regionHStride == 1) {
            int nx = gx - this.regionGX0;
            int nz = gz - this.regionGZ0;
            if (nx >= 0 && nx < this.regionNX && nz >= 0 && nz < this.regionNZ) {
                return this.nodeRawBiomes[nx * this.regionNZ + nz];
            }
        }
        return this.getCachedGenBiome(gx, gz);
    }

    /**
     * Samples the 1:1 exact block-scale vanilla/BOP biome ID at world position {@code (wx, wz)}.
     */
    public int sampleExactBiome(int wx, int wz) {
        if (this.voronoiExact) {
            return this.sampleVoronoiExactBiome(wx, wz);
        }
        try {
            return this.biomeIndexLayer.getInts(wx, wz, 1, 1)[0];
        } finally {
            IntCache.resetIntCache();
        }
    }

    /**
     * Samples a rectangle of 1:4 generation-layer biome IDs into a reusable scratch buffer.
     */
    public int[] sampleGenBiomeRect(int gx0, int gz0, int w, int h) {
        int count = w * h;
        if (this.biomeRectScratch.length < count) {
            this.biomeRectScratch = new int[count];
        }
        int[] out = this.biomeRectScratch;
        if (w <= 64 && h <= 64) {
            for (int iz = 0; iz < h; iz++) {
                int gz = gz0 + iz;
                int rowOff = iz * w;
                for (int ix = 0; ix < w; ix++) {
                    out[rowOff + ix] = this.getCachedGenBiome(gx0 + ix, gz);
                }
            }
            return out;
        }
        try {
            int[] raw = this.genBiomes.getInts(gx0, gz0, w, h);
            System.arraycopy(raw, 0, out, 0, count);
        } finally {
            IntCache.resetIntCache();
        }
        return out;
    }

    /**
     * Computes the exact BOP 4-block lattice surface height at {@code (wx, wz)} independent of current tile bounds.
     * Uses the precomputed noise region when in-bounds, or a 512-slot cached single-column evaluator otherwise.
     */
    public double sampleExactSurfaceY(int wx, int wz) {
        int gx = Math.floorDiv(wx, GTH_SIZE);
        int gz = Math.floorDiv(wz, GTH_SIZE);

        if (this.level >= 0 && this.regionHStride == 1) {
            int nx = gx - this.regionGX0;
            int nz = gz - this.regionGZ0;
            if (nx >= 0 && nx < this.regionNX && nz >= 0 && nz < this.regionNZ) {
                return this.regionNodeHeights[nx * this.regionNZ + nz];
            }
        }

        DensityBlock blk = this.peekDensityBlock(gx >> DENS_BLOCK_SHIFT, gz >> DENS_BLOCK_SHIFT);
        if (blk != null) {
            return blk.heights[((gx & DENS_BLOCK_MASK) << DENS_BLOCK_SHIFT) | (gz & DENS_BLOCK_MASK)];
        }

        long key = (((long) gx) << 32) | (gz & 0xFFFFFFFFL);
        int slot = (gx & SURF_CACHE_SIDE_MASK) | ((gz & SURF_CACHE_SIDE_MASK) << 6);
        if (this.surfCacheValid[slot] && this.surfCacheKeys[slot] == key) {
            return this.surfCacheVals[slot];
        }

        BOPWorldSnapshot1_12 snap = this.snapshot;
        double avgHeight;
        double varAbove;
        double varBelow;
        double minHeight;
        double maxHeight;
        double sideways;
        double[] weightsArr;
        int weightsOff;

        int centerId = snap.sanitizeVanillaBiomeId(this.getCachedGenBiome(gx, gz));
        if (snap.noNeighborInfluence[centerId]) {
            avgHeight = snap.avgHeight[centerId];
            varAbove = snap.variationAbove[centerId];
            varBelow = snap.variationBelow[centerId];
            minHeight = snap.minHeight[centerId];
            maxHeight = snap.maxHeight[centerId];
            sideways = snap.sidewaysNoiseAmount[centerId];
            weightsArr = snap.octaveWeights;
            weightsOff = centerId * BOPByteNoise1_12.NUM_OCTAVES;
        } else {
            avgHeight = 0.0d;
            varAbove = 0.0d;
            varBelow = 0.0d;
            minHeight = 0.0d;
            maxHeight = 255.0d;
            sideways = 0.0d;
            double[] blended = this.singleBlendedWeights;
            for (int k = 0; k < BOPByteNoise1_12.NUM_OCTAVES; k++) {
                blended[k] = 0.0d;
            }
            for (int i = -2; i <= 2; i++) {
                int ngx = gx + i;
                for (int j = -2; j <= 2; j++) {
                    float w = RADIAL_FALLOFF_5X5[i + 2 + (j + 2) * 5];
                    int rawId = this.getCachedGenBiome(ngx, gz + j);
                    if (rawId < 0 || rawId >= snap.hasSettings.length || !snap.hasSettings[rawId]) {
                        continue;
                    }
                    double dw = (double) w;
                    avgHeight += dw * snap.avgHeight[rawId];
                    varAbove += dw * snap.variationAbove[rawId];
                    varBelow += dw * snap.variationBelow[rawId];
                    minHeight += dw * snap.minHeight[rawId];
                    maxHeight += dw * snap.maxHeight[rawId];
                    sideways += dw * snap.sidewaysNoiseAmount[rawId];
                    int wOff = rawId * BOPByteNoise1_12.NUM_OCTAVES;
                    for (int k = 0; k < BOPByteNoise1_12.NUM_OCTAVES; k++) {
                        blended[k] += dw * snap.octaveWeights[wOff + k];
                    }
                }
            }
            weightsArr = blended;
            weightsOff = 0;
        }

        double xzNoiseVal = this.byteNoiseGen.sampleWeighted(gx, gz, weightsArr, weightsOff);
        double amp = (double) snap.amplitude * (xzNoiseVal < 0.0d ? varBelow : varAbove);
        double baseLevel = avgHeight + xzNoiseVal * amp * (1.0d - sideways);
        double xyzAmp = amp * sideways;

        double h;
        int lastNy = COLUMN_NODES - 1;
        if (abs(xyzAmp) < 1.0e-12d) {
            //Zero sideways amplitude: 3D noise does not affect density at all
            int ny = lastNy;
            double d0 = evalNodeDensity(ny, minHeight, maxHeight, baseLevel, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 1.0d);
            while (d0 <= 0.0d && ny > 0) {
                ny--;
                d0 = evalNodeDensity(ny, minHeight, maxHeight, baseLevel, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 1.0d);
            }
            if (d0 <= 0.0d) {
                h = -1000.0d;
            } else if (ny == lastNy) {
                h = (lastNy + 1) * GTV_SIZE;
            } else {
                double d1 = evalNodeDensity(ny + 1, minHeight, maxHeight, baseLevel, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 1.0d);
                double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
                h = (ny + t) * GTV_SIZE;
            }
        } else {
            double coordScale = snap.coordinateScale;
            double heightScale = snap.heightScale;
            double mainScaleX = (double) (snap.coordinateScale / snap.mainNoiseScaleX);
            double mainScaleY = (double) (snap.heightScale / snap.mainNoiseScaleY);
            double mainScaleZ = (double) (snap.coordinateScale / snap.mainNoiseScaleZ);

            this.xyzNoiseGenA.generate3D(this.singleNoiseA, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
            this.xyzNoiseGenB.generate3D(this.singleNoiseB, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
            this.xyzBalanceNoiseGen.generate3D(this.singleNoiseBalance, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);

            double lowerScale = snap.lowerLimitScale;
            double upperScale = snap.upperLimitScale;

            int ny = lastNy;
            double d0 = evalNodeDensity(ny, minHeight, maxHeight, baseLevel, xyzAmp,
                    this.singleNoiseA[ny], this.singleNoiseB[ny], this.singleNoiseBalance[ny], lowerScale, upperScale);
            while (d0 <= 0.0d && ny > 0) {
                ny--;
                d0 = evalNodeDensity(ny, minHeight, maxHeight, baseLevel, xyzAmp,
                        this.singleNoiseA[ny], this.singleNoiseB[ny], this.singleNoiseBalance[ny], lowerScale, upperScale);
            }

            if (d0 <= 0.0d) {
                h = -1000.0d;
            } else if (ny == lastNy) {
                h = (lastNy + 1) * GTV_SIZE;
            } else {
                double d1 = evalNodeDensity(ny + 1, minHeight, maxHeight, baseLevel, xyzAmp,
                        this.singleNoiseA[ny + 1], this.singleNoiseB[ny + 1], this.singleNoiseBalance[ny + 1], lowerScale, upperScale);
                double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
                h = (ny + t) * GTV_SIZE;
            }
        }

        this.surfCacheKeys[slot] = key;
        this.surfCacheValid[slot] = true;
        this.surfCacheVals[slot] = h;
        return h;
    }

    public double columnHeight(int blockX, int blockZ) {
        if (this.columnHeights != null && this.columnHeights.length >= this.size * this.size) {
            int nx = clamp((blockX - this.baseX) >> this.level, 0, this.size - 1);
            int nz = clamp((blockZ - this.baseZ) >> this.level, 0, this.size - 1);
            double h = this.columnHeights[nx * this.size + nz];
            if (h > -500.0d) {
                return h;
            }
        }
        return this.snapshot.seaLevel;
    }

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
     * Resolves the coarse-LOD (L4+) canopy leaf state for a heightfield face.
     * <p>
     * Uses the solid endpoint along {@code faceEdge} (just like {@link #getStateOverride}) so tall giant-tree
     * canopy walls (Redwood Forest, Sacred Springs) render as leaves rather than stone/dirt cliffs whenever the face
     * lies above the underlying ground surface or on a moderate/top slope.
     */
    public int getCanopyState(int blockX, int blockY, int blockZ, double density0, double density1, int faceEdge, boolean moderateSlope) {
        if (!this.hasCanopy || this.level < HEIGHT_FIELD_LEVEL) {
            return 0;
        }
        int ux = (blockX - this.baseX) >> this.level;
        int uz = (blockZ - this.baseZ) >> this.level;
        boolean c1Solid = density1 > density0;

        int sx;
        int sz;
        if (faceEdge == 0) {
            sx = ux + (c1Solid ? 1 : 0);
            sz = uz + 1;
        } else if (faceEdge == 1) {
            sx = ux + 1;
            sz = uz + 1;
        } else {
            sx = ux + 1;
            sz = uz + (c1Solid ? 1 : 0);
        }
        sx = clamp(sx, 0, this.size - 1);
        sz = clamp(sz, 0, this.size - 1);
        int colIdx = sx * this.size + sz;
        int state = this.canopyStates[colIdx];
        if (state == 0) {
            return 0;
        }
        if (moderateSlope) {
            return state;
        }
        //Steep face: only paint leaves if this voxel lies above the real terrain surface (i.e. inside the extruded canopy)
        double groundY = this.columnHeights[colIdx];
        return (groundY > -500.0d && blockY + (1 << this.level) > groundY) ? state : 0;
    }

    private void computeSingleColumnTerrain(int colIdx, int gx, int gz, int rawBiomeId) {
        BOPWorldSnapshot1_12 snap = this.snapshot;
        int centerId = snap.sanitizeVanillaBiomeId(rawBiomeId);
        this.finishColumnTerrain(
                colIdx, gx, gz,
                snap.avgHeight[centerId], snap.variationAbove[centerId], snap.variationBelow[centerId],
                snap.minHeight[centerId], snap.maxHeight[centerId], snap.sidewaysNoiseAmount[centerId],
                snap.octaveWeights, centerId * BOPByteNoise1_12.NUM_OCTAVES);
    }

    private void computeColumnTerrain(int colIdx, int gx, int gz, int[] biomeGrid, int cx, int cz, int gridW) {
        BOPWorldSnapshot1_12 snap = this.snapshot;
        int centerId = snap.sanitizeVanillaBiomeId(biomeGrid[cx + cz * gridW]);
        if (snap.noNeighborInfluence[centerId]) {
            this.computeSingleColumnTerrain(colIdx, gx, gz, centerId);
            return;
        }

        double avgHeight = 0.0d;
        double varAbove = 0.0d;
        double varBelow = 0.0d;
        double minHeight = 0.0d;
        //new TerrainSettings().maxHeight initializes to 255.0 before accumulating weighted biome settings
        double maxHeight = 255.0d;
        double sideways = 0.0d;
        double[] blended = this.blendedOctaveWeights;
        for (int k = 0; k < BOPByteNoise1_12.NUM_OCTAVES; k++) {
            blended[k] = 0.0d;
        }

        for (int i = -2; i <= 2; i++) {
            for (int j = -2; j <= 2; j++) {
                float w = RADIAL_FALLOFF_5X5[i + 2 + (j + 2) * 5];
                int rawId = biomeGrid[(cx + i) + (cz + j) * gridW];
                if (rawId < 0 || rawId >= snap.hasSettings.length || !snap.hasSettings[rawId]) {
                    continue;
                }
                double dw = (double) w;
                avgHeight += dw * snap.avgHeight[rawId];
                varAbove += dw * snap.variationAbove[rawId];
                varBelow += dw * snap.variationBelow[rawId];
                minHeight += dw * snap.minHeight[rawId];
                maxHeight += dw * snap.maxHeight[rawId];
                sideways += dw * snap.sidewaysNoiseAmount[rawId];

                int wOff = rawId * BOPByteNoise1_12.NUM_OCTAVES;
                for (int k = 0; k < BOPByteNoise1_12.NUM_OCTAVES; k++) {
                    blended[k] += dw * snap.octaveWeights[wOff + k];
                }
            }
        }

        this.finishColumnTerrain(colIdx, gx, gz, avgHeight, varAbove, varBelow, minHeight, maxHeight, sideways, blended, 0);
    }

    private void finishColumnTerrain(
            int colIdx, int gx, int gz,
            double avgHeight, double varAbove, double varBelow,
            double minHeight, double maxHeight, double sideways,
            double[] weightsArr, int weightsOffset) {
        double xzNoiseVal = this.byteNoiseGen.sampleWeighted(gx, gz, weightsArr, weightsOffset);
        double amp = (double) this.snapshot.amplitude * (xzNoiseVal < 0.0d ? varBelow : varAbove);
        this.colBaseLevel[colIdx] = avgHeight + xzNoiseVal * amp * (1.0d - sideways);
        this.colXyzAmplitude[colIdx] = amp * sideways;
        this.colMinHeight[colIdx] = minHeight;
        this.colMaxHeight[colIdx] = maxHeight;
    }

    public int getBiome(int x, int z) {
        return this.biomes[((x - this.baseX) >> this.level) * this.size + ((z - this.baseZ) >> this.level)];
    }

    /**
     * Returns {@code true} if the entire tile Y range {@code [minBlockY, maxBlockY]} is guaranteed to have uniform
     * water sign, uniform terrain sign, and zero overlapping structures/trees/canopy, so dual contouring will emit an
     * empty tile without running {@link #get3d}.
     */
    public boolean isUniformYRange(int minBlockY, int maxBlockY) {
        int seaLevel = this.snapshot.seaLevel;
        if (minBlockY <= seaLevel && maxBlockY > seaLevel) {
            return false; //water surface crosses inside this tile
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
            return true; //strictly air across entire tile
        }
        int nyHi = clamp(floorI((maxBlockY - 0.5d) / GTV_SIZE), 0, this.regionNY - 2) + 1;
        return nyHi < this.regionMinAirNodeY; //strictly solid across entire tile
    }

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
            boolean needBopStructs = this.structures.overlapsY(minBlockY, maxBlockY);
            boolean needCqrStructs = this.cqrStructures != null && this.cqrStructures.overlapsY(minBlockY, maxBlockY);
            boolean needRcStructs = this.rcStructures != null && this.rcStructures.overlapsY(minBlockY, maxBlockY);
            if (needBopStructs || needCqrStructs || needRcStructs) {
                Arrays.fill(this.stateOverride, 0);
                this.hasStateOverrides = true;
                this.hasSeaLanterns = (needBopStructs && this.structures.hasSeaLanterns())
                        || (needCqrStructs && this.cqrStructures.hasEmissive())
                        || (needRcStructs && this.rcStructures.hasEmissive());
                if (needBopStructs) {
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

        //Overlay structures, individual trees/giant features (level 0..2), or forest canopy (level 3)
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

    private void computeColumnHeights(double lowerScale, double upperScale) {
        int rnx = this.regionNX;
        int rnz = this.regionNZ;
        int rny = this.regionNY;
        int lastNy = rny - 1;
        double[] regDens = this.regionDensity = ensureCapacity(this.regionDensity, rnx * rnz * rny);
        double[] nodeHeights = this.regionNodeHeights = ensureCapacity(this.regionNodeHeights, rnx * rnz);
        int maxSolidNy = -1;
        int minAirNy = rny;

        double[] minHs = this.colMinHeight;
        double[] maxHs = this.colMaxHeight;
        double[] baseLvls = this.colBaseLevel;
        double[] xyzAmps = this.colXyzAmplitude;
        double[] regA = this.noiseRegionA;
        double[] regB = this.noiseRegionB;
        double[] regBal = this.noiseRegionBalance;

        for (int nx = 0; nx < rnx; nx++) {
            int rowOff = nx * rnz;
            for (int nz = 0; nz < rnz; nz++) {
                int colIdx = rowOff + nz;
                int baseIdx = colIdx * rny;
                double minH = minHs[colIdx];
                double maxH = maxHs[colIdx];
                double baseLvl = baseLvls[colIdx];
                double xyzAmp = xyzAmps[colIdx];
                boolean colHasXyz = abs(xyzAmp) >= 1.0e-12d;

                int highestSolid = -1;
                int lowestAir = rny;
                for (int ny = 0; ny < rny; ny++) {
                    int idx = baseIdx + ny;
                    double d = colHasXyz
                            ? evalNodeDensity(ny, minH, maxH, baseLvl, xyzAmp, regA[idx], regB[idx], regBal[idx], lowerScale, upperScale)
                            : evalNodeDensity(ny, minH, maxH, baseLvl, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 1.0d);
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
        AtomicReferenceArray<DensityBlock> l2 = this.snapshot.sharedDensL2;
        if (l2 != null) {
            b = l2.get((bx & DENS_L2_MASK) | ((bz & DENS_L2_MASK) << 4));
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
        AtomicReferenceArray<DensityBlock> l2 = this.snapshot.sharedDensL2;
        if (l2 != null) {
            b = l2.get(l2Slot);
            if (b != null && b.key == key) {
                this.densL1[l1Slot] = b;
                return b;
            }
        }
        b = this.buildDensityBlock(bx, bz, key);
        this.densL1[l1Slot] = b;
        if (l2 != null) {
            l2.lazySet(l2Slot, b);
        }
        return b;
    }

    private DensityBlock buildDensityBlock(int bx, int bz, long key) {
        int gx0 = bx << DENS_BLOCK_SHIFT;
        int gz0 = bz << DENS_BLOCK_SHIFT;
        int gridW = DENS_BLOCK_SIZE + 4; //20 (16 + 2-node radial border on each side)
        int gridArea = gridW * gridW;
        if (this.genGridScratch.length < gridArea) {
            this.genGridScratch = new int[gridArea];
        }
        int[] genGrid = this.genGridScratch;
        int g0x = gx0 - 2;
        int g0z = gz0 - 2;
        for (int iz = 0; iz < gridW; iz++) {
            int gz = g0z + iz;
            int rowOff = iz * gridW;
            for (int ix = 0; ix < gridW; ix++) {
                genGrid[rowOff + ix] = this.getCachedGenBiome(g0x + ix, gz);
            }
        }

        BOPWorldSnapshot1_12 snap = this.snapshot;
        int[] rawBiomes = new int[DENS_BLOCK_AREA];
        double[] baseLvls = this.blockBaseLevel;
        double[] xyzAmps = this.blockXyzAmp;
        double[] minHs = this.blockMinH;
        double[] maxHs = this.blockMaxH;
        double[] blended = this.blendedOctaveWeights;

        boolean anyXyz = false;
        int maxActiveNy = -1;

        for (int ix = 0; ix < DENS_BLOCK_SIZE; ix++) {
            int cx = ix + 2;
            int gx = gx0 + ix;
            int outRow = ix << DENS_BLOCK_SHIFT;
            for (int iz = 0; iz < DENS_BLOCK_SIZE; iz++) {
                int cz = iz + 2;
                int gz = gz0 + iz;
                int colIdx = outRow + iz;
                int rawId = genGrid[cx + cz * gridW];
                rawBiomes[colIdx] = rawId;

                int centerId = snap.sanitizeVanillaBiomeId(rawId);
                double avgHeight;
                double varAbove;
                double varBelow;
                double minHeight;
                double maxHeight;
                double sideways;
                double[] weightsArr;
                int weightsOff;

                if (snap.noNeighborInfluence[centerId]) {
                    avgHeight = snap.avgHeight[centerId];
                    varAbove = snap.variationAbove[centerId];
                    varBelow = snap.variationBelow[centerId];
                    minHeight = snap.minHeight[centerId];
                    maxHeight = snap.maxHeight[centerId];
                    sideways = snap.sidewaysNoiseAmount[centerId];
                    weightsArr = snap.octaveWeights;
                    weightsOff = centerId * BOPByteNoise1_12.NUM_OCTAVES;
                } else {
                    avgHeight = 0.0d;
                    varAbove = 0.0d;
                    varBelow = 0.0d;
                    minHeight = 0.0d;
                    maxHeight = 255.0d;
                    sideways = 0.0d;
                    for (int k = 0; k < BOPByteNoise1_12.NUM_OCTAVES; k++) {
                        blended[k] = 0.0d;
                    }
                    for (int i = -2; i <= 2; i++) {
                        for (int j = -2; j <= 2; j++) {
                            float w = RADIAL_FALLOFF_5X5[i + 2 + (j + 2) * 5];
                            int nid = genGrid[(cx + i) + (cz + j) * gridW];
                            if (nid < 0 || nid >= snap.hasSettings.length || !snap.hasSettings[nid]) {
                                continue;
                            }
                            double dw = (double) w;
                            avgHeight += dw * snap.avgHeight[nid];
                            varAbove += dw * snap.variationAbove[nid];
                            varBelow += dw * snap.variationBelow[nid];
                            minHeight += dw * snap.minHeight[nid];
                            maxHeight += dw * snap.maxHeight[nid];
                            sideways += dw * snap.sidewaysNoiseAmount[nid];
                            int wOff = nid * BOPByteNoise1_12.NUM_OCTAVES;
                            for (int k = 0; k < BOPByteNoise1_12.NUM_OCTAVES; k++) {
                                blended[k] += dw * snap.octaveWeights[wOff + k];
                            }
                        }
                    }
                    weightsArr = blended;
                    weightsOff = 0;
                }

                double xzNoiseVal = this.byteNoiseGen.sampleWeighted(gx, gz, weightsArr, weightsOff);
                double amp = (double) snap.amplitude * (xzNoiseVal < 0.0d ? varBelow : varAbove);
                double xyzAmp = amp * sideways;
                baseLvls[colIdx] = avgHeight + xzNoiseVal * amp * (1.0d - sideways);
                xyzAmps[colIdx] = xyzAmp;
                minHs[colIdx] = minHeight;
                maxHs[colIdx] = maxHeight;

                if (abs(xyzAmp) >= 1.0e-12d) {
                    anyXyz = true;
                    int topNy = min(COLUMN_NODES - 1, floorI(maxHeight / GTV_SIZE));
                    if (topNy > maxActiveNy) {
                        maxActiveNy = topNy;
                    }
                }
            }
        }

        int nyCount = (anyXyz && maxActiveNy >= 0) ? (maxActiveNy + 1) : 0;
        double[] regA = this.blockNoiseA;
        double[] regB = this.blockNoiseB;
        double[] regBal = this.blockNoiseBal;
        if (nyCount > 0) {
            double coordScale = snap.coordinateScale;
            double heightScale = snap.heightScale;
            double mainScaleX = (double) (snap.coordinateScale / snap.mainNoiseScaleX);
            double mainScaleY = (double) (snap.heightScale / snap.mainNoiseScaleY);
            double mainScaleZ = (double) (snap.coordinateScale / snap.mainNoiseScaleZ);
            this.xyzNoiseGenA.generate3D(regA, gx0, 0, gz0, DENS_BLOCK_SIZE, nyCount, DENS_BLOCK_SIZE, coordScale, heightScale, coordScale);
            this.xyzNoiseGenB.generate3D(regB, gx0, 0, gz0, DENS_BLOCK_SIZE, nyCount, DENS_BLOCK_SIZE, coordScale, heightScale, coordScale);
            this.xyzBalanceNoiseGen.generate3D(regBal, gx0, 0, gz0, DENS_BLOCK_SIZE, nyCount, DENS_BLOCK_SIZE, mainScaleX, mainScaleY, mainScaleZ);
        }

        double lowerScale = snap.lowerLimitScale;
        double upperScale = snap.upperLimitScale;
        double[] dens = new double[DENS_BLOCK_AREA * COLUMN_NODES];
        double[] nodeHeights = new double[DENS_BLOCK_AREA];
        byte[] maxSolidArr = new byte[DENS_BLOCK_AREA];
        byte[] minAirArr = new byte[DENS_BLOCK_AREA];
        int lastNy = COLUMN_NODES - 1;

        for (int colIdx = 0; colIdx < DENS_BLOCK_AREA; colIdx++) {
            int baseIdx = colIdx * COLUMN_NODES;
            int noiseBase = colIdx * nyCount;
            double minH = minHs[colIdx];
            double maxH = maxHs[colIdx];
            double baseLvl = baseLvls[colIdx];
            double xyzAmp = xyzAmps[colIdx];
            boolean colHasXyz = nyCount > 0 && abs(xyzAmp) >= 1.0e-12d;

            int highestSolid = -1;
            int lowestAir = COLUMN_NODES;
            for (int ny = 0; ny < COLUMN_NODES; ny++) {
                double d;
                if (colHasXyz && ny < nyCount) {
                    int nIdx = noiseBase + ny;
                    d = evalNodeDensity(ny, minH, maxH, baseLvl, xyzAmp, regA[nIdx], regB[nIdx], regBal[nIdx], lowerScale, upperScale);
                } else {
                    d = evalNodeDensity(ny, minH, maxH, baseLvl, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 1.0d);
                }
                dens[baseIdx + ny] = d;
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
    static final class DensityBlock {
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

    private void fillHeightField(double[] out, int minBlockY, int level, int size) {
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

    private double nodeDensity(int nx, int ny, int nz, double lowerScale, double upperScale) {
        int colIdx = nx * this.regionNZ + nz;
        int idx = colIdx * this.regionNY + ny;
        return evalNodeDensity(
                ny,
                this.colMinHeight[colIdx], this.colMaxHeight[colIdx],
                this.colBaseLevel[colIdx], this.colXyzAmplitude[colIdx],
                this.noiseRegionA[idx], this.noiseRegionB[idx], this.noiseRegionBalance[idx],
                lowerScale, upperScale);
    }

    private static double evalNodeDensity(
            int ny, double minHeight, double maxHeight, double baseLevel, double xyzAmplitude,
            double rawA, double rawB, double rawBalance, double lowerScale, double upperScale) {
        int y = ny << GTV_SHIFT; //ny * 8
        if (y < minHeight) {
            return minHeight - y;
        }
        if (y > maxHeight) {
            return maxHeight - y;
        }

        double xyzA = rawA / lowerScale;
        double xyzB = rawB / upperScale;
        double balance = (rawBalance / 10.0d + 1.0d) / 2.0d;
        //ChunkGeneratorOverworldBOP.populateNoiseArray intentionally/accidentally calls MathHelper.clamp (func_151237_a), not clampedLerp (func_151238_b)
        double xyzNoiseValue = MathHelper.clamp(xyzA, xyzB, balance) / 50.0d;

        double depth = baseLevel - y + xyzAmplitude * xyzNoiseValue;
        if (ny > 29) {
            double closeToTopFactor = (float) (ny - 29) / 3.0f;
            depth = depth * (1.0d - closeToTopFactor) + -10.0d * closeToTopFactor;
        }
        return depth;
    }

    private static double[] ensureCapacity(double[] arr, int length) {
        return arr.length >= length ? arr : new double[length];
    }
}
