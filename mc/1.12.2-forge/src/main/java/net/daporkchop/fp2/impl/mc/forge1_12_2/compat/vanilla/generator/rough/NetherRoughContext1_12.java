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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough;

import lombok.NonNull;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.minecraft.init.Biomes;
import net.minecraft.world.WorldServer;
import net.minecraft.world.gen.NoiseGeneratorOctaves;

import java.util.Random;

import static net.daporkchop.lib.common.math.PMath.*;

/**
 * Holds the initialized per-thread state for emulating vanilla {@code ChunkGeneratorHell} terrain density and
 * surface patches (soul sand / gravel / lava sea / bedrock floor & roof).
 * <p>
 * Uses its own {@link NoiseGeneratorOctaves} instances constructed from {@code new Random(seed)} in the exact
 * vanilla constructor order, and always evaluates full 17-node vertical runs from {@code y = 0} to preserve
 * vanilla {@code NoiseGeneratorImproved} corner caching.
 */
public class NetherRoughContext1_12 {
    //vanilla Nether density grid: 4 blocks horizontal, 8 blocks vertical, 17 Y nodes (Y = 0..128)
    public static final int NH_SHIFT = 2;
    public static final int NH_SIZE = 1 << NH_SHIFT;
    public static final int NV_SHIFT = 3;
    public static final int NV_SIZE = 1 << NV_SHIFT;
    public static final int COLUMN_NODES = 17;
    public static final int LAVA_LEVEL = 32;

    private static final double[] Y_OFFSET = new double[COLUMN_NODES];

    static {
        for (int j = 0; j < COLUMN_NODES; ++j) {
            double v = Math.cos((double) j * Math.PI * 6.0d / (double) COLUMN_NODES) * 2.0d;
            double d2 = j;
            if (j > COLUMN_NODES / 2) {
                d2 = COLUMN_NODES - 1 - j;
            }
            if (d2 < 4.0d) {
                d2 = 4.0d - d2;
                v -= d2 * d2 * d2 * 10.0d;
            }
            Y_OFFSET[j] = v;
        }
    }

    public final int size;
    public final int hellBiomeId;

    protected final NoiseGeneratorOctaves lperlinNoise1;
    protected final NoiseGeneratorOctaves lperlinNoise2;
    protected final NoiseGeneratorOctaves perlinNoise1;
    protected final NoiseGeneratorOctaves slowsandGravelNoiseGen;

    //reusable density grid buffer: layout = (gx * regionNZ + gz) * COLUMN_NODES + gy
    protected double[] densityGrid = new double[0];
    protected double[] pnrRegion = new double[0];
    protected double[] arRegion = new double[0];
    protected double[] brRegion = new double[0];
    protected final double[] colBuf = new double[COLUMN_NODES];
    protected final double[] surfBuf = new double[1];

    protected int regionNX;
    protected int regionNZ;
    protected int regionGX0;
    protected int regionGZ0;
    protected int regionHStride = 1;

    protected int baseX;
    protected int baseZ;
    protected int level = -1;

