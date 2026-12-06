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
import net.daporkchop.fp2.core.engine.DirectTilePosAccess;
import net.daporkchop.fp2.core.engine.api.server.IFarTileProvider;
import net.daporkchop.fp2.core.engine.Tile;
import net.daporkchop.fp2.core.engine.TileData;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.server.gen.rough.AbstractDualContouringRoughVoxelGenerator;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.biome.ATBiome1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12;
import net.daporkchop.lib.common.reference.ReferenceStrength;
import net.daporkchop.lib.common.reference.cache.Cached;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeHills;
import net.minecraft.world.biome.BiomeMesa;
import net.minecraft.world.biome.BiomeSavannaMutated;

import java.util.Arrays;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static java.lang.Math.*;
import static net.daporkchop.fp2.api.world.level.BlockLevelConstants.*;
import static net.daporkchop.fp2.core.engine.EngineConstants.*;

/**
 * Rough voxel generator for the default vanilla overworld ({@code ChunkGeneratorOverworld}).
 * <p>
 * Emulates vanilla's heightmap density directly at coarse resolution (like {@code CWGVoxelGenerator1_12} does for
 * CubicWorldGen), overlaid with procedural biome-aware trees/canopy and vanilla surface structure silhouettes.
 *
 * @author DaPorkchop_
 */
public class VanillaRoughGenerator1_12 extends AbstractDualContouringRoughVoxelGenerator<VanillaRoughContext1_12> {
    private static final byte KIND_NORMAL = 0;
    private static final byte KIND_MESA = 1;
    private static final byte KIND_MESA_FOREST = 2;
    private static final byte KIND_HILLS = 3;
    private static final byte KIND_HILLS_MUTATED = 4;
    private static final byte KIND_HILLS_TREES = 5;
    private static final byte KIND_SAVANNA_MUTATED = 6;
    private static final byte KIND_REDWOOD_TAIGA = 7;

    protected final CQRWorldSnapshot1_12 cqrSnapshot;
    protected final RCWorldSnapshot1_12 rcSnapshot;
    protected final AtomicReferenceArray<VanillaRoughContext1_12.DensityBlock> sharedDensL2 = new AtomicReferenceArray<>(VanillaRoughContext1_12.DENS_L2_SLOTS);
    protected final Cached<VanillaRoughContext1_12> ctx;
    protected final int waterStateId;
    protected final int stoneStateId;
    private final byte[] biomeKind;
    private final int[] biomeTopStateId;
    private final int[] biomeFillerStateId;
    private final boolean[] biomeCanSnow;
    private final boolean[] biomeSnowEnabled;
    private final float[] biomeDefaultTemp;

    public VanillaRoughGenerator1_12(@NonNull IFarLevelServer world, @NonNull IFarTileProvider provider) {
        super(world, provider);

        WorldServer worldServer = (WorldServer) world.implLevel();
        this.cqrSnapshot = CQRWorldSnapshot1_12.tryCreate(this.registry(), worldServer);
        this.rcSnapshot = RCWorldSnapshot1_12.tryCreate(this.registry(), worldServer);
        this.waterStateId = this.registry().state2id(Blocks.WATER.getDefaultState());
        this.stoneStateId = this.registry().state2id(Blocks.STONE.getDefaultState());

        int fp2BiomesCount = this.registry().biomesCount();
        this.biomeKind = new byte[fp2BiomesCount];
        this.biomeTopStateId = new int[fp2BiomesCount];
        this.biomeFillerStateId = new int[fp2BiomesCount];
        this.biomeCanSnow = new boolean[fp2BiomesCount];
        this.biomeSnowEnabled = new boolean[fp2BiomesCount];
        this.biomeDefaultTemp = new float[fp2BiomesCount];
        for (int fp2Id = 0; fp2Id < fp2BiomesCount; fp2Id++) {
            Biome biome = (Biome) this.registry().id2biome(fp2Id);
            if (biome == null) {
                this.biomeDefaultTemp[fp2Id] = 0.5f;
                continue;
            }
            this.biomeSnowEnabled[fp2Id] = biome.getEnableSnow();
            this.biomeDefaultTemp[fp2Id] = biome.getDefaultTemperature();

            if (biome instanceof BiomeMesa) {
                boolean hasForest = biome == Biomes.MESA_ROCK || biome == Biomes.MUTATED_MESA_ROCK
                        || (biome.decorator != null && biome.decorator.treesPerChunk > 0);
                this.biomeKind[fp2Id] = hasForest ? KIND_MESA_FOREST : KIND_MESA;
            } else if (biome instanceof BiomeHills) {
                this.biomeCanSnow[fp2Id] = true;
                if (biome == Biomes.MUTATED_EXTREME_HILLS || biome == Biomes.MUTATED_EXTREME_HILLS_WITH_TREES) {
                    this.biomeKind[fp2Id] = KIND_HILLS_MUTATED;
                } else if (biome == Biomes.EXTREME_HILLS_WITH_TREES || biome == Biomes.EXTREME_HILLS_EDGE) {
                    this.biomeKind[fp2Id] = KIND_HILLS_TREES;
                } else {
                    this.biomeKind[fp2Id] = KIND_HILLS;
                }
            } else if (biome instanceof BiomeSavannaMutated) {
                this.biomeCanSnow[fp2Id] = true;
                this.biomeKind[fp2Id] = KIND_SAVANNA_MUTATED;
            } else if (biome == Biomes.REDWOOD_TAIGA || biome == Biomes.REDWOOD_TAIGA_HILLS
                    || biome == Biomes.MUTATED_REDWOOD_TAIGA || biome == Biomes.MUTATED_REDWOOD_TAIGA_HILLS) {
                this.biomeCanSnow[fp2Id] = true;
                this.biomeKind[fp2Id] = KIND_REDWOOD_TAIGA;
            } else {
                IBlockState top = ((ATBiome1_12) biome).getTopBlock();
                IBlockState filler = ((ATBiome1_12) biome).getFillerBlock();
                boolean isSurfaceIce = top != null && (top.getBlock() == Blocks.ICE || top.getBlock() == Blocks.PACKED_ICE);
                if (top != null && top.getBlock() == Blocks.ICE) {
                    top = Blocks.PACKED_ICE.getDefaultState();
                }
                if (filler != null && filler.getBlock() == Blocks.ICE) {
                    filler = Blocks.PACKED_ICE.getDefaultState();
                }
                this.biomeTopStateId[fp2Id] = top != null ? this.registry().state2id(top) : 0;
                this.biomeFillerStateId[fp2Id] = filler != null ? this.registry().state2id(filler) : 0;
                this.biomeCanSnow[fp2Id] = !isSurfaceIce;
                this.biomeKind[fp2Id] = KIND_NORMAL;
            }
        }

        this.ctx = Cached.threadLocal(() -> new VanillaRoughContext1_12(this.registry(), worldServer, CACHE_SIZE, this.cqrSnapshot, this.rcSnapshot, this.sharedDensL2), ReferenceStrength.SOFT);
    }

