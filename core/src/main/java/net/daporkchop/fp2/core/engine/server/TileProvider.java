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

package net.daporkchop.fp2.core.engine.server;

import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.objects.ObjectRBTreeSet;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.Synchronized;
import net.daporkchop.fp2.api.event.FEventHandler;
import net.daporkchop.fp2.api.storage.FStorageException;
import net.daporkchop.fp2.api.world.level.FBlockLevel;
import net.daporkchop.fp2.core.engine.EngineConstants;
import net.daporkchop.fp2.core.engine.TileCoordLimits;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.api.server.IFarTileProvider;
import net.daporkchop.fp2.core.engine.api.server.gen.IFarGeneratorExact;
import net.daporkchop.fp2.core.engine.api.server.gen.IFarGeneratorRough;
import net.daporkchop.fp2.core.engine.api.server.gen.IFarScaler;
import net.daporkchop.fp2.core.engine.api.server.storage.FTileStorage;
import net.daporkchop.fp2.core.engine.server.scale.VoxelScalerClustering;
import net.daporkchop.fp2.core.engine.server.storage.TileOccupancyIndex;
import net.daporkchop.fp2.core.engine.server.tracking.TrackerManager;
import net.daporkchop.fp2.core.engine.tile.ITileHandle;
import net.daporkchop.fp2.core.engine.server.storage.DefaultTileStorage;
import net.daporkchop.fp2.core.server.event.ColumnSavedEvent;
import net.daporkchop.fp2.core.server.event.CubeSavedEvent;
import net.daporkchop.fp2.core.server.event.TickEndEvent;
import net.daporkchop.fp2.core.server.world.ExactFBlockLevelHolder;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;
import net.daporkchop.fp2.core.util.threading.scheduler.ApproximatelyPrioritizedSharedFutureScheduler;
import net.daporkchop.fp2.core.util.threading.scheduler.Scheduler;
import net.daporkchop.lib.common.misc.string.PStrings;
import net.daporkchop.lib.common.misc.threadfactory.PThreadFactories;
import net.daporkchop.lib.unsafe.PUnsafe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static net.daporkchop.fp2.core.FP2Core.*;
import static net.daporkchop.lib.common.util.PValidation.*;

/**
 * @author DaPorkchop_
 */
@Getter
public abstract class TileProvider implements IFarTileProvider {
    protected final IFarLevelServer world;

    protected final IFarGeneratorRough generatorRough;
    protected final IFarGeneratorExact generatorExact;
    protected final IFarScaler scaler;

    protected final FTileStorage storage;

    protected final TileCoordLimits coordLimits;

    protected final TrackerManager trackerManager;

    protected final Scheduler<PriorityTask, ITileHandle> scheduler; //TODO: make this global rather than per-mode and per-dimension

    protected final Set<TilePos> updatesPending = new ObjectRBTreeSet<>();
    protected boolean updateQueueClosed = false;
    protected volatile boolean hasPendingDirtyUpdates = false;
    protected long lastCompletedTick = -1L;

    protected boolean open = false;

    public TileProvider(@NonNull IFarLevelServer world) {
        this.world = world;

        this.coordLimits = new TileCoordLimits(world.coordLimits());

        this.generatorRough = fp2().eventBus().fireAndGetFirst(new RoughGeneratorCreationEvent(world, this)).orElse(null);
        this.generatorExact = fp2().eventBus().fireAndGetFirst(new ExactGeneratorCreationEvent(world, this))
                .orElseThrow(() -> new IllegalStateException("no exact generator available for world '" + world.id() + '\''));

        if (this.generatorRough == null) {
            fp2().log().warn("no rough generator exists for world '%s' (generator=%s)! Falling back to exact generator, this will have serious performance implications.", world.id(), world.terrainGeneratorInfo().implGenerator());
            // A volatile in-memory world clone is intentionally not used on 1.12.2 Forge because cloning/mocking WorldServer
            // carries a high risk of breaking modded terrain generators and populators; vanilla dimensions use dedicated rough generators instead.
        }

        //TODO: maybe i should use an event for this?
        this.scaler = new VoxelScalerClustering(world, this);

        try {
            //open the tile storage
            this.storage = world.storageCategory().openOrCreateItem("tiles", DefaultTileStorage.factory(this));

            //create the task scheduler
            this.scheduler = new ApproximatelyPrioritizedSharedFutureScheduler<>(
                    scheduler -> new TileWorker(this, scheduler),
                    this.world.workerManager().createChildWorkerGroup()
                            .threads(fp2().globalConfig().performance().terrainThreads())
                            .threadFactory(PThreadFactories.builder().daemon().minPriority().collapsingId()
                                    .name(PStrings.fastFormat("FP2 %s Worker #%%d", world.id())).build()),
                    PriorityTask.approxComparator());

            //create the tracker manager
            this.trackerManager = new TrackerManager(this);

            //register self to listen for events
            //TODO: figure out why i was registering this to the global event bus?
            // fp2().eventBus().registerWeak(this);
            world.eventBus().registerWeak(this);

            //mark self as open in order to make all resources be released on close
            this.open = true;
        } catch (Exception e) {
            //something went wrong, call close() to clean up any resources which may have been opened
            try {
                this.close();
            } catch (Exception e1) {
                e.addSuppressed(e1);
            }

            PUnsafe.throwException(e); //rethrow exception
            throw new AssertionError(); //impossible
        }
    }

