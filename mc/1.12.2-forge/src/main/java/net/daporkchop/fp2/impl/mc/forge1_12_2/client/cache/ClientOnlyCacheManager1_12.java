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

package net.daporkchop.fp2.impl.mc.forge1_12_2.client.cache;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import lombok.NonNull;
import net.daporkchop.fp2.api.storage.FStorageException;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.core.client.cache.ClientWorldFingerprintIndex;
import net.daporkchop.fp2.core.client.cache.ServerCachePaths;
import net.daporkchop.fp2.core.config.FP2Config;
import net.daporkchop.fp2.core.engine.api.ctx.IFarClientContext;
import net.daporkchop.fp2.core.engine.server.tracking.Tracker;
import net.daporkchop.fp2.impl.mc.forge1_12_2.FP2Forge1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.client.multiplayer.ATChunkProviderClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.client.network.ATNetHandlerPlayClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.world.FWorldClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cc.FP2CubicChunks1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.BeaconBeamCache1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.world.registry.GameRegistry1_12;
import net.daporkchop.lib.common.math.BinMath;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Manages the client-only caching lifecycle for a single {@link NetHandlerPlayClient} connection.
 * <p>
 * Remains completely inactive in singleplayer, on servers that have FP2 installed, or when
 * {@link FP2Config#clientSideCaching()} is disabled.
 */
@SideOnly(Side.CLIENT)
public final class ClientOnlyCacheManager1_12 implements AutoCloseable {
    private static final int HANDSHAKE_GRACE_TICKS = 20;
    private static final int MIN_RESOLVE_CHUNKS = 4;
    private static final int MAX_RESOLVE_WAIT_TICKS = 30;
    private static final int MAX_SNAPSHOTS_PER_TICK = 8;
    private static final int BLOCK_EDIT_DEBOUNCE_TICKS = 5;
    private static final int FULL_CHUNK_DEBOUNCE_TICKS = 2;
    private static final int PARTIAL_CHUNK_DEBOUNCE_TICKS = 2;
    private static final int SCALE_TICK_INTERVAL = 10;
    private static final int AUTOSAVE_INTERVAL_TICKS = 1200; // 60 seconds
    private static final double TELEPORT_DETECT_DIST_SQ = 128.0d * 128.0d;
    private static final int INPLACE_CONFLICT_MIN_SAMPLES = 4;
    private static final int INPLACE_CONFLICT_MAX_SAMPLES = 16;
    private static final int INPLACE_CONFLICT_TIMEOUT_TICKS = 60; // 3 seconds for tiny islands/lobbies

    private static final class DetachedSession {
        final ClientOnlyTileEngine1_12 engine;
        final ClientWorldFingerprintIndex fingerprintIndex;
        final int dimId;
        final Path beaconFile;

        DetachedSession(ClientOnlyTileEngine1_12 engine, ClientWorldFingerprintIndex fingerprintIndex, int dimId, Path beaconFile) {
            this.engine = engine;
            this.fingerprintIndex = fingerprintIndex;
            this.dimId = dimId;
            this.beaconFile = beaconFile;
        }

        void closeQuietly(@NonNull FP2Forge1_12 fp2) {
            if (this.beaconFile != null) {
                BeaconBeamCache1_12.unbindClientCacheFile(this.dimId, this.beaconFile);
            }
            if (this.fingerprintIndex != null) {
                try {
                    this.fingerprintIndex.saveIfDirty();
                } catch (IOException e) {
                    fp2.log().warn("Failed to save client world fingerprints for %s", e, this.fingerprintIndex.worldDir());
                }
            }
            if (this.engine != null) {
                this.engine.close();
            }
        }
    }

    private final FP2Forge1_12 fp2;
    private final FWorldClient1_12 fWorldClient;
    private final NetHandlerPlayClient netHandler;
    private final Minecraft mc;

    private final Object lifecycleLock = new Object();

    private volatile boolean serverHasFp2 = false;
    private volatile boolean closed = false;
    private volatile boolean clientReady = false;
    private volatile boolean storageOpenFailedForWorld = false;

    private volatile ClientOnlyTileEngine1_12 activeEngine;
    private ClientWorldFingerprintIndex activeFingerprintIndex;
    private Path activeBeaconFile;
    private int activeDimId;

    // Client-thread-only state
    private WorldClient trackedWorld;
    private long clientTickCounter = 0L;
    private long readyAtTick = -1L;
    private long worldObservedAtTick = -1L;
    private long lastAutosaveTick = 0L;
    private ClientWorldFingerprintIndex.SpawnPoint currentSpawnPoint;

    private final Long2ObjectOpenHashMap<ClientChunkSnapshot1_12> loadedSnapshots = new Long2ObjectOpenHashMap<>();
    private final Long2LongOpenHashMap dirtyChunkReadyTick = new Long2LongOpenHashMap();

    // In-place proxy switch detection (e.g. Velocity/Multiverse respawn or teleport inside same WorldClient)
    private double lastPlayerX = Double.NaN;
    private double lastPlayerZ = Double.NaN;
    private boolean checkingInPlaceConflict = false;
    private boolean inPlaceRespawnTriggered = false;
    private boolean inPlaceSpawnChanged = false;
    private long inPlaceCheckStartedTick = -1L;
    private String pendingRespawnWorldType = null;
    private final List<ClientChunkSnapshot1_12> inPlaceConflictBuffered = new ArrayList<>();

    public ClientOnlyCacheManager1_12(
            @NonNull FP2Forge1_12 fp2,
            @NonNull FWorldClient1_12 fWorldClient,
            @NonNull NetHandlerPlayClient netHandler) {
        this.fp2 = fp2;
        this.fWorldClient = fWorldClient;
        this.netHandler = netHandler;
        this.mc = ((ATNetHandlerPlayClient1_12) netHandler).getClient();
        this.dirtyChunkReadyTick.defaultReturnValue(-1L);
    }

    public IFarClientContext activeContext() {
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        return engine != null ? engine.activeContext() : null;
    }

    public FP2Config activeConfig() {
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        return engine != null ? engine.activeConfig() : null;
    }

    public Tracker.Stats debugTrackerStats() {
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        return engine != null ? engine.debugTrackerStats() : null;
    }

    public void onClientReady() {
        this.clientReady = true;
    }

    /**
     * Permanently disables client-only caching for this connection because the remote server has FP2 installed.
     * May be called from the network thread.
     */
    public void onServerHandshakeReceived() {
        DetachedSession detached;
        synchronized (this.lifecycleLock) {
            this.serverHasFp2 = true;
            detached = this.detachActiveSessionLocked();
        }
        if (detached != null) {
            this.fp2.log().info("Received late FP2 server handshake; shutting down client-only caching session.");
            // Unload FWorldClient level synchronously BEFORE SPacketSessionBegin calls loadActiveLevel(),
            // then close RocksDB/executors off the Netty I/O thread so packet processing does not stall.
            if (detached.engine != null) {
                detached.engine.detachRenderContext();
            }
            Thread closer = new Thread(() -> detached.closeQuietly(this.fp2), "FP2 ClientCache Handshake Shutdown");
            closer.setDaemon(true);
            closer.start();
        }
    }

    /**
     * Handles live config updates (including toggling {@link FP2Config#clientSideCaching()} on/off or debug session reload).
     */
    public void onConfigPacket(FP2Config config) {
        if (this.closed || this.serverHasFp2 || this.isLocalServer()) {
            return;
        }
        if (config == null || !config.clientSideCaching()) {
            DetachedSession detached = this.detachActiveSession();
            if (detached != null) {
                detached.closeQuietly(this.fp2);
            }
            return;
        }

        FP2Config effective = this.fp2.client().effectiveClientConfig(config);
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        if (engine != null) {
            EntityPlayerSP player = this.mc.player;
            double px = player != null ? player.posX : 0.0d;
            double py = player != null ? player.posY : 64.0d;
            double pz = player != null ? player.posZ : 0.0d;
            engine.updateConfig(effective, px, py, pz);
        } else {
            // Re-enable immediately on next client tick (bypassing grace delay if already connected)
            this.storageOpenFailedForWorld = false;
        }
    }

    /**
     * Debug Ctrl+9 handler: wipes cached tiles for the current sub-world and re-ingests currently loaded chunks.
     */
    public void dropAllTiles() {
        if (this.closed || this.serverHasFp2) {
            return;
        }
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        if (engine == null) {
            return;
        }
        engine.dropAllTiles();
        if (this.activeFingerprintIndex != null) {
            this.activeFingerprintIndex.clearFingerprints();
        }
        this.mc.addScheduledTask(() -> {
            if (!this.closed && this.activeEngine == engine && this.trackedWorld != null) {
                this.loadedSnapshots.clear();
                this.dirtyChunkReadyTick.clear();
                this.markAllLoadedChunksDirty(this.trackedWorld);
            }
        });
    }

    // Packet hooks (always invoked on the client thread)

    public void onWorldChanged(WorldClient newWorld) {
        if (this.closed || this.serverHasFp2) {
            return;
        }
        if (newWorld != this.trackedWorld) {
            this.resetForWorldChange(newWorld);
            if (newWorld != null) {
                this.markAllLoadedChunksDirty(newWorld);
            }
        }
    }

    /**
     * Handles {@code SPacketRespawn}. When the dimension ID matches the current dimension (Velocity/Paper/Multiverse
     * same-dimension sub-world switch or death respawn), MC 1.12.2 keeps the same {@link WorldClient} instance, so we
     * must explicitly check for world-type changes and trigger buffered in-place world conflict verification.
     */
    public void onRespawn(WorldClient newWorld, String respawnWorldType) {
        if (this.closed || this.serverHasFp2) {
            return;
        }
        if (newWorld != this.trackedWorld) {
            this.resetForWorldChange(newWorld);
            if (newWorld != null) {
                this.markAllLoadedChunksDirty(newWorld);
            }
            return;
        }
        if (newWorld == null || this.isLocalServer() || !this.fp2.globalConfig().clientSideCaching()) {
            return;
        }
        this.lastPlayerX = Double.NaN;
        this.lastPlayerZ = Double.NaN;
        if (this.activeEngine != null && this.activeFingerprintIndex != null) {
            if (respawnWorldType != null && !respawnWorldType.isEmpty()
                    && !this.activeFingerprintIndex.isCompatibleWorldType(respawnWorldType)) {
                this.fp2.log().info("Detected same-dimension worldType change (%s -> %s); switching cache sub-world.",
                        this.activeFingerprintIndex.worldType(), respawnWorldType);
                this.switchSubWorldInPlace(newWorld, respawnWorldType, null);
            } else {
                this.beginInPlaceConflictCheck(true, false, respawnWorldType);
            }
        }
    }

    public void onSpawnPosition(@NonNull BlockPos pos) {
        if (this.closed || this.serverHasFp2 || this.isLocalServer()) {
            return;
        }
        ClientWorldFingerprintIndex.SpawnPoint nextSpawn = new ClientWorldFingerprintIndex.SpawnPoint(pos.getX(), pos.getY(), pos.getZ());
        boolean changed = this.currentSpawnPoint != null && !this.currentSpawnPoint.equals(nextSpawn);
        this.currentSpawnPoint = nextSpawn;

        if (this.activeFingerprintIndex != null) {
            if (changed) {
                if (this.checkingInPlaceConflict) {
                    this.inPlaceSpawnChanged = true;
                } else {
                    this.beginInPlaceConflictCheck(false, true, null);
                }
            } else if (!this.checkingInPlaceConflict) {
                this.activeFingerprintIndex.recordSpawnPoint(nextSpawn);
            }
        }
    }

    public void onChunkData(int cx, int cz, boolean fullChunk) {
        if (this.closed || this.serverHasFp2 || this.isLocalServer() || !this.fp2.globalConfig().clientSideCaching()) {
            return;
        }
        long key = BinMath.packXY(cx, cz);
        long targetTick = this.clientTickCounter + (fullChunk ? FULL_CHUNK_DEBOUNCE_TICKS : PARTIAL_CHUNK_DEBOUNCE_TICKS);
        long existing = this.dirtyChunkReadyTick.get(key);
        if (existing < 0L || targetTick < existing) {
            this.dirtyChunkReadyTick.put(key, targetTick);
        }
    }

    public void onBlockChanged(int bx, int bz) {
        if (this.closed || this.serverHasFp2 || this.isLocalServer() || !this.fp2.globalConfig().clientSideCaching()) {
            return;
        }
        int cx = bx >> 4;
        int cz = bz >> 4;
        long readyAt = this.clientTickCounter + BLOCK_EDIT_DEBOUNCE_TICKS;
        this.markChunkDirtyAt(cx, cz, readyAt);

        // Edge blocks can affect neighboring blocks' getActualState (fences, stairs, panes, etc.)
        int lx = bx & 15;
        int lz = bz & 15;
        if (lx == 0) {
            this.markChunkDirtyAt(cx - 1, cz, readyAt);
        } else if (lx == 15) {
            this.markChunkDirtyAt(cx + 1, cz, readyAt);
        }
        if (lz == 0) {
            this.markChunkDirtyAt(cx, cz - 1, readyAt);
        } else if (lz == 15) {
            this.markChunkDirtyAt(cx, cz + 1, readyAt);
        }
    }

    public void onChunkUnload(int cx, int cz) {
        if (this.closed || this.serverHasFp2) {
            return;
        }
        long key = BinMath.packXY(cx, cz);
        boolean wasDirty = this.dirtyChunkReadyTick.remove(key) >= 0L;

        // Capture any last-second pending edits right before the chunk leaves WorldClient
        if (wasDirty && this.trackedWorld != null && this.activeEngine != null && this.fp2.globalConfig().clientSideCaching()) {
            Chunk chunk = this.trackedWorld.getChunkProvider().getLoadedChunk(cx, cz);
            if (chunk != null && !chunk.isEmpty()) {
                this.captureAndIngestChunk(this.trackedWorld, chunk, GameRegistry1_12.get());
            }
        }
        this.loadedSnapshots.remove(key);
    }

    /**
     * Called at the end of every client tick on the client thread.
     */
    public void onClientTick() {
        if (this.closed || this.serverHasFp2) {
            return;
        }
        this.clientTickCounter++;

        if (this.isLocalServer()) {
            if (this.activeEngine != null) {
                this.resetForWorldChange(null);
            }
            return;
        }

        WorldClient world = this.mc.world;
        EntityPlayerSP player = this.mc.player;
        if (world == null || player == null) {
            if (this.trackedWorld != null || this.activeEngine != null) {
                this.resetForWorldChange(null);
            }
            return;
        }

        if (!this.fp2.globalConfig().clientSideCaching()) {
            if (this.activeEngine != null) {
                DetachedSession detached = this.detachActiveSession();
                if (detached != null) {
                    detached.closeQuietly(this.fp2);
                }
            }
            this.dirtyChunkReadyTick.clear();
            this.loadedSnapshots.clear();
            return;
        }

        if (FP2CubicChunks1_12.isCubicWorld(world)) {
            if (this.activeEngine != null) {
                this.resetForWorldChange(null);
            }
            return;
        }

        // Wait a short grace period on initial connect so FP2 servers have time to send SPacketHandshake
        if (!this.clientReady) {
            return;
        }
        if (this.readyAtTick < 0L) {
            this.readyAtTick = this.clientTickCounter;
        }
        if (this.clientTickCounter - this.readyAtTick < HANDSHAKE_GRACE_TICKS) {
            return;
        }

        // Detect world/dimension changes
        if (world != this.trackedWorld) {
            this.resetForWorldChange(world);
            this.markAllLoadedChunksDirty(world);
        }

        // Detect large teleports for in-place proxy world switch verification
        if (this.activeEngine != null) {
            if (!Double.isNaN(this.lastPlayerX)) {
                double dx = player.posX - this.lastPlayerX;
                double dz = player.posZ - this.lastPlayerZ;
                if (dx * dx + dz * dz >= TELEPORT_DETECT_DIST_SQ && !this.checkingInPlaceConflict) {
                    this.beginInPlaceConflictCheck(false, false, null);
                }
            }
            this.lastPlayerX = player.posX;
            this.lastPlayerZ = player.posZ;
        }

        // Capture a bounded batch of dirty chunks on the client thread
        this.drainDirtyChunks(world);

        // Resolve timed-out in-place conflict checks (e.g. small Skyblock island / minigame arena with < 4 chunks)
        if (this.checkingInPlaceConflict && this.activeEngine != null
                && this.inPlaceCheckStartedTick >= 0L
                && this.clientTickCounter - this.inPlaceCheckStartedTick >= INPLACE_CONFLICT_TIMEOUT_TICKS) {
            this.finalizeInPlaceConflictCheck(world, this.activeEngine);
        }

        // If engine isn't started yet (and didn't fatally fail for this world), try resolving & opening it
        if (this.activeEngine == null && !this.storageOpenFailedForWorld) {
            if (this.loadedSnapshots.isEmpty() && this.dirtyChunkReadyTick.isEmpty()) {
                // E.g. user just toggled clientSideCaching ON mid-session
                this.markAllLoadedChunksDirty(world);
                this.drainDirtyChunks(world);
            }
            this.tryStartEngineForWorld(world, player);
        }

        // Tick active engine tracking, coarse scaling, and periodic autosave
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        if (engine != null) {
            engine.updatePlayerPosition(player.posX, player.posY, player.posZ);

            if ((this.clientTickCounter % SCALE_TICK_INTERVAL) == 0L) {
                engine.tickScaling();
            }

            if (this.clientTickCounter - this.lastAutosaveTick >= AUTOSAVE_INTERVAL_TICKS) {
                this.lastAutosaveTick = this.clientTickCounter;
                if (this.activeFingerprintIndex != null) {
                    try {
                        this.activeFingerprintIndex.saveIfDirty();
                    } catch (IOException e) {
                        this.fp2.log().warn("Failed to autosave client world fingerprints", e);
                    }
                }
                BeaconBeamCache1_12.flushClientCacheFile(this.activeDimId);
            }
        }
    }

    private void tryStartEngineForWorld(@NonNull WorldClient world, @NonNull EntityPlayerSP player) {
        int informativeCount = 0;
        for (ClientChunkSnapshot1_12 snap : this.loadedSnapshots.values()) {
            if (snap.fingerprint().isInformative()) {
                informativeCount++;
                if (informativeCount >= MIN_RESOLVE_CHUNKS) {
                    break;
                }
            }
        }

        long waitedTicks = this.worldObservedAtTick >= 0L ? (this.clientTickCounter - this.worldObservedAtTick) : 0L;
        if (informativeCount < MIN_RESOLVE_CHUNKS && waitedTicks < MAX_RESOLVE_WAIT_TICKS) {
            return; // Wait briefly for initial chunks to arrive before resolving proxy sub-world
        }

        this.openEngineForCurrentSnapshots(world, player);
    }

    private void openEngineForCurrentSnapshots(@NonNull WorldClient world, @NonNull EntityPlayerSP player) {
        this.openEngineForSnapshots(world, player, this.pendingRespawnWorldType, this.loadedSnapshots.values());
    }

    private void openEngineForSnapshots(
            @NonNull WorldClient world,
            @NonNull EntityPlayerSP player,
            String worldTypeOverride,
            @NonNull Collection<ClientChunkSnapshot1_12> resolveSnapshots) {
        if (this.closed || this.serverHasFp2) {
            return;
        }
        String serverKey = this.resolveCurrentServerKey();
        int dimId = world.provider.getDimension();
        Path dimDir = ServerCachePaths.dimensionDir(this.mc.gameDir.toPath(), serverKey, dimId);
        String worldType = (worldTypeOverride != null && !worldTypeOverride.isEmpty())
                ? worldTypeOverride
                : (world.getWorldInfo().getTerrainType() != null
                        ? world.getWorldInfo().getTerrainType().getName()
                        : "");

        List<ClientWorldFingerprintIndex.ChunkFingerprint> initialSamples = new ArrayList<>(resolveSnapshots.size());
        for (ClientChunkSnapshot1_12 snap : resolveSnapshots) {
            if (snap.fingerprint().isInformative()) {
                initialSamples.add(snap.fingerprint());
            }
        }

        ClientWorldFingerprintIndex index;
        try {
            index = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, worldType, this.currentSpawnPoint, initialSamples);
        } catch (IOException e) {
            this.fp2.log().warn("Failed to resolve client-side server cache directory at %s; disabling client-side caching for this world", e, dimDir);
            this.storageOpenFailedForWorld = true;
            return;
        }

        FP2Config effectiveConfig = this.fp2.client().effectiveClientConfig(this.fp2.globalConfig());
        Path beaconFile = index.worldDir().resolve("beacons.dat");
        ClientOnlyTileEngine1_12 engine;
        // Hold lifecycleLock across engine construction so a concurrent late SPacketHandshake on the Netty thread
        // cannot race past loadLevel() and cause SPacketSessionBegin to fail with "level already loaded".
        synchronized (this.lifecycleLock) {
            if (this.closed || this.serverHasFp2 || world != this.trackedWorld) {
                return;
            }
            try {
                engine = new ClientOnlyTileEngine1_12(this.fp2, this.fWorldClient, world, index.worldDir(), effectiveConfig);
            } catch (FStorageException | RuntimeException e) {
                this.fp2.log().warn("Failed to open client-side cache storage at %s (is another client using it?); disabling client-side caching for this world", e, index.worldDir());
                this.storageOpenFailedForWorld = true;
                return;
            }
            this.activeEngine = engine;
            this.activeFingerprintIndex = index;
            this.activeDimId = dimId;
            this.activeBeaconFile = beaconFile;
        }

        this.lastAutosaveTick = this.clientTickCounter;
        this.lastPlayerX = player.posX;
        this.lastPlayerZ = player.posZ;
        this.clearInPlaceConflictState();

        BeaconBeamCache1_12.bindClientCacheFile(dimId, beaconFile);
        BeaconBeamCache1_12.syncLoadedWorldBeacons(world);

        this.fp2.log().info("Activated client-only caching for server '%s' (dim=%d) at %s", serverKey, dimId, index.worldDir());

        // Start tracking around player and enqueue all already-snapshotted 2x2 quads
        engine.updatePlayerPosition(player.posX, player.posY, player.posZ);
        for (ClientChunkSnapshot1_12 snap : this.loadedSnapshots.values()) {
            this.tryEnqueueQuadsAround(engine, snap.cx(), snap.cz());
        }
    }

    private void drainDirtyChunks(@NonNull WorldClient world) {
        if (this.dirtyChunkReadyTick.isEmpty()) {
            return;
        }
        LongArrayList ready = null;
        ObjectIterator<Long2LongMap.Entry> it = this.dirtyChunkReadyTick.long2LongEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2LongMap.Entry e = it.next();
            if (e.getLongValue() <= this.clientTickCounter) {
                if (ready == null) {
                    ready = new LongArrayList(MAX_SNAPSHOTS_PER_TICK);
                }
                ready.add(e.getLongKey());
                it.remove();
                if (ready.size() >= MAX_SNAPSHOTS_PER_TICK) {
                    break;
                }
            }
        }
        if (ready == null || ready.isEmpty()) {
            return;
        }

        FGameRegistry registry = GameRegistry1_12.get();
        IChunkProvider provider = world.getChunkProvider();
        for (int i = 0, n = ready.size(); i < n; i++) {
            long key = ready.getLong(i);
            int cx = BinMath.unpackX(key);
            int cz = BinMath.unpackY(key);
            Chunk chunk = provider.getLoadedChunk(cx, cz);
            if (chunk != null && !chunk.isEmpty()) {
                this.captureAndIngestChunk(world, chunk, registry);
            }
        }
    }

    private void captureAndIngestChunk(@NonNull WorldClient world, @NonNull Chunk chunk, @NonNull FGameRegistry registry) {
        ClientChunkSnapshot1_12 snapshot = ClientChunkSnapshot1_12.capture(world, chunk, registry);
        long key = BinMath.packXY(snapshot.cx(), snapshot.cz());
        this.loadedSnapshots.put(key, snapshot);

        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        if (engine == null) {
            return;
        }

        // Buffer incoming chunks during in-place proxy switch verification so a new sub-world's chunks
        // are NEVER written into the old sub-world's RocksDB before conflict evaluation completes.
        if (this.checkingInPlaceConflict && this.activeFingerprintIndex != null) {
            this.inPlaceConflictBuffered.add(snapshot);
            List<ClientWorldFingerprintIndex.ChunkFingerprint> informative = this.extractInformative(this.inPlaceConflictBuffered);
            if (informative.size() >= INPLACE_CONFLICT_MIN_SAMPLES) {
                ClientWorldFingerprintIndex.MatchSummary summary = this.activeFingerprintIndex.evaluate(informative);
                if ((summary.overlap() >= 3 && summary.avgScore() < 0.22d)
                        || (summary.overlap() >= 2 && summary.avgScore() < 0.15d)) {
                    this.fp2.log().info("Detected in-place multi-world switch (overlap=%d, match=%.2f); switching cache sub-world.",
                            summary.overlap(), summary.avgScore());
                    List<ClientChunkSnapshot1_12> newWorldSnaps = new ArrayList<>(this.inPlaceConflictBuffered);
                    String worldType = this.pendingRespawnWorldType;
                    this.clearInPlaceConflictState();
                    this.switchSubWorldInPlace(world, worldType, newWorldSnaps);
                    return;
                }
                if (summary.isDefiniteMatch()) {
                    this.commitInPlaceBuffered(engine);
                    return;
                }
                if (informative.size() >= INPLACE_CONFLICT_MAX_SAMPLES) {
                    this.finalizeInPlaceConflictCheck(world, engine);
                    return;
                }
            }
            return;
        }

        if (this.activeFingerprintIndex != null) {
            this.activeFingerprintIndex.recordChunk(snapshot.fingerprint());
        }
        this.tryEnqueueQuadsAround(engine, snapshot.cx(), snapshot.cz());
    }

    private void finalizeInPlaceConflictCheck(@NonNull WorldClient world, @NonNull ClientOnlyTileEngine1_12 engine) {
        if (!this.checkingInPlaceConflict) {
            return;
        }
        ClientWorldFingerprintIndex index = this.activeFingerprintIndex;
        if (index == null) {
            this.clearInPlaceConflictState();
            return;
        }

        List<ClientWorldFingerprintIndex.ChunkFingerprint> informative = this.extractInformative(this.inPlaceConflictBuffered);
        ClientWorldFingerprintIndex.MatchSummary summary = index.evaluate(informative);

        boolean shouldSwitch = summary.isDefiniteConflict();
        if (!shouldSwitch && !summary.isDefiniteMatch()) {
            String worldType = (this.pendingRespawnWorldType != null && !this.pendingRespawnWorldType.isEmpty())
                    ? this.pendingRespawnWorldType
                    : (world.getWorldInfo().getTerrainType() != null
                            ? world.getWorldInfo().getTerrainType().getName()
                            : "");
            Path dimDir = ServerCachePaths.dimensionDir(this.mc.gameDir.toPath(), this.resolveCurrentServerKey(), world.provider.getDimension());
            try {
                if (ClientWorldFingerprintIndex.hasBetterExistingWorld(dimDir, index.worldDir(), worldType, this.currentSpawnPoint, informative)) {
                    this.fp2.log().info("Detected in-place multi-world switch matching an existing sub-world; switching cache.");
                    shouldSwitch = true;
                }
            } catch (IOException ignored) {
            }
            if (!shouldSwitch && this.inPlaceRespawnTriggered && this.inPlaceSpawnChanged
                    && this.currentSpawnPoint != null && !index.hasKnownSpawn(this.currentSpawnPoint)) {
                this.fp2.log().info("Detected same-dimension respawn with new spawn point %s; switching cache sub-world.", this.currentSpawnPoint);
                shouldSwitch = true;
            }
        }

        if (shouldSwitch) {
            List<ClientChunkSnapshot1_12> newWorldSnaps = new ArrayList<>(this.inPlaceConflictBuffered);
            String worldType = this.pendingRespawnWorldType;
            this.clearInPlaceConflictState();
            this.switchSubWorldInPlace(world, worldType, newWorldSnaps);
        } else {
            this.commitInPlaceBuffered(engine);
        }
    }

    private void commitInPlaceBuffered(@NonNull ClientOnlyTileEngine1_12 engine) {
        List<ClientChunkSnapshot1_12> buffered = new ArrayList<>(this.inPlaceConflictBuffered);
        this.clearInPlaceConflictState();
        ClientWorldFingerprintIndex index = this.activeFingerprintIndex;
        if (index != null) {
            for (ClientChunkSnapshot1_12 snap : buffered) {
                index.recordChunk(snap.fingerprint());
            }
            if (this.currentSpawnPoint != null) {
                index.recordSpawnPoint(this.currentSpawnPoint);
            }
        }
        for (ClientChunkSnapshot1_12 snap : buffered) {
            this.tryEnqueueQuadsAround(engine, snap.cx(), snap.cz());
        }
    }

    private List<ClientWorldFingerprintIndex.ChunkFingerprint> extractInformative(@NonNull List<ClientChunkSnapshot1_12> snapshots) {
        List<ClientWorldFingerprintIndex.ChunkFingerprint> out = new ArrayList<>(snapshots.size());
        for (int i = 0, n = snapshots.size(); i < n; i++) {
            ClientWorldFingerprintIndex.ChunkFingerprint fp = snapshots.get(i).fingerprint();
            if (fp.isInformative()) {
                out.add(fp);
            }
        }
        return out;
    }

    private void switchSubWorldInPlace(@NonNull WorldClient world, String worldTypeOverride, List<ClientChunkSnapshot1_12> freshSnapshots) {
        DetachedSession detached = this.detachActiveSession();
        if (detached != null) {
            detached.closeQuietly(this.fp2);
        }
        this.storageOpenFailedForWorld = false;
        this.worldObservedAtTick = this.clientTickCounter;

        // Replace loadedSnapshots with only the fresh post-switch snapshots (and re-mark remaining loaded chunks dirty)
        // so leftover pre-switch chunks from the old sub-world cannot poison resolveOrCreate or pollute the new DB.
        this.loadedSnapshots.clear();
        this.dirtyChunkReadyTick.clear();
        if (freshSnapshots != null && !freshSnapshots.isEmpty()) {
            for (ClientChunkSnapshot1_12 snap : freshSnapshots) {
                this.loadedSnapshots.put(BinMath.packXY(snap.cx(), snap.cz()), snap);
            }
        }
        this.markAllLoadedChunksDirty(world);
        for (ClientChunkSnapshot1_12 snap : this.loadedSnapshots.values()) {
            this.dirtyChunkReadyTick.remove(BinMath.packXY(snap.cx(), snap.cz()));
        }

        EntityPlayerSP player = this.mc.player;
        if (player != null) {
            if (!this.loadedSnapshots.isEmpty()) {
                this.openEngineForSnapshots(world, player, worldTypeOverride, this.loadedSnapshots.values());
            } else {
                // World type changed immediately on respawn before new chunks arrived; let tryStartEngineForWorld wait briefly.
                this.pendingRespawnWorldType = worldTypeOverride;
            }
        }
    }

    private void beginInPlaceConflictCheck(boolean respawnTriggered, boolean spawnChanged, String respawnWorldType) {
        this.checkingInPlaceConflict = true;
        this.inPlaceRespawnTriggered = this.inPlaceRespawnTriggered || respawnTriggered;
        this.inPlaceSpawnChanged = this.inPlaceSpawnChanged || spawnChanged;
        if (respawnWorldType != null && !respawnWorldType.isEmpty()) {
            this.pendingRespawnWorldType = respawnWorldType;
        }
        this.inPlaceCheckStartedTick = this.clientTickCounter;
        this.inPlaceConflictBuffered.clear();
    }

    private void clearInPlaceConflictState() {
        this.checkingInPlaceConflict = false;
        this.inPlaceRespawnTriggered = false;
        this.inPlaceSpawnChanged = false;
        this.inPlaceCheckStartedTick = -1L;
        this.pendingRespawnWorldType = null;
        this.inPlaceConflictBuffered.clear();
    }

    private void tryEnqueueQuadsAround(@NonNull ClientOnlyTileEngine1_12 engine, int cx, int cz) {
        // A chunk (cx, cz) participates in the 2x2 quads of L0 tile columns (cx, cz), (cx+1, cz), (cx, cz+1), (cx+1, cz+1)
        for (int dx = 0; dx <= 1; dx++) {
            for (int dz = 0; dz <= 1; dz++) {
                int tx = cx + dx;
                int tz = cz + dz;
                ClientChunkSnapshot1_12 c00 = this.loadedSnapshots.get(BinMath.packXY(tx - 1, tz - 1));
                if (c00 == null) {
                    continue;
                }
                ClientChunkSnapshot1_12 c01 = this.loadedSnapshots.get(BinMath.packXY(tx - 1, tz));
                if (c01 == null) {
                    continue;
                }
                ClientChunkSnapshot1_12 c10 = this.loadedSnapshots.get(BinMath.packXY(tx, tz - 1));
                if (c10 == null) {
                    continue;
                }
                ClientChunkSnapshot1_12 c11 = this.loadedSnapshots.get(BinMath.packXY(tx, tz));
                if (c11 == null) {
                    continue;
                }
                engine.enqueueL0Column(tx, tz, c00, c01, c10, c11);
            }
        }
    }

    private void markChunkDirtyAt(int cx, int cz, long readyTick) {
        long key = BinMath.packXY(cx, cz);
        this.dirtyChunkReadyTick.put(key, readyTick);
    }

    private void markAllLoadedChunksDirty(@NonNull WorldClient world) {
        IChunkProvider provider = world.getChunkProvider();
        if (provider instanceof ATChunkProviderClient1_12) {
            Long2ObjectMap<Chunk> loaded = ((ATChunkProviderClient1_12) provider).getLoadedChunks();
            if (loaded != null) {
                for (Chunk chunk : loaded.values()) {
                    if (chunk != null && !chunk.isEmpty()) {
                        this.dirtyChunkReadyTick.put(BinMath.packXY(chunk.x, chunk.z), this.clientTickCounter);
                    }
                }
            }
        }
    }

    private void resetForWorldChange(WorldClient newWorld) {
        DetachedSession detached = this.detachActiveSession();
        if (detached != null) {
            detached.closeQuietly(this.fp2);
        }
        this.trackedWorld = newWorld;
        this.worldObservedAtTick = newWorld != null ? this.clientTickCounter : -1L;
        this.storageOpenFailedForWorld = false;
        this.currentSpawnPoint = null;
        this.lastPlayerX = Double.NaN;
        this.lastPlayerZ = Double.NaN;
        this.clearInPlaceConflictState();
        this.loadedSnapshots.clear();
        this.dirtyChunkReadyTick.clear();
    }

    private DetachedSession detachActiveSession() {
        synchronized (this.lifecycleLock) {
            return this.detachActiveSessionLocked();
        }
    }

    private DetachedSession detachActiveSessionLocked() {
        ClientOnlyTileEngine1_12 engine = this.activeEngine;
        ClientWorldFingerprintIndex index = this.activeFingerprintIndex;
        int dimId = this.activeDimId;
        Path beaconFile = this.activeBeaconFile;

        this.activeEngine = null;
        this.activeFingerprintIndex = null;
        this.activeBeaconFile = null;

        if (engine == null && index == null && beaconFile == null) {
            return null;
        }
        return new DetachedSession(engine, index, dimId, beaconFile);
    }

    private String resolveCurrentServerKey() {
        ServerData data = this.mc.getCurrentServerData();
        if (data != null) {
            return ServerCachePaths.resolveServerKey(data.serverIP, data.serverName, data.isOnLAN());
        }
        NetworkManager netManager = ((ATNetHandlerPlayClient1_12) this.netHandler).getNetManager();
        if (netManager != null) {
            SocketAddress remote = netManager.getRemoteAddress();
            if (remote != null) {
                String raw = remote.toString();
                // SocketAddress.toString() often looks like "example.com/1.2.3.4:25565" or "/127.0.0.1:25565"
                int slash = raw.indexOf('/');
                if (slash == 0) {
                    raw = raw.substring(1);
                } else if (slash > 0) {
                    int colon = raw.lastIndexOf(':');
                    String host = raw.substring(0, slash);
                    String portPart = colon > slash ? raw.substring(colon) : "";
                    raw = host + portPart;
                }
                return ServerCachePaths.resolveServerKey(raw, null, false);
            }
        }
        return "unknown_server";
    }

    private boolean isLocalServer() {
        return this.mc.isIntegratedServerRunning() || this.mc.isSingleplayer();
    }

    @Override
    public void close() {
        this.closed = true;
        DetachedSession detached = this.detachActiveSession();
        if (detached != null) {
            detached.closeQuietly(this.fp2);
        }
        this.trackedWorld = null;
        this.loadedSnapshots.clear();
        this.dirtyChunkReadyTick.clear();
    }
}