    @Override
    public Optional<? extends Collection<TilePos>> batchGenerationGroup(@NonNull TilePos pos) {
        int level = pos.level();
        if (level > 4) {
            return Optional.empty();
        }
        int minY = this.provider().coordLimits().min(level).y();
        int maxY = this.provider().coordLimits().max(level).y(); //exclusive
        if (maxY - minY <= 1 || maxY - minY > 32) {
            return Optional.empty();
        }
        Set<TilePos> out = DirectTilePosAccess.newPositionHashSet();
        for (int y = minY; y < maxY; y++) {
            TilePos p = new TilePos(level, pos.x(), y, pos.z());
            if (this.provider().coordLimits().contains(p)) {
                out.add(p);
            }
        }
        return (out.size() > 1 && out.contains(pos)) ? Optional.of(out) : Optional.empty();
    }

    @Override
    public boolean canGenerate(@NonNull TilePos pos) {
        return true;
    }

    @Override
    public void generate(@NonNull TilePos pos, @NonNull Tile tile) {
        int level = pos.level();
        int baseX = pos.minBlockX();
        int baseY = pos.minBlockY();
        int baseZ = pos.minBlockZ();

        VanillaRoughContext1_12 ctx = this.ctx.get();
        ctx.init(baseX + (CACHE_MIN << level), baseZ + (CACHE_MIN << level), level);
        int minBlockY = baseY + (CACHE_MIN << level);
        int maxBlockY = minBlockY + ((CACHE_SIZE - 1) << level);
        if (ctx.isUniformYRange(minBlockY, maxBlockY, this.seaLevel()) && (level != 0 || !this.hasAnyExactDataNear(baseX, baseY, baseZ))) {
            tile.extra(0L);
            return;
        }
        double[][] densityMap = this.densityMapCache.get();

        //water
        assert cacheIndex(0, 0, 1) - cacheIndex(0, 0, 0) == 1 : "cache coordinate order must be z-minor";

        double scaleFactor = 1.0d / (1 << level);
        for (int x = CACHE_MIN; x < CACHE_MAX; x++) {
            for (int y = CACHE_MIN; y < CACHE_MAX; y++) {
                final int idx = cacheIndex(x, y, CACHE_MIN);
                Arrays.fill(densityMap[0], idx, idx + CACHE_SIZE, (this.seaLevel() + 1e-4d - (baseY + (y << level))) * scaleFactor);
            }
        }

        //blocks
        ctx.get3d(densityMap[1], minBlockY);

        //actually create the mesh (using dual contouring)
        this.dualContour(baseX, baseY, baseZ, level, tile, densityMap, ctx);
    }

