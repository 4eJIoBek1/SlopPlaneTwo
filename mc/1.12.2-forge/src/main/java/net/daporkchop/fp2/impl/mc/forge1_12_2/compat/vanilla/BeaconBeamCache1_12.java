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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla;

import lombok.NonNull;
import net.daporkchop.fp2.core.FP2Core;
import net.minecraft.block.Block;
import net.minecraft.block.BlockStainedGlass;
import net.minecraft.block.BlockStainedGlassPane;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBeacon;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.storage.ISaveHandler;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Compact per-dimension cache of active beacons and their colored beam segments, populated when chunks are loaded,
 * saved, or read from disk for exact LOD tile generation, and persisted under {@code <world>/fp2/beacons_dim<id>.dat}.
 */
public final class BeaconBeamCache1_12 {
    public static final BeaconBeamCache1_12 INSTANCE = new BeaconBeamCache1_12();

    private static final int FILE_MAGIC = 0x46503242; // "FP2B"
    private static final int FILE_VERSION = 1;
    private static final int MAX_PERSISTED_CHUNKS = 1_000_000;
    private static final int MAX_PERSISTED_ENTRIES_PER_CHUNK = 4096;
    private static final int MAX_PERSISTED_SEGMENTS = 256;

    private static final AtomicLong NEXT_EPOCH = new AtomicLong(0L);

    public static final class BeamSegment {
        public final float r;
        public final float g;
        public final float b;
        public final int height;

        public BeamSegment(float r, float g, float b, int height) {
            this.r = r;
            this.g = g;
            this.b = b;
            this.height = height;
        }
    }

    public static final class BeaconEntry {
        public final int x;
        public final int y;
        public final int z;
        public final BeamSegment[] segments;

