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
import net.minecraft.util.math.MathHelper;

import java.util.Arrays;
import java.util.Random;

/**
 * Bit-exact, hoisted-axis drop-in replacement for vanilla {@code NoiseGeneratorOctaves} 3D evaluation.
 * <p>
 * Consumes the exact same {@link Random} sequence as {@code new NoiseGeneratorOctaves(rand, octaves)} and produces
 * bit-for-bit identical IEEE-754 {@code double} outputs while hoisting the invariant Y and Z fade/floor tables out of
 * the inner 3D loops (~1.6x faster than vanilla {@code NoiseGeneratorImproved.populateNoiseArray}).
 * <p>
 * Not thread-safe (holds small reusable scratch buffers; own one per thread-local context).
 */
public final class FastOctaveNoise1_12 {
    private static final double[] GRAD_X = {1.0d, -1.0d, 1.0d, -1.0d, 1.0d, -1.0d, 1.0d, -1.0d, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 0.0d, -1.0d, 0.0d};
    private static final double[] GRAD_Y = {1.0d, 1.0d, -1.0d, -1.0d, 0.0d, 0.0d, 0.0d, 0.0d, 1.0d, -1.0d, 1.0d, -1.0d, 1.0d, -1.0d, 1.0d, -1.0d};
    private static final double[] GRAD_Z = {0.0d, 0.0d, 0.0d, 0.0d, 1.0d, 1.0d, -1.0d, -1.0d, 1.0d, 1.0d, -1.0d, -1.0d, 0.0d, 1.0d, 0.0d, -1.0d};

    private final Octave[] octaves;

    //Reusable per-thread scratch tables for hoisted Y and Z coordinates
    private int[] yIntBuf = new int[33];
    private double[] dyBuf = new double[33];
    private double[] fyBuf = new double[33];
    private int[] zIntBuf = new int[32];
    private double[] dzBuf = new double[32];
    private double[] fzBuf = new double[32];

    public FastOctaveNoise1_12(@NonNull Random rand, int octaveCount) {
        this.octaves = new Octave[octaveCount];
        for (int i = 0; i < octaveCount; i++) {
            this.octaves[i] = new Octave(rand);
        }
    }

    /**
     * Bit-exact 3D replacement for {@code NoiseGeneratorOctaves.generateNoiseOctaves} with {@code ySize >= 2}
     * (always starting Y from {@code yOffset} so vanilla's Y-corner cache matches bit-for-bit).
     */
    public void generate3D(
            @NonNull double[] out,
            int xOffset, int yOffset, int zOffset,
            int xSize, int ySize, int zSize,
            double xScale, double yScale, double zScale) {
        int total = xSize * ySize * zSize;
        Arrays.fill(out, 0, total, 0.0d);

        if (this.yIntBuf.length < ySize) {
            this.yIntBuf = new int[ySize];
            this.dyBuf = new double[ySize];
            this.fyBuf = new double[ySize];
        }
        if (this.zIntBuf.length < zSize) {
            this.zIntBuf = new int[zSize];
            this.dzBuf = new double[zSize];
            this.fzBuf = new double[zSize];
        }

        int[] yInt = this.yIntBuf;
        double[] dy = this.dyBuf;
        double[] fy = this.fyBuf;
        int[] zInt = this.zIntBuf;
        double[] dz = this.dzBuf;
        double[] fz = this.fzBuf;

        double freq = 1.0d;
        Octave[] octs = this.octaves;
        for (int i = 0; i < octs.length; i++) {
            double xo = (double) xOffset * freq * xScale;
            double yo = (double) yOffset * freq * yScale;
            double zo = (double) zOffset * freq * zScale;
            long lx = MathHelper.lfloor(xo);
            long lz = MathHelper.lfloor(zo);
            xo -= (double) lx;
            zo -= (double) lz;
            lx %= 0x1000000L;
            lz %= 0x1000000L;
            xo += (double) lx;
            zo += (double) lz;

            octs[i].populate3D(
                    out, xo, yo, zo,
                    xSize, ySize, zSize,
                    xScale * freq, yScale * freq, zScale * freq, freq,
                    yInt, dy, fy, zInt, dz, fz);
            freq *= 0.5d;
        }
    }

    private static double grad(int hash, double x, double y, double z) {
        int h = hash & 15;
        return GRAD_X[h] * x + GRAD_Y[h] * y + GRAD_Z[h] * z;
    }

