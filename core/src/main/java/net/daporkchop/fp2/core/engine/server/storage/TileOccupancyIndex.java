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

package net.daporkchop.fp2.core.engine.server.storage;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import lombok.NonNull;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.tile.ITileMetadata;

import java.util.concurrent.ConcurrentMap;

/**
 * Bounded, thread-safe, monotonic-by-timestamp in-memory cache of tile emptiness.
 *
 * @author DaPorkchop_
 */
public final class TileOccupancyIndex {
    public static final class Entry {
        public final long timestamp;
        public final boolean nonEmpty;

        public Entry(long timestamp, boolean nonEmpty) {
            this.timestamp = timestamp;
            this.nonEmpty = nonEmpty;
        }

        public boolean isEmpty() {
            return !this.nonEmpty;
        }
    }

    private final Cache<TilePos, Entry> cache;
    private final ConcurrentMap<TilePos, Entry> map;

    public TileOccupancyIndex(int concurrencyLevel) {
        this.cache = CacheBuilder.newBuilder()
                .concurrencyLevel(Math.max(1, concurrencyLevel))
                .maximumSize(262_144L)
                .build();
        this.map = this.cache.asMap();
    }

    /**
     * Records occupancy for {@code pos} if {@code timestamp} is at least as new as any already-cached entry.
     */
    public void record(@NonNull TilePos pos, long timestamp, boolean nonEmpty) {
        if (timestamp == ITileMetadata.TIMESTAMP_BLANK) {
            return;
        }
        Entry entry = new Entry(timestamp, nonEmpty);
        this.map.merge(pos, entry, (oldVal, newVal) -> newVal.timestamp >= oldVal.timestamp ? newVal : oldVal);
    }

    /**
     * @return the cached occupancy entry for {@code pos}, or {@code null} if unknown
     */
    public Entry get(@NonNull TilePos pos) {
        return this.cache.getIfPresent(pos);
    }

    public boolean isKnownEmpty(@NonNull TilePos pos) {
        Entry entry = this.cache.getIfPresent(pos);
        return entry != null && !entry.nonEmpty;
    }

    public boolean isInitialized(@NonNull TilePos pos) {
        return this.cache.getIfPresent(pos) != null;
    }

    public void clear() {
        this.cache.invalidateAll();
    }
}
