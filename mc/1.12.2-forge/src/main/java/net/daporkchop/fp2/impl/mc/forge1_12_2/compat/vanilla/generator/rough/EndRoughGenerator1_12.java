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
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.core.engine.DirectTilePosAccess;
import net.daporkchop.fp2.core.engine.api.server.IFarTileProvider;
import net.daporkchop.fp2.core.engine.Tile;
import net.daporkchop.fp2.core.engine.TileData;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.server.gen.rough.AbstractDualContouringRoughVoxelGenerator;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12;
import net.daporkchop.lib.common.reference.ReferenceStrength;
import net.daporkchop.lib.common.reference.cache.Cached;
import net.minecraft.init.Blocks;
import net.minecraft.world.WorldServer;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;

import static net.daporkchop.fp2.core.engine.EngineConstants.*;

/**
 * Rough voxel generator for the vanilla End ({@code ChunkGeneratorEnd}).
 * <p>
 * Emulates vanilla's island density directly at coarse resolution and overlays deterministic vanilla End Cities
 * (when map features are enabled). There is no water in the End, so both density layers carry the same block
 * density (a flat air layer would produce degenerate zero gradients). Other minor features (obsidian spikes,
 * chorus plants, end gateways, the central island bedrock fountain) are intentionally ignored.
 *
 * @author DaPorkchop_
 */
public class EndRoughGenerator1_12 extends AbstractDualContouringRoughVoxelGenerator<EndRoughContext1_12> {
    protected final EndRoughStructures1_12.Templates endCityTemplates;
    protected final CQRWorldSnapshot1_12 cqrSnapshot;
    protected final RCWorldSnapshot1_12 rcSnapshot;
    protected final Cached<EndRoughContext1_12> ctx;

    public EndRoughGenerator1_12(@NonNull IFarLevelServer world, @NonNull IFarTileProvider provider) {
        super(world, provider);

        WorldServer worldServer = (WorldServer) world.implLevel();
        this.endCityTemplates = worldServer.getWorldInfo().isMapFeaturesEnabled()
                ? EndRoughStructures1_12.loadTemplates(this.registry())
                : null;
        this.cqrSnapshot = CQRWorldSnapshot1_12.tryCreate(this.registry(), worldServer);
        this.rcSnapshot = RCWorldSnapshot1_12.tryCreate(this.registry(), worldServer);
        this.ctx = Cached.threadLocal(() -> new EndRoughContext1_12(
                this.registry(), worldServer, CACHE_SIZE, this.cqrSnapshot, this.rcSnapshot, this.endCityTemplates), ReferenceStrength.SOFT);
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

        int minBlockY = baseY + (CACHE_MIN << level);
        int maxBlockY = minBlockY + ((CACHE_SIZE - 1) << level);

        EndRoughContext1_12 ctx = this.ctx.get();
        ctx.init(baseX + (CACHE_MIN << level), baseZ + (CACHE_MIN << level), level);

        if ((minBlockY >= 128 || maxBlockY < 0)
                && !ctx.hasStructuresInYRange(minBlockY, maxBlockY)
                && (level != 0 || !this.hasAnyExactDataNear(baseX, baseY, baseZ))) {
            tile.extra(0L);
            return;
        }

        double[][] densityMap = this.densityMapCache.get();

        //blocks (both layers carry block density - the End has no liquids)
        ctx.get3d(densityMap[1], minBlockY);
        System.arraycopy(densityMap[1], 0, densityMap[0], 0, densityMap[1].length);

        //actually create the mesh (using dual contouring)
        this.dualContour(baseX, baseY, baseZ, level, tile, densityMap, ctx);
    }

    @Override
    protected int getFaceState(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, double density0, double density1, int edge, int layer, EndRoughContext1_12 ctx) {
        int override = ctx.getStateOverride(blockX, blockY, blockZ, density0, density1, edge);
        if (override != 0) {
            return override;
        }
        //everything else solid in the End is end stone (buildSurfaces is a no-op for our output)
        return this.registry().state2id(Blocks.END_STONE.getDefaultState());
    }

    @Override
    protected void populateVoxelBlockData(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, TileData data, EndRoughContext1_12 ctx) {
        //the End has no meaningful sky light falloff for rough purposes, use full brightness
        data.light = BlockLevelConstants.packLight(15, ctx.getBlockLightNear(blockX, blockY, blockZ));
        data.biome = ctx.getBiome(blockX, blockZ);
    }
}
