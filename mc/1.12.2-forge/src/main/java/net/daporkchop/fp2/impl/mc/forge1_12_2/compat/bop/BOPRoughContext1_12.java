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
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.minecraft.init.Biomes;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import net.minecraft.world.gen.layer.GenLayer;
import net.minecraft.world.gen.layer.IntCache;

import java.util.Random;

import static net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.VanillaTerrainGenConstants1_12.*;
import static net.daporkchop.lib.common.math.PMath.*;
import static net.daporkchop.lib.common.util.PValidation.*;

/**
 * Thread-local {@code ChunkGeneratorOverworldBOP} emulation context for coarse/rough terrain generation.
 * Not thread-safe; one instance is allocated per worker thread.
 */
public final class BOPRoughContext1_12 {
    private static final int COLUMN_NODES = 33;
    private static final int HEIGHT_FIELD_LEVEL = 4;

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

    private final FGameRegistry registry;
    private final BOPWorldSnapshot1_12 snapshot;
    private final int fallbackFp2BiomeId;

    //per-thread GenLayer instances (IntCache is also thread-local via MixinIntCache1_12)
    private final GenLayer genBiomes;       //1:4 generation scale
    private final GenLayer biomeIndexLayer; //1:1 block scale

    //noise generators matching ChunkGeneratorOverworldBOP constructor seed sequence
    private final NoiseGeneratorOctaves xyzNoiseGenA;
    private final NoiseGeneratorOctaves xyzNoiseGenB;
    private final NoiseGeneratorOctaves xyzBalanceNoiseGen;
    private final BOPByteNoise1_12 byteNoiseGen;

    //per-column precomputed terrain parameters (length >= regionNX * regionNZ)
    private double[] colBaseLevel = new double[0];
    private double[] colXyzAmplitude = new double[0];
    private double[] colMinHeight = new double[0];
    private double[] colMaxHeight = new double[0];
    private final double[] blendedOctaveWeights = new double[BOPByteNoise1_12.NUM_OCTAVES];

    //3D noise regions (node space)
    private double[] noiseRegionA = new double[0];
    private double[] noiseRegionB = new double[0];
    private double[] noiseRegionBalance = new double[0];
    private final double[] colBuf = new double[COLUMN_NODES];
    private double[] columnHeights = new double[0];

    private int regionNX;
    private int regionNY;
    private int regionNZ;
    private int regionGX0;
    private int regionGZ0;
    private int regionHStride;

    private int baseX;
    private int baseZ;
    private int level = -1;

