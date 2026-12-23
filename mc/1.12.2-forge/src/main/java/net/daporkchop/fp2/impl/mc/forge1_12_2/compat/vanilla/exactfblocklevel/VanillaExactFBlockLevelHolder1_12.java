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

import it.unimi.dsi.fastutil.longs.AbstractLongComparator;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import net.daporkchop.fp2.api.event.FEventHandler;
import net.daporkchop.fp2.core.minecraft.util.threading.asynccache.AsyncCacheNBT;
import net.daporkchop.fp2.core.minecraft.world.chunks.AbstractChunksExactFBlockLevelHolder;
import net.daporkchop.fp2.core.minecraft.world.chunks.AbstractPrefetchedChunksExactFBlockLevel;
import net.daporkchop.fp2.core.server.event.ColumnSavedEvent;
import net.daporkchop.fp2.core.server.event.TickEndEvent;
import net.daporkchop.fp2.core.server.world.ExactFBlockLevelHolder;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;
import net.daporkchop.fp2.core.util.datastructure.Datastructures;
import net.daporkchop.fp2.core.util.datastructure.NDimensionalIntSegtreeSet;
import net.daporkchop.fp2.core.util.threading.futurecache.IAsyncCache;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.chunk.storage.ATAnvilChunkLoader1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.interfaz.world.IMixinWorldServer1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.ic2.IC2BlockCompat1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.BeaconBeamCache1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.region.ThreadSafeRegionFileCache;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vs.ValkyrienSkiesCompat1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.server.world.level.FLevelServer1_12;
import net.daporkchop.lib.common.function.exception.ERunnable;
import net.daporkchop.lib.common.math.BinMath;
import net.daporkchop.lib.math.vector.Vec2i;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.MinecraftException;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

import java.io.IOException;
import java.util.List;

import static net.daporkchop.fp2.core.FP2Core.*;
import static net.daporkchop.lib.common.util.PValidation.*;

/**
 * Default implementation of {@link ExactFBlockLevelHolder} for vanilla worlds.
 *
 * @author DaPorkchop_
 */
public class VanillaExactFBlockLevelHolder1_12 extends AbstractChunksExactFBlockLevelHolder<ChunkWithTileStates1_12> {
    private static final int MAX_CHUNKS_SYNCED_PER_PASS = 24;
    private static final int MIN_SCAN_INTERVAL_TICKS = 5;
    private static final int MAX_SCAN_INTERVAL_TICKS = 40;
    private static final int LOAD_NUDGE_TICKS = 5;

    private final WorldServer mcWorld;
    private final AnvilChunkLoader chunkLoader;
    private final Long2ByteMap syncedPopulatedMask = new Long2ByteOpenHashMap();
    private final LongArrayList pendingCandidates = new LongArrayList();
    private int pendingIndex = 0;
    private int scanIntervalTicks = MIN_SCAN_INTERVAL_TICKS;
    private int ticksUntilNextScan = 0;
    private volatile boolean chunkLoadNudge = false;

    public VanillaExactFBlockLevelHolder1_12(@NonNull FLevelServer1_12 level) {
        super(level, 4);
        this.mcWorld = (WorldServer) level.implLevel();
        this.chunkLoader = (AnvilChunkLoader) this.mcWorld.getChunkProvider().chunkLoader;
        MinecraftForge.EVENT_BUS.register(this);
    }

    @Override
    public void close() {
        MinecraftForge.EVENT_BUS.unregister(this);
        this.pendingCandidates.clear();
        this.pendingIndex = 0;
        super.close();
    }