    public NetherRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size) {
        this.size = size;
        this.hellBiomeId = registry.biome2id(Biomes.HELL);

        Random rand = new Random(world.getSeed());
        this.lperlinNoise1 = new NoiseGeneratorOctaves(rand, 16);
        this.lperlinNoise2 = new NoiseGeneratorOctaves(rand, 16);
        this.perlinNoise1 = new NoiseGeneratorOctaves(rand, 8);
        this.slowsandGravelNoiseGen = new NoiseGeneratorOctaves(rand, 4);
    }

    public void init(int minBlockX, int minBlockZ, int level) {
        if (this.level == level && this.baseX == minBlockX && this.baseZ == minBlockZ) {
            return;
        }
        this.baseX = minBlockX;
        this.baseZ = minBlockZ;
        this.level = level;

        int step = 1 << level;
        int spanBlocks = (this.size - 1) * step;

        if (level >= NH_SHIFT) {
            //one lattice column per tile voxel (strided in 4-block lattice units)
            this.regionHStride = step >> NH_SHIFT;
            this.regionGX0 = floorDiv(minBlockX, NH_SIZE);
            this.regionGZ0 = floorDiv(minBlockZ, NH_SIZE);
            this.regionNX = this.size + 1;
            this.regionNZ = this.size + 1;
        } else {
            this.regionHStride = 1;
            this.regionGX0 = floorDiv(minBlockX - 1, NH_SIZE);
            this.regionGZ0 = floorDiv(minBlockZ - 1, NH_SIZE);
            int gxMax = floorDiv(minBlockX + spanBlocks + 1, NH_SIZE) + 1;
            int gzMax = floorDiv(minBlockZ + spanBlocks + 1, NH_SIZE) + 1;
            this.regionNX = gxMax - this.regionGX0 + 1;
            this.regionNZ = gzMax - this.regionGZ0 + 1;
        }

        int total = this.regionNX * this.regionNZ * COLUMN_NODES;
        if (this.densityGrid.length < total) {
            this.densityGrid = new double[total];
        }

        if (this.regionHStride == 1) {
            if (this.pnrRegion.length < total) {
                this.pnrRegion = new double[total];
                this.arRegion = new double[total];
                this.brRegion = new double[total];
            }
            this.pnrRegion = this.perlinNoise1.generateNoiseOctaves(
                    this.pnrRegion, this.regionGX0, 0, this.regionGZ0,
                    this.regionNX, COLUMN_NODES, this.regionNZ,
                    8.555150000000001d, 34.2206d, 8.555150000000001d);
            this.arRegion = this.lperlinNoise1.generateNoiseOctaves(
                    this.arRegion, this.regionGX0, 0, this.regionGZ0,
                    this.regionNX, COLUMN_NODES, this.regionNZ,
                    684.412d, 2053.236d, 684.412d);
            this.brRegion = this.lperlinNoise2.generateNoiseOctaves(
                    this.brRegion, this.regionGX0, 0, this.regionGZ0,
                    this.regionNX, COLUMN_NODES, this.regionNZ,
                    684.412d, 2053.236d, 684.412d);

            int idx = 0;
            for (int x = 0; x < this.regionNX; x++) {
                for (int z = 0; z < this.regionNZ; z++) {
                    for (int k = 0; k < COLUMN_NODES; k++) {
                        this.densityGrid[idx] = combineDensity(this.pnrRegion[idx], this.arRegion[idx], this.brRegion[idx], k);
                        idx++;
                    }
                }
            }
        } else {
            double[] pnrCol = this.colBuf;
            double[] arCol = new double[COLUMN_NODES];
            double[] brCol = new double[COLUMN_NODES];
            int idx = 0;
            for (int x = 0; x < this.regionNX; x++) {
                int gx = this.regionGX0 + x * this.regionHStride;
                for (int z = 0; z < this.regionNZ; z++) {
                    int gz = this.regionGZ0 + z * this.regionHStride;
                    this.perlinNoise1.generateNoiseOctaves(pnrCol, gx, 0, gz, 1, COLUMN_NODES, 1,
                            8.555150000000001d, 34.2206d, 8.555150000000001d);
                    this.lperlinNoise1.generateNoiseOctaves(arCol, gx, 0, gz, 1, COLUMN_NODES, 1,
                            684.412d, 2053.236d, 684.412d);
                    this.lperlinNoise2.generateNoiseOctaves(brCol, gx, 0, gz, 1, COLUMN_NODES, 1,
                            684.412d, 2053.236d, 684.412d);
                    for (int k = 0; k < COLUMN_NODES; k++) {
                        this.densityGrid[idx++] = combineDensity(pnrCol[k], arCol[k], brCol[k], k);
                    }
                }
            }
        }
    }

    private static double combineDensity(double pnr, double ar, double br, int k) {
        double d5 = ar / 512.0d;
        double d6 = br / 512.0d;
        double d7 = (pnr / 10.0d + 1.0d) / 2.0d;
        double d8 = d7 < 0.0d ? d5 : (d7 > 1.0d ? d6 : d5 + (d6 - d5) * d7);
        d8 -= Y_OFFSET[k];
        if (k > COLUMN_NODES - 4) {
            double d9 = (float) (k - (COLUMN_NODES - 4)) / 3.0f;
            d8 = d8 * (1.0d - d9) - 10.0d * d9;
        }
        return d8;
    }

    /**
     * Samples the raw vanilla Nether 3D terrain density (before bedrock/lava overrides) at block position {@code (bx, by, bz)}.
     */
    public double sampleTerrainDensity(int bx, int by, int bz) {
        if (by < 0 || by >= 128) {
            return -10.0d;
        }
        double sx = (this.level == 0) ? (bx - 0.5d) : (double) bx;
        double sy = (this.level == 0) ? (by - 0.5d) : (double) by;
        double sz = (this.level == 0) ? (bz - 0.5d) : (double) bz;

        double fy = clamp(sy / (double) NV_SIZE, 0.0d, COLUMN_NODES - 1.0001d);
        int gy = (int) fy;
        double ty = fy - gy;

        double fx = (sx / (double) NH_SIZE - this.regionGX0) / (double) this.regionHStride;
        double fz = (sz / (double) NH_SIZE - this.regionGZ0) / (double) this.regionHStride;
        int ix = clamp(floorI(fx), 0, this.regionNX - 2);
        int iz = clamp(floorI(fz), 0, this.regionNZ - 2);
        double tx = clamp(fx - ix, 0.0d, 1.0d);
        double tz = clamp(fz - iz, 0.0d, 1.0d);

        int c00 = (ix * this.regionNZ + iz) * COLUMN_NODES + gy;
        int c01 = (ix * this.regionNZ + (iz + 1)) * COLUMN_NODES + gy;
        int c10 = ((ix + 1) * this.regionNZ + iz) * COLUMN_NODES + gy;
        int c11 = ((ix + 1) * this.regionNZ + (iz + 1)) * COLUMN_NODES + gy;

        double[] g = this.densityGrid;
        double v00 = g[c00] + (g[c00 + 1] - g[c00]) * ty;
        double v01 = g[c01] + (g[c01 + 1] - g[c01]) * ty;
        double v10 = g[c10] + (g[c10 + 1] - g[c10]) * ty;
        double v11 = g[c11] + (g[c11 + 1] - g[c11]) * ty;

        double v0 = v00 + (v01 - v00) * tz;
        double v1 = v10 + (v11 - v10) * tz;
        return v0 + (v1 - v0) * tx;
    }

    /**
     * Fills the 3D opaque density map for a tile starting at {@code (baseX, minBlockY, baseZ)} with stride {@code 1 << level}.
     */
    public void get3d(double[] out, int minBlockY) {
        int size = this.size;
        int step = 1 << this.level;
        double scaleFactor = 1.0d / (double) step;

        for (int dx = 0; dx < size; dx++) {
            int bx = this.baseX + dx * step;
            for (int dy = 0; dy < size; dy++) {
                int by = minBlockY + dy * step;
                int rowBase = (dx * size + dy) * size;

                if (by >= 128) {
                    double d = -(by - 127.5d) * scaleFactor;
                    for (int dz = 0; dz < size; dz++) {
                        out[rowBase + dz] = d;
                    }
                    continue;
                }
                if (by <= 2 || by >= 125) {
                    double d = (by >= 125) ? (127.5d - by) * scaleFactor : 1.0d;
                    for (int dz = 0; dz < size; dz++) {
                        out[rowBase + dz] = d;
                    }
                    continue;
                }

                double lavaD = (LAVA_LEVEL + 1e-4d - by) * scaleFactor;
                for (int dz = 0; dz < size; dz++) {
                    int bz = this.baseZ + dz * step;
                    double td = this.sampleTerrainDensity(bx, by, bz);
                    out[rowBase + dz] = Math.max(td, lavaD);
                }
            }
        }
    }

    /**
     * Evaluates vanilla's soul sand noise at {@code (blockX, blockZ)}.
     */
    public double sampleSoulSandNoise(int blockX, int blockZ) {
        this.slowsandGravelNoiseGen.generateNoiseOctaves(this.surfBuf, blockX, blockZ, 0, 1, 1, 1, 0.03125d, 0.03125d, 1.0d);
        return this.surfBuf[0];
    }

    /**
     * Evaluates vanilla's gravel noise at {@code (blockX, blockZ)}.
     */
    public double sampleGravelNoise(int blockX, int blockZ) {
        this.slowsandGravelNoiseGen.generateNoiseOctaves(this.surfBuf, blockX, 109, blockZ, 1, 1, 1, 0.03125d, 1.0d, 0.03125d);
        return this.surfBuf[0];
    }
}