    @Override
    @SneakyThrows(FStorageException.class)
    public void close() {
        //try-with-resources to ensure that everything is closed
        try (FTileStorage storage = this.storage;
             Scheduler<PriorityTask, ITileHandle> scheduler = this.scheduler;
             TrackerManager trackerManager = this.trackerManager) {

            if (this.open) { //the provider has been fully opened, we should unregister ourself from the event bus and flush all the queues
                this.world.eventBus().unregister(this);

                this.onTickEnd(null);
                this.shutdownUpdateQueue();
            }
        }

        //original shutdown order:
        /*this.trackerManager.close();

        fp2().eventBus().unregister(this);

        this.scheduler.close();

        this.onTickEnd(null);
        this.shutdownUpdateQueue();

        fp2().log().trace("Shutting down storage in world '%s'", this.world.id());
        this.storage.close();*/
    }

    protected boolean anyVanillaTerrainExistsAt(@NonNull TilePos pos) {
        int x = pos.minBlockX();
        int y = pos.minBlockY();
        int z = pos.minBlockZ();
        int sideLength = pos.sideLength();
        int maxY = y + sideLength;
        int worldMaxY = this.world().coordLimits().maxY();
        if (y >= worldMaxY) {
            y = worldMaxY - 1;
            maxY = worldMaxY;
        }
        try (FBlockLevel world = this.world().exactBlockLevelHolder().worldFor(ExactFBlockLevelHolder.AllowGenerationRequirement.DONT_CARE)) {
            return world.containsAnyData(x, y, z, x + sideLength, maxY, z + sideLength);
        }
    }

    protected boolean anyVanillaTerrainExistsNear(@NonNull TilePos pos) {
        if (pos.level() != 0) {
            return this.anyVanillaTerrainExistsAt(pos);
        }
        int x = pos.minBlockX();
        int y = pos.minBlockY();
        int z = pos.minBlockZ();
        int sideLength = pos.sideLength();
        try (FBlockLevel world = this.world().exactBlockLevelHolder().worldFor(ExactFBlockLevelHolder.AllowGenerationRequirement.DONT_CARE)) {
            return world.containsAnyData(
                    x - sideLength, y - sideLength, z - sideLength,
                    x + (sideLength << 1), y + (sideLength << 1), z + (sideLength << 1));
        }
    }

    //TODO: make this package-private once it gets merged with VoxelTileProvider
    public boolean anyVanillaTerrainExistsAt(@NonNull List<TilePos> positions) {
        return positions.stream().anyMatch(this::anyVanillaTerrainExistsAt);
    }

    @Override
    public CompletableFuture<ITileHandle> requestLoad(@NonNull TilePos pos) {
        return this.scheduler.schedule(TaskStage.LOAD.taskForPosition(pos));
    }

    @Override
    public CompletableFuture<ITileHandle> requestUpdate(@NonNull TilePos pos) {
        return this.scheduler.schedule(TaskStage.UPDATE.taskForPosition(pos));
    }

    @Override
    public long currentTimestamp() {
        checkState(this.lastCompletedTick >= 0L, "no game ticks have been completed?!?");
        return this.lastCompletedTick;
    }

    public boolean canGenerateRough(@NonNull TilePos pos) {
        return this.generatorRough != null && this.generatorRough.canGenerate(pos);
    }

    @Override
    public boolean hasPendingDirtyUpdates() {
        return this.hasPendingDirtyUpdates;
    }

    protected void scheduleForUpdate(@NonNull TilePos pos) {
        this.scheduleForUpdate(ImmutableList.of(pos));
    }

    protected void scheduleForUpdate(@NonNull TilePos... positions) {
        this.scheduleForUpdate(Arrays.asList(positions));
    }

    protected void scheduleForUpdate(@NonNull Collection<TilePos> positions) {
        positions.forEach(pos -> checkArg(pos.level() == 0, "position must be at level 0! %s", pos));

        synchronized (this.updatesPending) {
            if (this.updateQueueClosed) {
                return;
            }
            if (!positions.isEmpty()) {
                this.hasPendingDirtyUpdates = true;
            }
            this.updatesPending.addAll(positions);
        }
    }

    @FEventHandler
    protected abstract void onColumnSaved(ColumnSavedEvent event);

    @FEventHandler
    protected abstract void onCubeSaved(CubeSavedEvent event);

