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

package net.daporkchop.fp2.core.client.cache;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NonNull;
import lombok.ToString;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-world structural fingerprint index and resolver for distinguishing multiple worlds behind proxy servers
 * (BungeeCord, Velocity, Multiverse) that share a single server IP and dimension ID.
 * <p>
 * Each sub-world lives in {@code <dimDir>/world_<N>/} with:
 * <ul>
 *     <li>{@code meta.dat}: world type, last-used timestamp, and observed world spawn coordinates</li>
 *     <li>{@code chunks.fp}: compact per-chunk surface + bedrock/deep fingerprints (25 bytes/chunk)</li>
 * </ul>
 */
public final class ClientWorldFingerprintIndex {
    private static final int META_MAGIC = 0x4650324D; // "FP2M"
    private static final int META_VERSION = 1;
    private static final int FP_MAGIC = 0x46503246; // "FP2F"
    private static final int FP_VERSION = 1;
    private static final int MAX_KNOWN_SPAWNS = 16;
    private static final int MAX_PERSISTED_CHUNKS = 4_000_000;

    private static final String META_FILE_NAME = "meta.dat";
    private static final String FP_FILE_NAME = "chunks.fp";
    private static final String WORLD_DIR_PREFIX = "world_";

    private static final double MATCH_THRESHOLD = 0.45d;
    private static final double CONFLICT_THRESHOLD_MULTI = 0.25d;
    private static final double CONFLICT_THRESHOLD_SINGLE = 0.15d;

    public static long packChunkPos(int cx, int cz) {
        return ((long) cx & 0xFFFFFFFFL) | (((long) cz & 0xFFFFFFFFL) << 32);
    }

    /**
     * Packs an 8-bit non-zero signature byte for a single sampled column's height and block state ID.
     * Always returns a value in {@code 1..255} so {@code 0} unambiguously represents a void/air column.
     */
    public static int packColumnSample(int y, int stateId) {
        int h = ((y >> 2) * 37) ^ (stateId * 131) ^ (stateId >>> 7);
        int b = h & 0xFF;
        return b == 0 ? 1 : b;
    }

    /**
     * Compact per-chunk structural fingerprint.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ChunkFingerprint {
        private final int cx;
        private final int cz;
        /**
         * 8 sampled column bytes (1..255 = surface height/block hash, 0 = void column).
         */
        private final long surfaceSig;
        /**
         * If {@link #hasBedrock} is true, 64-bit bedrock presence mask at Y=1..4 across 16 sampled (x,z) columns.
         * Otherwise, 8 sampled lowest-opaque column bytes (1..255, 0 = void column).
         */
        private final long deepSig;
        private final boolean hasBedrock;

        public ChunkFingerprint(int cx, int cz, long surfaceSig, long deepSig, boolean hasBedrock) {
            this.cx = cx;
            this.cz = cz;
            this.surfaceSig = surfaceSig;
            this.deepSig = deepSig;
            this.hasBedrock = hasBedrock;
        }

        public long packedPos() {
            return packChunkPos(this.cx, this.cz);
        }

