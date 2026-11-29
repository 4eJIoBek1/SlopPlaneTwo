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

import java.util.Random;

/**
 * Clean, zero-allocation reimplementation of Biomes O' Plenty's {@code NoiseGeneratorBOPByte}
 * (6 octaves, {@code octavesToSkip = 0}, smooth interpolation) that evaluates any lattice point
 * {@code (gx, gz)} independently.
 */
public final class BOPByteNoise1_12 {
    public static final int NUM_OCTAVES = 6;
    private static final double SCALING_6_OCTAVES = 48.0d; //NoiseGeneratorBOPByte.doubleScalingsPerNumOctave[6]

    private static final int[] RC2_A = { 1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0 };
    private static final int[] RC2_B = { 0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1 };
    private static final int[] SMOOTH_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            double t = (double) i / 256.0d;
            SMOOTH_TABLE[i] = (int) (256.0d * t * t * t * (t * (t * 6.0d - 15.0d) + 10.0d));
        }
    }

    private final int[][] permutations = new int[NUM_OCTAVES][512];
    private final int[] offsetU = new int[NUM_OCTAVES];
    private final int[] offsetV = new int[NUM_OCTAVES];

    public BOPByteNoise1_12(@NonNull Random rand) {
        //consume Random in the exact same order as NoiseGeneratorBOPByte(rand, 6, 5, 5)
        for (int octave = 0; octave < NUM_OCTAVES; octave++) {
            int[] perm = this.permutations[octave];
            for (int i = 0; i < 256; i++) {
                perm[i] = i;
            }
            for (int i = 0; i < 256; i++) {
                int j = rand.nextInt(256 - i) + i;
                int tmp = perm[i];
                perm[i] = perm[j];
                perm[j] = tmp;
                perm[i + 256] = perm[i];
            }
            this.offsetU[octave] = rand.nextInt();
            this.offsetV[octave] = rand.nextInt();
        }
    }

    private static int randomCombineTwo(int seed, int a, int b) {
        int j = seed & 0xF;
        return RC2_A[j] * a + RC2_B[j] * b;
    }

    private static int interpolateSmooth(int t, int a, int b) {
        return a + SMOOTH_TABLE[t] * (b - a) / 255;
    }

    public double sampleWeighted(int gx, int gz, @NonNull double[] weights, int weightsOffset) {
        double total = 0.0d;
        for (int octave = 0; octave < NUM_OCTAVES; octave++) {
            int shift = 7 - octave;
            long u = ((long) gx << shift) + (long) this.offsetU[octave];
            long v = ((long) gz << shift) + (long) this.offsetV[octave];

            int intU = (int) ((u >> 8) & 0xFFL);
            int fracU = (int) (u & 0xFFL);
            int intV = (int) ((v >> 8) & 0xFFL);
            int fracV = (int) (v & 0xFFL);

            int[] perm = this.permutations[octave];
            int permU0 = perm[intU];
            int permU1 = perm[intU + 1];
            int permV0 = perm[permU0] + intV;
            int permV1 = perm[permU1] + intV;

            int val00 = randomCombineTwo(perm[permV0], fracU, fracV);
            int val01 = randomCombineTwo(perm[permV1], fracU - 255, fracV);
            int val10 = randomCombineTwo(perm[permV0 + 1], fracU, fracV - 255);
            int val11 = randomCombineTwo(perm[permV1 + 1], fracU - 255, fracV - 255);

            int val0 = interpolateSmooth(fracU, val00, val01);
            int val1 = interpolateSmooth(fracU, val10, val11);
            int val = interpolateSmooth(fracV, val0, val1) >> 1;
            byte b = val >= 127 ? (byte) 127 : (val <= -127 ? (byte) -127 : (byte) val);

            total += weights[weightsOffset + octave] * (double) b;
        }
        return total / SCALING_6_OCTAVES;
    }
}