    @SubscribeEvent
    public void onChunkLoad(ChunkEvent.Load event) {
        if (event.getWorld() == this.mcWorld) {
            Chunk chunk = event.getChunk();
            if (chunk != null && !ValkyrienSkiesCompat1_12.isChunkInShipyard(chunk.x, chunk.z)) {
                this.chunkLoadNudge = true;
            }
        }
    }

    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getWorld() == this.mcWorld) {
            Chunk chunk = event.getChunk();
            if (chunk != null) {
                long packedPos = BinMath.packXY(chunk.x, chunk.z);
                synchronized (this.syncedPopulatedMask) {
                    this.syncedPopulatedMask.remove(packedPos);
                }
            }
        }
    }

    private static boolean isLoadedPopulated(@NonNull ChunkProviderServer provider, int cx, int cz) {
        Chunk c = provider.loadedChunks.get(ChunkPos.asLong(cx, cz));
        return c != null && !c.isEmpty() && c.isTerrainPopulated();
    }

    private static byte computePopulatedMask(@NonNull ChunkProviderServer provider, int cx, int cz) {
        int mask = 1;
        if (isLoadedPopulated(provider, cx - 1, cz)) {
            mask |= 2;
        }
        if (isLoadedPopulated(provider, cx, cz - 1)) {
            mask |= 4;
        }
        if (isLoadedPopulated(provider, cx - 1, cz - 1)) {
            mask |= 8;
        }
        return (byte) mask;
    }

    @Override
    protected void onColumnSaved(@NonNull ColumnSavedEvent event) {
        if (ValkyrienSkiesCompat1_12.isChunkInShipyard(event.pos().x(), event.pos().y())) {
            return;
        }
        super.onColumnSaved(event);

        if (event.column().isFullyPopulated()) {
            long packedPos = BinMath.packXY(event.pos().x(), event.pos().y());
            synchronized (this.syncedPopulatedMask) {
                this.syncedPopulatedMask.put(packedPos, (byte) (this.syncedPopulatedMask.get(packedPos) | 1));
            }
        }
    }

    private static long minChunkDistSq(int cx, int cz, @NonNull List<EntityPlayer> players) {
        if (players.isEmpty()) {
            return 0L;
        }
        long best = Long.MAX_VALUE;
        for (int i = 0, n = players.size(); i < n; i++) {
            EntityPlayer player = players.get(i);
            long dx = (long) cx - (((int) Math.floor(player.posX)) >> 4);
            long dz = (long) cz - (((int) Math.floor(player.posZ)) >> 4);
            long distSq = dx * dx + dz * dz;
            if (distSq < best) {
                best = distSq;
            }
        }
        return best;
    }

    private void drainPendingCandidates(@NonNull ChunkProviderServer chunkProvider, boolean hasSkyLight, int height, boolean recheckLight) {
        int synced = 0;
        int size = this.pendingCandidates.size();
        while (this.pendingIndex < size && synced < MAX_CHUNKS_SYNCED_PER_PASS) {
            long packedPos = this.pendingCandidates.getLong(this.pendingIndex++);
            int cx = BinMath.unpackX(packedPos);
            int cz = BinMath.unpackY(packedPos);

            // Read loadedChunks directly to avoid ChunkProviderServer#getLoadedChunk clearing unloadQueued
            Chunk chunk = chunkProvider.loadedChunks.get(ChunkPos.asLong(cx, cz));
            if (chunk == null || chunk.isEmpty() || !chunk.isTerrainPopulated()) {
                continue;
            }

            byte popMask = computePopulatedMask(chunkProvider, cx, cz);
            synchronized (this.syncedPopulatedMask) {
                byte prevMask = this.syncedPopulatedMask.get(packedPos);
                if ((popMask & ~prevMask) == 0) {
                    continue;
                }
            }

            if (recheckLight && !hasSkyLight && (!chunk.isLightPopulated() || ChunkBlockLightFixer1_12.needsRelight(chunk, height))) {
                continue;
            }

            if (!chunk.needsSaving(false) && this.chunksExistIndex().contains(cx, cz)) {
                synchronized (this.syncedPopulatedMask) {
                    this.syncedPopulatedMask.put(packedPos, (byte) (this.syncedPopulatedMask.get(packedPos) | popMask));
                }
                continue;
            }

            try {
                //AnvilChunkLoader.saveChunk serializes NBT, fires ChunkDataEvent.Save for immediate FP2 sync, and queues async disk I/O
                this.chunkLoader.saveChunk(this.mcWorld, chunk);
                synchronized (this.syncedPopulatedMask) {
                    this.syncedPopulatedMask.put(packedPos, (byte) (this.syncedPopulatedMask.get(packedPos) | popMask));
                }
            } catch (IOException | MinecraftException e) {
                fp2().log().warn("Failed to sync newly populated chunk (%d, %d) to FP2", e, cx, cz);
            }
            synced++;
        }

        if (this.pendingIndex >= size) {
            this.pendingCandidates.clear();
            this.pendingIndex = 0;
        }
    }

    @FEventHandler
    private void onTickEnd(TickEndEvent event) {
        if (this.mcWorld.disableLevelSaving) {
            return;
        }

        boolean hasSkyLight = this.mcWorld.provider.hasSkyLight();
        int height = this.mcWorld.provider.getActualHeight();
        ChunkProviderServer chunkProvider = this.mcWorld.getChunkProvider();

        // Phase A: drain queued candidates across ticks without triggering a new full scan
        if (this.pendingIndex < this.pendingCandidates.size()) {
            this.drainPendingCandidates(chunkProvider, hasSkyLight, height, true);
            return;
        }

        // Phase B: adaptive full scan when queue is empty
        if (this.chunkLoadNudge) {
            this.chunkLoadNudge = false;
            if (this.ticksUntilNextScan > LOAD_NUDGE_TICKS) {
                this.ticksUntilNextScan = LOAD_NUDGE_TICKS;
            }
            if (this.scanIntervalTicks > LOAD_NUDGE_TICKS) {
                this.scanIntervalTicks = LOAD_NUDGE_TICKS;
            }
        }

        if (this.ticksUntilNextScan > 1) {
            this.ticksUntilNextScan--;
            return;
        }
        this.ticksUntilNextScan = 0;

        this.pendingCandidates.clear();
        this.pendingIndex = 0;

        for (Chunk chunk : chunkProvider.getLoadedChunks()) {
            if (ValkyrienSkiesCompat1_12.isChunkInShipyard(chunk.x, chunk.z)) {
                continue;
            }
            if (chunk.isEmpty() || !chunk.isTerrainPopulated()) {
                continue;
            }

            byte popMask = computePopulatedMask(chunkProvider, chunk.x, chunk.z);
            long packedPos = BinMath.packXY(chunk.x, chunk.z);
            synchronized (this.syncedPopulatedMask) {
                byte prevMask = this.syncedPopulatedMask.get(packedPos);
                if ((popMask & ~prevMask) == 0) {
                    continue;
                }
            }

            if (!hasSkyLight && (!chunk.isLightPopulated() || ChunkBlockLightFixer1_12.needsRelight(chunk, height))) {
                continue;
            }

            if (!chunk.needsSaving(false) && this.chunksExistIndex().contains(chunk.x, chunk.z)) {
                synchronized (this.syncedPopulatedMask) {
                    this.syncedPopulatedMask.put(packedPos, (byte) (this.syncedPopulatedMask.get(packedPos) | popMask));
                }
                continue;
            }

            this.pendingCandidates.add(packedPos);
        }

        if (this.pendingCandidates.isEmpty()) {
            this.scanIntervalTicks = Math.min(this.scanIntervalTicks << 1, MAX_SCAN_INTERVAL_TICKS);
            this.ticksUntilNextScan = this.scanIntervalTicks;
            return;
        }

        this.scanIntervalTicks = MIN_SCAN_INTERVAL_TICKS;
        this.ticksUntilNextScan = this.scanIntervalTicks;

        if (this.pendingCandidates.size() > 1) {
            List<EntityPlayer> players = this.mcWorld.playerEntities;
            LongArrays.quickSort(this.pendingCandidates.elements(), 0, this.pendingCandidates.size(), new AbstractLongComparator() {
                @Override
                public int compare(long a, long b) {
                    int ax = BinMath.unpackX(a);
                    int az = BinMath.unpackY(a);
                    int bx = BinMath.unpackX(b);
                    int bz = BinMath.unpackY(b);
                    int d = Long.compare(minChunkDistSq(ax, az, players), minChunkDistSq(bx, bz, players));
                    if (d == 0 && (d = Integer.compare(ax, bx)) == 0) {
                        d = Integer.compare(az, bz);
                    }
                    return d;
                }
            });
        }

        this.drainPendingCandidates(chunkProvider, hasSkyLight, height, false);
    }

    @Override
    protected NDimensionalIntSegtreeSet createChunksExistIndex(@NonNull IFarLevelServer level) {
        AnvilChunkLoader io = (AnvilChunkLoader) ((WorldServer) level.implLevel()).getChunkProvider().chunkLoader;
        return Datastructures.INSTANCE.nDimensionalIntSegtreeSet()
                .dimensions(2)
                .threadSafe(true)
                .initialPoints(() -> ThreadSafeRegionFileCache.INSTANCE.allChunks(io.chunkSaveLocation.toPath().resolve("region"))
                        .filter(pos -> !ValkyrienSkiesCompat1_12.isChunkInShipyard(pos.x, pos.z))
                        .map(pos -> new int[]{ pos.x, pos.z })
                        .parallel())
                .build();
    }

    @Override
    protected AsyncCacheNBT<Vec2i, ?, ChunkWithTileStates1_12, ?> createChunkCache(@NonNull IFarLevelServer level) {
        return new ChunkCache((WorldServer) level.implLevel(), (AnvilChunkLoader) ((WorldServer) level.implLevel()).getChunkProvider().chunkLoader);
    }

    @Override
    protected AbstractPrefetchedChunksExactFBlockLevel<ChunkWithTileStates1_12> prefetchedWorld(boolean generationAllowed, @NonNull List<ChunkWithTileStates1_12> chunks) {
        return new PrefetchedChunksFBlockLevel1_12(this, generationAllowed, chunks);
    }

    /**
     * {@link IAsyncCache} for chunks.
     *
     * @author DaPorkchop_
     */
    //TODO: this doesn't handle the difference between "chunk is populated" and "chunk and its neighbors are populated", which is important because vanilla is very dumb
    @RequiredArgsConstructor
    @Getter
    protected static class ChunkCache extends AsyncCacheNBT<Vec2i, Object, ChunkWithTileStates1_12, NBTTagCompound> {
        @NonNull
        private final WorldServer world;
        @NonNull
        private final AnvilChunkLoader io;

        @Override
        protected ChunkWithTileStates1_12 load(@NonNull Vec2i key, boolean allowGeneration) {
            if (ValkyrienSkiesCompat1_12.isChunkInShipyard(key.x(), key.y())) {
                //Valkyrien Skies shipyard chunks are never populated (MixinChunk cancels populate()) and belong to assembled ships,
                //  not world terrain. Return null when generation isn't allowed, or a lightweight empty placeholder when generation is forced.
                return allowGeneration ? ChunkWithTileStates1_12.empty(key.x(), key.y()) : null;
            }
            return super.load(key, allowGeneration);
        }

        @Override
        protected ChunkWithTileStates1_12 parseNBT(@NonNull Vec2i key, @NonNull Object param, @NonNull NBTTagCompound nbt) {
            Chunk chunk = ((ATAnvilChunkLoader1_12) this.io).invokeCheckedReadChunkFromNBT(this.world, key.x(), key.y(), nbt);
            if (chunk == null || !this.isUsable(chunk)) {
                return null;
            }
            BeaconBeamCache1_12.scanChunkFromNBT(this.world, chunk, nbt);
            return new ChunkWithTileStates1_12(chunk, IC2BlockCompat1_12.extractTileEntityStates(chunk, nbt));
        }

        @Override
        @SneakyThrows(IOException.class)
        protected ChunkWithTileStates1_12 loadFromDisk(@NonNull Vec2i key, @NonNull Object param) {
            Object[] data = this.io.loadChunk__Async(this.world, key.x(), key.y());
            Chunk chunk = data != null ? (Chunk) data[0] : null;
            if (chunk == null || !this.isUsable(chunk)) {
                return null;
            }
            NBTTagCompound nbt = data.length > 1 && data[1] instanceof NBTTagCompound ? (NBTTagCompound) data[1] : null;
            BeaconBeamCache1_12.scanChunkFromNBT(this.world, chunk, nbt);
            return new ChunkWithTileStates1_12(chunk, IC2BlockCompat1_12.extractTileEntityStates(chunk, nbt));
        }

        /**
         * Checks whether the given chunk contains all of the data needed to generate terrain from it.
         *
         * <p>Chunks in dimensions without skylight which were generated by fp2 are flagged as being lit even though their block
         * light was never actually computed (see {@link ChunkBlockLightFixer1_12}). Such chunks are rejected here so that
         * {@link #triggerGeneration(Vec2i, Object)} gets a chance to relight them - otherwise they would be rendered without
         * any light at all.</p>
         */
        private boolean isUsable(@NonNull Chunk chunk) {
            if (!chunk.isTerrainPopulated()) {
                return false;
            }
            if (this.world.provider.hasSkyLight()) {
                return true;
            }
            return chunk.isLightPopulated()
                    && !ChunkBlockLightFixer1_12.needsRelight(chunk, this.world.provider.getActualHeight());
        }

        @Override
        protected void triggerGeneration(@NonNull Vec2i key, @NonNull Object param) {
            ((IMixinWorldServer1_12) this.world).fp2_levelServer().workerManager().workExecutor().run((ERunnable) () -> {
                int x = key.x();
                int z = key.y();

                //see net.minecraftforge.server.command.ChunkGenWorker#doWork() for more info

                Chunk chunk = this.world.getChunk(x, z);
                this.world.getChunk(x + 1, z);
                this.world.getChunk(x + 1, z + 1);
                this.world.getChunk(x, z + 1);

                checkState(chunk.isTerrainPopulated(), "chunk at (%d, %d) couldn't be populated!", x, z);

                //make sure that the chunk is fully lit
                if (!chunk.isLightPopulated()) {
                    //try to light the chunk without loading any additional chunks
                    chunk.checkLight();

                    if (!chunk.isLightPopulated()) {
                        //load all the chunks all around the chunk, in the hopes that that will be enough
                        for (int dx = -1; dx <= 1; dx++) {
                            for (int dz = -1; dz <= 1; dz++) {
                                this.world.getChunk(x + dx, z + dz);
                            }
                        }
                        chunk.checkLight();

                        if (!chunk.isLightPopulated()) {
                            // Alfheim (and similar lighting engines) require neighbor chunks' lighting to be initialized too,
                            // which in turn requires a 5x5 neighborhood loaded around (x, z).
                            for (int dx = -2; dx <= 2; dx++) {
                                for (int dz = -2; dz <= 2; dz++) {
                                    this.world.getChunk(x + dx, z + dz);
                                }
                            }
                            for (int dx = -1; dx <= 1; dx++) {
                                for (int dz = -1; dz <= 1; dz++) {
                                    if (dx != 0 || dz != 0) {
                                        Chunk neighbor = this.world.getChunk(x + dx, z + dz);
                                        if (!neighbor.isLightPopulated()) {
                                            neighbor.checkLight();
                                        }
                                    }
                                }
                            }
                            chunk.checkLight();
                        }

                        //if that isn't enough, we throw our hands up in despair and then die
                        checkState(chunk.isLightPopulated(), "chunk at (%d, %d) couldn't be lit!", x, z);
                    }
                }

                if (!this.world.provider.hasSkyLight()) {
                    //vanilla's lighting code is completely clueless in dimensions without skylight: checkLight() above only sets the isLightPopulated flag and
                    //  leaves the block light at zero, and a chunk which was loaded from disk is never relit again. since fp2 generates chunks which are far
                    //  away from any player (and therefore never ticked by the vanilla light engine), the chunk has to be lit manually - otherwise it will be
                    //  rendered with no light at all (the nether's lava oceans are the most obvious example)
                    int height = this.world.provider.getActualHeight();
                    if (ChunkBlockLightFixer1_12.needsRelight(chunk, height)) {
                        ChunkBlockLightFixer1_12.relight(this.world, chunk, height);
                    }
                }

                this.io.saveChunk(this.world, chunk);
            }).join();
        }
    }
}
