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
import net.minecraft.world.gen.NoiseGeneratorPerlin;

import java.util.Arrays;
import java.util.Random;

/**
 * Reproduces vanilla {@code BiomeMesa}'s stratified terracotta clay bands, valley red sand, and wooded plateau
 * top blocks for both Vanilla and Biomes O' Plenty rough generators across all LODs.
 */
public final class VanillaMesaSurface1_12 {
    private final VanillaRoughStates1_12 states;
    private final int[] clayBands = new int[64];
    private final NoiseGeneratorPerlin clayBandsOffsetNoise;

    public VanillaMesaSurface1_12(long worldSeed, @NonNull VanillaRoughStates1_12 states) {
        this.states = states;
        Arrays.fill(this.clayBands, this.states.hardenedClay);
        Random random = new Random(worldSeed);
        this.clayBandsOffsetNoise = new NoiseGeneratorPerlin(random, 1);
        this.generateBands(random);
    }

    private void generateBands(Random random) {
        for (int l1 = 0; l1 < 64; ++l1) {
            l1 += random.nextInt(5) + 1;
            if (l1 < 64) {
                this.clayBands[l1] = this.states.orangeTerracotta;
            }
        }

        int i2 = random.nextInt(4) + 2;
        for (int i = 0; i < i2; ++i) {
            int j = random.nextInt(3) + 1;
            int k = random.nextInt(64);
            for (int l = 0; k + l < 64 && l < j; ++l) {
                this.clayBands[k + l] = this.states.yellowTerracotta;
            }
        }

        int j2 = random.nextInt(4) + 2;
        for (int k2 = 0; k2 < j2; ++k2) {
            int i3 = random.nextInt(3) + 2;
            int l3 = random.nextInt(64);
            for (int i1 = 0; l3 + i1 < 64 && i1 < i3; ++i1) {
                this.clayBands[l3 + i1] = this.states.brownTerracotta;
            }
        }

        int l2 = random.nextInt(4) + 2;
        for (int j3 = 0; j3 < l2; ++j3) {
            int i4 = random.nextInt(3) + 1;
            int k4 = random.nextInt(64);
            for (int j1 = 0; k4 + j1 < 64 && j1 < i4; ++j1) {
                this.clayBands[k4 + j1] = this.states.redTerracotta;
            }
        }

        int k3 = random.nextInt(3) + 3;
        int j4 = 0;
        for (int l4 = 0; l4 < k3; ++l4) {
            j4 += random.nextInt(16) + 4;
            for (int k1 = 0; j4 + k1 < 64 && k1 < 1; ++k1) {
                this.clayBands[j4 + k1] = this.states.whiteTerracotta;
                if (j4 + k1 > 1 && random.nextBoolean()) {
                    this.clayBands[j4 + k1 - 1] = this.states.lightGrayTerracotta;
                }
                if (j4 + k1 < 63 && random.nextBoolean()) {
                    this.clayBands[j4 + k1 + 1] = this.states.lightGrayTerracotta;
                }
            }
        }
    }

    /**
     * Returns the terracotta band state ID at {@code (x, y, z)}, matching {@code BiomeMesa.getBand}.
     */
    public int getBand(int x, int y, int z) {
        int offset = (int) Math.round(this.clayBandsOffsetNoise.getValue((double) x / 512.0d, (double) x / 512.0d) * 2.0d);
        return this.clayBands[(y + offset) & 63];
    }

    /**
     * Resolves the surface or cliff face state ID for any {@code BiomeMesa} column/cliff at any LOD level.
     */
    public int getFaceState(
            int blockX, int blockY, int blockZ, int level,
            double nx, double ny, double nz,
            double density0, double density1, int edge,
            double columnHeight, double surfaceNoise, int seaLevel, boolean hasForest) {
        double horizSq = nx * nx + nz * nz;
        boolean upwardTop = ny < 0.0d && (ny * ny) >= 1.0d * horizSq;

        int worldY;
        if (level >= 4) {
            int colY = (int) Math.floor(columnHeight);
            worldY = upwardTop ? colY : Math.min(colY, blockY + (1 << (level - 1)));
        } else if (level == 0) {
            worldY = blockY - 1;
        } else {
            int step = 1 << level;
            if (edge == 1 && ny < 0.0d && density0 != density1) {
                double t = density0 / (density0 - density1);
                if (t < 0.0d) {
                    t = 0.0d;
                } else if (t > 1.0d) {
                    t = 1.0d;
                }
                worldY = (int) Math.floor(blockY + t * step) - 1;
            } else {
                worldY = blockY + (step >> 1) - 1;
            }
        }

        int bandX = (level == 0) ? (blockX - 1) : blockX;
        int k = (int) (surfaceNoise / 3.0d + 3.0d);
        boolean flag = Math.cos(surfaceNoise / 3.0d * Math.PI) > 0.0d;

        if (worldY < seaLevel - 1) {
            return this.states.orangeTerracotta;
        }

        if (upwardTop) {
            if (hasForest && worldY > 86 + k * 2) {
                return flag ? this.states.coarseDirt : this.states.grass;
            }
            if (worldY > seaLevel + 3 + k) {
                return (worldY >= 64 && worldY <= 127)
                        ? (flag ? this.states.hardenedClay : this.getBand(bandX, worldY, blockZ))
                        : this.states.orangeTerracotta;
            }
            return this.states.redSand;
        } else {
            if (worldY <= seaLevel + 3 + k && columnHeight <= seaLevel + 3 + k) {
                return this.states.orangeTerracotta;
            }
            return this.getBand(bandX, worldY, blockZ);
        }
    }
}