    @FEventHandler
    private void onTickEnd(TickEndEvent event) {
        this.lastCompletedTick = this.world.timestamp();
        checkState(this.lastCompletedTick >= 0L, "lastCompletedTick (%d) < 0?!?", this.lastCompletedTick);

        this.flushUpdateQueue();
    }

    @Synchronized("updatesPending")
    protected void flushUpdateQueue() {
        if (this.updateQueueClosed) {
            return;
        }
        checkState(this.lastCompletedTick >= 0L, "flushed update queue before any game ticks were completed?!?");

        if (!this.updatesPending.isEmpty()) {
            //iterate up through all of the scaler outputs and enqueue them all for marking as dirty
            Collection<TilePos> last = this.updatesPending;
            for (int level = 0; level + 1 < EngineConstants.MAX_LODS; level++) {
                Collection<TilePos> next = this.scaler.uniqueOutputs(last);
                this.updatesPending.addAll(next);
                last = next;
            }

            //actually mark all of the queued tiles as dirty
            this.storage.multiMarkDirty(new ArrayList<>(this.updatesPending), this.lastCompletedTick);

            //clear the pending updates queue
            this.updatesPending.clear();
        }
        this.hasPendingDirtyUpdates = false;
    }

    @Synchronized("updatesPending")
    protected void shutdownUpdateQueue() {
        this.flushUpdateQueue();
        this.updateQueueClosed = true;
        this.updatesPending.clear();
    }

    /**
     * @author DaPorkchop_
     */
    @RequiredArgsConstructor
    @Getter
    private static final class ExactGeneratorCreationEvent implements IFarGeneratorExact.CreationEvent {
        @NonNull
        private final IFarLevelServer world;
        @NonNull
        private final IFarTileProvider provider;
    }

    /**
     * @author DaPorkchop_
     */
    @RequiredArgsConstructor
    @Getter
    private static final class RoughGeneratorCreationEvent implements IFarGeneratorRough.CreationEvent {
        @NonNull
        private final IFarLevelServer world;
        @NonNull
        private final IFarTileProvider provider;
    }

    /**
     * @author DaPorkchop_
     */
    public static class Vanilla extends TileProvider {
        public Vanilla(@NonNull IFarLevelServer world) {
            super(world);
        }

        @Override
        protected void onColumnSaved(ColumnSavedEvent event) {
            if (event.column().isFullyPopulated()) {
                //schedule the saved column and its immediate horizontal neighbors so adjacent exact or
                //  boundary-stitched rough tiles update cleanly
                int colX = event.pos().x();
                int colZ = event.pos().y();
                int minY = this.coordLimits.min(0).y();
                int maxY = this.coordLimits.max(0).y();

                int sectionMask = event.column().nonEmptySectionMask();
                int expandedMask = sectionMask == -1 ? -1 : (sectionMask | (sectionMask << 1) | (sectionMask >>> 1));
                TileOccupancyIndex occupancy = this.storage.occupancyIndex();

                List<TilePos> positions = new ArrayList<>((maxY + 1 - minY) * 16);
                for (int dx = -1; dx <= 2; dx++) {
                    for (int dz = -1; dz <= 2; dz++) {
                        for (int y = minY; y <= maxY; y++) {
                            TilePos pos = new TilePos(0, colX + dx, y, colZ + dz);
                            if (!this.coordLimits.contains(pos)) {
                                continue;
                            }
                            if (expandedMask != -1 && y >= 0 && y < 32 && (expandedMask & (1 << y)) == 0
                                    && occupancy != null && occupancy.isKnownEmpty(pos)) {
                                continue;
                            }
                            positions.add(pos);
                        }
                    }
                }
                if (!positions.isEmpty()) {
                    this.scheduleForUpdate(positions);
                }
            }
        }

        @Override
        protected void onCubeSaved(CubeSavedEvent event) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * @author DaPorkchop_
     */
    public static class CubicChunks extends TileProvider {
        public CubicChunks(@NonNull IFarLevelServer world) {
            super(world);
        }

        @Override
        protected void onColumnSaved(ColumnSavedEvent event) {
            //no-op
        }

        @Override
        protected void onCubeSaved(CubeSavedEvent event) {
            if (event.cube().isFullyPopulated()) {
                int cx = event.pos().x();
                int cy = event.pos().y();
                int cz = event.pos().z();

                List<TilePos> positions = new ArrayList<>(64);
                for (int dx = -1; dx <= 2; dx++) {
                    for (int dy = -1; dy <= 2; dy++) {
                        for (int dz = -1; dz <= 2; dz++) {
                            TilePos pos = new TilePos(0, cx + dx, cy + dy, cz + dz);
                            if (this.coordLimits.contains(pos)) {
                                positions.add(pos);
                            }
                        }
                    }
                }
                this.scheduleForUpdate(positions);
            }
        }
    }
}
