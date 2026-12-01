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

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import lombok.NonNull;
import net.minecraft.block.state.IBlockState;
import net.minecraft.world.chunk.Chunk;

import javax.annotation.Nullable;

/**
 * Immutable pair of a {@link Chunk} (or {@code null} for a synthetic empty chunk, e.g. filtered shipyard chunks)
 * and optional pre-resolved blockstates derived from chunk TileEntity NBT.
 */
public final class ChunkWithTileStates1_12 {
    public final int x;
    public final int z;
    @Nullable
    public final Chunk chunk;
    @Nullable
    public final Int2ObjectMap<IBlockState> tileStates;

    public ChunkWithTileStates1_12(@NonNull Chunk chunk, @Nullable Int2ObjectMap<IBlockState> tileStates) {
        this.x = chunk.x;
        this.z = chunk.z;
        this.chunk = chunk;
        this.tileStates = tileStates;
    }

    private ChunkWithTileStates1_12(int x, int z) {
        this.x = x;
        this.z = z;
        this.chunk = null;
        this.tileStates = null;
    }

    /**
     * Creates a lightweight, thread-safe empty chunk placeholder without instantiating {@link Chunk}
     * (which fires Forge capability events) or client-only {@code EmptyChunk}.
     */
    public static ChunkWithTileStates1_12 empty(int x, int z) {
        return new ChunkWithTileStates1_12(x, z);
    }
}