    @Override
    protected int getFaceState(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, double density0, double density1, int edge, int layer, VanillaRoughContext1_12 ctx) {
        if (layer == 0) { //layer 0 is always water lol
            return this.waterStateId;
        }

        //explicit per-voxel overrides from rough structures, individual trees (L0..L2), or L3 canopy
        int override = ctx.getStateOverride(blockX, blockY, blockZ, density0, density1, edge);
        if (override != 0) {
            return override;
        }

        //upward-facing surfaces get the biome's top block (or coarse-LOD forest canopy leaves on L4+),
        //  steep transitions get filler block (dirt/sandstone/...), and sheer cliffs/overhangs remain stone.
        //the raw density gradient points towards increasing density (downwards into solid ground at a surface),
        //  so an upward-exposed surface has ny < 0 (i.e. -ny > 0).
        double horizSq = nx * nx + nz * nz;
        double vert = -ny;
        double vertSq = vert * vert;

        if (ny < 0.0d && vertSq >= 0.40d * horizSq) {
            int canopyState = ctx.getCanopyState(blockX, blockZ);
            if (canopyState != 0) {
                return canopyState;
            }
        }

        int biomeId = ctx.getBiome(blockX, blockZ);
        if (biomeId >= 0 && biomeId < this.biomeKind.length) {
            byte kind = this.biomeKind[biomeId];
            if (kind == KIND_MESA || kind == KIND_MESA_FOREST) {
                return ctx.mesaSurface.getFaceState(
                        blockX, blockY, blockZ, level,
                        nx, ny, nz,
                        density0, density1, edge,
                        ctx.columnHeight(blockX, blockZ),
                        ctx.sampleSurfaceNoise(blockX, blockZ),
                        this.seaLevel(), kind == KIND_MESA_FOREST);
            }

            if (ny < 0.0d) {
                int topId;
                int fillerId;
                if (kind == KIND_NORMAL) {
                    topId = this.biomeTopStateId[biomeId];
                    fillerId = this.biomeFillerStateId[biomeId];
                } else if (kind == KIND_HILLS) {
                    double n = ctx.sampleSurfaceNoise(blockX, blockZ);
                    if (n > 1.0d) {
                        topId = fillerId = ctx.states.stone;
                    } else {
                        topId = ctx.states.grass;
                        fillerId = ctx.states.dirt;
                    }
                } else if (kind == KIND_HILLS_MUTATED) {
                    double n = ctx.sampleSurfaceNoise(blockX, blockZ);
                    if (n < -1.0d || n > 2.0d) {
                        topId = fillerId = ctx.states.gravel;
                    } else if (n > 1.0d) {
                        topId = fillerId = ctx.states.stone;
                    } else {
                        topId = ctx.states.grass;
                        fillerId = ctx.states.dirt;
                    }
                } else if (kind == KIND_HILLS_TREES) {
                    topId = ctx.states.grass;
                    fillerId = ctx.states.dirt;
                } else if (kind == KIND_SAVANNA_MUTATED) {
                    double n = ctx.sampleSurfaceNoise(blockX, blockZ);
                    if (n > 1.75d) {
                        topId = fillerId = ctx.states.stone;
                    } else if (n > -0.5d) {
                        topId = ctx.states.coarseDirt;
                        fillerId = ctx.states.dirt;
                    } else {
                        topId = ctx.states.grass;
                        fillerId = ctx.states.dirt;
                    }
                } else { //KIND_REDWOOD_TAIGA
                    double n = ctx.sampleSurfaceNoise(blockX, blockZ);
                    fillerId = ctx.states.dirt;
                    if (n > 1.75d) {
                        topId = ctx.states.coarseDirt;
                    } else if (n > -0.95d) {
                        topId = ctx.states.podzol;
                    } else {
                        topId = ctx.states.grass;
                    }
                }

                if (vertSq >= 1.0d * horizSq) { //gentle/moderate slopes up to 45 degrees: biome topBlock (grass/sand/snow)
                    if (this.biomeCanSnow[biomeId]) {
                        int surfCheckY = (level >= 4) ? (int) Math.floor(ctx.columnHeight(blockX, blockZ)) : (blockY + (1 << level) - 1);
                        if (surfCheckY >= this.seaLevel()
                                && (this.biomeSnowEnabled[biomeId] || this.biomeDefaultTemp[biomeId] - (surfCheckY - 64) * (0.05f / 30.0f) < 0.15f)) {
                            return ctx.states.snowBlock;
                        }
                    }
                    if (topId != 0) {
                        return topId;
                    } else if (fillerId != 0) {
                        return fillerId;
                    }
                } else if (vertSq >= 0.10d * horizSq) { //hillside slopes (~45 to ~72 degrees): pure fillerBlock (dirt/sandstone)
                    if (fillerId != 0) {
                        return fillerId;
                    } else if (topId != 0) {
                        return topId;
                    }
                }
                //steeper than ~72 degrees: sheer cliff, falls through to stone
            }
        }

        return this.stoneStateId;
    }

    @Override
    protected void populateVoxelBlockData(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, TileData data, VanillaRoughContext1_12 ctx) {
        int blockLight = ctx.getBlockLightNear(blockX, blockY, blockZ);
        blockY++;

        int seaLevel = this.seaLevel() >> level << level; //truncate lower bits in order to scale the sea level to the current zoom level
        data.light = BlockLevelConstants.packLight(blockY < seaLevel ? max(15 - (seaLevel - blockY) * 3, 0) : 15, blockLight);
        data.biome = ctx.getBiome(blockX, blockZ);
    }
}
