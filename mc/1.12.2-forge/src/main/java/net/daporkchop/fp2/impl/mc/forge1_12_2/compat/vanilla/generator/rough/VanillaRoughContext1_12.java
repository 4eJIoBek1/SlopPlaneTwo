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
import net.minecraft.world.WorldServer;
import net.minecraft.world.gen.ChunkGeneratorSettings;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorPerlin;

import java.util.Arrays;
import java.util.Random;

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
    protected final VanillaRoughTrees1_12 trees;

    protected final IBiomeProvider biomeProvider;
    protected final BiomeWeightHelper weightHelper;

    protected final ChunkGeneratorSettings settings;

    protected final NoiseGeneratorOctaves minLimitNoise;
    protected final NoiseGeneratorOctaves maxLimitNoise;
    protected final NoiseGeneratorOctaves mainNoise;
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
    protected int regionNX;
    protected int regionNY;
    protected int regionNZ;
    protected int regionGX0;
    protected int regionGZ0;
    protected int regionHStride; //column spacing in vanilla lattice units (1, or step/4 for level >= GTH_SHIFT)
    protected final double[] colBuf = new double[COLUMN_NODES]; //scratch for a single column of octave noise
    protected double[] columnHeights; //per-column surface heights (size * size)
    protected int[] nodeBiomes = new int[0];

    //Per-lattice-point block state overrides for trees & structures (size^3)
    protected final int[] stateOverride;
    protected boolean hasStateOverrides;
    protected boolean hasSeaLanterns;

    //Coarse-LOD (level >= 3) forest canopy height & leaf state per column (size * size)
    protected final double[] canopyHeights;
    protected final int[] canopyStates;
    protected boolean hasCanopy;

    //Single-column scratch & small cache for exact surfaceY queries outside the current tile's noise region
    private static final int SURF_CACHE_SIZE = 512;
    private static final int SURF_CACHE_MASK = SURF_CACHE_SIZE - 1;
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
        this.size = notNegative(size, "size");
        this.biomes = new int[this.size * this.size];
        this.vanillaBiomes = new int[this.size * this.size];
        this.columnHeights = new double[this.size * this.size];
        this.stateOverride = new int[this.size * this.size * this.size];
        this.canopyHeights = new double[this.size * this.size];
        this.canopyStates = new int[this.size * this.size];

        this.registry = registry;
        this.extStateData = registry.extendedStateRegistryData();
        this.states = new VanillaRoughStates1_12(registry);
        long seed = world.getSeed();
        this.mesaSurface = new VanillaMesaSurface1_12(seed, this.states);

        String generatorOptions = world.getWorldInfo().getGeneratorOptions();
        this.settings = ChunkGeneratorSettings.Factory.jsonToFactory(generatorOptions).build();

        this.biomeProvider = BiomeHelper.from(world.getBiomeProvider());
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
        this.minLimitNoise = new NoiseGeneratorOctaves(rand, 16);
        this.maxLimitNoise = new NoiseGeneratorOctaves(rand, 16);
        this.mainNoise = new NoiseGeneratorOctaves(rand, 8);
        this.surfaceNoise = new NoiseGeneratorPerlin(rand, 4);
        new NoiseGeneratorOctaves(rand, 10); //scaleNoise
        this.depthNoise = new NoiseGeneratorOctaves(rand, 16);
        new NoiseGeneratorOctaves(rand, 8); //forestNoise

        this.heights = new double[this.size * this.size];
        this.variations = new double[this.size * this.size];
        this.depthShaped = new double[this.size * this.size];
    }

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

        int hStep = 1 << level;
        int spanBlocks = (this.size - 1) * hStep;

        // 1. Biomes for voxel coloring (size x size grid)
        this.biomeProvider.generateBiomesAndWeightedHeightsVariations(
                baseX, baseZ, level, this.size, this.biomes,
                this.heights = ensureCapacity(this.heights, this.size * this.size),
                this.variations = ensureCapacity(this.variations, this.size * this.size),
                this.weightHelper);

        //save raw vanilla biome IDs and convert this.biomes to FP2 IDs
        for (int i = 0; i < this.size * this.size; i++) {
            int rawId = this.biomes[i];
            this.vanillaBiomes[i] = rawId;
            this.biomes[i] = this.registry.biome2id(FastRegistry.getBiome(rawId));
        }

        // 2. Exact 4x4 lattice nodes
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

            int nodeCount = n * n;
            this.nodeBiomes = ensureCapacity(this.nodeBiomes, nodeCount);
            this.heights = ensureCapacity(this.heights, nodeCount);
            this.variations = ensureCapacity(this.variations, nodeCount);
            this.biomeProvider.generateBiomesAndWeightedHeightsVariations(
                    this.regionGX0 << GTH_SHIFT, this.regionGZ0 << GTH_SHIFT, GTH_SHIFT, n,
                    this.nodeBiomes, this.heights, this.variations, this.weightHelper);
        }

        // 3. depthShaped at lattice nodes (regionNX x regionNZ)
        int nodeCount = this.regionNX * this.regionNZ;
        this.depthShaped = ensureCapacity(this.depthShaped, nodeCount);
        int s = this.regionHStride;

        if (level >= GTH_SHIFT) {
            double[] depthRaw = this.depthNoise.generateNoiseOctaves(
                    new double[nodeCount], Math.floorDiv(this.regionGX0, s), Math.floorDiv(this.regionGZ0, s), this.regionNX, this.regionNZ,
                    this.settings.depthNoiseScaleX * s, this.settings.depthNoiseScaleZ * s, this.settings.depthNoiseScaleExponent);
            for (int i = 0; i < nodeCount; i++) {
                this.depthShaped[i] = shapeDepth(depthRaw[i]);
            }
        } else {
            double[] depthRaw = this.depthNoise.generateNoiseOctaves(
                    new double[nodeCount], this.regionGX0, this.regionGZ0, this.regionNX, this.regionNZ,
                    this.settings.depthNoiseScaleX, this.settings.depthNoiseScaleZ, this.settings.depthNoiseScaleExponent);
            for (int i = 0; i < nodeCount; i++) {
                this.depthShaped[i] = shapeDepth(depthRaw[i]);
            }
        }

        // 4. Generate full 33-node 3D noise columns ONCE per (baseX, baseZ, level)
        //    (reused across all 16 vertical L0 tiles in batchGenerationGroup, and needed for exact surface heights)
        this.regionNY = COLUMN_NODES;
        double coordScale = this.settings.coordinateScale;
        double heightScale = this.settings.heightScale;
        double mainScaleX = this.settings.coordinateScale / this.settings.mainNoiseScaleX;
        double mainScaleY = this.settings.heightScale / this.settings.mainNoiseScaleY;
        double mainScaleZ = this.settings.coordinateScale / this.settings.mainNoiseScaleZ;

        this.minRegion = ensureCapacity(this.minRegion, nodeCount * COLUMN_NODES);
        this.maxRegion = ensureCapacity(this.maxRegion, nodeCount * COLUMN_NODES);
        this.mainRegion = ensureCapacity(this.mainRegion, nodeCount * COLUMN_NODES);

        for (int ix = 0; ix < this.regionNX; ix++) {
            int gx = this.regionGX0 + ix * this.regionHStride;
            for (int iz = 0; iz < this.regionNZ; iz++) {
                int gz = this.regionGZ0 + iz * this.regionHStride;
                int idx = (ix * this.regionNZ + iz) * COLUMN_NODES;

                this.minLimitNoise.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                System.arraycopy(this.colBuf, 0, this.minRegion, idx, COLUMN_NODES);
                this.maxLimitNoise.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
                System.arraycopy(this.colBuf, 0, this.maxRegion, idx, COLUMN_NODES);
                this.mainNoise.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);
                System.arraycopy(this.colBuf, 0, this.mainRegion, idx, COLUMN_NODES);
            }
        }

        // 5. Compute exact per-column surface heights
        this.computeColumnHeights(this.settings.baseSize, this.settings.stretchY, this.settings.lowerLimitScale, this.settings.upperLimitScale);

        // 6. Prepare structures & trees/canopy for this tile column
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
            //Precompute coarse-LOD forest canopy per column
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

    @Override
    public int sampleExactBiome(int wx, int wz) {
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
        this.biomeProvider.generateBiomes(gx << GTH_SHIFT, gz << GTH_SHIFT, GTH_SHIFT, 1, this.singleBiomeScratch);
        return this.singleBiomeScratch[0];
    }

    /**
     * Computes the exact vanilla lattice surface height at {@code (wx, wz)} independent of the current tile bounds.
     * Uses the already-computed noise region when in-bounds, or a small cached single-column evaluator when out-of-bounds.
     */
    public double sampleExactSurfaceY(int wx, int wz) {
        int gx = Math.floorDiv(wx, GTH_SIZE);
        int gz = Math.floorDiv(wz, GTH_SIZE);

        //Fast path: column already computed in current tile's noise region (level <= GTH_SHIFT has regionHStride == 1)
        if (this.level >= 0 && this.regionHStride == 1) {
            int nx = gx - this.regionGX0;
            int nz = gz - this.regionGZ0;
            if (nx >= 0 && nx < this.regionNX && nz >= 0 && nz < this.regionNZ) {
                return this.surfaceHeightFromRegionNode(nx, nz);
            }
        }

        //Check per-context single-column cache
        long key = (((long) gx) << 32) | (gz & 0xFFFFFFFFL);
        int slot = (int) ((key ^ (key >>> 33)) * 0xff51afd7ed558ccdL >>> 33) & SURF_CACHE_MASK;
        if (this.surfCacheValid[slot] && this.surfCacheKeys[slot] == key) {
            return this.surfCacheVals[slot];
        }

        //Evaluate single vanilla lattice column (gx, gz)
        int smoothRadius = this.weightHelper.smoothRadius();
        int smoothDiameter = this.weightHelper.smoothDiameter();
        this.biomeProvider.generateBiomes(
                (gx - smoothRadius) << GTH_SHIFT, (gz - smoothRadius) << GTH_SHIFT, GTH_SHIFT, smoothDiameter,
                this.singleSmoothBiomes);
        this.weightHelper.compute(this.singleSmoothBiomes, 0, smoothDiameter, this.singleHeightScratch, this.singleVarScratch, 0);
        this.depthNoise.generateNoiseOctaves(
                this.singleDepthScratch, gx, gz, 1, 1,
                this.settings.depthNoiseScaleX, this.settings.depthNoiseScaleZ, this.settings.depthNoiseScaleExponent);

        double coordScale = this.settings.coordinateScale;
        double heightScale = this.settings.heightScale;
        double mainScaleX = this.settings.coordinateScale / this.settings.mainNoiseScaleX;
        double mainScaleY = this.settings.heightScale / this.settings.mainNoiseScaleY;
        double mainScaleZ = this.settings.coordinateScale / this.settings.mainNoiseScaleZ;

        this.minLimitNoise.generateNoiseOctaves(this.singleMinBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
        this.maxLimitNoise.generateNoiseOctaves(this.singleMaxBuf, gx, 0, gz, 1, COLUMN_NODES, 1, coordScale, heightScale, coordScale);
        this.mainNoise.generateNoiseOctaves(this.singleMainBuf, gx, 0, gz, 1, COLUMN_NODES, 1, mainScaleX, mainScaleY, mainScaleZ);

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

    private double surfaceHeightFromRegionNode(int nx, int nz) {
        double baseSize = this.settings.baseSize;
        double stretchY = this.settings.stretchY;
        double lowerScale = this.settings.lowerLimitScale;
        double upperScale = this.settings.upperLimitScale;

        int lastNy = this.regionNY - 1;
        int ny = lastNy;
        double d0 = this.nodeDensity(nx, ny, nz, baseSize, stretchY, lowerScale, upperScale);
        while (d0 <= 0.0d && ny > 0) {
            d0 = this.nodeDensity(nx, --ny, nz, baseSize, stretchY, lowerScale, upperScale);
        }
        if (d0 <= 0.0d) {
            return -1000.0d;
        } else if (ny == lastNy) {
            return (lastNy + 1) * GTV_SIZE;
        } else {
            double d1 = this.nodeDensity(nx, ny + 1, nz, baseSize, stretchY, lowerScale, upperScale);
            double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
            return (ny + t) * GTV_SIZE;
        }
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
        this.surfaceNoise.getRegion(this.singleSurfaceNoise, blockX, blockZ, 1, 1, 0.0625d, 0.0625d, 1.0d);
        return this.singleSurfaceNoise[0];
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

        double upperScale = this.settings.upperLimitScale;
        double lowerScale = this.settings.lowerLimitScale;
        double baseSize = this.settings.baseSize;
        double stretchY = this.settings.stretchY;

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

                    double v000 = this.nodeDensity(nx0, ny0, nz0, baseSize, stretchY, lowerScale, upperScale);
                    double v001 = this.nodeDensity(nx0, ny0, nz0 + 1, baseSize, stretchY, lowerScale, upperScale);
                    double v010 = this.nodeDensity(nx0, ny0 + 1, nz0, baseSize, stretchY, lowerScale, upperScale);
                    double v011 = this.nodeDensity(nx0, ny0 + 1, nz0 + 1, baseSize, stretchY, lowerScale, upperScale);
                    double v100 = this.nodeDensity(nx0 + 1, ny0, nz0, baseSize, stretchY, lowerScale, upperScale);
                    double v101 = this.nodeDensity(nx0 + 1, ny0, nz0 + 1, baseSize, stretchY, lowerScale, upperScale);
                    double v110 = this.nodeDensity(nx0 + 1, ny0 + 1, nz0, baseSize, stretchY, lowerScale, upperScale);
                    double v111 = this.nodeDensity(nx0 + 1, ny0 + 1, nz0 + 1, baseSize, stretchY, lowerScale, upperScale);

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
        int size = this.size;
        int level = this.level;
        double[] heights = this.columnHeights = ensureCapacity(this.columnHeights, size * size);
        int lastNy = this.regionNY - 1;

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

                int ny = lastNy;
                double d0 = this.nodeDensity(nx0, ny, nz0, baseSize, stretchY, lowerScale, upperScale);
                while (d0 <= 0.0d && ny > 0) {
                    d0 = this.nodeDensity(nx0, --ny, nz0, baseSize, stretchY, lowerScale, upperScale);
                }

                double h;
                if (d0 <= 0.0d) {
                    h = -1000.0d;
                } else if (ny == lastNy) {
                    h = (lastNy + 1) * GTV_SIZE;
                } else {
                    double d1 = this.nodeDensity(nx0, ny + 1, nz0, baseSize, stretchY, lowerScale, upperScale);
                    double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
                    h = (ny + t) * GTV_SIZE;
                }
                heights[dx * size + dz] = h;
            }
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
