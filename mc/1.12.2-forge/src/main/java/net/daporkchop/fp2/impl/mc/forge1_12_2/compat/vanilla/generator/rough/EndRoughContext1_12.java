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
import net.minecraft.init.Biomes;
import net.minecraft.util.Rotation;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorSimplex;

import java.util.Arrays;
import java.util.Random;

import static java.lang.Math.max;
import static net.daporkchop.lib.common.math.PMath.floorI;

/**
 * Holds the initialized state for a vanilla {@code ChunkGeneratorEnd} emulation context.
 * <p>
 * Not thread-safe. End generation is much simpler than the overworld: a single fixed biome, no water, no
 * blending, just 3D density on an 8x4-block grid plus the island falloff function and deterministic vanilla
 * End Cities (via {@link EndRoughStructures1_12}). Minor features (obsidian spikes, chorus plants, end gateways)
 * are intentionally ignored.
 * <p>
 * Like {@link VanillaRoughContext1_12}, this uses own {@link NoiseGeneratorOctaves} instances created with the
 * world seed in exactly the same order as the vanilla constructor, avoiding all private field access.
 *
 * @author DaPorkchop_
 */
public class EndRoughContext1_12 implements CQRTerrainAccess1_12 {
    //vanilla End density grid: 8 blocks horizontal, 4 blocks vertical
    public static final int EH_SHIFT = 3;
    public static final int EH_SIZE = 1 << EH_SHIFT;
    public static final int EV_SHIFT = 2;
    public static final int EV_SIZE = 1 << EV_SHIFT;

    //vanilla's density noise runs always cover the full y lattice: 33 nodes, 4 blocks apart
    public static final int COLUMN_NODES = 33;

    //exact vanilla noise scales (see ChunkGeneratorEnd.getHeights, d0 = 684.412 * 2)
    private static final double NOISE_XZ = 684.412d * 2.0d;
    private static final double NOISE_Y = 684.412d;
    private static final double MAIN_XZ = NOISE_XZ / 80.0d;
    private static final double MAIN_Y = 4.277575000000001d;

    public final int size;
    public final int[] biomes; //fp2 biome ids

    protected final FGameRegistry registry;
    protected final FExtendedStateRegistryData extStateData;
    protected final EndRoughStructures1_12 endCities;
    protected final CQRRoughStructures1_12 cqrStructures;
    protected final RCRoughStructures1_12 rcStructures;
    protected final int skyBiomeId;
    protected final int[] stateOverride;
    protected boolean hasStateOverrides;
    protected boolean hasEmissive;

    protected final IBiomeProvider biomeProvider;

    protected final NoiseGeneratorOctaves lperlinNoise1;
    protected final NoiseGeneratorOctaves lperlinNoise2;
    protected final NoiseGeneratorOctaves perlinNoise1;
    protected final NoiseGeneratorSimplex islandNoise;

    protected final float[] islandHeights; //island falloff value per column

    //reusable bulk noise regions (grid space, x-major layout: index = (x * nz + z) * ny + y)
    protected double[] pnrRegion = new double[0];
    protected double[] arRegion = new double[0];
    protected double[] brRegion = new double[0];
    protected final double[] colBuf = new double[COLUMN_NODES]; //scratch for a single column of octave noise
    protected final double[] cityPnrBuf = new double[3 * COLUMN_NODES * 3]; //scratch for exact vanilla MapGenEndCity Y check
    protected final double[] cityArBuf = new double[3 * COLUMN_NODES * 3];
    protected final double[] cityBrBuf = new double[3 * COLUMN_NODES * 3];
    protected final double[] cityDensityBuf = new double[3 * COLUMN_NODES * 3];
    protected int regionNX;
    protected int regionNY;
    protected int regionNZ;
    protected int regionGX0;
    protected int regionGZ0;
    protected int regionHStride; //column spacing in vanilla lattice units (1, or step/8 for level >= EH_SHIFT)

    //current initialization position (block space)
    protected int baseX;
    protected int baseY;
    protected int baseZ;
    protected int level = -1;

