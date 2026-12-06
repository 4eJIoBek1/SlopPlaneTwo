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
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRRoughStructures1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRTerrainAccess1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCRoughStructures1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaMesaSurface1_12;
import net.minecraft.init.Biomes;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import net.minecraft.world.gen.layer.GenLayer;
import net.minecraft.world.gen.layer.IntCache;

import java.util.Arrays;
import java.util.Random;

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
    private final BOPRoughTrees1_12 trees;

    //per-thread GenLayer instances (IntCache is also thread-local via MixinIntCache1_12)
    private final GenLayer genBiomes;       //1:4 generation scale
    private final GenLayer biomeIndexLayer; //1:1 block scale

    //noise generators matching ChunkGeneratorOverworldBOP constructor seed sequence
    private final NoiseGeneratorOctaves xyzNoiseGenA;
    private final NoiseGeneratorOctaves xyzNoiseGenB;
    private final NoiseGeneratorOctaves xyzBalanceNoiseGen;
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
    private final double[] colBuf = new double[COLUMN_NODES];
    private double[] columnHeights;

    //Per-lattice-point block state overrides for trees & structures (size^3)
    private final int[] stateOverride;
    private boolean hasStateOverrides;
    private boolean hasSeaLanterns;

    //Coarse-LOD (level >= 3) forest canopy height & leaf state per column (size * size)
    private final double[] canopyHeights;
    private final int[] canopyStates;
    private boolean hasCanopy;

    //Single-column scratch & small cache for exact surfaceY queries outside the current tile's noise region
    private static final int SURF_CACHE_SIZE = 512;
    private static final int SURF_CACHE_MASK = SURF_CACHE_SIZE - 1;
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

        this.registry = registry;
        this.extStateData = registry.extendedStateRegistryData();
        this.snapshot = snapshot;
        this.fallbackFp2BiomeId = registry.biome2id(Biomes.PLAINS);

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

        Random rand = new Random(snapshot.seed);
        this.xyzNoiseGenA = new NoiseGeneratorOctaves(rand, 16);
        this.xyzNoiseGenB = new NoiseGeneratorOctaves(rand, 16);
        this.xyzBalanceNoiseGen = new NoiseGeneratorOctaves(rand, 8);
        this.surfaceNoise = new NoiseGeneratorPerlin(rand, 4); //stoneNoiseGen in BOP (advances Random identically)
        this.byteNoiseGen = new BOPByteNoise1_12(rand);
        this.mesaSurface = new VanillaMesaSurface1_12(snapshot.seed, snapshot.states.vanilla);
    }

    public void init(int baseX, int baseZ, int level) {
        if (this.baseX == baseX && this.baseZ == baseZ && this.level == level) {
            return;
        }

        this.baseX = baseX;
        this.baseZ = baseZ;
        this.level = level;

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
        this.colBaseLevel = ensureCapacity(this.colBaseLevel, nodeCount);
        this.colXyzAmplitude = ensureCapacity(this.colXyzAmplitude, nodeCount);
        this.colMinHeight = ensureCapacity(this.colMinHeight, nodeCount);
        this.colMaxHeight = ensureCapacity(this.colMaxHeight, nodeCount);
        if (this.nodeRawBiomes.length < nodeCount) {
            this.nodeRawBiomes = new int[nodeCount];
        }

        if (this.regionHStride <= 4) {
            //L0..L4: sample a single padded 1:4 grid covering all nodes plus the 5x5 radial neighborhood
            int spanG = (this.regionNX - 1) * this.regionHStride;
            int gridW = spanG + 5;
            int gridH = spanG + 5;
            int[] genGrid;
            try {
                genGrid = this.genBiomes.getInts(this.regionGX0 - 2, this.regionGZ0 - 2, gridW, gridH);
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
                        if (level >= 2) {
                            this.vanillaBiomes[ix * this.size + iz] = rawId;
                            this.biomes[ix * this.size + iz] = this.toFp2BiomeId(rawId);
                        }
                    }
                }
            } finally {
                IntCache.resetIntCache();
            }

            if (level == 0) {
                this.sampleFineBiomes(baseX, baseZ, 1);
            } else if (level == 1) {
                this.sampleFineBiomes(baseX, baseZ, 2);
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

        //Generate full 33-node 3D noise columns ONCE per (baseX, baseZ, level)
        //  (reused across all vertical L0 tiles in batchGenerationGroup and for exact surface heights)
        this.regionNY = COLUMN_NODES;
        BOPWorldSnapshot1_12 snap = this.snapshot;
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
                int idx = (ix * this.regionNZ + iz) * COLUMN_NODES;

                this.xyzNoiseGenA.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                System.arraycopy(this.colBuf, 0, this.noiseRegionA, idx, COLUMN_NODES);
                this.xyzNoiseGenB.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                System.arraycopy(this.colBuf, 0, this.noiseRegionB, idx, COLUMN_NODES);
                this.xyzBalanceNoiseGen.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);
                System.arraycopy(this.colBuf, 0, this.noiseRegionBalance, idx, COLUMN_NODES);
            }
        }

        //Precompute exact per-column surface heights
        this.computeColumnHeights(snap.lowerLimitScale, snap.upperLimitScale);

        //Prepare structures & trees/canopy for this tile column
        this.structures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this);
        if (this.cqrStructures != null) {
            this.cqrStructures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this);
        }
        if (this.rcStructures != null) {
            this.rcStructures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this, this::excludesTreesNonRC);
        }

        this.hasCanopy = false;
        if (level <= 2) {
            this.trees.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this, this.structures);
        } else {
            for (int dx = 0; dx < this.size; dx++) {
                int wx = baseX + (dx << level);
                for (int dz = 0; dz < this.size; dz++) {
                    int wz = baseZ + (dz << level);
                    int colIdx = dx * this.size + dz;
                    double surf = this.columnHeights[colIdx];
                    if (surf > -500.0d && !this.excludesTrees(wx, wz)) {
                        int rawBiome = this.vanillaBiomes[colIdx];
                        double ch = this.trees.canopyHeight(rawBiome, wx, wz, surf);
                        this.canopyHeights[colIdx] = ch;
                        if (ch > 0.0d) {
                            this.canopyStates[colIdx] = this.trees.canopyLeafState(rawBiome, wx, wz);
                            this.hasCanopy = true;
                        } else {
                            this.canopyStates[colIdx] = 0;
                        }
                    } else {
                        this.canopyHeights[colIdx] = 0.0d;
                        this.canopyStates[colIdx] = 0;
                    }
                }
            }
        }
    }

    private void sampleFineBiomes(int baseX, int baseZ, int step) {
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

    private int toFp2BiomeId(int vanillaId) {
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
        try {
            return this.genBiomes.getInts(gx, gz, 1, 1)[0];
        } finally {
            IntCache.resetIntCache();
        }
    }

    /**
     * Samples the 1:1 exact block-scale vanilla/BOP biome ID at world position {@code (wx, wz)}.
     */
    public int sampleExactBiome(int wx, int wz) {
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
        try {
            int[] raw = this.genBiomes.getInts(gx0, gz0, w, h);
            System.arraycopy(raw, 0, this.biomeRectScratch, 0, count);
        } finally {
            IntCache.resetIntCache();
        }
        return this.biomeRectScratch;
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
                return this.surfaceHeightFromRegionNode(nx, nz, this.snapshot.lowerLimitScale, this.snapshot.upperLimitScale);
            }
        }

        long key = (((long) gx) << 32) | (gz & 0xFFFFFFFFL);
        int slot = (int) ((key ^ (key >>> 33)) * 0xff51afd7ed558ccdL >>> 33) & SURF_CACHE_MASK;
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

        try {
            int[] grid = this.genBiomes.getInts(gx - 2, gz - 2, 5, 5);
            int centerId = snap.sanitizeVanillaBiomeId(grid[2 + 2 * 5]);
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
                    for (int j = -2; j <= 2; j++) {
                        float w = RADIAL_FALLOFF_5X5[i + 2 + (j + 2) * 5];
                        int rawId = grid[(2 + i) + (2 + j) * 5];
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
        } finally {
            IntCache.resetIntCache();
        }

        double xzNoiseVal = this.byteNoiseGen.sampleWeighted(gx, gz, weightsArr, weightsOff);
        double amp = (double) snap.amplitude * (xzNoiseVal < 0.0d ? varBelow : varAbove);
        double baseLevel = avgHeight + xzNoiseVal * amp * (1.0d - sideways);
        double xyzAmp = amp * sideways;

        double coordScale = snap.coordinateScale;
        double heightScale = snap.heightScale;
        double mainScaleX = (double) (snap.coordinateScale / snap.mainNoiseScaleX);
        double mainScaleY = (double) (snap.heightScale / snap.mainNoiseScaleY);
        double mainScaleZ = (double) (snap.coordinateScale / snap.mainNoiseScaleZ);

        this.xyzNoiseGenA.generateNoiseOctaves(this.singleNoiseA, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
        this.xyzNoiseGenB.generateNoiseOctaves(this.singleNoiseB, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
        this.xyzBalanceNoiseGen.generateNoiseOctaves(this.singleNoiseBalance, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);

        double lowerScale = snap.lowerLimitScale;
        double upperScale = snap.upperLimitScale;

        int lastNy = COLUMN_NODES - 1;
        int ny = lastNy;
        double d0 = evalNodeDensity(ny, minHeight, maxHeight, baseLevel, xyzAmp,
                this.singleNoiseA[ny], this.singleNoiseB[ny], this.singleNoiseBalance[ny], lowerScale, upperScale);
        while (d0 <= 0.0d && ny > 0) {
            ny--;
            d0 = evalNodeDensity(ny, minHeight, maxHeight, baseLevel, xyzAmp,
                    this.singleNoiseA[ny], this.singleNoiseB[ny], this.singleNoiseBalance[ny], lowerScale, upperScale);
        }

        double h;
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

        this.surfCacheKeys[slot] = key;
        this.surfCacheValid[slot] = true;
        this.surfCacheVals[slot] = h;
        return h;
    }

    private double surfaceHeightFromRegionNode(int nx, int nz, double lowerScale, double upperScale) {
        int lastNy = this.regionNY - 1;
        int ny = lastNy;
        double d0 = this.nodeDensity(nx, ny, nz, lowerScale, upperScale);
        while (d0 <= 0.0d && ny > 0) {
            d0 = this.nodeDensity(nx, --ny, nz, lowerScale, upperScale);
        }
        if (d0 <= 0.0d) {
            return -1000.0d;
        } else if (ny == lastNy) {
            return (lastNy + 1) * GTV_SIZE;
        } else {
            double d1 = this.nodeDensity(nx, ny + 1, nz, lowerScale, upperScale);
            double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
            return (ny + t) * GTV_SIZE;
        }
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

        double lowerScale = this.snapshot.lowerLimitScale;
        double upperScale = this.snapshot.upperLimitScale;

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
            for (int dy = 0; dy < size; dy++) {
                int blockY = minBlockY + (dy << level);
                double fy = (blockY - 0.5d) / GTV_SIZE;
                int ny0 = floorI(fy);
                double ty = fy - ny0;
                if (ny0 < 0) {
                    ny0 = 0;
                    ty = 0.0d;
                } else if (ny0 >= this.regionNY - 1) {
                    ny0 = this.regionNY - 2;
                    ty = 1.0d;
                }
                for (int dz = 0; dz < size; dz++, i++) {
                    int blockZ = minBlockZ + (dz << level);
                    int nz0;
                    double tz;
                    if (level >= GTH_SHIFT) {
                        nz0 = dz;
                        tz = 0.0d;
                    } else {
                        double fz = (blockZ - 0.5d) / GTH_SIZE - this.regionGZ0;
                        nz0 = floorI(fz);
                        tz = fz - nz0;
                    }
                    if (nz0 < 0) {
                        nz0 = 0;
                        tz = 0.0d;
                    } else if (nz0 >= this.regionNZ - 1) {
                        nz0 = this.regionNZ - 2;
                        tz = 1.0d;
                    }

                    double v000 = this.nodeDensity(nx0, ny0, nz0, lowerScale, upperScale);
                    double v001 = this.nodeDensity(nx0, ny0, nz0 + 1, lowerScale, upperScale);
                    double v010 = this.nodeDensity(nx0, ny0 + 1, nz0, lowerScale, upperScale);
                    double v011 = this.nodeDensity(nx0, ny0 + 1, nz0 + 1, lowerScale, upperScale);
                    double v100 = this.nodeDensity(nx0 + 1, ny0, nz0, lowerScale, upperScale);
                    double v101 = this.nodeDensity(nx0 + 1, ny0, nz0 + 1, lowerScale, upperScale);
                    double v110 = this.nodeDensity(nx0 + 1, ny0 + 1, nz0, lowerScale, upperScale);
                    double v111 = this.nodeDensity(nx0 + 1, ny0 + 1, nz0 + 1, lowerScale, upperScale);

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
        int size = this.size;
        int level = this.level;
        double[] heights = this.columnHeights = ensureCapacity(this.columnHeights, size * size);

        for (int dx = 0; dx < size; dx++) {
            int nx0;
            if (level >= GTH_SHIFT) {
                nx0 = dx;
            } else {
                int blockX = this.baseX + (dx << level);
                nx0 = clamp(floorI((double) blockX / GTH_SIZE - this.regionGX0), 0, this.regionNX - 1);
            }
            for (int dz = 0; dz < size; dz++) {
                int nz0;
                if (level >= GTH_SHIFT) {
                    nz0 = dz;
                } else {
                    int blockZ = this.baseZ + (dz << level);
                    nz0 = clamp(floorI((double) blockZ / GTH_SIZE - this.regionGZ0), 0, this.regionNZ - 1);
                }
                heights[dx * size + dz] = this.surfaceHeightFromRegionNode(nx0, nz0, lowerScale, upperScale);
            }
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
