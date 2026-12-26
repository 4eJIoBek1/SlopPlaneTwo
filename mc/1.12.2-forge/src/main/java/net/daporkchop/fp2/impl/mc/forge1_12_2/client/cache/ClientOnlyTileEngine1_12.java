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

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import lombok.Getter;
import lombok.NonNull;
import net.daporkchop.fp2.api.storage.FStorage;
import net.daporkchop.fp2.api.storage.FStorageException;
import net.daporkchop.fp2.api.storage.external.FStorageCategory;
import net.daporkchop.fp2.api.storage.external.FStorageCategoryFactory;
import net.daporkchop.fp2.api.util.Identifier;
import net.daporkchop.fp2.api.util.math.IntAxisAlignedBB;
import net.daporkchop.fp2.api.world.level.GenerationNotAllowedException;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.core.client.world.AbstractWorldClient;
import net.daporkchop.fp2.core.config.FP2Config;
import net.daporkchop.fp2.core.engine.DirectTilePosAccess;
import net.daporkchop.fp2.core.engine.EngineConstants;
import net.daporkchop.fp2.core.engine.Tile;
import net.daporkchop.fp2.core.engine.TileCoordLimits;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.api.ctx.IFarClientContext;
import net.daporkchop.fp2.core.engine.api.server.storage.FTileStorage;
import net.daporkchop.fp2.core.engine.ctx.ClientContext;
import net.daporkchop.fp2.core.engine.server.gen.exact.VanillaVoxelGenerator;
import net.daporkchop.fp2.core.engine.server.scale.VoxelScalerClustering;
import net.daporkchop.fp2.core.engine.server.storage.DefaultTileStorage;
import net.daporkchop.fp2.core.engine.server.tracking.Tracker;
import net.daporkchop.fp2.core.engine.tile.ITileMetadata;
import net.daporkchop.fp2.core.engine.tile.ITileSnapshot;
import net.daporkchop.fp2.core.engine.tile.TileSnapshot;
import net.daporkchop.fp2.core.storage.rocks.RocksStorage;
import net.daporkchop.fp2.impl.mc.forge1_12_2.FP2Forge1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.world.FWorldClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.world.level.FLevelClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.world.registry.GameRegistry1_12;
import net.daporkchop.lib.common.math.BinMath;
import net.daporkchop.lib.common.misc.threadfactory.PThreadFactories;
import net.daporkchop.lib.common.pool.recycler.Recycler;
import net.daporkchop.lib.common.util.PorkUtil;
import net.daporkchop.lib.primitive.list.LongList;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.lang.Math.*;
import static net.daporkchop.fp2.core.debug.FP2Debug.*;
import static net.daporkchop.fp2.core.engine.EngineConstants.*;
import static net.daporkchop.fp2.core.util.math.MathUtil.*;
import static net.daporkchop.lib.common.math.PMath.*;

/**
 * Self-contained client-side LOD tile engine for remote servers without FP2.
 * <p>
 * Reuses FP2's own {@link RocksStorage}, {@link DefaultTileStorage}, {@link VanillaVoxelGenerator},
 * {@link VoxelScalerClustering}, and {@link ClientContext} rendering pipeline so cached multiplayer
 * terrain looks and behaves identically to singleplayer/server FP2.
 */
@SideOnly(Side.CLIENT)
public final class ClientOnlyTileEngine1_12 implements AutoCloseable {
    private static final int HORIZONTAL_LIMIT = 30_000_000;
    private static final int MIN_CACHE_SCALE_LEVEL = 6; // Always maintain at least L0..L6 (up to 16k+ blocks)
    private static final int DB_TIMESTAMP_BATCH_SIZE = 256;
    private static final int DB_SNAPSHOT_BATCH_SIZE = 32; // caps DefaultTileStorage off-heap scratch to ~3 MiB/thread
    private static final int SCALE_BATCH_SIZE = 64;
    private static final double UPDATE_TRIGGER_DISTANCE_SQUARED = sq(T_VOXELS >> 1);
    private static final AtomicLong SESSION_ID_COUNTER = new AtomicLong(1_000_000L);

    private static final class TrackingWindow {
        final double x;
        final double y;
        final double z;
        final int cutoffTiles;
        final int minLevel;
        final int maxLevel; // exclusive

        TrackingWindow(double x, double y, double z, int cutoffTiles, int minLevel, int maxLevel) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.cutoffTiles = cutoffTiles;
            this.minLevel = minLevel;
            this.maxLevel = maxLevel;
        }

        boolean isVisible(@NonNull TilePos pos, @NonNull TileCoordLimits coordLimits) {
            int lvl = pos.level();
            if (lvl < this.minLevel || lvl >= this.maxLevel || !coordLimits.contains(pos)) {
                return false;
            }
            int baseX = asrRound(floorI(this.x), T_SHIFT + lvl);
            int baseY = asrRound(floorI(this.y), T_SHIFT + lvl);
            int baseZ = asrRound(floorI(this.z), T_SHIFT + lvl);
            return abs(pos.x() - baseX) <= this.cutoffTiles
                    && abs(pos.y() - baseY) <= this.cutoffTiles
                    && abs(pos.z() - baseZ) <= this.cutoffTiles;
        }