    public EndRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size) {
        this(registry, world, size, null, null, null);
    }

    public EndRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size, CQRWorldSnapshot1_12 cqrSnapshot) {
        this(registry, world, size, cqrSnapshot, null, null);
    }

    public EndRoughContext1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, int size, CQRWorldSnapshot1_12 cqrSnapshot, RCWorldSnapshot1_12 rcSnapshot) {
        this(registry, world, size, cqrSnapshot, rcSnapshot, null);
    }

    public EndRoughContext1_12(
            @NonNull FGameRegistry registry,
            @NonNull WorldServer world,
            int size,
            CQRWorldSnapshot1_12 cqrSnapshot,
            RCWorldSnapshot1_12 rcSnapshot,
            EndRoughStructures1_12.Templates endCityTemplates) {
        this.size = size;
        this.biomes = new int[this.size * this.size];

        this.registry = registry;
        this.extStateData = registry.extendedStateRegistryData();
        boolean mapFeatures = world.getWorldInfo().isMapFeaturesEnabled();
        this.endCities = (mapFeatures && endCityTemplates != null)
                ? new EndRoughStructures1_12(world.getSeed(), true, endCityTemplates)
                : null;
        this.cqrStructures = cqrSnapshot != null ? new CQRRoughStructures1_12(cqrSnapshot, 2) : null;
        this.rcStructures = rcSnapshot != null ? new RCRoughStructures1_12(rcSnapshot, 2) : null;
        this.skyBiomeId = Biome.getIdForBiome(Biomes.SKY);
        this.stateOverride = (this.endCities != null || cqrSnapshot != null || rcSnapshot != null)
                ? new int[this.size * this.size * this.size]
                : null;

        this.biomeProvider = BiomeHelper.from(world.getBiomeProvider());

        //same order as ChunkGeneratorEnd's constructor. noiseGen5/noiseGen6 are unused for density in 1.12.2,
        //  but they must still be created to keep the Random sequence identical for islandNoise.
        Random rand = new Random(world.getSeed());
        this.lperlinNoise1 = new NoiseGeneratorOctaves(rand, 16);
        this.lperlinNoise2 = new NoiseGeneratorOctaves(rand, 16);
        this.perlinNoise1 = new NoiseGeneratorOctaves(rand, 8);
        new NoiseGeneratorOctaves(rand, 10); //noiseGen5 (unused)
        new NoiseGeneratorOctaves(rand, 16); //noiseGen6 (unused)
        this.islandNoise = new NoiseGeneratorSimplex(rand);

        this.islandHeights = new float[this.size * this.size];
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

        this.biomeProvider.generateBiomes(baseX, baseZ, level, this.size, this.biomes);

        //convert biome IDs to fp2 IDs
        for (int i = 0; i < this.size * this.size; i++) {
            this.biomes[i] = this.registry.biome2id(FastRegistry.getBiome(this.biomes[i]));
        }

        //precompute island falloff per column (depends only on x/z)
        for (int dx = 0; dx < this.size; dx++) {
            int blockX = baseX + (dx << level);
            int chunkX = Math.floorDiv(blockX, 16);
            double gridX = (double) blockX / EH_SIZE - chunkX * 2;
            for (int dz = 0; dz < this.size; dz++) {
                int blockZ = baseZ + (dz << level);
                int chunkZ = Math.floorDiv(blockZ, 16);
                double gridZ = (double) blockZ / EH_SIZE - chunkZ * 2;
                this.islandHeights[dx * this.size + dz] = getIslandHeightValue(chunkX, chunkZ, gridX, gridZ, this.islandNoise);
            }
        }

        int step = 1 << level;
        int spanBlocks = (this.size - 1) * step;

        if (this.endCities != null || this.cqrStructures != null || this.rcStructures != null) {
            if (this.endCities != null) {
                this.endCities.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this);
            }
            if (this.cqrStructures != null) {
                this.cqrStructures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this);
            }
            if (this.rcStructures != null) {
                this.rcStructures.prepareForTile(baseX, baseX + spanBlocks, baseZ, baseZ + spanBlocks, level, this, null);
            }
        }

        this.densityColumnsComputed = false;
    }

    private boolean densityColumnsComputed = false;

    private void ensureDensityColumns() {
        if (this.densityColumnsComputed) {
            return;
        }
        this.densityColumnsComputed = true;

        int level = this.level;
        int step = 1 << level;
        int spanBlocks = (this.size - 1) * step;

        //Precompute the 33-node density noise columns once per (baseX, baseZ, level) column batch.
        //Vanilla always samples the three density noises on the native lattice: columns every 8 blocks, y nodes
        //  every 4 blocks, with the y index run starting at 0 (the full run is 3*33*3 nodes per chunk). The y run
        //  MUST start at 0 because NoiseGeneratorImproved keeps a per-column cache of x-interpolated corner gradients.
        boolean exactH = level >= EH_SHIFT;
        if (exactH) { //samples are grid-aligned: one column per tile node
            this.regionGX0 = Math.floorDiv(this.baseX, EH_SIZE);
            this.regionGZ0 = Math.floorDiv(this.baseZ, EH_SIZE);
            this.regionHStride = step >> EH_SHIFT;
            this.regionNX = this.regionNZ = this.size;
        } else { //finer than the vanilla grid: cover the native columns and interpolate
            this.regionGX0 = Math.floorDiv(this.baseX - 1, EH_SIZE);
            this.regionGZ0 = Math.floorDiv(this.baseZ - 1, EH_SIZE);
            int maxGX = Math.floorDiv(this.baseX + spanBlocks - 1, EH_SIZE);
            int maxGZ = Math.floorDiv(this.baseZ + spanBlocks - 1, EH_SIZE);
            this.regionHStride = 1;
            this.regionNX = maxGX - this.regionGX0 + 2;
            this.regionNZ = maxGZ - this.regionGZ0 + 2;
        }
        this.regionNY = COLUMN_NODES;

        this.pnrRegion = ensureCapacity(this.pnrRegion, this.regionNX * this.regionNZ * this.regionNY);
        this.arRegion = ensureCapacity(this.arRegion, this.regionNX * this.regionNZ * this.regionNY);
        this.brRegion = ensureCapacity(this.brRegion, this.regionNX * this.regionNZ * this.regionNY);

        for (int ix = 0; ix < this.regionNX; ix++) {
            int gx = this.regionGX0 + ix * this.regionHStride;
            for (int iz = 0; iz < this.regionNZ; iz++) {
                int gz = this.regionGZ0 + iz * this.regionHStride;
                int idx = (ix * this.regionNZ + iz) * this.regionNY;

                this.perlinNoise1.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, MAIN_XZ, MAIN_Y, MAIN_XZ);
                System.arraycopy(this.colBuf, 0, this.pnrRegion, idx, COLUMN_NODES);
                this.lperlinNoise1.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, NOISE_XZ, NOISE_Y, NOISE_XZ);
                System.arraycopy(this.colBuf, 0, this.arRegion, idx, COLUMN_NODES);
                this.lperlinNoise2.generateNoiseOctaves(this.colBuf, gx, 0, gz, 1, COLUMN_NODES, 1, NOISE_XZ, NOISE_Y, NOISE_XZ);
                System.arraycopy(this.colBuf, 0, this.brRegion, idx, COLUMN_NODES);
            }
        }
    }

    public boolean hasStructuresInYRange(int minBlockY, int maxBlockY) {
        return (this.endCities != null && this.endCities.overlapsY(minBlockY, maxBlockY))
                || (this.cqrStructures != null && this.cqrStructures.overlapsY(minBlockY, maxBlockY))
                || (this.rcStructures != null && this.rcStructures.overlapsY(minBlockY, maxBlockY));
    }

    @Override
    public int sampleExactBiome(int wx, int wz) {
        return this.skyBiomeId;
    }

    @Override
    public double sampleExactSurfaceY(int wx, int wz) {
        return 64.0d;
    }

    @Override
    public boolean isVanillaStructureInRange(int chunkX, int chunkZ, int radiusChunks, int structureMask) {
        return false;
    }

    public int getStateOverride(int blockX, int blockY, int blockZ, double density0, double density1, int faceEdge) {
        if (!this.hasStateOverrides || this.stateOverride == null) {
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
        if (!this.hasEmissive || this.stateOverride == null) {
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

    protected int biomeIndex(int x, int z) {
        return ((x - this.baseX) >> this.level) * this.size + ((z - this.baseZ) >> this.level);
    }

    public int getBiome(int x, int z) {
        return this.biomes[this.biomeIndex(x, z)];
    }

    /**
     * Vanilla {@code ChunkGeneratorEnd.getIslandHeightValue}, generalized to fractional grid coordinates
     * (vanilla only ever calls it with whole grid nodes, but the formula is continuous).
     */
    protected static float getIslandHeightValue(int chunkX, int chunkZ, double gridX, double gridZ, @NonNull NoiseGeneratorSimplex islandNoise) {
        double f = chunkX * 2 + gridX;
        double f1 = chunkZ * 2 + gridZ;
        double f2 = 100.0d - Math.sqrt(f * f + f1 * f1) * 8.0d;
        if (f2 > 80.0d) {
            f2 = 80.0d;
        }
        if (f2 < -100.0d) {
            f2 = -100.0d;
        }

        for (int i = -12; i <= 12; i++) {
            for (int j = -12; j <= 12; j++) {
                long k = (long) chunkX + i;
                long l = (long) chunkZ + j;
                if (k * k + l * l > 4096L && islandNoise.getValue((double) k, (double) l) < -0.9d) {
                    double f3 = (Math.abs(k) * 3439.0d + Math.abs(l) * 147.0d) % 13.0d + 9.0d;
                    double g = gridX - i * 2;
                    double g1 = gridZ - j * 2;
                    double f4 = 100.0d - Math.sqrt(g * g + g1 * g1) * f3;
                    if (f4 > 80.0d) {
                        f4 = 80.0d;
                    }
                    if (f4 < -100.0d) {
                        f4 = -100.0d;
                    }
                    if (f4 > f2) {
                        f2 = f4;
                    }
                }
            }
        }
        return (float) f2;
    }

    /**
     * Exact vanilla {@code ChunkGeneratorEnd.isIslandChunk(chunkX, chunkZ)}.
     */
    public boolean isVanillaIslandChunk(int chunkX, int chunkZ) {
        return (long) chunkX * (long) chunkX + (long) chunkZ * (long) chunkZ > 4096L
                && this.getVanillaIslandHeightValue(chunkX, chunkZ, 1, 1) >= 0.0f;
    }

    /**
     * Exact vanilla {@code ChunkGeneratorEnd.getIslandHeightValue(int, int, int, int)} using float arithmetic
     * and {@code (double) -0.9f} threshold so End City placement matches vanilla on borderline islands.
     */
    protected float getVanillaIslandHeightValue(int chunkX, int chunkZ, int gx, int gz) {
        float f = (float) (chunkX * 2 + gx);
        float f1 = (float) (chunkZ * 2 + gz);
        float f2 = 100.0f - MathHelper.sqrt(f * f + f1 * f1) * 8.0f;
        if (f2 > 80.0f) {
            f2 = 80.0f;
        }
        if (f2 < -100.0f) {
            f2 = -100.0f;
        }

        for (int i = -12; i <= 12; i++) {
            for (int j = -12; j <= 12; j++) {
                long k = (long) chunkX + i;
                long l = (long) chunkZ + j;
                if (k * k + l * l > 4096L && this.islandNoise.getValue((double) k, (double) l) < (double) -0.9f) {
                    float f3 = (MathHelper.abs((float) k) * 3439.0f + MathHelper.abs((float) l) * 147.0f) % 13.0f + 9.0f;
                    f = (float) (gx - i * 2);
                    f1 = (float) (gz - j * 2);
                    float f4 = 100.0f - MathHelper.sqrt(f * f + f1 * f1) * f3;
                    if (f4 > 80.0f) {
                        f4 = 80.0f;
                    }
                    if (f4 < -100.0f) {
                        f4 = -100.0f;
                    }
                    if (f4 > f2) {
                        f2 = f4;
                    }
                }
            }
        }
        return f2;
    }

    /**
     * Exact vanilla {@code MapGenEndCity.getYPosForStructure(chunkX, chunkZ, endProvider)} without allocating
     * a {@code ChunkPrimer}. Reproduces vanilla 1.12.2's {@code ChunkPrimer.findGroundBlockIdx(x, z)}
     * (which scans column {@code (x, z + 1)} due to {@code + 255 + y} indexing and returns {@code y + 1}).
     */
    public int getVanillaEndCityYPos(int chunkX, int chunkZ, @NonNull Rotation rotation) {
        this.perlinNoise1.generateNoiseOctaves(this.cityPnrBuf, chunkX * 2, 0, chunkZ * 2, 3, COLUMN_NODES, 3, MAIN_XZ, MAIN_Y, MAIN_XZ);
        this.lperlinNoise1.generateNoiseOctaves(this.cityArBuf, chunkX * 2, 0, chunkZ * 2, 3, COLUMN_NODES, 3, NOISE_XZ, NOISE_Y, NOISE_XZ);
        this.lperlinNoise2.generateNoiseOctaves(this.cityBrBuf, chunkX * 2, 0, chunkZ * 2, 3, COLUMN_NODES, 3, NOISE_XZ, NOISE_Y, NOISE_XZ);

        int k = 0;
        for (int l = 0; l < 3; l++) {
            for (int i1 = 0; i1 < 3; i1++) {
                float f = this.getVanillaIslandHeightValue(chunkX, chunkZ, l, i1);
                for (int j1 = 0; j1 < COLUMN_NODES; j1++, k++) {
                    double d2 = this.cityArBuf[k] / 512.0d;
                    double d3 = this.cityBrBuf[k] / 512.0d;
                    double d5 = (this.cityPnrBuf[k] / 10.0d + 1.0d) / 2.0d;
                    double d4 = d5 < 0.0d ? d2 : (d5 > 1.0d ? d3 : d2 + (d3 - d2) * d5);
                    d4 -= 8.0d;
                    d4 += (double) f;
                    if (j1 > 14) {
                        double d6 = (float) (j1 - 14) / 64.0f;
                        d6 = MathHelper.clamp(d6, 0.0d, 1.0d);
                        d4 = d4 * (1.0d - d6) + -3000.0d * d6;
                    }
                    if (j1 < 8) {
                        double d7 = (float) (8 - j1) / 7.0f;
                        d4 = d4 * (1.0d - d7) + -30.0d * d7;
                    }
                    this.cityDensityBuf[k] = d4;
                }
            }
        }

        int dx = 5;
        int dz = 5;
        if (rotation == Rotation.CLOCKWISE_90) {
            dx = -5;
        } else if (rotation == Rotation.CLOCKWISE_180) {
            dx = -5;
            dz = -5;
        } else if (rotation == Rotation.COUNTERCLOCKWISE_90) {
            dz = -5;
        }

        int y00 = findVanillaEndGroundIdx(this.cityDensityBuf, 7, 7);
        int y01 = findVanillaEndGroundIdx(this.cityDensityBuf, 7, 7 + dz);
        int y10 = findVanillaEndGroundIdx(this.cityDensityBuf, 7 + dx, 7);
        int y11 = findVanillaEndGroundIdx(this.cityDensityBuf, 7 + dx, 7 + dz);
        return Math.min(Math.min(y00, y01), Math.min(y10, y11));
    }

    private static int findVanillaEndGroundIdx(double[] buf, int x, int z) {
        //Vanilla 1.12.2 ChunkPrimer.findGroundBlockIdx(x, z) indexes (x<<12 | z<<8) + 255 + y for y=255..0,
        //  which for y=1..255 reads column (x, z + 1) at actualY = y - 1 and returns y (= actualY + 1).
        int cz = z + 1;
        int i1 = x >> 3;
        int i2 = x & 7;
        int j1 = cz >> 3;
        int j2 = cz & 7;
        int idx00 = ((i1 + 0) * 3 + j1 + 0) * COLUMN_NODES;
        int idx01 = ((i1 + 0) * 3 + j1 + 1) * COLUMN_NODES;
        int idx10 = ((i1 + 1) * 3 + j1 + 0) * COLUMN_NODES;
        int idx11 = ((i1 + 1) * 3 + j1 + 1) * COLUMN_NODES;

        for (int k1 = 31; k1 >= 0; k1--) {
            double d1 = buf[idx00 + k1];
            double d2 = buf[idx01 + k1];
            double d3 = buf[idx10 + k1];
            double d4 = buf[idx11 + k1];
            double d5 = (buf[idx00 + k1 + 1] - d1) * 0.25d;
            double d6 = (buf[idx01 + k1 + 1] - d2) * 0.25d;
            double d7 = (buf[idx10 + k1 + 1] - d3) * 0.25d;
            double d8 = (buf[idx11 + k1 + 1] - d4) * 0.25d;
            for (int l1 = 3; l1 >= 0; l1--) {
                double c00 = d1 + d5 * l1;
                double c01 = d2 + d6 * l1;
                double c10 = d3 + d7 * l1;
                double c11 = d4 + d8 * l1;
                double d10 = c00 + (c10 - c00) * 0.125d * i2;
                double d11 = c01 + (c11 - c01) * 0.125d * i2;
                double d15 = d10 + (d11 - d10) * 0.125d * j2;
                if (d15 > 0.0d) {
                    return (k1 << 2) + l1 + 1;
                }
            }
        }
        return 0;
    }

    /**
     * Generates a 3d grid of densities.
     * <p>
     * The generated region will be a cube with a side length of {@link #size}, and the lowest point is at
     * ({@link #baseX}, {@code baseY}, {@link #baseZ}) in blocks (including cache padding). Vanilla only
     * generates terrain below y=128; anything at or above returns strong negative density (air).
     *
     * @param out   the array to write the generated density values to
     * @param baseY the base Y coordinate (in blocks, already includes cache padding)
     */
    public void get3d(@NonNull double[] out, int baseY) {
        this.ensureDensityColumns();
        this.baseY = baseY;
        this.hasStateOverrides = false;
        this.hasEmissive = false;

        int level = this.level;
        int step = 1 << level;
        int size = this.size;

        //End grid is 8 blocks horizontal / 4 blocks vertical: samples coincide with vanilla lattice nodes at
        //  level >= 3 / level >= 2 respectively, otherwise generate the covering native grid and trilinearly
        //  interpolate.
        boolean exactH = level >= EH_SHIFT;

        int minBlockX = this.baseX;
        int minBlockY = baseY;
        int minBlockZ = this.baseZ;
        int spanBlocks = (size - 1) * step;

        for (int i = 0, dx = 0; dx < size; dx++) {
            int blockX = minBlockX + (dx << level);
            int nx0;
            double tx;
            if (exactH) { //samples coincide with the generated columns
                nx0 = dx;
                tx = 0.0d;
            } else {
                double fx = (blockX - 0.5d) / EH_SIZE - this.regionGX0;
                nx0 = floorI(fx);
                tx = fx - nx0;
            }
            if (nx0 < 0) {
                nx0 = 0;
                tx = 0.0d;
            } else if (nx0 >= this.regionNX - 1) { //the last sample is the far edge of the grid, interpolate on the last cell
                nx0 = this.regionNX - 2;
                tx = 1.0d;
            }
            for (int dy = 0; dy < size; dy++) {
                int blockY = minBlockY + (dy << level);
                double fy = (blockY - 0.5d) / EV_SIZE; //absolute y lattice index, same as vanilla's j1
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
                    if (exactH) {
                        nz0 = dz;
                        tz = 0.0d;
                    } else {
                        double fz = (blockZ - 0.5d) / EH_SIZE - this.regionGZ0;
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

                    double density;
                    if (blockY >= 128) {
                        density = -30.0d; //vanilla never writes blocks at y >= 128
                    } else {
                        double pnr = sampleTrilinear(this.pnrRegion, this.regionNX, this.regionNY, this.regionNZ, nx0, ny0, nz0, tx, ty, tz);
                        double ar = sampleTrilinear(this.arRegion, this.regionNX, this.regionNY, this.regionNZ, nx0, ny0, nz0, tx, ty, tz);
                        double br = sampleTrilinear(this.brRegion, this.regionNX, this.regionNY, this.regionNZ, nx0, ny0, nz0, tx, ty, tz);

                        double d2 = ar / 512.0d;
                        double d3 = br / 512.0d;
                        double d5 = (pnr / 10.0d + 1.0d) / 2.0d;
                        double d4 = d5 < 0.0d ? d2 : (d5 > 1.0d ? d3 : d2 + (d3 - d2) * d5);
                        d4 -= 8.0d;
                        d4 += this.islandHeights[dx * size + dz];

                        //pin the top down, exactly like vanilla (fy is the absolute y grid index, i.e. j1)
                        if (fy > 14.0d) {
                            double t = (fy - 14.0d) / 64.0d;
                            if (t > 1.0d) {
                                t = 1.0d;
                            }
                            d4 = d4 * (1.0d - t) + -3000.0d * t;
                        }
                        if (fy < 8.0d) {
                            double t = (8.0d - fy) / 7.0d;
                            d4 = d4 * (1.0d - t) + -30.0d * t;
                        }

                        density = d4;
                    }

                    out[i] = density;
                }
            }
        }

        boolean needEndCities = this.endCities != null && this.endCities.overlapsY(minBlockY, minBlockY + spanBlocks);
        boolean needCqr = this.cqrStructures != null && this.cqrStructures.overlapsY(minBlockY, minBlockY + spanBlocks);
        boolean needRc = this.rcStructures != null && this.rcStructures.overlapsY(minBlockY, minBlockY + spanBlocks);
        if (this.stateOverride != null && (needEndCities || needCqr || needRc)) {
            Arrays.fill(this.stateOverride, 0);
            this.hasStateOverrides = true;
            this.hasEmissive = (needCqr && this.cqrStructures.hasEmissive())
                    || (needRc && this.rcStructures.hasEmissive());
            if (needEndCities) {
                this.endCities.applyStructures(out, this.stateOverride, minBlockX, minBlockY, minBlockZ, level, size);
            }
            if (needCqr) {
                this.cqrStructures.applyStructures(out, this.stateOverride, null, null, minBlockX, minBlockY, minBlockZ, level, size);
            }
            if (needRc) {
                this.rcStructures.applyStructures(out, this.stateOverride, null, null, minBlockX, minBlockY, minBlockZ, level, size);
            }
        }
    }

    protected static double[] ensureCapacity(double[] arr, int length) {
        return arr.length >= length ? arr : new double[length];
    }

    protected static double sampleTrilinear(@NonNull double[] region, int nx, int ny, int nz, int x0, int y0, int z0, double tx, double ty, double tz) {
        int x1 = x0 + 1;
        int y1 = y0 + 1;
        int z1 = z0 + 1;

        //x-major layout: index = (x * nz + z) * ny + y
        double v000 = region[(x0 * nz + z0) * ny + y0];
        double v001 = region[(x0 * nz + z0 + 1) * ny + y0];
        double v010 = region[(x0 * nz + z0) * ny + y0 + 1];
        double v011 = region[(x0 * nz + z0 + 1) * ny + y0 + 1];
        double v100 = region[(x1 * nz + z0) * ny + y0];
        double v101 = region[(x1 * nz + z0 + 1) * ny + y0];
        double v110 = region[(x1 * nz + z0) * ny + y0 + 1];
        double v111 = region[(x1 * nz + z0 + 1) * ny + y0 + 1];

        double v00 = v000 + (v001 - v000) * tz;
        double v01 = v010 + (v011 - v010) * tz;
        double v10 = v100 + (v101 - v100) * tz;
        double v11 = v110 + (v111 - v110) * tz;

        double v0 = v00 + (v01 - v00) * ty;
        double v1 = v10 + (v11 - v10) * ty;

        return v0 + (v1 - v0) * tx;
    }
}
