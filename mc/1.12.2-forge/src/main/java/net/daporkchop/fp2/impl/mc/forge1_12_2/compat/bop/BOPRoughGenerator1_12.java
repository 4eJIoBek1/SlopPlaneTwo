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
import net.daporkchop.fp2.core.engine.DirectTilePosAccess;
import net.daporkchop.fp2.core.engine.Tile;
import net.daporkchop.fp2.core.engine.TileData;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.api.server.IFarTileProvider;
import net.daporkchop.fp2.core.engine.server.gen.rough.AbstractDualContouringRoughVoxelGenerator;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;
import net.daporkchop.lib.common.reference.ReferenceStrength;
import net.daporkchop.lib.common.reference.cache.Cached;
import net.minecraft.world.WorldServer;

import java.util.Arrays;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;

import static java.lang.Math.*;
import static net.daporkchop.fp2.core.engine.EngineConstants.*;

/**
 * Rough voxel generator for Biomes O' Plenty overworld worlds ({@code ChunkGeneratorOverworldBOP}),
 * overlaid with procedural BOP trees, giant redwoods/sacred oaks, giant mushrooms & flowers,
 * far-LOD forest canopy, and BOP/vanilla surface structures (including custom-block BOP villages).
 */
public class BOPRoughGenerator1_12 extends AbstractDualContouringRoughVoxelGenerator<BOPRoughContext1_12> {
    protected final BOPWorldSnapshot1_12 snapshot;
    protected final Cached<BOPRoughContext1_12> ctx;

    public BOPRoughGenerator1_12(@NonNull IFarLevelServer world, @NonNull IFarTileProvider provider) throws Exception {
        super(world, provider);

        Object implGenerator = world.terrainGeneratorInfo().implGenerator();
        this.snapshot = new BOPWorldSnapshot1_12(this.registry(), (WorldServer) world.implLevel(), implGenerator);
        this.ctx = Cached.threadLocal(() -> new BOPRoughContext1_12(this.registry(), this.snapshot, CACHE_SIZE), ReferenceStrength.SOFT);
    }

    @Override
    public Optional<? extends Collection<TilePos>> batchGenerationGroup(@NonNull TilePos pos) {
        int level = pos.level();
        if (level > 4) {
            return Optional.empty();
        }
        int minY = this.provider().coordLimits().min(level).y();
        int maxY = this.provider().coordLimits().max(level).y();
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

        BOPRoughContext1_12 ctx = this.ctx.get();
        ctx.init(baseX + (CACHE_MIN << level), baseZ + (CACHE_MIN << level), level);
        int minBlockY = baseY + (CACHE_MIN << level);
        int maxBlockY = minBlockY + ((CACHE_SIZE - 1) << level);
        if (ctx.isUniformYRange(minBlockY, maxBlockY) && (level != 0 || !this.hasAnyExactDataNear(baseX, baseY, baseZ))) {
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
                Arrays.fill(densityMap[0], idx, idx + CACHE_SIZE, (this.snapshot.seaLevel + 1e-4d - (baseY + (y << level))) * scaleFactor);
            }
        }

        //terrain + structures + trees/canopy
        ctx.get3d(densityMap[1], minBlockY);

        this.dualContour(baseX, baseY, baseZ, level, tile, densityMap, ctx);
    }

    @Override
    protected int getFaceState(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, double density0, double density1, int edge, int layer, BOPRoughContext1_12 ctx) {
        if (layer == 0) {
            return this.snapshot.waterStateId;
        }

        //explicit per-voxel overrides from rough structures, individual trees/giant features (L0..L2), or L3 canopy
        int override = ctx.getStateOverride(blockX, blockY, blockZ, density0, density1, edge);
        if (override != 0) {
            return override;
        }

        double horizSq = nx * nx + nz * nz;
        double vert = -ny;
        double vertSq = vert * vert;

        if (ny < 0.0d) {
            int canopyState = ctx.getCanopyState(blockX, blockY, blockZ, density0, density1, edge, vertSq >= 0.40d * horizSq);
            if (canopyState != 0) {
                return canopyState;
            }
        }

        int biomeId = ctx.getBiome(blockX, blockZ);
        if (biomeId >= 0 && biomeId < this.snapshot.mesaKind.length && this.snapshot.mesaKind[biomeId] != 0) {
            return ctx.mesaSurface.getFaceState(
                    blockX, blockY, blockZ, level,
                    nx, ny, nz,
                    density0, density1, edge,
                    ctx.columnHeight(blockX, blockZ),
                    ctx.sampleSurfaceNoise(blockX, blockZ),
                    this.snapshot.seaLevel,
                    this.snapshot.mesaKind[biomeId] == 2);
        }

        if (ny < 0.0d && biomeId >= 0 && biomeId < this.snapshot.topStateId.length) {
            if (vertSq >= 1.0d * horizSq) {
                if (blockY < this.snapshot.seaLevel - 1) {
                    return this.snapshot.seaFloorStateId[biomeId];
                }
                if (this.snapshot.canSnow[biomeId]) {
                    int surfCheckY = (level >= BOPRoughContext1_12.HEIGHT_FIELD_LEVEL)
                            ? (int) Math.floor(ctx.columnHeight(blockX, blockZ))
                            : (blockY + (1 << level) - 1);
                    if (surfCheckY >= this.snapshot.seaLevel
                            && (this.snapshot.snowEnabled[biomeId]
                                    || this.snapshot.defaultTemp[biomeId] - (surfCheckY - 64) * (0.05f / 30.0f) < 0.15f)) {
                        return this.snapshot.states.vanilla.snowBlock;
                    }
                }
                return this.snapshot.topStateId[biomeId];
            } else if (vertSq >= 0.10d * horizSq) {
                return this.snapshot.fillerStateId[biomeId];
            }
        }

        return this.snapshot.stoneStateId;
    }

    @Override
    protected void populateVoxelBlockData(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, TileData data, BOPRoughContext1_12 ctx) {
        int blockLight = ctx.getBlockLightNear(blockX, blockY, blockZ);
        blockY++;

        int seaLevel = this.snapshot.seaLevel >> level << level;
        data.light = BlockLevelConstants.packLight(blockY < seaLevel ? max(15 - (seaLevel - blockY) * 3, 0) : 15, blockLight);
        data.biome = ctx.getBiome(blockX, blockZ);
    }
}
