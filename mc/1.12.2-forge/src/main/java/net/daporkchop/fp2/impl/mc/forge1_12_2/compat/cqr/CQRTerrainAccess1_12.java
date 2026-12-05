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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr;

/**
 * Thread-local terrain & biome query bridge used by {@link CQRRoughStructures1_12} so the same CQR structure
 * predictor works across Vanilla Overworld, Biomes O' Plenty Overworld, and End rough generators without touching
 * non-thread-safe Minecraft {@code World} methods.
 */
public interface CQRTerrainAccess1_12 {
    int STRUCT_VILLAGE = 1 << 0;
    int STRUCT_TEMPLE = 1 << 1;
    int STRUCT_MONUMENT = 1 << 2;
    int STRUCT_MANSION = 1 << 3;
    int STRUCT_MINESHAFT = 1 << 4;

    /**
     * Samples the 1:1 block-scale vanilla/modded biome ID at world position {@code (wx, wz)}.
     */
    int sampleExactBiome(int wx, int wz);

    /**
     * Computes the exact underlying terrain surface height (excluding trees/canopy) at {@code (wx, wz)}.
     */
    double sampleExactSurfaceY(int wx, int wz);

    /**
     * Checks whether any vanilla structure indicated by {@code structureMask} can spawn within {@code radiusChunks}
     * (Chebyshev distance in chunks) of {@code (chunkX, chunkZ)}.
     */
    boolean isVanillaStructureInRange(int chunkX, int chunkZ, int radiusChunks, int structureMask);
}