    public BOPRoughContext1_12(@NonNull FGameRegistry registry, @NonNull BOPWorldSnapshot1_12 snapshot, int size) {
        this.size = notNegative(size, "size");
        this.biomes = new int[this.size * this.size];
        this.registry = registry;
        this.snapshot = snapshot;
        this.fallbackFp2BiomeId = registry.biome2id(Biomes.PLAINS);

        GenLayer[] layers = snapshot.createThreadLocalGenLayers();
        this.genBiomes = layers[0];
        this.biomeIndexLayer = layers[1];

        Random rand = new Random(snapshot.seed);
        this.xyzNoiseGenA = new NoiseGeneratorOctaves(rand, 16);
        this.xyzNoiseGenB = new NoiseGeneratorOctaves(rand, 16);
        this.xyzBalanceNoiseGen = new NoiseGeneratorOctaves(rand, 8);
        new NoiseGeneratorPerlin(rand, 4); //stoneNoiseGen (surface only, advances Random identically to BOP)
        this.byteNoiseGen = new BOPByteNoise1_12(rand);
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

        if (this.regionHStride <= 4) {
            //L0..L4: sample a single padded 1:4 grid covering all nodes plus the 5x5 radial neighborhood
            int spanG = (this.regionNX - 1) * this.regionHStride;
            int gridW = spanG + 5;
            int gridH = spanG + 5;
            int[] genGrid;
            try {
                genGrid = this.genBiomes.getInts(this.regionGX0 - 2, this.regionGZ0 - 2, gridW, gridH);
            } finally {
                IntCache.resetIntCache();
            }

            for (int ix = 0; ix < this.regionNX; ix++) {
                int cx = ix * this.regionHStride + 2;
                int gx = this.regionGX0 + ix * this.regionHStride;
                for (int iz = 0; iz < this.regionNZ; iz++) {
                    int cz = iz * this.regionHStride + 2;
                    int gz = this.regionGZ0 + iz * this.regionHStride;
                    this.computeColumnTerrain(ix * this.regionNZ + iz, gx, gz, genGrid, cx, cz, gridW);
                    if (level >= 2) {
                        this.biomes[ix * this.size + iz] = this.toFp2BiomeId(genGrid[cx + cz * gridW]);
                    }
                }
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
                    this.computeSingleColumnTerrain(ix * this.regionNZ + iz, gx, gz, rawId);
                    this.biomes[ix * this.size + iz] = this.toFp2BiomeId(rawId);
                }
            }
        }
    }

    private void sampleFineBiomes(int baseX, int baseZ, int step) {
        int querySize = this.size * step;
        int[] indexGrid;
        try {
            indexGrid = this.biomeIndexLayer.getInts(baseX, baseZ, querySize, querySize);
        } finally {
            IntCache.resetIntCache();
        }
        for (int dx = 0; dx < this.size; dx++) {
            int qx = dx * step;
            for (int dz = 0; dz < this.size; dz++) {
                int qz = dz * step;
                this.biomes[dx * this.size + dz] = this.toFp2BiomeId(indexGrid[qx + qz * querySize]);
            }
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
        int level = this.level;
        int step = 1 << level;
        int size = this.size;

        int minBlockX = this.baseX;
        int minBlockY = baseY;
        int minBlockZ = this.baseZ;
        int spanBlocks = (size - 1) * step;

        boolean heightField = level >= HEIGHT_FIELD_LEVEL;
        this.regionNY = heightField
                ? COLUMN_NODES
                : Math.max(Math.min(((minBlockY + spanBlocks) >> GTV_SHIFT) + 2, COLUMN_NODES), 2);

        BOPWorldSnapshot1_12 snap = this.snapshot;
        double coordScale = snap.coordinateScale;
        double heightScale = snap.heightScale;
        //match float divisions used in ChunkGeneratorOverworldBOP.populateNoiseArray
        double mainScaleX = (double) (snap.coordinateScale / snap.mainNoiseScaleX);
        double mainScaleY = (double) (snap.heightScale / snap.mainNoiseScaleY);
        double mainScaleZ = (double) (snap.coordinateScale / snap.mainNoiseScaleZ);

        int totalNodes = this.regionNX * this.regionNZ * this.regionNY;
        this.noiseRegionA = ensureCapacity(this.noiseRegionA, totalNodes);
        this.noiseRegionB = ensureCapacity(this.noiseRegionB, totalNodes);
        this.noiseRegionBalance = ensureCapacity(this.noiseRegionBalance, totalNodes);

        for (int ix = 0; ix < this.regionNX; ix++) {
            int gx = this.regionGX0 + ix * this.regionHStride;
            for (int iz = 0; iz < this.regionNZ; iz++) {
                int gz = this.regionGZ0 + iz * this.regionHStride;
                int idx = (ix * this.regionNZ + iz) * this.regionNY;

                this.xyzNoiseGenA.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, this.regionNY, 1, coordScale, heightScale, coordScale);
                System.arraycopy(this.colBuf, 0, this.noiseRegionA, idx, this.regionNY);
                this.xyzNoiseGenB.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, this.regionNY, 1, coordScale, heightScale, coordScale);
                System.arraycopy(this.colBuf, 0, this.noiseRegionB, idx, this.regionNY);
                this.xyzBalanceNoiseGen.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, this.regionNY, 1, mainScaleX, mainScaleY, mainScaleZ);
                System.arraycopy(this.colBuf, 0, this.noiseRegionBalance, idx, this.regionNY);
            }
        }

        double lowerScale = snap.lowerLimitScale;
        double upperScale = snap.upperLimitScale;

        if (heightField) {
            this.fillHeightField(out, minBlockY, level, size, lowerScale, upperScale);
            return;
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
    }

    private void fillHeightField(double[] out, int minBlockY, int level, int size, double lowerScale, double upperScale) {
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
                double d0 = this.nodeDensity(nx0, ny, nz0, lowerScale, upperScale);
                while (d0 <= 0.0d && ny > 0) {
                    d0 = this.nodeDensity(nx0, --ny, nz0, lowerScale, upperScale);
                }

                double h;
                if (d0 <= 0.0d) {
                    h = -1000.0d;
                } else if (ny == lastNy) {
                    h = (lastNy + 1) * GTV_SIZE;
                } else {
                    double d1 = this.nodeDensity(nx0, ny + 1, nz0, lowerScale, upperScale);
                    double t = d0 - d1 > 0.0d ? d0 / (d0 - d1) : 0.0d;
                    h = (ny + t) * GTV_SIZE;
                }
                heights[dx * size + dz] = h;
            }
        }

        for (int i = 0, dx = 0; dx < size; dx++) {
            for (int dy = 0; dy < size; dy++) {
                double blockY = minBlockY + (dy << level);
                for (int dz = 0; dz < size; dz++, i++) {
                    double h = heights[dx * size + dz];
                    out[i] = (h > -500.0d ? h + 0.5d : h) - blockY;
                }
            }
        }
    }

    private double nodeDensity(int nx, int ny, int nz, double lowerScale, double upperScale) {
        int colIdx = nx * this.regionNZ + nz;
        int y = ny << GTV_SHIFT; //ny * 8
        double minHeight = this.colMinHeight[colIdx];
        if (y < minHeight) {
            return minHeight - y;
        }
        double maxHeight = this.colMaxHeight[colIdx];
        if (y > maxHeight) {
            return maxHeight - y;
        }

        int idx = colIdx * this.regionNY + ny;
        double xyzA = this.noiseRegionA[idx] / lowerScale;
        double xyzB = this.noiseRegionB[idx] / upperScale;
        double balance = (this.noiseRegionBalance[idx] / 10.0d + 1.0d) / 2.0d;
        //ChunkGeneratorOverworldBOP.populateNoiseArray intentionally/accidentally calls MathHelper.clamp (func_151237_a), not clampedLerp (func_151238_b)
        double xyzNoiseValue = MathHelper.clamp(xyzA, xyzB, balance) / 50.0d;

        double depth = this.colBaseLevel[colIdx] - y + this.colXyzAmplitude[colIdx] * xyzNoiseValue;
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