        public BeaconEntry(int x, int y, int z, @NonNull BeamSegment[] segments) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.segments = segments;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof BeaconEntry)) {
                return false;
            }
            BeaconEntry other = (BeaconEntry) o;
            if (this.x != other.x || this.y != other.y || this.z != other.z || this.segments.length != other.segments.length) {
                return false;
            }
            for (int i = 0; i < this.segments.length; i++) {
                BeamSegment a = this.segments[i];
                BeamSegment b = other.segments[i];
                if (a.height != b.height || Float.compare(a.r, b.r) != 0 || Float.compare(a.g, b.g) != 0 || Float.compare(a.b, b.b) != 0) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            int h = this.x * 31 + this.y;
            h = h * 31 + this.z;
            h = h * 31 + this.segments.length;
            return h;
        }
    }

    public static final class DimensionBeacons {
        final long epoch = NEXT_EPOCH.incrementAndGet();
        final Object chunkLock = new Object();
        final ConcurrentHashMap<Long, List<BeaconEntry>> byChunk = new ConcurrentHashMap<>();
        final Set<Long> loadedServerChunks = ConcurrentHashMap.newKeySet();
        final AtomicBoolean dirty = new AtomicBoolean(false);
        volatile Path saveFile;
        volatile WorldServer serverWorld;
        volatile boolean unloaded;

        public Collection<List<BeaconEntry>> allChunkEntries() {
            return this.byChunk.values();
        }

        public boolean isEmpty() {
            return this.byChunk.isEmpty();
        }

        void updateChunk(int cx, int cz, List<BeaconEntry> entries) {
            long key = ChunkPos.asLong(cx, cz);
            if (entries == null || entries.isEmpty()) {
                if (this.byChunk.remove(key) != null) {
                    this.dirty.set(true);
                }
            } else {
                List<BeaconEntry> prev = this.byChunk.put(key, entries);
                if (!entries.equals(prev)) {
                    this.dirty.set(true);
                }
            }
        }

        void updateChunkFromNBT(int cx, int cz, List<BeaconEntry> entries) {
            long key = ChunkPos.asLong(cx, cz);
            synchronized (this.chunkLock) {
                if (this.unloaded || this.loadedServerChunks.contains(key)) {
                    return;
                }
                this.updateChunk(cx, cz, entries);
            }
        }
    }

    private static final ConcurrentHashMap<Integer, DimensionBeacons> DIMENSIONS = new ConcurrentHashMap<>();

    private BeaconBeamCache1_12() {
    }

    public static DimensionBeacons getDimension(int dimId) {
        return DIMENSIONS.get(dimId);
    }

    /**
     * Binds a persistent client-only beacon cache file for a remote multiplayer dimension and loads any previously cached beacons.
     */
    public static void bindClientCacheFile(int dimId, @NonNull Path file) {
        DimensionBeacons existing = DIMENSIONS.get(dimId);
        if (existing != null && existing.serverWorld != null) {
            return; // owned by integrated/local WorldServer
        }
        DimensionBeacons dim = new DimensionBeacons();
        dim.saveFile = file;
        loadFromDisk(dim, file);
        DimensionBeacons prev = DIMENSIONS.put(dimId, dim);
        if (prev != null && prev != dim) {
            synchronized (prev.chunkLock) {
                prev.unloaded = true;
            }
            if (prev.saveFile != null) {
                saveToDisk(prev);
            }
        }
    }

    /**
     * Persists any dirty client-only beacon cache entries for the given dimension.
     */
    public static void flushClientCacheFile(int dimId) {
        DimensionBeacons dim = DIMENSIONS.get(dimId);
        if (dim != null && dim.serverWorld == null && dim.saveFile != null) {
            saveToDisk(dim);
        }
    }

    /**
     * Saves and clears a client-only beacon cache for the given dimension if bound to {@code file}.
     */
    public static void unbindClientCacheFile(int dimId, @NonNull Path file) {
        DimensionBeacons dim = DIMENSIONS.get(dimId);
        if (dim != null && dim.serverWorld == null && file.equals(dim.saveFile)) {
            synchronized (dim.chunkLock) {
                dim.unloaded = true;
            }
            saveToDisk(dim);
            DIMENSIONS.remove(dimId, dim);
        }
    }

    private static DimensionBeacons getOrCreateDimension(int dimId) {
        return DIMENSIONS.computeIfAbsent(dimId, k -> new DimensionBeacons());
    }

    /**
     * Scans a chunk loaded from disk via {@code AnvilChunkLoader} (during FP2 exact tile generation) for active beacons.
     */
    public static void scanChunkFromNBT(@NonNull WorldServer world, @NonNull Chunk chunk, NBTTagCompound nbt) {
        if (nbt == null || !nbt.hasKey("Level", 10)) {
            return;
        }
        int dimId = world.provider.getDimension();
        DimensionBeacons dim = DIMENSIONS.get(dimId);
        if (dim == null || dim.unloaded || dim.serverWorld != world) {
            return;
        }
        long epoch = dim.epoch;
        long chunkKey = ChunkPos.asLong(chunk.x, chunk.z);
        if (dim.loadedServerChunks.contains(chunkKey)) {
            return;
        }

        NBTTagCompound levelTag = nbt.getCompoundTag("Level");
        List<BeaconEntry> found = null;
        if (levelTag.hasKey("TileEntities", 9)) {
            NBTTagList teList = levelTag.getTagList("TileEntities", 10);
            for (int i = 0; i < teList.tagCount(); i++) {
                NBTTagCompound teTag = teList.getCompoundTagAt(i);
                String id = teTag.getString("id");
                if (!"minecraft:beacon".equals(id) && !"Beacon".equals(id)) {
                    continue;
                }
                if (teTag.getInteger("Levels") <= 0) {
                    continue;
                }
                int bx = teTag.getInteger("x");
                int by = teTag.getInteger("y");
                int bz = teTag.getInteger("z");
                if ((bx >> 4) != chunk.x || (bz >> 4) != chunk.z || by < 0 || by >= 256) {
                    continue;
                }
                if (chunk.getBlockState(bx & 15, by, bz & 15).getBlock() != Blocks.BEACON) {
                    continue;
                }
                BeamSegment[] segments = computeBeamSegments(chunk, bx, by, bz);
                if (segments != null) {
                    if (found == null) {
                        found = new ArrayList<>(1);
                    }
                    found.add(new BeaconEntry(bx, by, bz, segments));
                }
            }
        }

        DimensionBeacons current = DIMENSIONS.get(dimId);
        if (current != dim || current.unloaded || current.epoch != epoch || current.serverWorld != world) {
            return;
        }
        dim.updateChunkFromNBT(chunk.x, chunk.z, found);
    }

    /**
     * Scans a live loaded chunk for active {@link TileEntityBeacon}s and updates its cache entry.
     */
    public static void scanLoadedChunk(@NonNull World world, @NonNull Chunk chunk) {
        scanLoadedChunkInternal(world, chunk, null);
    }

    private static void scanLoadedChunkInternal(@NonNull World world, @NonNull Chunk chunk, DimensionBeacons targetDim) {
        Map<BlockPos, TileEntity> teMap = chunk.getTileEntityMap();
        List<BeaconEntry> found = null;
        boolean hasUncertainBeacon = false;
        if (!teMap.isEmpty()) {
            for (TileEntity te : teMap.values()) {
                if (!(te instanceof TileEntityBeacon)) {
                    continue;
                }
                TileEntityBeacon beacon = (TileEntityBeacon) te;
                BlockPos pos = beacon.getPos();
                if ((pos.getX() >> 4) != chunk.x || (pos.getZ() >> 4) != chunk.z) {
                    continue;
                }
                if (beacon.getLevels() <= 0) {
                    int pyramidState = checkMinPyramid(world, pos);
                    if (pyramidState < 0) {
                        // Neighbor chunk of a chunk-edge beacon pyramid is not loaded yet (or already unloaded);
                        // do not wipe a previously cached active beacon on partial chunk load/unload.
                        hasUncertainBeacon = true;
                        continue;
                    }
                    if (pyramidState == 0) {
                        continue;
                    }
                }
                BeamSegment[] segments = computeBeamSegments(chunk, pos.getX(), pos.getY(), pos.getZ());
                if (segments != null) {
                    if (found == null) {
                        found = new ArrayList<>(1);
                    }
                    found.add(new BeaconEntry(pos.getX(), pos.getY(), pos.getZ(), segments));
                }
            }
        }

        if (hasUncertainBeacon && found == null) {
            return;
        }

        DimensionBeacons dim = targetDim;
        if (dim == null) {
            int dimId = world.provider.getDimension();
            dim = found != null ? getOrCreateDimension(dimId) : DIMENSIONS.get(dimId);
        }
        if (dim != null && !dim.unloaded) {
            dim.updateChunk(chunk.x, chunk.z, found);
        }
    }

    /**
     * Refreshes all beacons in currently loaded client chunks (picks up newly placed/broken beacons or stained glass).
     */
    public static void syncLoadedWorldBeacons(@NonNull World world) {
        int dimId = world.provider.getDimension();
        Map<Long, List<BeaconEntry>> activeByChunk = null;
        List<Long> uncertainChunks = null;
        for (TileEntity te : world.loadedTileEntityList) {
            if (!(te instanceof TileEntityBeacon)) {
                continue;
            }
            TileEntityBeacon beacon = (TileEntityBeacon) te;
            BlockPos pos = beacon.getPos();
            Chunk chunk = world.getChunkProvider().getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null || chunk.isEmpty()) {
                continue;
            }
            if (beacon.getLevels() <= 0) {
                int pyramidState = checkMinPyramid(world, pos);
                if (pyramidState < 0) {
                    if (uncertainChunks == null) {
                        uncertainChunks = new ArrayList<>(1);
                    }
                    uncertainChunks.add(ChunkPos.asLong(chunk.x, chunk.z));
                    continue;
                }
                if (pyramidState == 0) {
                    continue;
                }
            }
            BeamSegment[] segments = computeBeamSegments(chunk, pos.getX(), pos.getY(), pos.getZ());
            if (segments != null) {
                if (activeByChunk == null) {
                    activeByChunk = new HashMap<>();
                }
                long ck = ChunkPos.asLong(chunk.x, chunk.z);
                activeByChunk.computeIfAbsent(ck, k -> new ArrayList<>(1))
                        .add(new BeaconEntry(pos.getX(), pos.getY(), pos.getZ(), segments));
            }
        }

        DimensionBeacons dim = activeByChunk != null ? getOrCreateDimension(dimId) : DIMENSIONS.get(dimId);
        if (dim == null) {
            return;
        }

        if (activeByChunk != null) {
            for (Map.Entry<Long, List<BeaconEntry>> e : activeByChunk.entrySet()) {
                long ck = e.getKey();
                dim.updateChunk((int) ck, (int) (ck >> 32), e.getValue());
            }
        }

        // Remove beacons from chunks that are currently loaded on this world if they are no longer active
        for (Long ck : new ArrayList<>(dim.byChunk.keySet())) {
            if ((activeByChunk != null && activeByChunk.containsKey(ck))
                    || (uncertainChunks != null && uncertainChunks.contains(ck))) {
                continue;
            }
            int cx = (int) ck.longValue();
            int cz = (int) (ck.longValue() >> 32);
            Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
            if (chunk != null && !chunk.isEmpty()) {
                dim.updateChunk(cx, cz, Collections.emptyList());
            }
        }
    }

    /**
     * Checks whether the 3x3 base directly below {@code beaconPos} is a valid beacon pyramid layer.
     *
     * @return {@code 1} if valid, {@code 0} if definitely invalid, or {@code -1} if a neighboring chunk is not loaded
     */
    private static int checkMinPyramid(@NonNull World world, @NonNull BlockPos beaconPos) {
        int by = beaconPos.getY() - 1;
        if (by < 0) {
            return 0;
        }
        BlockPos.MutableBlockPos checkPos = new BlockPos.MutableBlockPos();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                checkPos.setPos(beaconPos.getX() + dx, by, beaconPos.getZ() + dz);
                if (!world.isBlockLoaded(checkPos)) {
                    return -1;
                }
                Block block = world.getBlockState(checkPos).getBlock();
                if (!block.isBeaconBase(world, checkPos, beaconPos)) {
                    return 0;
                }
            }
        }
        return 1;
    }

    /**
     * Computes vanilla-matching beacon beam segments from {@code y + 1} to {@code 255} using only the chunk's column
     * (thread-safe for off-thread NBT scanning during exact LOD generation).
     * Returns {@code null} if an opaque non-bedrock block obstructs the beam.
     */
    @SuppressWarnings("deprecation")
    private static BeamSegment[] computeBeamSegments(@NonNull Chunk chunk, int bx, int by, int bz) {
        int lx = bx & 15;
        int lz = bz & 15;
        List<float[]> colors = new ArrayList<>(4);
        List<Integer> heights = new ArrayList<>(4);

        float[] curColor = new float[]{ 1.0f, 1.0f, 1.0f };
        int curHeight = 1;
        boolean firstGlass = true;

        for (int cy = by + 1; cy < 256; cy++) {
            IBlockState state = chunk.getBlockState(lx, cy, lz);
            Block block = state.getBlock();
            float[] glassColor = null;
            if (block == Blocks.STAINED_GLASS) {
                glassColor = state.getValue(BlockStainedGlass.COLOR).getColorComponentValues();
            } else if (block == Blocks.STAINED_GLASS_PANE) {
                glassColor = state.getValue(BlockStainedGlassPane.COLOR).getColorComponentValues();
            } else {
                if (state.getLightOpacity() >= 15 && block != Blocks.BEDROCK) {
                    return null; // obstructed
                }
                curHeight++;
                continue;
            }

            float[] nextColor;
            if (firstGlass) {
                nextColor = new float[]{ glassColor[0], glassColor[1], glassColor[2] };
                firstGlass = false;
            } else {
                nextColor = new float[]{
                        (curColor[0] + glassColor[0]) * 0.5f,
                        (curColor[1] + glassColor[1]) * 0.5f,
                        (curColor[2] + glassColor[2]) * 0.5f
                };
            }

            if (Float.compare(nextColor[0], curColor[0]) == 0
                    && Float.compare(nextColor[1], curColor[1]) == 0
                    && Float.compare(nextColor[2], curColor[2]) == 0) {
                curHeight++;
            } else {
                colors.add(curColor);
                heights.add(curHeight);
                curColor = nextColor;
                curHeight = 1;
            }
        }

        // Extend the top segment well above Y=256 (matching vanilla's 256-block extra beam height)
        colors.add(curColor);
        heights.add(curHeight + 256);

        BeamSegment[] out = new BeamSegment[colors.size()];
        for (int i = 0; i < out.length; i++) {
            float[] c = colors.get(i);
            out[i] = new BeamSegment(c[0], c[1], c[2], heights.get(i));
        }
        return out;
    }

    private static Path resolveSaveFile(@NonNull WorldServer world) {
        ISaveHandler saveHandler = world.getSaveHandler();
        File worldDir = saveHandler != null ? saveHandler.getWorldDirectory() : null;
        if (worldDir == null) {
            return null;
        }
        return worldDir.toPath().resolve("fp2").resolve("beacons_dim" + world.provider.getDimension() + ".dat");
    }

    private static void loadFromDisk(@NonNull DimensionBeacons dim, @NonNull Path file) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != FILE_MAGIC || in.readInt() != FILE_VERSION) {
                return;
            }
            int chunkCount = in.readInt();
            if (chunkCount < 0 || chunkCount > MAX_PERSISTED_CHUNKS) {
                FP2Core.fp2().log().warn("Ignoring corrupt FP2 beacon cache %s (invalid chunkCount=%d)", file, chunkCount);
                return;
            }
            for (int c = 0; c < chunkCount; c++) {
                long ck = in.readLong();
                int entryCount = in.readInt();
                if (entryCount < 0 || entryCount > MAX_PERSISTED_ENTRIES_PER_CHUNK) {
                    FP2Core.fp2().log().warn("Ignoring corrupt FP2 beacon cache %s (invalid entryCount=%d)", file, entryCount);
                    return;
                }
                List<BeaconEntry> list = new ArrayList<>(entryCount);
                for (int e = 0; e < entryCount; e++) {
                    int x = in.readInt();
                    int y = in.readInt();
                    int z = in.readInt();
                    int segCount = in.readInt();
                    if (segCount < 0 || segCount > MAX_PERSISTED_SEGMENTS) {
                        FP2Core.fp2().log().warn("Ignoring corrupt FP2 beacon cache %s (invalid segCount=%d)", file, segCount);
                        return;
                    }
                    BeamSegment[] segs = new BeamSegment[segCount];
                    for (int s = 0; s < segCount; s++) {
                        float r = in.readFloat();
                        float g = in.readFloat();
                        float b = in.readFloat();
                        int h = in.readInt();
                        segs[s] = new BeamSegment(r, g, b, h);
                    }
                    list.add(new BeaconEntry(x, y, z, segs));
                }
                if (!list.isEmpty()) {
                    dim.byChunk.putIfAbsent(ck, list);
                }
            }
        } catch (IOException | RuntimeException e) {
            FP2Core.fp2().log().warn("Failed to load FP2 beacon cache from %s", e, file);
        }
    }

    private static void saveToDisk(@NonNull DimensionBeacons dim) {
        Path file = dim.saveFile;
        if (file == null || !dim.dirty.compareAndSet(true, false)) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(FILE_MAGIC);
                out.writeInt(FILE_VERSION);
                List<Map.Entry<Long, List<BeaconEntry>>> snapshot = new ArrayList<>(dim.byChunk.entrySet());
                out.writeInt(snapshot.size());
                for (Map.Entry<Long, List<BeaconEntry>> chunkEntry : snapshot) {
                    out.writeLong(chunkEntry.getKey());
                    List<BeaconEntry> entries = chunkEntry.getValue();
                    out.writeInt(entries.size());
                    for (BeaconEntry be : entries) {
                        out.writeInt(be.x);
                        out.writeInt(be.y);
                        out.writeInt(be.z);
                        out.writeInt(be.segments.length);
                        for (BeamSegment seg : be.segments) {
                            out.writeFloat(seg.r);
                            out.writeFloat(seg.g);
                            out.writeFloat(seg.b);
                            out.writeInt(seg.height);
                        }
                    }
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            dim.dirty.set(true);
            FP2Core.fp2().log().warn("Failed to save FP2 beacon cache to %s", e, file);
        }
    }

    @SubscribeEvent
    public void onWorldLoad(WorldEvent.Load event) {
        World world = event.getWorld();
        if (world instanceof WorldServer) {
            WorldServer ws = (WorldServer) world;
            int dimId = ws.provider.getDimension();
            DimensionBeacons dim = new DimensionBeacons();
            dim.serverWorld = ws;
            Path file = resolveSaveFile(ws);
            dim.saveFile = file;
            if (file != null) {
                loadFromDisk(dim, file);
            }
            DimensionBeacons prev = DIMENSIONS.put(dimId, dim);
            if (prev != null) {
                synchronized (prev.chunkLock) {
                    prev.unloaded = true;
                }
            }
        }
    }

    @SubscribeEvent
    public void onWorldSave(WorldEvent.Save event) {
        World world = event.getWorld();
        if (world instanceof WorldServer) {
            DimensionBeacons dim = DIMENSIONS.get(world.provider.getDimension());
            if (dim != null && dim.serverWorld == world) {
                saveToDisk(dim);
            }
        }
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        World world = event.getWorld();
        int dimId = world.provider.getDimension();
        DimensionBeacons dim = DIMENSIONS.get(dimId);
        if (dim == null) {
            return;
        }
        if (world instanceof WorldServer) {
            if (dim.serverWorld == world) {
                synchronized (dim.chunkLock) {
                    dim.unloaded = true;
                }
                saveToDisk(dim);
                DIMENSIONS.remove(dimId, dim);
            }
        } else if (dim.serverWorld == null) {
            // Client-only (multiplayer): flush (if bound to a server cache file) and clear cached beacons when leaving the dimension/server
            synchronized (dim.chunkLock) {
                dim.unloaded = true;
            }
            if (dim.saveFile != null) {
                saveToDisk(dim);
            }
            DIMENSIONS.remove(dimId, dim);
        }
    }

    @SubscribeEvent
    public void onChunkLoad(ChunkEvent.Load event) {
        World world = event.getWorld();
        Chunk chunk = event.getChunk();
        if (world == null || chunk == null || chunk.isEmpty()) {
            return;
        }
        int dimId = world.provider.getDimension();
        if (world instanceof WorldServer) {
            DimensionBeacons dim = DIMENSIONS.get(dimId);
            if (dim != null && dim.serverWorld == world) {
                synchronized (dim.chunkLock) {
                    if (dim.unloaded) {
                        return;
                    }
                    dim.loadedServerChunks.add(ChunkPos.asLong(chunk.x, chunk.z));
                    scanLoadedChunkInternal(world, chunk, dim);
                }
            }
        } else {
            // Client world: only scan on chunk events in multiplayer (when no local WorldServer owns this dimension)
            DimensionBeacons dim = DIMENSIONS.get(dimId);
            if (dim == null || dim.serverWorld == null) {
                scanLoadedChunk(world, chunk);
            }
        }
    }

    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        // Refresh one final time before unloading so any in-chunk changes are captured
        World world = event.getWorld();
        Chunk chunk = event.getChunk();
        if (world == null || chunk == null || chunk.isEmpty()) {
            return;
        }
        int dimId = world.provider.getDimension();
        if (world instanceof WorldServer) {
            DimensionBeacons dim = DIMENSIONS.get(dimId);
            if (dim != null && dim.serverWorld == world) {
                synchronized (dim.chunkLock) {
                    if (dim.unloaded) {
                        return;
                    }
                    scanLoadedChunkInternal(world, chunk, dim);
                    dim.loadedServerChunks.remove(ChunkPos.asLong(chunk.x, chunk.z));
                }
            }
        } else {
            DimensionBeacons dim = DIMENSIONS.get(dimId);
            if (dim == null || dim.serverWorld == null) {
                scanLoadedChunk(world, chunk);
            }
        }
    }
}