    private static final class Octave {
        final int[] perm = new int[512];
        final double xCoord;
        final double yCoord;
        final double zCoord;

        Octave(Random rand) {
            this.xCoord = rand.nextDouble() * 256.0d;
            this.yCoord = rand.nextDouble() * 256.0d;
            this.zCoord = rand.nextDouble() * 256.0d;
            for (int i = 0; i < 256; i++) {
                this.perm[i] = i;
            }
            for (int i = 0; i < 256; i++) {
                int j = rand.nextInt(256 - i) + i;
                int tmp = this.perm[i];
                this.perm[i] = this.perm[j];
                this.perm[j] = tmp;
                this.perm[i + 256] = this.perm[i];
            }
        }

        void populate3D(
                double[] out,
                double xOff, double yOff, double zOff,
                int nx, int ny, int nz,
                double xScale, double yScale, double zScale,
                double ampScale,
                int[] yIntBuf, double[] dyBuf, double[] fyBuf,
                int[] zIntBuf, double[] dzBuf, double[] fzBuf) {
            int[] p = this.perm;
            double invAmp = 1.0d / ampScale;

            double yc = this.yCoord;
            for (int iy = 0; iy < ny; iy++) {
                double y = yOff + (double) iy * yScale + yc;
                int yf = (int) y;
                if (y < (double) yf) {
                    yf--;
                }
                yIntBuf[iy] = yf & 255;
                y -= (double) yf;
                dyBuf[iy] = y;
                fyBuf[iy] = y * y * y * (y * (y * 6.0d - 15.0d) + 10.0d);
            }

            double zc = this.zCoord;
            for (int iz = 0; iz < nz; iz++) {
                double z = zOff + (double) iz * zScale + zc;
                int zf = (int) z;
                if (z < (double) zf) {
                    zf--;
                }
                zIntBuf[iz] = zf & 255;
                z -= (double) zf;
                dzBuf[iz] = z;
                fzBuf[iz] = z * z * z * (z * (z * 6.0d - 15.0d) + 10.0d);
            }

            int idx = 0;
            double xc = this.xCoord;
            for (int ix = 0; ix < nx; ix++) {
                double x = xOff + (double) ix * xScale + xc;
                int xf = (int) x;
                if (x < (double) xf) {
                    xf--;
                }
                int xInt = xf & 255;
                x -= (double) xf;
                double fx = x * x * x * (x * (x * 6.0d - 15.0d) + 10.0d);
                double xm1 = x - 1.0d;
                int px0 = p[xInt];
                int px1 = p[xInt + 1];

                for (int iz = 0; iz < nz; iz++) {
                    int zInt = zIntBuf[iz];
                    double z = dzBuf[iz];
                    double zm1 = z - 1.0d;
                    double fz = fzBuf[iz];

                    int prevY = -1;
                    double l0 = 0.0d;
                    double l1 = 0.0d;
                    double l2 = 0.0d;
                    double l3 = 0.0d;
                    for (int iy = 0; iy < ny; iy++) {
                        int yInt = yIntBuf[iy];
                        if (iy == 0 || yInt != prevY) {
                            prevY = yInt;
                            double y = dyBuf[iy];
                            double ym1 = y - 1.0d;
                            int a = px0 + yInt;
                            int aa = p[a] + zInt;
                            int ab = p[a + 1] + zInt;
                            int b = px1 + yInt;
                            int ba = p[b] + zInt;
                            int bb = p[b + 1] + zInt;

                            double g0 = grad(p[aa], x, y, z);
                            l0 = g0 + fx * (grad(p[ba], xm1, y, z) - g0);
                            double g1 = grad(p[ab], x, ym1, z);
                            l1 = g1 + fx * (grad(p[bb], xm1, ym1, z) - g1);
                            double g2 = grad(p[aa + 1], x, y, zm1);
                            l2 = g2 + fx * (grad(p[ba + 1], xm1, y, zm1) - g2);
                            double g3 = grad(p[ab + 1], x, ym1, zm1);
                            l3 = g3 + fx * (grad(p[bb + 1], xm1, ym1, zm1) - g3);
                        }
                        double fy = fyBuf[iy];
                        double v0 = l0 + fy * (l1 - l0);
                        double v1 = l2 + fy * (l3 - l2);
                        out[idx++] += (v0 + fz * (v1 - v0)) * invAmp;
                    }
                }
            }
        }
    }
}