        public boolean isInformative() {
            return this.hasBedrock || this.surfaceSig != 0L || this.deepSig != 0L;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SpawnPoint {
        private final int x;
        private final int y;
        private final int z;

        public SpawnPoint(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    @Getter
    public static final class MatchSummary {
        private final int overlap;
        private final double avgScore;

        MatchSummary(int overlap, double avgScore) {
            this.overlap = overlap;
            this.avgScore = avgScore;
        }

        public boolean isDefiniteMatch() {
            return this.overlap >= 1 && this.avgScore >= MATCH_THRESHOLD;
        }

        public boolean isDefiniteConflict() {
            return (this.overlap >= 2 && this.avgScore < CONFLICT_THRESHOLD_MULTI)
                    || (this.overlap == 1 && this.avgScore < CONFLICT_THRESHOLD_SINGLE);
        }
    }

    @Getter
    public static final class WorldMeta {
        private final String worldType;
        private long lastUsedMillis;
        private final Set<SpawnPoint> knownSpawns;

        WorldMeta(String worldType, long lastUsedMillis, @NonNull Set<SpawnPoint> knownSpawns) {
            this.worldType = normalizeWorldType(worldType);
            this.lastUsedMillis = lastUsedMillis;
            this.knownSpawns = new LinkedHashSet<>(knownSpawns);
        }

        boolean isCompatibleWorldType(String requestedType) {
            String req = normalizeWorldType(requestedType);
            return this.worldType.isEmpty() || req.isEmpty() || this.worldType.equals(req);
        }

        boolean addSpawnPoint(SpawnPoint spawn) {
            if (spawn == null) {
                return false;
            }
            if (this.knownSpawns.contains(spawn)) {
                return false;
            }
            if (this.knownSpawns.size() >= MAX_KNOWN_SPAWNS) {
                // Evict oldest recorded spawn point to stay bounded
                SpawnPoint first = this.knownSpawns.iterator().next();
                this.knownSpawns.remove(first);
            }
            this.knownSpawns.add(spawn);
            return true;
        }
    }

    private final Path worldDir;
    private final WorldMeta meta;
    private final Long2ObjectMap<ChunkFingerprint> fingerprints;
    private final AtomicBoolean metaDirty = new AtomicBoolean(false);
    private final AtomicBoolean fpDirty = new AtomicBoolean(false);

    private ClientWorldFingerprintIndex(@NonNull Path worldDir, @NonNull WorldMeta meta, @NonNull Long2ObjectMap<ChunkFingerprint> fingerprints) {
        this.worldDir = worldDir;
        this.meta = meta;
        this.fingerprints = fingerprints;
    }

    public Path worldDir() {
        return this.worldDir;
    }

    public synchronized String worldType() {
        return this.meta.worldType;
    }

    public synchronized boolean isCompatibleWorldType(String requestedType) {
        return this.meta.isCompatibleWorldType(requestedType);
    }

    public synchronized boolean hasKnownSpawn(SpawnPoint spawn) {
        return spawn != null && this.meta.knownSpawns.contains(spawn);
    }

    public synchronized int chunkCount() {
        return this.fingerprints.size();
    }

    public synchronized void recordSpawnPoint(SpawnPoint spawn) {
        if (this.meta.addSpawnPoint(spawn)) {
            this.meta.lastUsedMillis = System.currentTimeMillis();
            this.metaDirty.set(true);
        }
    }

    public synchronized void recordChunk(@NonNull ChunkFingerprint fp) {
        if (!fp.isInformative()) {
            return;
        }
        long key = fp.packedPos();
        ChunkFingerprint prev = this.fingerprints.get(key);
        if (!fp.equals(prev)) {
            this.fingerprints.put(key, fp);
            this.fpDirty.set(true);
        }
    }

    public synchronized void clearFingerprints() {
        if (!this.fingerprints.isEmpty()) {
            this.fingerprints.clear();
            this.fpDirty.set(true);
        }
    }

    /**
     * Evaluates a batch of live chunks against this index (useful both for world resolution and in-flight proxy switch detection).
     */
    public synchronized MatchSummary evaluate(@NonNull Collection<ChunkFingerprint> samples) {
        return evaluateAgainstMap(this.fingerprints, samples);
    }

    /**
     * Persists metadata and chunk fingerprints atomically if modified.
     */
    public void saveIfDirty() throws IOException {
        boolean saveMeta = this.metaDirty.compareAndSet(true, false);
        boolean saveFp = this.fpDirty.compareAndSet(true, false);
        if (!saveMeta && !saveFp) {
            return;
        }

        Files.createDirectories(this.worldDir);

        if (saveMeta) {
            WorldMeta metaSnap;
            synchronized (this) {
                this.meta.lastUsedMillis = System.currentTimeMillis();
                metaSnap = new WorldMeta(this.meta.worldType, this.meta.lastUsedMillis, this.meta.knownSpawns);
            }
            try {
                writeMeta(this.worldDir.resolve(META_FILE_NAME), metaSnap);
            } catch (IOException e) {
                this.metaDirty.set(true);
                throw e;
            }
        }

        if (saveFp) {
            List<ChunkFingerprint> fpSnap;
            synchronized (this) {
                fpSnap = new ArrayList<>(this.fingerprints.values());
            }
            try {
                writeFingerprints(this.worldDir.resolve(FP_FILE_NAME), fpSnap);
            } catch (IOException e) {
                this.fpDirty.set(true);
                throw e;
            }
        }
    }

    /**
     * Computes similarity in {@code [0.0, 1.0]} between two chunk fingerprints, or {@code -1.0} if neither chunk is informative.
     */
    public static double compareChunks(@NonNull ChunkFingerprint a, @NonNull ChunkFingerprint b) {
        double surfaceScore = compareByteLanes(a.surfaceSig, b.surfaceSig);
        if (a.hasBedrock && b.hasBedrock) {
            // Uniform solid bedrock at Y=1..4 (e.g. custom world with >=60/64 bits set) carries no seed entropy;
            // fall back to surface comparison for such worlds.
            if (Long.bitCount(a.deepSig) >= 60 && Long.bitCount(b.deepSig) >= 60) {
                return surfaceScore >= 0.0d ? surfaceScore : 1.0d;
            }
            // For two independent vanilla Overworld/Nether seeds (bedrock density 0.8/0.6/0.4/0.2 at Y=1..4),
            // expected random bit agreement is 38.4 / 64 (sigma ~ 3.86), whereas the same world matches ~64 / 64.
            // Noisy bedrock is authoritative: do NOT let matching flat surface (e.g. two different oceans/plains)
            // override a definite bedrock mismatch.
            int sameBits = 64 - Long.bitCount(a.deepSig ^ b.deepSig);
            return Math.max(0.0d, Math.min(1.0d, (sameBits - 42.0d) / 20.0d));
        }
        if (a.hasBedrock != b.hasBedrock) {
            // One world has bedrock at Y=1..4 and the other does not (e.g. Survival vs Void/Skyblock Lobby)
            return surfaceScore > 0.0d ? surfaceScore * 0.25d : 0.0d;
        }
        // Neither has bedrock (e.g. End, Skyblock, Void Lobby): compare both surface and bottom-opaque sample lanes
        double deepScore = compareByteLanes(a.deepSig, b.deepSig);
        if (surfaceScore >= 0.0d && deepScore >= 0.0d) {
            return (surfaceScore + deepScore) * 0.5d;
        }
        return Math.max(surfaceScore, deepScore);
    }

    private static double compareByteLanes(long sigA, long sigB) {
        int informative = 0;
        int matched = 0;
        for (int i = 0; i < 8; i++) {
            int shift = i << 3;
            int ba = (int) ((sigA >>> shift) & 0xFFL);
            int bb = (int) ((sigB >>> shift) & 0xFFL);
            if (ba == 0 && bb == 0) {
                continue;
            }
            informative++;
            if (ba == bb) {
                matched++;
            }
        }
        return informative == 0 ? -1.0d : (double) matched / (double) informative;
    }

    private static MatchSummary evaluateAgainstMap(@NonNull Long2ObjectMap<ChunkFingerprint> stored, @NonNull Collection<ChunkFingerprint> samples) {
        if (stored.isEmpty() || samples.isEmpty()) {
            return new MatchSummary(0, 0.0d);
        }
        int overlap = 0;
        double scoreSum = 0.0d;
        for (ChunkFingerprint sample : samples) {
            if (sample == null || !sample.isInformative()) {
                continue;
            }
            ChunkFingerprint existing = stored.get(sample.packedPos());
            if (existing == null || !existing.isInformative()) {
                continue;
            }
            double score = compareChunks(sample, existing);
            if (score >= 0.0d) {
                overlap++;
                scoreSum += score;
            }
        }
        return overlap == 0 ? new MatchSummary(0, 0.0d) : new MatchSummary(overlap, scoreSum / (double) overlap);
    }

    /**
     * Resolves the matching sub-world directory under {@code dimDir}, creating a new {@code world_<N>} directory if all existing
     * sub-worlds conflict or belong to a different world type / spawn point with no overlapping chunks.
     */
    public static ClientWorldFingerprintIndex resolveOrCreate(
            @NonNull Path dimDir,
            String worldType,
            SpawnPoint spawnPoint,
            @NonNull Collection<ChunkFingerprint> initialSamples) throws IOException {
        Files.createDirectories(dimDir);

        final class Candidate {
            final int index;
            final Path dir;
            final WorldMeta meta;
            final Long2ObjectMap<ChunkFingerprint> fps;
            final MatchSummary summary;

            Candidate(int index, Path dir, WorldMeta meta, Long2ObjectMap<ChunkFingerprint> fps, MatchSummary summary) {
                this.index = index;
                this.dir = dir;
                this.meta = meta;
                this.fps = fps;
                this.summary = summary;
            }
        }

        List<Candidate> matches = new ArrayList<>();
        List<Candidate> neutral = new ArrayList<>();
        int maxWorldIndex = -1;

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dimDir)) {
            for (Path entry : stream) {
                if (!Files.isDirectory(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (!name.startsWith(WORLD_DIR_PREFIX)) {
                    continue;
                }
                int idx;
                try {
                    idx = Integer.parseInt(name.substring(WORLD_DIR_PREFIX.length()));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (idx < 0) {
                    continue;
                }
                if (idx > maxWorldIndex) {
                    maxWorldIndex = idx;
                }

                WorldMeta meta = readMeta(entry.resolve(META_FILE_NAME));
                if (!meta.isCompatibleWorldType(worldType)) {
                    continue;
                }
                Long2ObjectMap<ChunkFingerprint> fps = readFingerprints(entry.resolve(FP_FILE_NAME));
                MatchSummary summary = evaluateAgainstMap(fps, initialSamples);
                if (summary.isDefiniteMatch()) {
                    matches.add(new Candidate(idx, entry, meta, fps, summary));
                } else if (!summary.isDefiniteConflict()) {
                    neutral.add(new Candidate(idx, entry, meta, fps, summary));
                }
            }
        }

        Candidate chosen = null;

        // 1. Definite terrain fingerprint match always wins (even if /setworldspawn changed).
        if (!matches.isEmpty()) {
            matches.sort(Comparator
                    .<Candidate>comparingDouble(c -> c.summary.avgScore).reversed()
                    .thenComparing(Comparator.<Candidate>comparingInt(c -> c.summary.overlap).reversed())
                    .thenComparing(Comparator.<Candidate>comparingLong(c -> c.meta.lastUsedMillis).reversed()));
            chosen = matches.get(0);
        }

        // 2. Otherwise among non-conflicting compatible worlds, prefer one with matching world spawn point.
        if (chosen == null && !neutral.isEmpty()) {
            if (spawnPoint != null) {
                List<Candidate> spawnMatches = new ArrayList<>();
                for (Candidate c : neutral) {
                    if (c.meta.knownSpawns.contains(spawnPoint)) {
                        spawnMatches.add(c);
                    }
                }
                if (!spawnMatches.isEmpty()) {
                    spawnMatches.sort(Comparator.<Candidate>comparingLong(c -> c.meta.lastUsedMillis).reversed());
                    chosen = spawnMatches.get(0);
                }
            }

            // 2b. Reuse an empty placeholder world (0 chunks, 0 known spawns) if present.
            if (chosen == null) {
                for (Candidate c : neutral) {
                    if (c.fps.isEmpty() && c.meta.knownSpawns.isEmpty()) {
                        chosen = c;
                        break;
                    }
                }
            }

            // 2c. If no spawn point was provided (e.g. vanilla Nether/End portal transfer where MC does not send
            // SPacketSpawnPosition), reuse the most recently used non-conflicting compatible world so exploring
            // distant portals does not shatter the dimension cache into world_0, world_1, world_2...
            if (chosen == null && spawnPoint == null) {
                neutral.sort(Comparator.<Candidate>comparingLong(c -> c.meta.lastUsedMillis).reversed());
                chosen = neutral.get(0);
            }

            // 2d. If a spawn point WAS provided (e.g. logging in directly inside the Nether after previously entering
            // via portal) and a non-conflicting compatible world has never recorded any spawn point yet, reuse it
            // rather than splitting the dimension cache.
            if (chosen == null && spawnPoint != null) {
                List<Candidate> spawnless = new ArrayList<>();
                for (Candidate c : neutral) {
                    if (c.meta.knownSpawns.isEmpty()) {
                        spawnless.add(c);
                    }
                }
                if (!spawnless.isEmpty()) {
                    spawnless.sort(Comparator.<Candidate>comparingLong(c -> c.meta.lastUsedMillis).reversed());
                    chosen = spawnless.get(0);
                }
            }
        }

        ClientWorldFingerprintIndex result;
        if (chosen != null) {
            chosen.meta.lastUsedMillis = System.currentTimeMillis();
            if (chosen.meta.worldType.isEmpty() && worldType != null && !worldType.trim().isEmpty()) {
                WorldMeta updated = new WorldMeta(worldType, chosen.meta.lastUsedMillis, chosen.meta.knownSpawns);
                updated.addSpawnPoint(spawnPoint);
                result = new ClientWorldFingerprintIndex(chosen.dir, updated, chosen.fps);
            } else {
                chosen.meta.addSpawnPoint(spawnPoint);
                result = new ClientWorldFingerprintIndex(chosen.dir, chosen.meta, chosen.fps);
            }
            result.metaDirty.set(true);
        } else {
            int nextIndex = maxWorldIndex + 1;
            Path newDir = dimDir.resolve(WORLD_DIR_PREFIX + nextIndex);
            Files.createDirectories(newDir);
            WorldMeta newMeta = new WorldMeta(worldType, System.currentTimeMillis(),
                    spawnPoint != null ? Collections.singleton(spawnPoint) : Collections.emptySet());
            result = new ClientWorldFingerprintIndex(newDir, newMeta, new Long2ObjectOpenHashMap<>());
            result.metaDirty.set(true);
        }

        for (ChunkFingerprint fp : initialSamples) {
            if (fp != null) {
                result.recordChunk(fp);
            }
        }
        result.saveIfDirty();
        return result;
    }

    /**
     * Checks whether another existing sub-world directory under {@code dimDir} (distinct from {@code currentWorldDir})
     * is a clear match for the given terrain samples or spawn point. Used to detect in-place proxy/Multiverse switches
     * even when the new world's chunks do not overlap the old world's cached coordinates.
     */
    public static boolean hasBetterExistingWorld(
            @NonNull Path dimDir,
            @NonNull Path currentWorldDir,
            String worldType,
            SpawnPoint spawnPoint,
            @NonNull Collection<ChunkFingerprint> samples) throws IOException {
        if (!Files.isDirectory(dimDir)) {
            return false;
        }
        Path normalizedCurrent = currentWorldDir.toAbsolutePath().normalize();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dimDir)) {
            for (Path entry : stream) {
                if (!Files.isDirectory(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (!name.startsWith(WORLD_DIR_PREFIX)) {
                    continue;
                }
                if (entry.toAbsolutePath().normalize().equals(normalizedCurrent)) {
                    continue;
                }
                WorldMeta meta = readMeta(entry.resolve(META_FILE_NAME));
                if (!meta.isCompatibleWorldType(worldType)) {
                    continue;
                }
                Long2ObjectMap<ChunkFingerprint> fps = readFingerprints(entry.resolve(FP_FILE_NAME));
                MatchSummary summary = evaluateAgainstMap(fps, samples);
                if (summary.isDefiniteMatch()) {
                    return true;
                }
                if (!summary.isDefiniteConflict() && spawnPoint != null && meta.knownSpawns.contains(spawnPoint)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizeWorldType(String worldType) {
        return worldType == null ? "" : worldType.trim().toLowerCase(Locale.ROOT);
    }

    private static WorldMeta readMeta(@NonNull Path file) {
        if (!Files.isRegularFile(file)) {
            return new WorldMeta("", 0L, Collections.emptySet());
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != META_MAGIC || in.readInt() != META_VERSION) {
                return new WorldMeta("", 0L, Collections.emptySet());
            }
            String worldType = in.readUTF();
            long lastUsed = in.readLong();
            int spawnCount = in.readInt();
            if (spawnCount < 0 || spawnCount > MAX_KNOWN_SPAWNS) {
                return new WorldMeta(worldType, lastUsed, Collections.emptySet());
            }
            Set<SpawnPoint> spawns = new LinkedHashSet<>(spawnCount);
            for (int i = 0; i < spawnCount; i++) {
                spawns.add(new SpawnPoint(in.readInt(), in.readInt(), in.readInt()));
            }
            return new WorldMeta(worldType, lastUsed, spawns);
        } catch (IOException | RuntimeException ignored) {
            return new WorldMeta("", 0L, Collections.emptySet());
        }
    }

    private static void writeMeta(@NonNull Path file, @NonNull WorldMeta meta) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            out.writeInt(META_MAGIC);
            out.writeInt(META_VERSION);
            out.writeUTF(meta.worldType);
            out.writeLong(meta.lastUsedMillis);
            out.writeInt(meta.knownSpawns.size());
            for (SpawnPoint sp : meta.knownSpawns) {
                out.writeInt(sp.x);
                out.writeInt(sp.y);
                out.writeInt(sp.z);
            }
        }
        moveAtomically(tmp, file);
    }

    private static Long2ObjectMap<ChunkFingerprint> readFingerprints(@NonNull Path file) {
        Long2ObjectOpenHashMap<ChunkFingerprint> out = new Long2ObjectOpenHashMap<>();
        if (!Files.isRegularFile(file)) {
            return out;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != FP_MAGIC || in.readInt() != FP_VERSION) {
                return out;
            }
            int count = in.readInt();
            if (count < 0 || count > MAX_PERSISTED_CHUNKS) {
                return out;
            }
            for (int i = 0; i < count; i++) {
                int cx = in.readInt();
                int cz = in.readInt();
                long surfaceSig = in.readLong();
                long deepSig = in.readLong();
                byte flags = in.readByte();
                ChunkFingerprint fp = new ChunkFingerprint(cx, cz, surfaceSig, deepSig, (flags & 1) != 0);
                out.put(fp.packedPos(), fp);
            }
        } catch (IOException | RuntimeException ignored) {
            // Return whatever valid prefix was read or empty map if corrupt
        }
        return out;
    }

    private static void writeFingerprints(@NonNull Path file, @NonNull List<ChunkFingerprint> entries) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            out.writeInt(FP_MAGIC);
            out.writeInt(FP_VERSION);
            out.writeInt(entries.size());
            for (int i = 0, n = entries.size(); i < n; i++) {
                ChunkFingerprint fp = entries.get(i);
                out.writeInt(fp.cx);
                out.writeInt(fp.cz);
                out.writeLong(fp.surfaceSig);
                out.writeLong(fp.deepSig);
                out.writeByte(fp.hasBedrock ? 1 : 0);
            }
        }
        moveAtomically(tmp, file);
    }

    private static void moveAtomically(@NonNull Path tmp, @NonNull Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
