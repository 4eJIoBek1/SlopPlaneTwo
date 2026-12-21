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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.exactfblocklevel;

import lombok.Getter;
import lombok.NonNull;
import lombok.SneakyThrows;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.api.world.level.GenerationNotAllowedException;
import net.daporkchop.fp2.core.minecraft.world.chunks.AbstractChunksExactFBlockLevelHolder;
import net.daporkchop.fp2.core.minecraft.world.chunks.AbstractPrefetchedChunksExactFBlockLevel;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.ic2.IC2BlockCompat1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.util.Util1_12;
import net.daporkchop.lib.common.math.BinMath;
import net.daporkchop.lib.common.pool.recycler.Recycler;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.DimensionType;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import javax.annotation.Nullable;
import java.util.List;

/**
 * @author DaPorkchop_
 */
@Getter
public class PrefetchedChunksFBlockLevel1_12 extends AbstractPrefetchedChunksExactFBlockLevel<ChunkWithTileStates1_12> implements IBlockAccess {
    public PrefetchedChunksFBlockLevel1_12(@NonNull AbstractChunksExactFBlockLevelHolder<ChunkWithTileStates1_12> holder, boolean generationAllowed, @NonNull List<ChunkWithTileStates1_12> chunks) {
        super(holder, generationAllowed, chunks);
    }

    @Override
    protected long packedChunkPosition(@NonNull ChunkWithTileStates1_12 entry) {
        return BinMath.packXY(entry.x, entry.z);
    }

    @Override
    protected int getState(int x, int y, int z, ChunkWithTileStates1_12 entry) throws GenerationNotAllowedException {
        if (entry.chunk == null) {
            return this.registry().state2id(Blocks.AIR.getDefaultState());
        }
        if (entry.tileStates != null) {
            IBlockState teState = entry.tileStates.get(IC2BlockCompat1_12.packLocalPos(x, y, z));
            if (teState != null) {
                int id = this.registry().state2id(teState);
                if (id >= 0) {
                    return id;
                }
            }
        }

        Recycler<BlockPos.MutableBlockPos> recycler = Util1_12.MUTABLEBLOCKPOS_RECYCLER.get();
        BlockPos.MutableBlockPos pos = recycler.allocate().setPos(x, y, z);

        int state = this.registry().state2id(entry.chunk.getBlockState(pos).getActualState(this, pos));

        recycler.release(pos);
        return state;
    }

    @Override
    protected int getBiome(int x, int y, int z, ChunkWithTileStates1_12 entry) throws GenerationNotAllowedException {
        if (entry.chunk == null) {
            return this.registry().biome2id(Biomes.PLAINS);
        }
        //Read biome array directly instead of Chunk#getBiome(pos, null): if a chunk has an uninitialized biome entry
        //  (0xFF / -1, e.g. Valkyrien Skies shipyard chunks or synthetic chunks), Chunk#getBiome would dereference the
        //  null BiomeProvider and throw NPE (and passing World#getBiomeProvider() is unsafe off-thread due to IntCache).
        int rawId = entry.chunk.getBiomeArray()[(z & 0xF) << 4 | (x & 0xF)] & 0xFF;
        Biome biome = rawId == 255 ? Biomes.PLAINS : FastRegistry.getBiome(rawId, Biomes.PLAINS);
        return this.registry().biome2id(biome);
    }

    @Override
    protected byte getLight(int x, int y, int z, ChunkWithTileStates1_12 entry) throws GenerationNotAllowedException {
        if (entry.chunk == null) {
            return BlockLevelConstants.packLight(EnumSkyBlock.SKY.defaultLightValue, EnumSkyBlock.BLOCK.defaultLightValue);
        }
        //Read light directly from ExtendedBlockStorage instead of Chunk#getLightFor:
        //  lighting mods such as Alfheim hook Chunk#getLightFor and try to lock/flush the lighting engine
        //  on the calling thread, spamming IllegalAccessException and stalling FP2 worker threads.
        Chunk chunk = entry.chunk;
        int lx = x & 15;
        int lz = z & 15;
        int sectionY = y >> 4;
        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        ExtendedBlockStorage section = (sectionY >= 0 && sectionY < sections.length) ? sections[sectionY] : null;
        WorldProvider provider = chunk.getWorld().provider;
        boolean hasSkyLight = provider.hasSkyLight();

        int skyLight;
        int blockLight;
        if (section == null) { //Chunk.NULL_BLOCK_STORAGE
            //Vanilla Chunk#getLightFor omits hasSkyLight() for NULL_BLOCK_STORAGE, so empty sections above
            //  the Nether bedrock roof (y >= 128) receive skyLight = 15. Mirror that quirk only for the Nether
            //  so FP2 matches vanilla roof brightness without lighting up open modded !hasSkyLight dimensions.
            boolean allowEmptySectionSky = hasSkyLight || provider.isNether() || provider.getDimensionType() == DimensionType.NETHER;
            skyLight = allowEmptySectionSky && y >= chunk.getHeightValue(lx, lz) ? EnumSkyBlock.SKY.defaultLightValue : 0;
            blockLight = 0;
        } else {
            skyLight = hasSkyLight && section.getSkyLight() != null ? section.getSkyLight(lx, y & 15, lz) : 0;
            blockLight = section.getBlockLight() != null ? section.getBlockLight(lx, y & 15, lz) : 0;
        }
        return BlockLevelConstants.packLight(skyLight, blockLight);
    }

    // IBlockAccess

    @Nullable
    @Override
    public TileEntity getTileEntity(BlockPos pos) {
        return null; //there are no tile entities!
    }

    @Override
    @SneakyThrows(GenerationNotAllowedException.class)
    public IBlockState getBlockState(BlockPos pos) {
        if (!this.holder().isValidPosition(pos.getX(), pos.getY(), pos.getZ())) { //position is outside world, return air
            return Blocks.AIR.getDefaultState();
        } else {
            //this is gross, i'd rather have it throw an exception than having to load the chunk. unfortunately, Block#getActualBlockState may have to access the state of
            //  a neighboring block, which may not have been prefetched. however, since we NEED to know the real block state at the position, we're forced to load the chunk...
            Chunk chunk = this.getOrLoadChunk(pos.getX(), pos.getY(), pos.getZ()).chunk;
            return chunk != null ? chunk.getBlockState(pos) : Blocks.AIR.getDefaultState();
        }
    }

    @Override
    public boolean isAirBlock(BlockPos pos) {
        IBlockState state = this.getBlockState(pos);
        return state.getBlock().isAir(state, this, pos);
    }

    @Override
    public int getStrongPower(BlockPos pos, EnumFacing direction) {
        return this.getBlockState(pos).getStrongPower(this, pos, direction);
    }

    @Override
    public boolean isSideSolid(BlockPos pos, EnumFacing side, boolean _default) {
        if (!this.holder().isValidPosition(pos.getX(), pos.getY(), pos.getZ())) { //position is outside world, return default
            return _default;
        }

        return this.getBlockState(pos).isSideSolid(this, pos, side);
    }

    @SideOnly(Side.CLIENT)
    @Override
    public int getCombinedLight(BlockPos pos, int lightValue) {
        throw new UnsupportedOperationException(); //this is a client-only method, i don't need to implement it
    }

    @SideOnly(Side.CLIENT)
    @Override
    public WorldType getWorldType() {
        throw new UnsupportedOperationException(); //this is a client-only method, i don't need to implement it
    }

    @SideOnly(Side.CLIENT)
    @Override
    public Biome getBiome(BlockPos pos) {
        throw new UnsupportedOperationException(); //this is a client-only method, i don't need to implement it
    }
}
