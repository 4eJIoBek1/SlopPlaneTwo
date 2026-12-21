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
import net.minecraft.init.Blocks;
import net.minecraft.world.WorldServer;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;

import static net.daporkchop.fp2.core.engine.EngineConstants.*;

/**
 * Rough voxel generator for the vanilla Nether ({@code ChunkGeneratorHell}).
 * <p>
 * Disabled by default and enabled via {@code quality.netherRoughGenerator}; when enabled, {@code netherMaxLevels}
 * is automatically bypassed because {@code generatorRough() != null}.
 */
public class NetherRoughGenerator1_12 extends AbstractDualContouringRoughVoxelGenerator<NetherRoughContext1_12> {
    protected final Cached<NetherRoughContext1_12> ctx;
    protected final int netherrackStateId;
    protected final int bedrockStateId;
    protected final int lavaStateId;
    protected final int soulSandStateId;
    protected final int gravelStateId;

    public NetherRoughGenerator1_12(@NonNull IFarLevelServer world, @NonNull IFarTileProvider provider) {
        super(world, provider);

        WorldServer worldServer = (WorldServer) world.implLevel();
        this.netherrackStateId = this.registry().state2id(Blocks.NETHERRACK.getDefaultState());
        this.bedrockStateId = this.registry().state2id(Blocks.BEDROCK.getDefaultState());
        this.lavaStateId = this.registry().state2id(Blocks.LAVA.getDefaultState());
        this.soulSandStateId = this.registry().state2id(Blocks.SOUL_SAND.getDefaultState());
        this.gravelStateId = this.registry().state2id(Blocks.GRAVEL.getDefaultState());
        this.ctx = Cached.threadLocal(() -> new NetherRoughContext1_12(this.registry(), worldServer, CACHE_SIZE), ReferenceStrength.SOFT);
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
        if (minBlockY >= 128 && (level != 0 || !this.hasAnyExactDataNear(baseX, baseY, baseZ))) {
            tile.extra(0L);
            return;
        }

        NetherRoughContext1_12 ctx = this.ctx.get();
        ctx.init(baseX + (CACHE_MIN << level), baseZ + (CACHE_MIN << level), level);
        double[][] densityMap = this.densityMapCache.get();

        //Nether has no transparent liquids (lava is opaque), so mirror layer 1 into layer 0 like EndRoughGenerator1_12
        ctx.get3d(densityMap[1], minBlockY);
        System.arraycopy(densityMap[1], 0, densityMap[0], 0, densityMap[1].length);

        this.dualContour(baseX, baseY, baseZ, level, tile, densityMap, ctx);
    }

    @Override
    protected int getFaceState(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, double density0, double density1, int edge, int layer, NetherRoughContext1_12 ctx) {
        int step = 1 << level;
        if (blockY + step <= 4 || blockY >= 125 || (edge == 1 && blockY + step >= 125)) {
            return this.bedrockStateId;
        }

        if (blockY <= NetherRoughContext1_12.LAVA_LEVEL) {
            int sampleY = (level >= 5 && blockY < NetherRoughContext1_12.LAVA_LEVEL)
                    ? (NetherRoughContext1_12.LAVA_LEVEL - 1)
                    : Math.max(4, Math.min(blockY, NetherRoughContext1_12.LAVA_LEVEL - 1));
            if (ctx.sampleTerrainDensity(blockX, sampleY, blockZ) <= 0.0d) {
                return this.lavaStateId;
            }
        }

        //Vanilla Nether replaces netherrack near Y=60..65 with soul sand / gravel patches
        if (blockY >= 59 && blockY <= 66 && ny < 0.0d && (ny * ny) >= (nx * nx + nz * nz)) {
            if (ctx.sampleSoulSandNoise(blockX, blockZ) > 0.0d) {
                return this.soulSandStateId;
            }
            if (ctx.sampleGravelNoise(blockX, blockZ) > 0.0d) {
                return this.gravelStateId;
            }
        }

        return this.netherrackStateId;
    }

    @Override
    protected void populateVoxelBlockData(int blockX, int blockY, int blockZ, int level, double nx, double ny, double nz, TileData data, NetherRoughContext1_12 ctx) {
        int blockLight = 0;
        if (blockY <= NetherRoughContext1_12.LAVA_LEVEL + 2) {
            int sampleY = (level >= 5 && blockY < NetherRoughContext1_12.LAVA_LEVEL)
                    ? (NetherRoughContext1_12.LAVA_LEVEL - 1)
                    : Math.max(4, Math.min(blockY, NetherRoughContext1_12.LAVA_LEVEL - 1));
            if (ctx.sampleTerrainDensity(blockX, sampleY, blockZ) <= 0.0d) {
                blockLight = 15;
            }
        }
        //Match vanilla Chunk#getLightFor's NULL_BLOCK_STORAGE quirk above the Nether bedrock roof (y >= 128):
        //  upward-facing roof surfaces (ny < 0, since density gradient points into solid ground) get skyLight = 15.
        int skyLight = (blockY + (1 << level) >= 128 && ny < 0.0d) ? 15 : 0;
        data.light = BlockLevelConstants.packLight(skyLight, blockLight);
        data.biome = ctx.hellBiomeId;
    }
}