        boolean shouldTriggerUpdate(@NonNull TrackingWindow next) {
            return this.cutoffTiles != next.cutoffTiles
                    || this.minLevel != next.minLevel
                    || this.maxLevel != next.maxLevel
                    || sq(this.x - next.x) + sq(this.y - next.y) + sq(this.z - next.z) >= UPDATE_TRIGGER_DISTANCE_SQUARED;
        }
    }

    private static final class PendingL0Column {
        final int tileX;
        final int tileZ;
        final long timestamp;
        final ClientChunkSnapshot1_12 c00;
        final ClientChunkSnapshot1_12 c01;
        final ClientChunkSnapshot1_12 c10;
        final ClientChunkSnapshot1_12 c11;

        PendingL0Column(int tileX, int tileZ, long timestamp,
                        ClientChunkSnapshot1_12 c00, ClientChunkSnapshot1_12 c01,
                        ClientChunkSnapshot1_12 c10, ClientChunkSnapshot1_12 c11) {
            this.tileX = tileX;
            this.tileZ = tileZ;
            this.timestamp = timestamp;
            this.c00 = c00;
            this.c01 = c01;
            this.c10 = c10;
            this.c11 = c11;
        }
    }

    private final FP2Forge1_12 fp2;
    private final FWorldClient1_12 fWorldClient;
    private final WorldClient mcWorld;
    @Getter
    private final Path worldDir;

    private final FGameRegistry registry;
    private final IntAxisAlignedBB blockCoordLimits;
    private final TileCoordLimits tileCoordLimits;

    private final FStorage rocksStorage;
    private final FStorageCategory levelCategory;
    private final FTileStorage tileStorage;

    private final VanillaVoxelGenerator exactGenerator;
    private final VoxelScalerClustering scaler;

    private final Identifier levelId;
    private final FLevelClient1_12 levelClient;
    @Getter
    private final ClientContext clientContext;

    private final ReentrantReadWriteLock storageLock = new ReentrantReadWriteLock();
    private final Object visibilityLock = new Object();
    private final Set<TilePos> sentToClient = DirectTilePosAccess.newPositionHashSet();
    @SuppressWarnings("unchecked")
    private final Set<TilePos>[] loadedNonEmptyByLevel = new Set[MAX_LODS];

    private final Object l0QueueLock = new Object();
    private final Long2ObjectOpenHashMap<PendingL0Column> pendingL0Columns = new Long2ObjectOpenHashMap<>();
    private final AtomicInteger inFlightL0Columns = new AtomicInteger(0);

    private final Object scaleLock = new Object();
    @SuppressWarnings("unchecked")
    private final Set<TilePos>[] dirtyScaleByLevel = new Set[MAX_LODS];
    private final AtomicBoolean scaleScheduled = new AtomicBoolean(false);

    private final ExecutorService ingestExecutor;
    private final ExecutorService trackerExecutor;

    private final AtomicLong nextTimestamp = new AtomicLong(Math.max(System.currentTimeMillis(), 1L));
    private final AtomicBoolean trackerScheduled = new AtomicBoolean(false);

    private volatile FP2Config effectiveConfig;
    private volatile TrackingWindow desiredTracking;
    private volatile TrackingWindow appliedTracking;
    private volatile long lastTrackDurationNanos;
    private volatile boolean closed = false;
    private final AtomicBoolean renderContextClosed = new AtomicBoolean(false);
    private final AtomicBoolean storageClosed = new AtomicBoolean(false);

    public ClientOnlyTileEngine1_12(
            @NonNull FP2Forge1_12 fp2,
            @NonNull FWorldClient1_12 fWorldClient,
            @NonNull WorldClient mcWorld,
            @NonNull Path worldDir,
            @NonNull FP2Config effectiveConfig) throws FStorageException {
        this.fp2 = fp2;
        this.fWorldClient = fWorldClient;
        this.mcWorld = mcWorld;
        this.worldDir = worldDir;
        this.effectiveConfig = effectiveConfig;

        for (int i = 0; i < MAX_LODS; i++) {
            this.loadedNonEmptyByLevel[i] = DirectTilePosAccess.newPositionHashSet();
            this.dirtyScaleByLevel[i] = new ObjectOpenHashSet<>();
        }

        this.registry = GameRegistry1_12.get();
        int maxY = Math.max(1, mcWorld.getHeight());
        this.blockCoordLimits = new IntAxisAlignedBB(-HORIZONTAL_LIMIT, 0, -HORIZONTAL_LIMIT, HORIZONTAL_LIMIT + 1, maxY, HORIZONTAL_LIMIT + 1);
        this.tileCoordLimits = new TileCoordLimits(this.blockCoordLimits);

        int seaLevel = mcWorld.getSeaLevel();
        this.exactGenerator = new VanillaVoxelGenerator(this.registry, seaLevel);
        this.scaler = new VoxelScalerClustering(this.registry, seaLevel);

        FStorage openedStorage = null;
        FStorageCategory openedCategory = null;
        FTileStorage openedTiles = null;
        FLevelClient1_12 loadedLevel = null;
        ClientContext createdContext = null;
        Identifier chosenLevelId = null;

        try {
            openedStorage = RocksStorage.open(worldDir.resolve("fp2"), fp2.globalConfig());
            byte[] registryToken = this.registry.registryToken();
            openedCategory = openedStorage.openOrCreateCategory("level_client", callback -> {
                callback.setToken(registryToken);
                Optional<byte[]> existingToken = callback.getExistingToken();
                return !existingToken.isPresent() || Arrays.equals(registryToken, existingToken.get())
                        ? FStorageCategoryFactory.ConfigurationResult.CREATE_IF_MISSING
                        : FStorageCategoryFactory.ConfigurationResult.DELETE_EXISTING_AND_CREATE;
            });
            openedTiles = openedCategory.openOrCreateItem("tiles", DefaultTileStorage.factory());

            chosenLevelId = resolveLevelIdentifier(mcWorld);
            AbstractWorldClient.COORD_LIMITS_HACK.set(this.blockCoordLimits);
            try {
                loadedLevel = fWorldClient.loadLevel(chosenLevelId, mcWorld);
                createdContext = new ClientContext(fp2, loadedLevel, effectiveConfig, SESSION_ID_COUNTER.incrementAndGet());
            } finally {
                AbstractWorldClient.COORD_LIMITS_HACK.remove();
            }
        } catch (Throwable t) {
            if (createdContext != null) {
                try {
                    createdContext.close();
                } catch (Throwable t1) {
                    t.addSuppressed(t1);
                }
            }
            if (loadedLevel != null && chosenLevelId != null) {
                try {
                    fWorldClient.unloadLevel(chosenLevelId);
                } catch (Throwable t1) {
                    t.addSuppressed(t1);
                }
            }
            if (openedTiles != null) {
                try {
                    openedTiles.close();
                } catch (Throwable t1) {
                    t.addSuppressed(t1);
                }
            }
            if (openedCategory != null) {
                try {
                    openedCategory.close();
                } catch (Throwable t1) {
                    t.addSuppressed(t1);
                }
            }
            if (openedStorage != null) {
                try {
                    openedStorage.close();
                } catch (Throwable t1) {
                    t.addSuppressed(t1);
                }
            }
            if (t instanceof FStorageException) {
                throw (FStorageException) t;
            }
            throw new RuntimeException("Failed to initialize client-only tile engine at " + worldDir, t);
        }

        this.rocksStorage = openedStorage;
        this.levelCategory = openedCategory;
        this.tileStorage = openedTiles;
        this.levelId = chosenLevelId;
        this.levelClient = loadedLevel;
        this.clientContext = createdContext;

        int workerThreads = Math.max(1, Math.min(fp2.globalConfig().performance().terrainThreads(), Math.max(2, PorkUtil.CPU_COUNT >> 1)));
        this.ingestExecutor = Executors.newFixedThreadPool(workerThreads, PThreadFactories.builder()
                .daemon().minPriority().collapsingId()
                .name("FP2 ClientCache Worker #%d").build());
        this.trackerExecutor = Executors.newSingleThreadExecutor(PThreadFactories.builder()
                .daemon().minPriority()
                .name("FP2 ClientCache Tracker").build());
    }

    private static Identifier resolveLevelIdentifier(@NonNull WorldClient worldClient) {
        try {
            return FP2Forge1_12.getIdentifierForWorld(worldClient);
        } catch (IllegalStateException ignored) {
            // Fallback for modded servers with duplicate DimensionType names
            return Identifier.fromLenient("minecraft", "dim_" + worldClient.provider.getDimension());
        }
    }

    public FP2Config activeConfig() {
        return this.effectiveConfig;
    }

    public IFarClientContext activeContext() {
        return this.closed ? null : this.clientContext;
    }

    public Tracker.Stats debugTrackerStats() {
        int loaded;
        int nonEmpty = 0;
        synchronized (this.visibilityLock) {
            loaded = this.sentToClient.size();
            for (int i = 0; i < MAX_LODS; i++) {
                nonEmpty += this.loadedNonEmptyByLevel[i].size();
            }
        }
        int queued;
        synchronized (this.l0QueueLock) {
            queued = this.pendingL0Columns.size();
        }
        int dirtyScale = 0;
        synchronized (this.scaleLock) {
            for (int i = 1; i < MAX_LODS; i++) {
                dirtyScale += this.dirtyScaleByLevel[i].size();
            }
        }
        long dur = this.lastTrackDurationNanos;
        return new Tracker.Stats(loaded, this.inFlightL0Columns.get(), queued + dirtyScale, nonEmpty, dur, dur);
    }

    /**
     * Updates the active effective configuration (cutoff distance, LoD levels, etc.) live.
     */
    public void updateConfig(@NonNull FP2Config newEffectiveConfig, double playerX, double playerY, double playerZ) {
        if (this.closed) {
            return;
        }
        this.effectiveConfig = newEffectiveConfig;
        this.clientContext.notifyConfigChange(newEffectiveConfig);
        this.updatePlayerPosition(playerX, playerY, playerZ);
    }

    /**
     * Updates player tracking position; triggers an asynchronous tracker pass when movement or config crosses the threshold.
     */
    public void updatePlayerPosition(double playerX, double playerY, double playerZ) {
        if (this.closed) {
            return;
        }
        FP2Config cfg = this.effectiveConfig;
        int minLevel = FP2_DEBUG && !cfg.debug().levelZeroTracking() ? 1 : 0;
        int maxLevel = Math.max(minLevel + 1, Math.min(MAX_LODS, cfg.maxLevels()));
        TrackingWindow next = new TrackingWindow(playerX, playerY, playerZ, asrRound(cfg.cutoffDistance(), T_SHIFT), minLevel, maxLevel);

        TrackingWindow prev = this.desiredTracking;
        if (prev == null || prev.shouldTriggerUpdate(next)) {
            this.desiredTracking = next;
            this.scheduleTrackerUpdate();
        }
    }

    /**
     * Schedules L0 tile generation for a 2x2 chunk column quad {@code (tileX-1..tileX, tileZ-1..tileZ)}.
     */
    public void enqueueL0Column(
            int tileX, int tileZ,
            @NonNull ClientChunkSnapshot1_12 c00,
            @NonNull ClientChunkSnapshot1_12 c01,
            @NonNull ClientChunkSnapshot1_12 c10,
            @NonNull ClientChunkSnapshot1_12 c11) {
        if (this.closed) {
            return;
        }
        long key = BinMath.packXY(tileX, tileZ);
        long ts = this.allocateTimestamp();
        boolean submit;
        synchronized (this.l0QueueLock) {
            submit = this.pendingL0Columns.put(key, new PendingL0Column(tileX, tileZ, ts, c00, c01, c10, c11)) == null;
        }
        if (submit) {
            try {
                this.ingestExecutor.execute(() -> this.processL0Column(key));
            } catch (RuntimeException ignored) {
                synchronized (this.l0QueueLock) {
                    this.pendingL0Columns.remove(key);
                }
            }
        }
    }

    /**
     * Requests a coarse LOD scaling pass if dirty tiles are waiting.
     */
    public void tickScaling() {
        if (this.closed) {
            return;
        }
        boolean hasDirty = false;
        synchronized (this.scaleLock) {
            int maxLvl = this.maxScaleLevel();
            for (int lvl = 1; lvl <= maxLvl; lvl++) {
                if (!this.dirtyScaleByLevel[lvl].isEmpty()) {
                    hasDirty = true;
                    break;
                }
            }
        }
        if (hasDirty && this.scaleScheduled.compareAndSet(false, true)) {
            try {
                this.ingestExecutor.execute(this::runScalingPass);
            } catch (RuntimeException ignored) {
                this.scaleScheduled.set(false);
            }
        }
    }

    /**
     * Clears all persisted cached tiles and unloads all tiles from the client cache (debug Ctrl+9 action).
     */
    public void dropAllTiles() {
        if (this.closed) {
            return;
        }
        this.storageLock.readLock().lock();
        try {
            if (this.closed) {
                return;
            }
            synchronized (this.l0QueueLock) {
                this.pendingL0Columns.clear();
            }
            synchronized (this.scaleLock) {
                for (int i = 0; i < MAX_LODS; i++) {
                    this.dirtyScaleByLevel[i].clear();
                }
            }
            this.tileStorage.clear();
            this.appliedTracking = null;
            synchronized (this.visibilityLock) {
                if (!this.sentToClient.isEmpty()) {
                    Set<TilePos> toUnload = DirectTilePosAccess.clonePositionsAsHashSet(this.sentToClient);
                    this.sentToClient.clear();
                    for (int i = 0; i < MAX_LODS; i++) {
                        this.loadedNonEmptyByLevel[i].clear();
                    }
                    if (!this.closed) {
                        this.clientContext.tileCache().unloadTiles(toUnload);
                    }
                }
            }
        } finally {
            this.storageLock.readLock().unlock();
        }
    }

    private int maxScaleLevel() {
        return Math.min(MAX_LODS - 1, Math.max(this.effectiveConfig.maxLevels() - 1, MIN_CACHE_SCALE_LEVEL));
    }

    private long allocateTimestamp() {
        return this.nextTimestamp.updateAndGet(prev -> Math.max(prev + 1L, System.currentTimeMillis()));
    }

    private void scheduleTrackerUpdate() {
        if (this.closed) {
            return;
        }
        if (this.trackerScheduled.compareAndSet(false, true)) {
            try {
                this.trackerExecutor.execute(this::runTrackerLoop);
            } catch (RuntimeException ignored) {
                this.trackerScheduled.set(false);
            }
        }
    }

    private void runTrackerLoop() {
        try {
            while (!this.closed) {
                this.trackerScheduled.set(false);
                TrackingWindow target = this.desiredTracking;
                if (target == null || target == this.appliedTracking) {
                    return;
                }
                this.applyTrackingWindow(target);
            }
        } catch (Throwable t) {
            if (!this.closed) {
                this.fp2.log().warn("Error in client-side cache tracker", t);
            }
        }
    }

    private void applyTrackingWindow(@NonNull TrackingWindow target) {
        long startNanos = System.nanoTime();
        TrackingWindow prev = this.appliedTracking;

        // 1. Unload any currently sent tiles that are no longer visible in target.
        // Note: TilePosHashSet extends SimpleSet whose iterator() copies into a temp ArrayList (it.remove() is a no-op).
        Set<TilePos> removed = DirectTilePosAccess.newPositionHashSet();
        boolean unloadedAny = false;
        synchronized (this.visibilityLock) {
            if (this.closed) {
                return;
            }
            this.sentToClient.forEach(pos -> {
                if (!target.isVisible(pos, this.tileCoordLimits)) {
                    this.loadedNonEmptyByLevel[pos.level()].remove(pos);
                    removed.add(pos);
                }
            });
            if (!removed.isEmpty()) {
                this.sentToClient.removeAll(removed);
                unloadedAny = true;
                this.clientContext.tileCache().unloadTiles(removed);
            }
        }

        // 2. Collect newly visible positions per level (coarsest -> finest so parent non-empty info is known first).
        this.storageLock.readLock().lock();
        try {
            if (this.closed) {
                return;
            }
            int playerX = floorI(target.x);
            int playerY = floorI(target.y);
            int playerZ = floorI(target.z);

            List<ITileSnapshot> toSend = new ArrayList<>(DB_TIMESTAMP_BATCH_SIZE);

            for (int lvl = target.maxLevel - 1; lvl >= target.minLevel; lvl--) {
                if (this.closed || this.desiredTracking != target) {
                    if (unloadedAny) {
                        // Step 1 already unloaded tiles from prev; clear appliedTracking so the next pass reloads everything cleanly.
                        this.appliedTracking = null;
                    }
                    return; // Superseded by newer player position/config
                }

                int baseX = asrRound(playerX, T_SHIFT + lvl);
                int baseY = asrRound(playerY, T_SHIFT + lvl);
                int baseZ = asrRound(playerZ, T_SHIFT + lvl);

                TilePos limMin = this.tileCoordLimits.min(lvl);
                TilePos limMax = this.tileCoordLimits.max(lvl);
                int minX = max(baseX - target.cutoffTiles, limMin.x());
                int minY = max(baseY - target.cutoffTiles, limMin.y());
                int minZ = max(baseZ - target.cutoffTiles, limMin.z());
                int maxX = min(baseX + target.cutoffTiles, limMax.x() - 1);
                int maxY = min(baseY + target.cutoffTiles, limMax.y() - 1);
                int maxZ = min(baseZ + target.cutoffTiles, limMax.z() - 1);

                List<TilePos> queryBatch = new ArrayList<>(DB_TIMESTAMP_BATCH_SIZE);
                for (int x = minX; x <= maxX; x++) {
                    for (int y = minY; y <= maxY; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            TilePos pos = new TilePos(lvl, x, y, z);
                            if (prev != null && prev.isVisible(pos, this.tileCoordLimits)) {
                                continue; // Already visible in previous window
                            }
                            queryBatch.add(pos);
                            if (queryBatch.size() >= DB_TIMESTAMP_BATCH_SIZE) {
                                this.loadBatchFromStorage(queryBatch, target, toSend);
                                queryBatch.clear();
                                if (this.closed || this.desiredTracking != target) {
                                    if (unloadedAny) {
                                        this.appliedTracking = null;
                                    }
                                    return;
                                }
                            }
                        }
                    }
                }
                if (!queryBatch.isEmpty()) {
                    this.loadBatchFromStorage(queryBatch, target, toSend);
                    queryBatch.clear();
                }
            }

            if (!toSend.isEmpty()) {
                this.flushLoadedSnapshotsLocked(toSend, target);
            }
        } finally {
            this.storageLock.readLock().unlock();
        }

        this.appliedTracking = target;
        this.lastTrackDurationNanos = System.nanoTime() - startNanos;
    }

    private void loadBatchFromStorage(@NonNull List<TilePos> positions, @NonNull TrackingWindow target, @NonNull List<ITileSnapshot> toSend) {
        // Pre-filter via lightweight timestamp lookup (8 bytes/key) so unexplored air/void never reads the data column
        // or allocates a large multiSnapshot off-heap scratch buffer.
        LongList timestamps = this.tileStorage.multiTimestamp(positions);
        List<TilePos> existingPositions = null;
        List<TilePos> missingPositions = null;
        for (int i = 0, n = positions.size(); i < n; i++) {
            TilePos pos = positions.get(i);
            if (timestamps.get(i) != ITileMetadata.TIMESTAMP_BLANK) {
                if (existingPositions == null) {
                    existingPositions = new ArrayList<>();
                }
                existingPositions.add(pos);
            } else {
                if (missingPositions == null) {
                    missingPositions = new ArrayList<>();
                }
                missingPositions.add(pos);
            }
        }

        if (existingPositions != null) {
            for (int off = 0, total = existingPositions.size(); off < total; off += DB_SNAPSHOT_BATCH_SIZE) {
                if (this.closed || this.desiredTracking != target) {
                    return;
                }
                int end = Math.min(total, off + DB_SNAPSHOT_BATCH_SIZE);
                List<TilePos> sub = existingPositions.subList(off, end);
                List<ITileSnapshot> snapshots = this.tileStorage.multiSnapshot(sub);
                synchronized (this.visibilityLock) {
                    if (this.closed || this.desiredTracking != target) {
                        return;
                    }
                    for (int i = 0, n = sub.size(); i < n; i++) {
                        TilePos pos = sub.get(i);
                        ITileSnapshot snap = snapshots.get(i);
                        if (snap != null && !snap.isEmpty()) {
                            boolean newlyLoaded = this.loadedNonEmptyByLevel[pos.level()].add(pos);
                            boolean newlySent = this.sentToClient.add(pos);
                            if (newlyLoaded || newlySent) {
                                toSend.add(snap);
                            }
                            if (pos.level() > target.minLevel) {
                                this.ensureChildPlaceholdersLocked(pos, target, toSend);
                            }
                        } else if (pos.level() + 1 < target.maxLevel && this.hasLoadedNonEmptyParentLocked(pos)) {
                            if (this.sentToClient.add(pos)) {
                                toSend.add(TileSnapshot.of(pos, 1L));
                            }
                        }
                    }
                    if (toSend.size() >= DB_TIMESTAMP_BATCH_SIZE) {
                        this.clientContext.tileCache().receiveTiles(toSend);
                        toSend.clear();
                    }
                }
            }
        }

        if (missingPositions != null) {
            synchronized (this.visibilityLock) {
                if (this.closed || this.desiredTracking != target) {
                    return;
                }
                for (int i = 0, n = missingPositions.size(); i < n; i++) {
                    TilePos pos = missingPositions.get(i);
                    if (pos.level() + 1 < target.maxLevel && this.hasLoadedNonEmptyParentLocked(pos)) {
                        if (this.sentToClient.add(pos)) {
                            toSend.add(TileSnapshot.of(pos, 1L));
                        }
                    }
                }
                if (toSend.size() >= DB_TIMESTAMP_BATCH_SIZE) {
                    this.clientContext.tileCache().receiveTiles(toSend);
                    toSend.clear();
                }
            }
        }
    }

    private void flushLoadedSnapshotsLocked(@NonNull List<ITileSnapshot> toSend, @NonNull TrackingWindow target) {
        synchronized (this.visibilityLock) {
            if (!this.closed && this.desiredTracking == target && !toSend.isEmpty()) {
                this.clientContext.tileCache().receiveTiles(toSend);
            }
            toSend.clear();
        }
    }

    private boolean hasLoadedNonEmptyParentLocked(@NonNull TilePos childPos) {
        int parentLevel = childPos.level() + 1;
        if (parentLevel >= MAX_LODS) {
            return false;
        }
        Set<TilePos> parents = this.loadedNonEmptyByLevel[parentLevel];
        if (parents.isEmpty()) {
            return false;
        }
        // BakeManager checks parent.down().allPositionsInBB(1, 3), i.e. child in [px*2 - 1 .. px*2 + 3].
        // Exact integer inverse: px in [(child - 2) >> 1 .. (child + 1) >> 1].
        int minPx = (childPos.x() - 2) >> 1;
        int maxPx = (childPos.x() + 1) >> 1;
        int minPy = (childPos.y() - 2) >> 1;
        int maxPy = (childPos.y() + 1) >> 1;
        int minPz = (childPos.z() - 2) >> 1;
        int maxPz = (childPos.z() + 1) >> 1;
        for (int px = minPx; px <= maxPx; px++) {
            for (int py = minPy; py <= maxPy; py++) {
                for (int pz = minPz; pz <= maxPz; pz++) {
                    if (parents.contains(new TilePos(parentLevel, px, py, pz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Ensures that every child tile checked by {@link net.daporkchop.fp2.core.engine.client.BakeManager} for hiding
     * {@code parentPos} that lies inside the active tracking window is present in {@code FarTileCache} (using an empty
     * placeholder if not yet loaded), preventing coarse/fine double-rendering and z-fighting.
     */
    private void ensureChildPlaceholdersLocked(@NonNull TilePos parentPos, @NonNull TrackingWindow window, @NonNull List<ITileSnapshot> toSend) {
        int childLevel = parentPos.level() - 1;
        if (childLevel < window.minLevel) {
            return;
        }
        int baseX = parentPos.x() << 1;
        int baseY = parentPos.y() << 1;
        int baseZ = parentPos.z() << 1;
        for (int dx = -1; dx <= 3; dx++) {
            for (int dy = -1; dy <= 3; dy++) {
                for (int dz = -1; dz <= 3; dz++) {
                    TilePos child = new TilePos(childLevel, baseX + dx, baseY + dy, baseZ + dz);
                    if (window.isVisible(child, this.tileCoordLimits) && this.sentToClient.add(child)) {
                        toSend.add(TileSnapshot.of(child, 1L));
                    }
                }
            }
        }
    }

    private void processL0Column(long key) {
        this.inFlightL0Columns.incrementAndGet();
        try {
            PendingL0Column col;
            synchronized (this.l0QueueLock) {
                col = this.pendingL0Columns.remove(key);
            }
            if (col == null || this.closed) {
                return;
            }

            this.storageLock.readLock().lock();
            try {
                if (this.closed) {
                    return;
                }

                int minTileY = this.tileCoordLimits.min(0).y();
                int maxTileY = this.tileCoordLimits.max(0).y() - 1;

                // Union of non-empty section masks across all 4 chunks, expanded by +-1 in Y for cross-section faces
                int unionMask = col.c00.nonEmptySectionMask()
                        | col.c01.nonEmptySectionMask()
                        | col.c10.nonEmptySectionMask()
                        | col.c11.nonEmptySectionMask();
                int expandedMask = unionMask | (unionMask << 1) | (unionMask >>> 1);

                // Also check if any inactive section previously existed in storage (so mined-out sky/air sections get cleared!)
                List<TilePos> inactivePositions = null;
                List<TilePos> genPositions = new ArrayList<>(maxTileY - minTileY + 1);
                for (int ty = minTileY; ty <= maxTileY; ty++) {
                    TilePos pos = new TilePos(0, col.tileX, ty, col.tileZ);
                    boolean sectionActive = ty >= 0 && ty < 32 && (expandedMask & (1 << ty)) != 0;
                    if (sectionActive) {
                        genPositions.add(pos);
                    } else {
                        if (inactivePositions == null) {
                            inactivePositions = new ArrayList<>();
                        }
                        inactivePositions.add(pos);
                    }
                }
                if (inactivePositions != null && !inactivePositions.isEmpty()) {
                    LongList inactiveTs = this.tileStorage.multiTimestamp(inactivePositions);
                    List<TilePos> maybeNonEmpty = null;
                    for (int i = 0, n = inactivePositions.size(); i < n; i++) {
                        if (inactiveTs.get(i) != ITileMetadata.TIMESTAMP_BLANK) {
                            if (maybeNonEmpty == null) {
                                maybeNonEmpty = new ArrayList<>();
                            }
                            maybeNonEmpty.add(inactivePositions.get(i));
                        }
                    }
                    if (maybeNonEmpty != null) {
                        List<ITileSnapshot> snaps = this.tileStorage.multiSnapshot(maybeNonEmpty);
                        for (int i = 0, n = maybeNonEmpty.size(); i < n; i++) {
                            ITileSnapshot existing = snaps.get(i);
                            if (existing != null && !existing.isEmpty()) {
                                genPositions.add(maybeNonEmpty.get(i));
                            }
                        }
                    }
                }
                if (genPositions.isEmpty()) {
                    return;
                }

                ClientChunkSnapshot1_12.QuadBlockLevel blockLevel = new ClientChunkSnapshot1_12.QuadBlockLevel(
                        this.registry, this.blockCoordLimits, col.tileX, col.tileZ,
                        col.c00, col.c01, col.c10, col.c11);

                Recycler<Tile> tileRecycler = Tile.recycler();
                List<Tile> generatedTiles = new ArrayList<>(genPositions.size());
                List<ITileMetadata> metadatas = new ArrayList<>(genPositions.size());
                long ts = col.timestamp;

                try {
                    for (int i = 0; i < genPositions.size(); i++) {
                        Tile tile = tileRecycler.allocate();
                        generatedTiles.add(tile);
                        this.exactGenerator.generate(blockLevel, genPositions.get(i), tile);
                        metadatas.add(ITileMetadata.ofTimestamp(ts));
                    }

                    // Persist to RocksDB; multiSet rejects stale out-of-order timestamps automatically.
                    BitSet updatedBits = this.tileStorage.multiSet(genPositions, metadatas, generatedTiles);
                    if (!updatedBits.isEmpty()) {
                        List<TilePos> updatedPositions = new ArrayList<>(updatedBits.cardinality());
                        for (int i = updatedBits.nextSetBit(0); i >= 0; i = updatedBits.nextSetBit(i + 1)) {
                            updatedPositions.add(genPositions.get(i));
                        }
                        List<ITileSnapshot> writtenSnapshots = this.readSnapshotsBatched(updatedPositions);
                        this.publishGeneratedTiles(updatedPositions, writtenSnapshots);
                        this.markParentsDirtyForScale(updatedPositions, 1);
                    }
                } catch (GenerationNotAllowedException impossible) {
                    throw new AssertionError(impossible);
                } finally {
                    for (Tile tile : generatedTiles) {
                        tileRecycler.release(tile);
                    }
                }
            } finally {
                this.storageLock.readLock().unlock();
            }
        } catch (Throwable t) {
            if (!this.closed) {
                this.fp2.log().warn("Failed to generate client-cached L0 tiles", t);
            }
        } finally {
            this.inFlightL0Columns.decrementAndGet();
        }
    }

    private void publishGeneratedTiles(@NonNull List<TilePos> positions, @NonNull List<ITileSnapshot> snapshots) {
        synchronized (this.visibilityLock) {
            if (this.closed) {
                return;
            }
            TrackingWindow window = this.desiredTracking;
            if (window == null) {
                return;
            }
            List<ITileSnapshot> toSend = null;
            for (int i = 0, n = positions.size(); i < n; i++) {
                TilePos pos = positions.get(i);
                if (!window.isVisible(pos, this.tileCoordLimits)) {
                    continue;
                }
                ITileSnapshot snap = snapshots.get(i);
                boolean nonEmpty = snap != null && !snap.isEmpty();
                if (nonEmpty) {
                    this.sentToClient.add(pos);
                    this.loadedNonEmptyByLevel[pos.level()].add(pos);
                    if (toSend == null) {
                        toSend = new ArrayList<>();
                    }
                    toSend.add(snap);
                    if (pos.level() > window.minLevel) {
                        this.ensureChildPlaceholdersLocked(pos, window, toSend);
                    }
                } else {
                    boolean wasNonEmpty = this.loadedNonEmptyByLevel[pos.level()].remove(pos);
                    boolean wasSent = this.sentToClient.contains(pos);
                    if (wasNonEmpty || wasSent) {
                        if (toSend == null) {
                            toSend = new ArrayList<>();
                        }
                        toSend.add(snap != null ? snap : TileSnapshot.of(pos, 1L));
                    }
                }
            }
            if (toSend != null && !toSend.isEmpty()) {
                this.clientContext.tileCache().receiveTiles(toSend);
            }
        }
    }

    private void markParentsDirtyForScale(@NonNull Collection<TilePos> childPositions, int targetLevel) {
        if (childPositions.isEmpty() || targetLevel > this.maxScaleLevel()) {
            return;
        }
        Collection<TilePos> parents = this.scaler.uniqueOutputs(childPositions);
        if (parents.isEmpty()) {
            return;
        }
        synchronized (this.scaleLock) {
            Set<TilePos> targetSet = this.dirtyScaleByLevel[targetLevel];
            for (TilePos parent : parents) {
                if (this.tileCoordLimits.contains(parent)) {
                    targetSet.add(parent);
                }
            }
        }
    }

    private void runScalingPass() {
        try {
            int maxLvl = this.maxScaleLevel();
            for (int lvl = 1; lvl <= maxLvl && !this.closed; lvl++) {
                while (!this.closed) {
                    List<TilePos> batch = this.pollDirtyScaleBatch(lvl, SCALE_BATCH_SIZE);
                    if (batch.isEmpty()) {
                        break;
                    }
                    this.scaleBatch(lvl, batch);
                }
            }
        } catch (Throwable t) {
            if (!this.closed) {
                this.fp2.log().warn("Failed during client-side LOD scaling", t);
            }
        } finally {
            this.scaleScheduled.set(false);
        }
    }

    private List<TilePos> pollDirtyScaleBatch(int level, int maxCount) {
        synchronized (this.scaleLock) {
            Set<TilePos> set = this.dirtyScaleByLevel[level];
            if (set.isEmpty()) {
                return Collections.emptyList();
            }
            List<TilePos> batch = new ArrayList<>(Math.min(set.size(), maxCount));
            Iterator<TilePos> it = set.iterator();
            while (it.hasNext() && batch.size() < maxCount) {
                batch.add(it.next());
                it.remove();
            }
            return batch;
        }
    }

    private void scaleBatch(int level, @NonNull List<TilePos> batch) {
        this.storageLock.readLock().lock();
        try {
            if (this.closed) {
                return;
            }

            List<TilePos> uniqueInputs = new ArrayList<>();
            for (TilePos srcPos : this.scaler.uniqueInputs(batch)) {
                if (this.tileCoordLimits.contains(srcPos)) {
                    uniqueInputs.add(srcPos);
                }
            }

            Map<TilePos, ITileSnapshot> childSnapshots = new HashMap<>(uniqueInputs.size());
            if (!uniqueInputs.isEmpty()) {
                List<TilePos> existingInputs = new ArrayList<>();
                for (int off = 0, total = uniqueInputs.size(); off < total; off += DB_TIMESTAMP_BATCH_SIZE) {
                    int end = Math.min(total, off + DB_TIMESTAMP_BATCH_SIZE);
                    List<TilePos> sub = uniqueInputs.subList(off, end);
                    LongList tsList = this.tileStorage.multiTimestamp(sub);
                    for (int i = 0, n = sub.size(); i < n; i++) {
                        if (tsList.get(i) != ITileMetadata.TIMESTAMP_BLANK) {
                            existingInputs.add(sub.get(i));
                        }
                    }
                }
                for (int off = 0, total = existingInputs.size(); off < total; off += DB_SNAPSHOT_BATCH_SIZE) {
                    int end = Math.min(total, off + DB_SNAPSHOT_BATCH_SIZE);
                    List<TilePos> sub = existingInputs.subList(off, end);
                    List<ITileSnapshot> snaps = this.tileStorage.multiSnapshot(sub);
                    for (int i = 0, n = sub.size(); i < n; i++) {
                        ITileSnapshot s = snaps.get(i);
                        if (s != null && !s.isEmpty()) {
                            childSnapshots.put(s.pos(), s);
                        }
                    }
                }
            }

            Recycler<Tile> tileRecycler = Tile.recycler();
            List<Tile> outTiles = new ArrayList<>(batch.size());
            List<ITileMetadata> metadatas = new ArrayList<>(batch.size());
            long ts = this.allocateTimestamp();

            try {
                for (int i = 0, n = batch.size(); i < n; i++) {
                    TilePos dstPos = batch.get(i);
                    List<TilePos> srcPositions = this.scaler.inputs(dstPos);
                    Tile dst = tileRecycler.allocate();
                    outTiles.add(dst);
                    metadatas.add(ITileMetadata.ofTimestamp(ts));

                    boolean anyNonEmpty = false;
                    for (int s = 0, sn = srcPositions.size(); s < sn; s++) {
                        if (childSnapshots.containsKey(srcPositions.get(s))) {
                            anyNonEmpty = true;
                            break;
                        }
                    }
                    if (!anyNonEmpty) {
                        continue;
                    }

                    Tile[] srcs = new Tile[srcPositions.size()];
                    try {
                        for (int s = 0, sn = srcPositions.size(); s < sn; s++) {
                            ITileSnapshot snap = childSnapshots.get(srcPositions.get(s));
                            if (snap != null && !snap.isEmpty()) {
                                srcs[s] = snap.loadTile(tileRecycler, Tile.CODEC);
                            }
                        }
                        this.scaler.scale(srcs, dst);
                    } finally {
                        for (Tile src : srcs) {
                            if (src != null) {
                                tileRecycler.release(src);
                            }
                        }
                    }
                }

                BitSet updatedBits = this.tileStorage.multiSet(batch, metadatas, outTiles);
                if (!updatedBits.isEmpty()) {
                    List<TilePos> updatedPositions = new ArrayList<>(updatedBits.cardinality());
                    for (int i = updatedBits.nextSetBit(0); i >= 0; i = updatedBits.nextSetBit(i + 1)) {
                        updatedPositions.add(batch.get(i));
                    }
                    List<ITileSnapshot> writtenSnapshots = this.readSnapshotsBatched(updatedPositions);
                    this.publishGeneratedTiles(updatedPositions, writtenSnapshots);

                    if (level + 1 <= this.maxScaleLevel()) {
                        this.markParentsDirtyForScale(updatedPositions, level + 1);
                    }
                }
            } finally {
                for (Tile t : outTiles) {
                    tileRecycler.release(t);
                }
            }
        } finally {
            this.storageLock.readLock().unlock();
        }
    }

    private List<ITileSnapshot> readSnapshotsBatched(@NonNull List<TilePos> positions) {
        if (positions.size() <= DB_SNAPSHOT_BATCH_SIZE) {
            return this.tileStorage.multiSnapshot(positions);
        }
        List<ITileSnapshot> out = new ArrayList<>(positions.size());
        for (int off = 0, total = positions.size(); off < total; off += DB_SNAPSHOT_BATCH_SIZE) {
            int end = Math.min(total, off + DB_SNAPSHOT_BATCH_SIZE);
            out.addAll(this.tileStorage.multiSnapshot(positions.subList(off, end)));
        }
        return out;
    }

    /**
     * Immediately stops tile cache updates and unloads the client rendering context/level from {@link FWorldClient1_12}.
     * Safe to call before {@link #close()} (e.g. on a late FP2 server handshake before {@code SPacketSessionBegin}).
     */
    public void detachRenderContext() {
        synchronized (this.visibilityLock) {
            this.closed = true;
        }
        if (this.renderContextClosed.compareAndSet(false, true)) {
            try (AutoCloseable unloadLevel = () -> this.fWorldClient.unloadLevel(this.levelId);
                 ClientContext ctx = this.clientContext) {
                // resources closed automatically in LIFO order
            } catch (Exception e) {
                this.fp2.log().warn("Error closing client-only render context", e);
            }
        }
    }

    @Override
    public void close() {
        synchronized (this.visibilityLock) {
            this.closed = true;
        }
        if (!this.storageClosed.compareAndSet(false, true)) {
            this.detachRenderContext();
            return;
        }

        synchronized (this.l0QueueLock) {
            this.pendingL0Columns.clear();
        }
        synchronized (this.scaleLock) {
            for (int i = 0; i < MAX_LODS; i++) {
                this.dirtyScaleByLevel[i].clear();
            }
        }

        this.trackerExecutor.shutdownNow();
        this.ingestExecutor.shutdownNow();
        try {
            this.trackerExecutor.awaitTermination(3L, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            this.ingestExecutor.awaitTermination(3L, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        // Ensure client rendering context and FWorldClient1_12 level are unloaded (no-op if detachRenderContext already ran)
        this.detachRenderContext();

        // Acquire write lock before closing RocksDB so no late worker can touch native handles after close
        this.storageLock.writeLock().lock();
        try {
            try (FStorage storage = this.rocksStorage;
                 FStorageCategory category = this.levelCategory;
                 FTileStorage tiles = this.tileStorage) {
                // resources closed automatically in LIFO order
            }
        } catch (Exception e) {
            this.fp2.log().warn("Error closing client-only RocksDB storage at %s", e, this.worldDir);
        } finally {
            this.storageLock.writeLock().unlock();
        }
    }
}
