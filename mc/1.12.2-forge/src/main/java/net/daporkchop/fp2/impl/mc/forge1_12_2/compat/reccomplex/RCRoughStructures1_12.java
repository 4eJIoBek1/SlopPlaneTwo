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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex;

import lombok.NonNull;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRTerrainAccess1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.BiomeDecorationInfo;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.BiomeNaturalSelector;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.DecorationEntry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.DecorationPool;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.LimitFactorSpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.NaturalCategoryBucket;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.NaturalEntry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.PlacerSpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.RaySpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.StaticSpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12.StructureSpec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static java.lang.Math.*;

/**
 * Thread-local predictor and 3D-mipmapped voxel rasterizer for Recurrent Complex structures:
 * <ul>
 *     <li>{@code StaticGeneration} (fixed-coordinate and repeating-pattern structures)</li>
 *     <li>{@code NaturalGeneration} (surface, floating, underwater, and half-buried structures; purely underground structures are skipped)</li>
 *     <li>{@code VanillaDecorationGeneration} / {@code RCBiomeDecorator} (large trees, giant mushrooms, cacti, desert wells)</li>
 * </ul>
 * Not thread-safe (owned by a thread-local rough terrain context).
 */
public final class RCRoughStructures1_12 {
    /**
     * Optional predicate indicating whether {@code (wx, wz)} is already occupied by a non-RC structure
     * (vanilla/BOP/CQR) where RC decoration trees should not grow.
     */
    @FunctionalInterface
    public interface TreeExclusionPredicate {
        boolean isExcluded(int wx, int wz);
    }

    //Exact Recurrent Complex XOR seed constants (verified against WorldGenStructures & StructureGenerator)
    private static final long POS_SEED = 1298319823120938102L;       //0x12048F0015F8B476L
    private static final long TRANSFORM_SEED = 1283901823092812394L; //0x11D155E7DBEC6A6AL
    private static final long PLACE_SEED = 1923419028309182309L;     //0x1AB15B6A60988765L
    private static final long DEC_CHUNK_SALT = 0x51A7E29C3B04F6D1L;

    private static final int TREE_EXCLUSION_PAD = 3;
    private static final int NATURAL_SKIRT_MAX_DEPTH = 10;
    private static final int PILLAR_UPWARDS_MAX_HEIGHT = 32;
    private static final int MAX_DEC_PER_TYPE_PER_CHUNK = 8;
    private static final int DEC_STRUCTURE_TRIES = 5;

    private static final int NAT_CACHE_SLOTS = 1024;
    private static final int NAT_CACHE_MASK = NAT_CACHE_SLOTS - 1;
    private static final int DEC_CACHE_SLOTS = 512;
    private static final int DEC_CACHE_MASK = DEC_CACHE_SLOTS - 1;

    private static final ResolvedStructure[] EMPTY_RESOLVED = new ResolvedStructure[0];

    private final RCWorldSnapshot1_12 snapshot;
    private final int exclusionSearchPad;

    //Direct-mapped per-chunk caches
    private int cachedSpawnX = Integer.MIN_VALUE;
    private int cachedSpawnZ = Integer.MIN_VALUE;
    private final long[] natCacheKeys = new long[NAT_CACHE_SLOTS];
    private final boolean[] natCacheValid = new boolean[NAT_CACHE_SLOTS];
    private final ResolvedStructure[][] natCacheVals = new ResolvedStructure[NAT_CACHE_SLOTS][];

    private final long[] decCacheKeys = new long[DEC_CACHE_SLOTS];
    private final boolean[] decCacheValid = new boolean[DEC_CACHE_SLOTS];
    private final ResolvedStructure[][] decCacheVals = new ResolvedStructure[DEC_CACHE_SLOTS][];

    //Reusable scratch buffers (zero per-chunk allocations in common empty-chunk case)
    private final Random chunkRand = new Random();
    private final Random auxRand = new Random();
    private final NaturalEntry[] pendingNatural = new NaturalEntry[64];
    private final int[] surfSamples = new int[16];
    private final int[] hitSamples = new int[16];
    private final boolean[] placeAllowed;
    private final boolean[] factorPos;
    private final double[] placeWeight;

    //Active instances for the currently initialized tile column
    private final List<ResolvedStructure> activeNatural = new ArrayList<>(8);
    private final List<ResolvedStructure> activeAll = new ArrayList<>(16);
    private final List<ResolvedStructure> renderActive = new ArrayList<>(16);
    private int activeMinY = Integer.MAX_VALUE;
    private int activeMaxY = Integer.MIN_VALUE;
    private boolean renderHasEmissive;

    public RCRoughStructures1_12(@NonNull RCWorldSnapshot1_12 snapshot, int exclusionSearchPad) {
        this.snapshot = snapshot;
        this.exclusionSearchPad = max(2, exclusionSearchPad);
        int wh = max(256, snapshot.worldHeight);
        this.placeAllowed = new boolean[wh];
        this.factorPos = new boolean[wh];
        this.placeWeight = new double[wh];
    }

    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return !this.renderActive.isEmpty() && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

    public boolean hasEmissive() {
        return this.renderHasEmissive;
    }

    /**
     * Returns {@code true} if {@code (wx, wz)} lies inside an active RC building's tree-exclusion zone
     * or inside an active RC decoration tree's core trunk zone (at fine LODs).
     */
    public boolean excludesTrees(int wx, int wz) {
        for (int i = 0, n = this.activeAll.size(); i < n; i++) {
            ResolvedStructure s = this.activeAll.get(i);
            if (wx >= s.exclMinX && wx <= s.exclMaxX && wz >= s.exclMinZ && wz <= s.exclMaxZ) {
                return true;
            }
        }
        return false;
    }

    private boolean excludesDecorationAt(int wx, int wz, TreeExclusionPredicate externalExcl) {
        if (externalExcl != null && externalExcl.isExcluded(wx, wz)) {
            return true;
        }
        for (int i = 0, n = this.activeNatural.size(); i < n; i++) {
            ResolvedStructure s = this.activeNatural.get(i);
            if (wx >= s.exclMinX && wx <= s.exclMaxX && wz >= s.exclMinZ && wz <= s.exclMaxZ) {
                return true;
            }
        }
        return false;
    }

    /**
     * Collects all Recurrent Complex structures overlapping {@code [tileMinX, tileMaxX] x [tileMinZ, tileMaxZ]}
     * at the given LOD level.
     */
    public void prepareForTile(
            int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ,
            int level,
            @NonNull CQRTerrainAccess1_12 terrain,
            TreeExclusionPredicate externalTreeExclusion) {
        this.activeNatural.clear();
        this.activeAll.clear();
        this.renderActive.clear();
        this.activeMinY = Integer.MAX_VALUE;
        this.activeMaxY = Integer.MIN_VALUE;
        this.renderHasEmissive = false;

        if (level > 5) {
            return;
        }

        //Refresh live world spawn point (handles new-world initialization where spawn changes after WorldEvent.Load)
        int spawnX = this.snapshot.getSpawnX();
        int spawnZ = this.snapshot.getSpawnZ();
        if (spawnX != this.cachedSpawnX || spawnZ != this.cachedSpawnZ) {
            this.cachedSpawnX = spawnX;
            this.cachedSpawnZ = spawnZ;
            Arrays.fill(this.natCacheValid, false);
        }

        int step = 1 << level;
        int searchPad = max(this.exclusionSearchPad, step);
        int searchMinX = tileMinX - searchPad;
        int searchMaxX = tileMaxX + searchPad;
        int searchMinZ = tileMinZ - searchPad;
        int searchMaxZ = tileMaxZ + searchPad;

        //When RC decorations are active at L0..L2, expand the search box for natural/static buildings so every
        //  decoration tree overlapping this tile checks the exact same building exclusion set across adjacent tiles.
        int decTrunkReach = (this.snapshot.hasAnyDecoration && level <= 2)
                ? max(this.snapshot.maxDecHalfExtent + step, searchPad + (this.snapshot.maxDecHalfExtent >>> 1) + 2)
                : 0;
        int natSearchPad = max(searchPad, decTrunkReach);
        int natSearchMinX = tileMinX - natSearchPad;
        int natSearchMaxX = tileMaxX + natSearchPad;
        int natSearchMinZ = tileMinZ - natSearchPad;
        int natSearchMaxZ = tileMaxZ + natSearchPad;

        //1. StaticGeneration (fixed coords or repeating patterns; visible up to L5)
        if (this.snapshot.hasAnyStatic) {
            this.collectStatic(natSearchMinX, natSearchMaxX, natSearchMinZ, natSearchMaxZ,
                    searchMinX, searchMaxX, searchMinZ, searchMaxZ,
                    tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, step, spawnX, spawnZ, terrain);
        }

        //2. NaturalGeneration (surface, floating, underwater, half-buried; visible up to L4)
        if (this.snapshot.hasAnyNatural && level <= 4) {
            int minSize = (level <= 2) ? 1 : (level == 3 ? 8 : 24);
            int half = this.snapshot.maxNaturalHalfExtent + TREE_EXCLUSION_PAD;
            int minCX = Math.floorDiv(natSearchMinX - 23 - half, 16);
            int maxCX = Math.floorDiv(natSearchMaxX - 8 + half, 16);
            int minCZ = Math.floorDiv(natSearchMinZ - 23 - half, 16);
            int maxCZ = Math.floorDiv(natSearchMaxZ - 8 + half, 16);

            for (int cx = minCX; cx <= maxCX; cx++) {
                for (int cz = minCZ; cz <= maxCZ; cz++) {
                    ResolvedStructure[] list = this.getOrEvalNaturalChunk(cx, cz, spawnX, spawnZ, terrain);
                    for (int i = 0; i < list.length; i++) {
                        ResolvedStructure s = list[i];
                        if (s.spec.maxDim < minSize) {
                            continue;
                        }
                        if (s.exclMaxX < natSearchMinX || s.exclMinX > natSearchMaxX
                                || s.exclMaxZ < natSearchMinZ || s.exclMinZ > natSearchMaxZ) {
                            continue;
                        }
                        this.activeNatural.add(s);
                        if (s.exclMaxX >= searchMinX && s.exclMinX <= searchMaxX
                                && s.exclMaxZ >= searchMinZ && s.exclMinZ <= searchMaxZ) {
                            this.activeAll.add(s);
                        }
                        int rPad = this.renderPadXZ(s, level, step);
                        if (s.maxX + rPad >= tileMinX && s.minX - rPad <= tileMaxX
                                && s.maxZ + rPad >= tileMinZ && s.minZ - rPad <= tileMaxZ) {
                            this.addRenderable(s, level, step);
                        }
                    }
                }
            }
        }

        //3. VanillaDecorationGeneration / RCBiomeDecorator (big trees, giant mushrooms, cacti, desert wells; L0..L2)
        if (this.snapshot.hasAnyDecoration && level <= 2) {
            int half = this.snapshot.maxDecHalfExtent;
            int minCX = Math.floorDiv(searchMinX - 23 - half, 16);
            int maxCX = Math.floorDiv(searchMaxX - 8 + half, 16);
            int minCZ = Math.floorDiv(searchMinZ - 23 - half, 16);
            int maxCZ = Math.floorDiv(searchMaxZ - 8 + half, 16);

            for (int cx = minCX; cx <= maxCX; cx++) {
                for (int cz = minCZ; cz <= maxCZ; cz++) {
                    ResolvedStructure[] list = this.getOrEvalDecorationChunk(cx, cz, terrain);
                    for (int i = 0; i < list.length; i++) {
                        ResolvedStructure s = list[i];
                        int rPad = this.renderPadXZ(s, level, step);
                        boolean overlapsRender = s.maxX + rPad >= tileMinX && s.minX - rPad <= tileMaxX
                                && s.maxZ + rPad >= tileMinZ && s.minZ - rPad <= tileMaxZ;
                        boolean overlapsExcl = s.exclMaxX >= searchMinX && s.exclMinX <= searchMaxX
                                && s.exclMaxZ >= searchMinZ && s.exclMinZ <= searchMaxZ;
                        if (!overlapsRender && !overlapsExcl) {
                            continue;
                        }
                        if (this.excludesDecorationAt(s.surfX, s.surfZ, externalTreeExclusion)) {
                            continue;
                        }
                        if (overlapsExcl) {
                            this.activeAll.add(s);
                        }
                        if (overlapsRender) {
                            this.addRenderable(s, level, step);
                        }
                    }
                }
            }
        }
    }

    private boolean needsClampAir(ResolvedStructure s, int level) {
        return !this.snapshot.hasWater || level >= 4 || s.isFloating || s.maxY > 96;
    }

    private int renderPadXZ(ResolvedStructure s, int level, int step) {
        if (this.needsClampAir(s, level)) {
            return step;
        }
        return s.grid.pillars.length > 0 ? (step >>> 1) : 0;
    }

    private void addRenderable(ResolvedStructure s, int level, int step) {
        this.renderActive.add(s);
        int pad = this.needsClampAir(s, level) ? step : 0;
        int effMinY = s.naturalSolidActive ? max(1, s.minY - NATURAL_SKIRT_MAX_DEPTH) : s.minY;
        if (s.grid.hasDownwardsPillar) {
            effMinY = 1;
        }
        effMinY = max(0, effMinY - pad);
        int effMaxY = s.grid.hasUpwardsPillar
                ? min(this.snapshot.worldHeight - 1, s.maxY + PILLAR_UPWARDS_MAX_HEIGHT)
                : s.maxY;
        effMaxY += pad;
        if (effMinY < this.activeMinY) {
            this.activeMinY = effMinY;
        }
        if (effMaxY > this.activeMaxY) {
            this.activeMaxY = effMaxY;
        }
        if (s.grid.hasEmissive) {
            this.renderHasEmissive = true;
        }
    }

    // ==================== STATIC GENERATION ====================

    private void collectStatic(
            int natSearchMinX, int natSearchMaxX, int natSearchMinZ, int natSearchMaxZ,
            int searchMinX, int searchMaxX, int searchMinZ, int searchMaxZ,
            int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ,
            int level, int step,
            int spawnX, int spawnZ,
            CQRTerrainAccess1_12 terrain) {
        int minSize = (level <= 2) ? 1 : (level == 3 ? 8 : (level == 4 ? 24 : 32));
        StaticSpec[] statics = this.snapshot.staticSpecs;
        for (int i = 0; i < statics.length; i++) {
            StaticSpec st = statics[i];
            if (st.placer.definitelyUnderground || st.placer.alwaysFail || st.structure.maxDim < minSize) {
                continue;
            }
            int half = (max(st.structure.sizeX, st.structure.sizeZ) >>> 1) + TREE_EXCLUSION_PAD + 1;
            int ax = st.anchorX(spawnX);
            int az = st.anchorZ(spawnZ);
            if (!st.hasPattern) {
                if (ax + half < natSearchMinX || ax - half > natSearchMaxX || az + half < natSearchMinZ || az - half > natSearchMaxZ) {
                    continue;
                }
                long seed = this.evalStaticSeedAt(statics, i, ax, az, spawnX, spawnZ);
                ResolvedStructure resolved = this.resolvePlacement(st.structure, st.placer, ax, az, seed, false, false, 0, terrain);
                if (resolved != null) {
                    this.activeNatural.add(resolved);
                    if (resolved.exclMaxX >= searchMinX && resolved.exclMinX <= searchMaxX
                            && resolved.exclMaxZ >= searchMinZ && resolved.exclMinZ <= searchMaxZ) {
                        this.activeAll.add(resolved);
                    }
                    int rPad = this.renderPadXZ(resolved, level, step);
                    if (resolved.maxX + rPad >= tileMinX && resolved.minX - rPad <= tileMaxX
                            && resolved.maxZ + rPad >= tileMinZ && resolved.minZ - rPad <= tileMaxZ) {
                        this.addRenderable(resolved, level, step);
                    }
                }
            } else {
                int rx = st.repeatX;
                int rz = st.repeatZ;
                int xStart;
                int xEnd;
                int xStep;
                if (rx > 0) {
                    int kMin = Math.floorDiv(natSearchMinX - half - ax, rx);
                    int kMax = Math.floorDiv(natSearchMaxX + half - ax, rx);
                    xStart = ax + kMin * rx;
                    xEnd = ax + kMax * rx;
                    xStep = rx;
                } else {
                    if (ax + half < natSearchMinX || ax - half > natSearchMaxX) {
                        continue;
                    }
                    xStart = xEnd = ax;
                    xStep = 1;
                }
                int zStart;
                int zEnd;
                int zStep;
                if (rz > 0) {
                    int kMin = Math.floorDiv(natSearchMinZ - half - az, rz);
                    int kMax = Math.floorDiv(natSearchMaxZ + half - az, rz);
                    zStart = az + kMin * rz;
                    zEnd = az + kMax * rz;
                    zStep = rz;
                } else {
                    if (az + half < natSearchMinZ || az - half > natSearchMaxZ) {
                        continue;
                    }
                    zStart = zEnd = az;
                    zStep = 1;
                }
                for (int px = xStart; px <= xEnd; px += xStep) {
                    for (int pz = zStart; pz <= zEnd; pz += zStep) {
                        long seed = this.evalStaticSeedAt(statics, i, px, pz, spawnX, spawnZ);
                        ResolvedStructure resolved = this.resolvePlacement(st.structure, st.placer, px, pz, seed, false, false, 0, terrain);
                        if (resolved != null) {
                            this.activeNatural.add(resolved);
                            if (resolved.exclMaxX >= searchMinX && resolved.exclMinX <= searchMaxX
                                    && resolved.exclMaxZ >= searchMinZ && resolved.exclMinZ <= searchMaxZ) {
                                this.activeAll.add(resolved);
                            }
                            int rPad = this.renderPadXZ(resolved, level, step);
                            if (resolved.maxX + rPad >= tileMinX && resolved.minX - rPad <= tileMaxX
                                    && resolved.maxZ + rPad >= tileMinZ && resolved.minZ - rPad <= tileMaxZ) {
                                this.addRenderable(resolved, level, step);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Computes the exact {@code chunkRand.nextLong()} seed consumed by {@code WorldGenStructures.planStaticStructuresInChunk}
     * for {@code statics[targetIdx]} at world surface coordinate {@code (targetX, targetZ)}.
     */
    private long evalStaticSeedAt(StaticSpec[] statics, int targetIdx, int targetX, int targetZ, int spawnX, int spawnZ) {
        int cx = targetX >> 4;
        int cz = targetZ >> 4;
        this.seedChunkPopRand(cx, cz);
        for (int j = 0; j < targetIdx; j++) {
            int n = countStaticHitsInChunk(statics[j], cx, cz, spawnX, spawnZ);
            for (int k = 0; k < n; k++) {
                this.chunkRand.nextLong();
            }
        }
        StaticSpec target = statics[targetIdx];
        if (!target.hasPattern) {
            return this.chunkRand.nextLong();
        }
        int ax = target.anchorX(spawnX);
        int az = target.anchorZ(spawnZ);
        int rx = target.repeatX;
        int rz = target.repeatZ;
        int cMinX = cx << 4;
        int cMaxX = cMinX + 15;
        int cMinZ = cz << 4;
        int cMaxZ = cMinZ + 15;
        int xStart = (rx > 0) ? (ax + Math.floorDiv(cMinX - ax + rx - 1, rx) * rx) : ax;
        int xStep = (rx > 0) ? rx : 1;
        int xEnd = (rx > 0) ? cMaxX : ax;
        int zStart = (rz > 0) ? (az + Math.floorDiv(cMinZ - az + rz - 1, rz) * rz) : az;
        int zStep = (rz > 0) ? rz : 1;
        int zEnd = (rz > 0) ? cMaxZ : az;
        for (int px = xStart; px <= xEnd && px >= cMinX && px <= cMaxX; px += xStep) {
            for (int pz = zStart; pz <= zEnd && pz >= cMinZ && pz <= cMaxZ; pz += zStep) {
                long s = this.chunkRand.nextLong();
                if (px == targetX && pz == targetZ) {
                    return s;
                }
            }
        }
        return this.chunkRand.nextLong();
    }

    private static int countStaticHitsInChunk(StaticSpec st, int cx, int cz, int spawnX, int spawnZ) {
        int ax = st.anchorX(spawnX);
        int az = st.anchorZ(spawnZ);
        if (!st.hasPattern) {
            return ((ax >> 4) == cx && (az >> 4) == cz) ? 1 : 0;
        }
        int cMinX = cx << 4;
        int cMaxX = cMinX + 15;
        int cMinZ = cz << 4;
        int cMaxZ = cMinZ + 15;
        int xHits = countAxisHitsInChunk(ax, st.repeatX, cMinX, cMaxX);
        if (xHits == 0) {
            return 0;
        }
        int zHits = countAxisHitsInChunk(az, st.repeatZ, cMinZ, cMaxZ);
        return xHits * zHits;
    }

    private static int countAxisHitsInChunk(int anchor, int repeat, int cMin, int cMax) {
        if (repeat <= 0) {
            return (anchor >= cMin && anchor <= cMax) ? 1 : 0;
        }
        int first = anchor + Math.floorDiv(cMin - anchor + repeat - 1, repeat) * repeat;
        if (first > cMax) {
            return 0;
        }
        return (cMax - first) / repeat + 1;
    }

    // ==================== NATURAL GENERATION (EXACT PopulateChunkEvent.Pre RNG) ====================

    private void seedChunkPopRand(int cx, int cz) {
        this.chunkRand.setSeed((long) cx * this.snapshot.chunkSeedMulX + (long) cz * this.snapshot.chunkSeedMulZ ^ this.snapshot.worldSeed);
    }

    private ResolvedStructure[] getOrEvalNaturalChunk(int cx, int cz, int spawnX, int spawnZ, CQRTerrainAccess1_12 terrain) {
        long key = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        int slot = hashSlot(key, NAT_CACHE_MASK);
        if (this.natCacheValid[slot] && this.natCacheKeys[slot] == key) {
            return this.natCacheVals[slot];
        }
        ResolvedStructure[] result = this.evalNaturalChunk(cx, cz, spawnX, spawnZ, terrain);
        this.natCacheKeys[slot] = key;
        this.natCacheValid[slot] = true;
        this.natCacheVals[slot] = result;
        return result;
    }

    private ResolvedStructure[] evalNaturalChunk(int cx, int cz, int spawnX, int spawnZ, CQRTerrainAccess1_12 terrain) {
        RCWorldSnapshot1_12 snap = this.snapshot;
        if (snap.dimensionId == 0 && snap.minDistToSpawnSq > 0.0f) {
            double dx = (double) (cx * 16 + 8) - (double) spawnX;
            double dz = (double) (cz * 16 + 8) - (double) spawnZ;
            if (dx * dx + dz * dz < (double) snap.minDistToSpawnSq) {
                return EMPTY_RESOLVED;
            }
        }

        int biomeGen = terrain.sampleExactBiome(cx * 16 + 8, cz * 16 + 8);
        if (biomeGen < 0 || biomeGen >= snap.biomeLen || !snap.biomeNaturalEnabled[biomeGen]) {
            return EMPTY_RESOLVED;
        }
        BiomeNaturalSelector selector = snap.naturalSelectors[biomeGen];
        if (selector == null) {
            return EMPTY_RESOLVED;
        }

        this.seedChunkPopRand(cx, cz);

        //Consume any StaticGeneration random.nextLong() calls (both single & repeating pattern) occurring before planStructuresInChunk
        if (snap.hasAnyStatic) {
            StaticSpec[] statics = snap.staticSpecs;
            for (int i = 0; i < statics.length; i++) {
                int hits = countStaticHitsInChunk(statics[i], cx, cz, spawnX, spawnZ);
                for (int k = 0; k < hits; k++) {
                    this.chunkRand.nextLong();
                }
            }
        }

        int biome00 = terrain.sampleExactBiome(cx * 16, cz * 16);
        if (biome00 < 0 || biome00 >= snap.biomeLen) {
            biome00 = biomeGen;
        }

        int dcx = (spawnX >> 4) - cx;
        int dcz = (spawnZ >> 4) - cz;
        float distToSpawn = (float) Math.sqrt((double) (dcx * dcx + dcz * dcz));

        //Exact replay of MixingStructureSelector.generatedStructures(...)
        int pendingCount = 0;
        NaturalCategoryBucket[] cats = selector.categories;
        double spawnMod = snap.structureSpawnChanceModifier;
        for (int c = 0; c < cats.length; c++) {
            NaturalCategoryBucket cat = cats[c];
            if (cat.spawnChancesByBiome == null) {
                continue;
            }
            double[] chances = cat.spawnChancesByBiome[biome00];
            if (chances == null) {
                continue;
            }
            double mult = cat.amountMultiplier * cat.distanceMultiplier(distToSpawn) * spawnMod;
            int count = 0;
            for (int i = 0; i < chances.length; i++) {
                if (this.chunkRand.nextDouble() < chances[i] * mult) {
                    count++;
                }
            }
            for (int k = 0; k < count; k++) {
                NaturalEntry picked = selectNaturalWeighted(this.chunkRand, cat.items, cat.totalWeight);
                if (picked != null && pendingCount < this.pendingNatural.length) {
                    this.pendingNatural[pendingCount++] = picked;
                }
            }
        }

        if (pendingCount == 0) {
            return EMPTY_RESOLVED;
        }

        List<ResolvedStructure> out = null;
        for (int i = 0; i < pendingCount; i++) {
            NaturalEntry entry = this.pendingNatural[i];
            long seed = this.chunkRand.nextLong();
            if (entry.placer.definitelyUnderground || entry.placer.alwaysFail) {
                continue;
            }

            //WorldGenStructures.randomSurfacePos(chunkPos, seed)
            this.auxRand.setSeed(seed ^ POS_SEED);
            int surfX = (cx << 4) + this.auxRand.nextInt(16) + 8;
            int surfZ = (cz << 4) + this.auxRand.nextInt(16) + 8;

            //Check biome-edge compatibility at surfaceBoundingBox center (WorldGenStructures.planStructureInChunk line 88)
            this.auxRand.setSeed(seed ^ TRANSFORM_SEED);
            int rot = entry.structure.rotatable ? this.auxRand.nextInt(4) : 0;
            boolean mir = entry.structure.mirrorable && this.auxRand.nextBoolean();
            int rotSX = (rot & 1) == 1 ? entry.structure.sizeZ : entry.structure.sizeX;
            int rotSZ = (rot & 1) == 1 ? entry.structure.sizeX : entry.structure.sizeZ;
            int minX = surfX - (rotSX / 2);
            int minZ = surfZ - (rotSZ / 2);
            int centerX = (minX + (minX + rotSX - 1)) / 2;
            int centerZ = (minZ + (minZ + rotSZ - 1)) / 2;
            int centerBiome = terrain.sampleExactBiome(centerX, centerZ);
            if (entry.weightForBiome(centerBiome) <= 0.0d) {
                continue;
            }

            ResolvedStructure resolved = this.resolvePlacementWithTransform(
                    entry.structure, entry.placer, surfX, surfZ, rot, mir, seed, false, false, 0, terrain);
            if (resolved != null) {
                if (out == null) {
                    out = new ArrayList<>(pendingCount);
                }
                out.add(resolved);
            }
        }

        return (out != null && !out.isEmpty()) ? out.toArray(new ResolvedStructure[0]) : EMPTY_RESOLVED;
    }

    // ==================== DECORATION GENERATION (RCBiomeDecorator / VanillaDecorationGeneration) ====================

    private ResolvedStructure[] getOrEvalDecorationChunk(int cx, int cz, CQRTerrainAccess1_12 terrain) {
        long key = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        int slot = hashSlot(key, DEC_CACHE_MASK);
        if (this.decCacheValid[slot] && this.decCacheKeys[slot] == key) {
            return this.decCacheVals[slot];
        }
        ResolvedStructure[] result = this.evalDecorationChunk(cx, cz, terrain);
        this.decCacheKeys[slot] = key;
        this.decCacheValid[slot] = true;
        this.decCacheVals[slot] = result;
        return result;
    }

    private ResolvedStructure[] evalDecorationChunk(int cx, int cz, CQRTerrainAccess1_12 terrain) {
        RCWorldSnapshot1_12 snap = this.snapshot;
        //Exact RCBiomeDecorator biome sample point: chunkPos.add(16, 0, 16)
        int biomeId = terrain.sampleExactBiome((cx << 4) + 16, (cz << 4) + 16);
        if (biomeId < 0 || biomeId >= snap.biomeLen) {
            return EMPTY_RESOLVED;
        }
        BiomeDecorationInfo info = snap.decorationInfos[biomeId];
        if (info == null) {
            return EMPTY_RESOLVED;
        }

        long chunkDecSeed = mix64(snap.worldSeed ^ DEC_CHUNK_SALT ^ ((long) cx * 341873128712L) ^ ((long) cz * 132897987541L));
        this.chunkRand.setSeed(chunkDecSeed);

        List<ResolvedStructure> out = null;

        for (int t = 0; t < RCWorldSnapshot1_12.DEC_COUNT; t++) {
            DecorationPool pool = info.pools[t];
            if (pool == null) {
                continue;
            }
            double baseWeight = snap.baseDecorationWeights[t];
            if (baseWeight <= 0.0d) {
                continue;
            }

            int origAmount;
            if (t == RCWorldSnapshot1_12.DEC_TREE) {
                origAmount = info.treesPerChunk;
                if (this.chunkRand.nextFloat() < info.extraTreeChance) {
                    origAmount++;
                }
            } else if (t == RCWorldSnapshot1_12.DEC_BIG_SHROOM) {
                origAmount = info.bigMushroomsPerChunk;
            } else if (t == RCWorldSnapshot1_12.DEC_CACTUS) {
                origAmount = info.cactiPerChunk;
            } else {
                origAmount = this.chunkRand.nextInt(100) == 0 ? 1 : 0;
            }
            if (origAmount <= 0) {
                continue;
            }

            double effWeight = pool.selectorTotalWeight * baseWeight;
            int rcAmount = 0;
            for (int i = 0; i < origAmount; i++) {
                if (this.chunkRand.nextDouble() * (effWeight + 1.0d) > 1.0d) {
                    rcAmount++;
                }
            }
            if (rcAmount <= 0) {
                continue;
            }
            if (rcAmount > MAX_DEC_PER_TYPE_PER_CHUNK) {
                rcAmount = MAX_DEC_PER_TYPE_PER_CHUNK;
            }

            boolean isFoliage = (t == RCWorldSnapshot1_12.DEC_TREE || t == RCWorldSnapshot1_12.DEC_BIG_SHROOM);

            for (int i = 0; i < rcAmount; i++) {
                for (int tries = 0; tries < DEC_STRUCTURE_TRIES; tries++) {
                    DecorationEntry picked = selectDecWeighted(this.chunkRand, pool.items, pool.itemsTotalWeight);
                    if (picked == null) {
                        break;
                    }
                    long seed = this.chunkRand.nextLong();
                    this.auxRand.setSeed(seed ^ POS_SEED);
                    int surfX = (cx << 4) + this.auxRand.nextInt(16) + 8;
                    int surfZ = (cz << 4) + this.auxRand.nextInt(16) + 8;

                    //Avoid stacking multiple RC tree trunks directly on top of each other inside the same chunk
                    if (isFoliage && out != null) {
                        boolean tooClose = false;
                        for (int k = 0, kn = out.size(); k < kn; k++) {
                            ResolvedStructure prev = out.get(k);
                            int ddx = surfX - prev.surfX;
                            int ddz = surfZ - prev.surfZ;
                            if (ddx * ddx + ddz * ddz < 25) {
                                tooClose = true;
                                break;
                            }
                        }
                        if (tooClose) {
                            continue;
                        }
                    }

                    ResolvedStructure resolved = this.resolvePlacement(
                            picked.structure, picked.placer, surfX, surfZ, seed, true, isFoliage, isFoliage ? info.minTreeY : 0, terrain);
                    if (resolved != null) {
                        if (out == null) {
                            out = new ArrayList<>(rcAmount);
                        }
                        out.add(resolved);
                        break;
                    }
                }
            }
        }

        return (out != null && !out.isEmpty()) ? out.toArray(new ResolvedStructure[0]) : EMPTY_RESOLVED;
    }

    // ==================== GENERIC PLACER EMULATION ====================

    private ResolvedStructure resolvePlacement(
            StructureSpec spec, PlacerSpec placer,
            int surfX, int surfZ, long seed,
            boolean isDecoration, boolean checkTreeSlope, int minTreeY,
            CQRTerrainAccess1_12 terrain) {
        this.auxRand.setSeed(seed ^ TRANSFORM_SEED);
        int rot = spec.rotatable ? this.auxRand.nextInt(4) : 0;
        boolean mir = spec.mirrorable && this.auxRand.nextBoolean();
        return this.resolvePlacementWithTransform(spec, placer, surfX, surfZ, rot, mir, seed, isDecoration, checkTreeSlope, minTreeY, terrain);
    }

    private ResolvedStructure resolvePlacementWithTransform(
            StructureSpec spec, PlacerSpec placer,
            int surfX, int surfZ, int rot, boolean mir, long seed,
            boolean isDecoration, boolean checkTreeSlope, int minTreeY,
            CQRTerrainAccess1_12 terrain) {
        if (placer.alwaysFail || placer.definitelyUnderground) {
            return null;
        }
        int rotSX = (rot & 1) == 1 ? spec.sizeZ : spec.sizeX;
        int rotSY = spec.sizeY;
        int rotSZ = (rot & 1) == 1 ? spec.sizeX : spec.sizeZ;
        int minX = surfX - (rotSX / 2);
        int minZ = surfZ - (rotSZ / 2);
        int maxX = minX + rotSX - 1;
        int maxZ = minZ + rotSZ - 1;

        RCWorldSnapshot1_12 snap = this.snapshot;
        int worldHeight = snap.worldHeight;
        int seaLevel = snap.seaLevel;
        int waterTop = seaLevel - 1;
        int maxAllowedY = worldHeight - rotSY;
        if (maxAllowedY < 1) {
            return null;
        }

        //Sample terrain surface across footprint (3x3 grid for medium/large structures, 5 points for small)
        int sampleCount = 0;
        int minSurfY = Integer.MAX_VALUE;
        int maxSurfY = Integer.MIN_VALUE;
        int waterCols = 0;

        if (!placer.isFloating) {
            int gridN = (max(rotSX, rotSZ) <= 5) ? 2 : 3;
            for (int ix = 0; ix < gridN; ix++) {
                int wx = (gridN == 1) ? surfX : (minX + ((rotSX - 1) * ix) / (gridN - 1));
                for (int iz = 0; iz < gridN; iz++) {
                    int wz = (gridN == 1) ? surfZ : (minZ + ((rotSZ - 1) * iz) / (gridN - 1));
                    double sf = terrain.sampleExactSurfaceY(wx, wz);
                    if (sf <= -500.0d) {
                        continue;
                    }
                    int sy = (int) Math.floor(sf);
                    this.surfSamples[sampleCount++] = sy;
                    if (sy < minSurfY) {
                        minSurfY = sy;
                    }
                    if (sy > maxSurfY) {
                        maxSurfY = sy;
                    }
                    if (snap.hasWater && sy < waterTop) {
                        waterCols++;
                    }
                }
            }
            if (sampleCount == 0) {
                return null;
            }
        } else {
            double sf = terrain.sampleExactSurfaceY(surfX, surfZ);
            minSurfY = maxSurfY = sf > -500.0d ? (int) Math.floor(sf) : seaLevel;
            this.surfSamples[0] = minSurfY;
            sampleCount = 1;
        }

        //Decoration trees/mushrooms require dry ground and non-cliff slope near the trunk (TransformerEnsureBlocks)
        if (checkTreeSlope) {
            double centerSf = terrain.sampleExactSurfaceY(surfX, surfZ);
            if (centerSf <= -500.0d) {
                return null;
            }
            int centerSy = (int) Math.floor(centerSf);
            if ((snap.hasWater && centerSy < seaLevel - 1) || centerSy < minTreeY) {
                return null;
            }
            //Check 4 points 2 blocks around trunk center so trees don't spawn perched on sheer cliffs
            int trunkMin = centerSy;
            int trunkMax = centerSy;
            int[] offX = {-2, 2, 0, 0};
            int[] offZ = {0, 0, -2, 2};
            for (int k = 0; k < 4; k++) {
                double nsf = terrain.sampleExactSurfaceY(surfX + offX[k], surfZ + offZ[k]);
                if (nsf <= -500.0d) {
                    return null;
                }
                int nsy = (int) Math.floor(nsf);
                if (nsy < trunkMin) {
                    trunkMin = nsy;
                }
                if (nsy > trunkMax) {
                    trunkMax = nsy;
                }
            }
            if (trunkMax - trunkMin > 4) {
                return null;
            }
        }

        //FactorMatch water checks (surface.rcgp rejects water; liquid_surface requires water)
        if (snap.hasWater) {
            if (placer.rejectLiquid && waterCols > 0) {
                return null;
            }
            if (placer.requireLiquid && waterCols == 0) {
                return null;
            }
        }

        //Evaluate GenericPlacer LimitFactors exactly over Y in [0..maxAllowedY]
        int safeBaseline = min(max(placer.baseline, 0), rotSY - 1);
        int baseY = this.evaluateLimitFactors(placer, rotSY, safeBaseline, sampleCount, waterTop, maxAllowedY, seed);
        if (baseY < 1 || baseY + rotSY - 1 > worldHeight - 2) {
            return null;
        }

        //Skip structures that end up completely buried underground (e.g. CuboneSkull)
        if (!placer.isFloating && baseY + rotSY - 1 < minSurfY - 2) {
            return null;
        }

        //Lazily fetch or build the immutable 3D-mipmapped voxel grid for this generation mode
        RCStructureVoxelGrid1_12 grid = snap.getOrBuildGrid(spec, isDecoration);
        if (grid == null || !grid.hasAnyEffect) {
            return null;
        }

        boolean naturalSolidActive = isDecoration ? grid.naturalSolidForDecoration : grid.naturalSolidForNatural;
        boolean naturalAirActive = !isDecoration && grid.naturalAirForNatural;

        //Tree exclusion box: full footprint for buildings, tighter trunk core for decoration trees
        int exclMinX;
        int exclMaxX;
        int exclMinZ;
        int exclMaxZ;
        if (isDecoration) {
            int coreR = max(2, min(rotSX, rotSZ) / 4);
            exclMinX = surfX - coreR;
            exclMaxX = surfX + coreR;
            exclMinZ = surfZ - coreR;
            exclMaxZ = surfZ + coreR;
        } else {
            exclMinX = minX - TREE_EXCLUSION_PAD;
            exclMaxX = maxX + TREE_EXCLUSION_PAD;
            exclMinZ = minZ - TREE_EXCLUSION_PAD;
            exclMaxZ = maxZ + TREE_EXCLUSION_PAD;
        }

        boolean floating = placer.isFloating || (baseY > maxSurfY + 4);
        return new ResolvedStructure(
                spec, grid,
                surfX, surfZ,
                minX, baseY, minZ,
                maxX, baseY + rotSY - 1, maxZ,
                exclMinX, exclMaxX, exclMinZ, exclMaxZ,
                rot, mir,
                isDecoration, floating,
                naturalSolidActive, naturalAirActive);
    }

    private int evaluateLimitFactors(
            PlacerSpec placer, int structHeight, int safeBaseline,
            int sampleCount, int waterTop, int maxAllowedY, long seed) {
        LimitFactorSpec[] factors = placer.limitFactors;
        if (factors.length == 0) {
            return -1;
        }
        RCWorldSnapshot1_12 snap = this.snapshot;
        int worldHeight = snap.worldHeight;
        int seaLevel = snap.seaLevel;

        Arrays.fill(this.placeAllowed, 0, maxAllowedY + 1, true);
        Arrays.fill(this.placeWeight, 0, maxAllowedY + 1, 1.0d);

        for (int f = 0; f < factors.length; f++) {
            LimitFactorSpec lf = factors[f];
            Arrays.fill(this.factorPos, 0, maxAllowedY + 1, false);
            int pos = worldHeight - 1;

            RaySpec[] rays = lf.rays;
            for (int r = 0; r < rays.length; r++) {
                RaySpec ray = rays[r];
                int before = pos;
                int nextPos = this.castRay(ray, pos, structHeight, safeBaseline, sampleCount, waterTop, worldHeight, seaLevel);
                if (nextPos == Integer.MIN_VALUE) {
                    break;
                }
                pos = nextPos;

                if (!Float.isNaN(ray.weight)) {
                    int lo = max(0, min(before, pos));
                    int hi = min(maxAllowedY, max(before, pos));
                    if (lo <= hi) {
                        float w = (float) Math.pow(ray.weight, lf.priority);
                        if (w <= 0.0f) {
                            for (int y = lo; y <= hi; y++) {
                                this.placeAllowed[y] = false;
                            }
                        } else {
                            for (int y = lo; y <= hi; y++) {
                                if (this.placeAllowed[y]) {
                                    this.factorPos[y] = true;
                                    this.placeWeight[y] *= w;
                                }
                            }
                        }
                    }
                }
            }

            //GenericPlacer line 92: intersect considerable with the union of this factor's positive intervals
            for (int y = 0; y <= maxAllowedY; y++) {
                if (!this.factorPos[y]) {
                    this.placeAllowed[y] = false;
                }
            }
        }

        double totalW = 0.0d;
        int validCount = 0;
        int lastValid = -1;
        for (int y = 0; y <= maxAllowedY; y++) {
            if (this.placeAllowed[y] && this.placeWeight[y] > 0.0d) {
                totalW += this.placeWeight[y];
                validCount++;
                lastValid = y;
            }
        }
        if (validCount == 0) {
            return -1;
        }
        if (validCount == 1) {
            return lastValid;
        }

        this.auxRand.setSeed(seed ^ PLACE_SEED);
        double pick = this.auxRand.nextDouble() * totalW;
        for (int y = 0; y <= maxAllowedY; y++) {
            if (this.placeAllowed[y] && this.placeWeight[y] > 0.0d) {
                pick -= this.placeWeight[y];
                if (pick <= 0.0d) {
                    return y;
                }
            }
        }
        return lastValid;
    }

    private int castRay(
            RaySpec ray, int curY, int structHeight, int safeBaseline,
            int sampleCount, int waterTop, int worldHeight, int seaLevel) {
        switch (ray.kind) {
            case RaySpec.KIND_DYNPOS:
                if (ray.intArg == RaySpec.DYN_BEDROCK) {
                    return 0;
                } else if (ray.intArg == RaySpec.DYN_SEALEVEL) {
                    return seaLevel;
                } else {
                    return worldHeight - 1 - structHeight;
                }
            case RaySpec.KIND_MOVE: {
                int ny = curY + ray.intArg;
                return (ny >= 0 && ny < worldHeight) ? ny : Integer.MIN_VALUE;
            }
            case RaySpec.KIND_DYNMOVE_HEIGHT:
                return curY + (ray.up ? structHeight : -structHeight);
            case RaySpec.KIND_AVERAGE:
                return this.castAverageRay(ray, curY, safeBaseline, sampleCount, waterTop);
            case RaySpec.KIND_MATCHER:
                return this.castMatcherRay(ray, curY, safeBaseline, sampleCount, waterTop);
            default:
                return Integer.MIN_VALUE;
        }
    }

    private int castAverageRay(RaySpec ray, int curY, int safeBaseline, int sampleCount, int waterTop) {
        boolean hasWater = this.snapshot.hasWater;
        int startY = curY + safeBaseline;
        int n = 0;
        for (int i = 0; i < sampleCount; i++) {
            int surf = this.surfSamples[i];
            int hit;
            switch (ray.matchMode) {
                case RaySpec.MATCH_LIQUID_ONLY:
                    if (!hasWater || surf >= waterTop) {
                        continue;
                    }
                    if (!ray.up) {
                        if (startY <= surf) {
                            continue;
                        }
                        hit = min(waterTop, startY);
                    } else {
                        if (startY > waterTop) {
                            continue;
                        }
                        hit = max(surf + 1, startY);
                    }
                    break;
                case RaySpec.MATCH_SOLID_OR_LIQUID: {
                    int top = (hasWater && surf < waterTop) ? waterTop : surf;
                    if (!ray.up) {
                        hit = min(top, startY);
                    } else {
                        if (startY > top) {
                            continue;
                        }
                        hit = startY;
                    }
                    break;
                }
                case RaySpec.MATCH_DRY_SOLID:
                    if (hasWater && surf < waterTop) {
                        continue;
                    }
                    if (!ray.up) {
                        hit = min(surf, startY);
                    } else {
                        if (startY > surf) {
                            continue;
                        }
                        hit = startY;
                    }
                    break;
                case RaySpec.MATCH_AIR_ONLY: {
                    int top = (hasWater && surf < waterTop) ? waterTop : surf;
                    if (!ray.up) {
                        if (startY <= top) {
                            continue;
                        }
                        hit = startY;
                    } else {
                        hit = max(top + 1, startY);
                        if (hit >= this.snapshot.worldHeight) {
                            continue;
                        }
                    }
                    break;
                }
                default: //MATCH_SOLID_ONLY
                    if (!ray.up) {
                        hit = min(surf, startY);
                    } else {
                        if (startY > surf) {
                            continue;
                        }
                        hit = startY;
                    }
                    break;
            }
            this.hitSamples[n++] = hit - safeBaseline;
        }
        if (n == 0) {
            return Integer.MIN_VALUE;
        }
        int avg = robustAverage(this.hitSamples, n);
        return avg >= 0 ? avg : Integer.MIN_VALUE;
    }

    private int castMatcherRay(RaySpec ray, int curY, int safeBaseline, int sampleCount, int waterTop) {
        boolean hasWater = this.snapshot.hasWater;
        int needed = max(1, (int) (sampleCount * ray.requiredRatio));
        int n = 0;
        if (ray.matchMode == RaySpec.MATCH_AIR_ONLY) {
            int startY = curY + safeBaseline;
            int worldHeight = this.snapshot.worldHeight;
            for (int i = 0; i < sampleCount; i++) {
                int surf = this.surfSamples[i];
                int top = (hasWater && surf < waterTop) ? waterTop : surf;
                if (!ray.up) {
                    if (startY <= top) {
                        continue;
                    }
                    this.hitSamples[n++] = curY;
                } else {
                    int hit = max(top + 1, startY);
                    if (hit >= worldHeight) {
                        continue;
                    }
                    this.hitSamples[n++] = hit - safeBaseline;
                }
            }
            if (n < needed) {
                return Integer.MIN_VALUE;
            }
            if (!ray.up) {
                return curY >= 0 ? curY : Integer.MIN_VALUE;
            }
            Arrays.sort(this.hitSamples, 0, n);
            int res = max(curY, this.hitSamples[needed - 1]);
            return res >= 0 && res < worldHeight ? res : Integer.MIN_VALUE;
        }
        for (int i = 0; i < sampleCount; i++) {
            int surf = this.surfSamples[i];
            int hit;
            switch (ray.matchMode) {
                case RaySpec.MATCH_LIQUID_ONLY:
                    if (!hasWater || surf >= waterTop) {
                        continue;
                    }
                    hit = waterTop;
                    break;
                case RaySpec.MATCH_SOLID_OR_LIQUID:
                    hit = (hasWater && surf < waterTop) ? waterTop : surf;
                    break;
                case RaySpec.MATCH_DRY_SOLID:
                    if (hasWater && surf < waterTop) {
                        continue;
                    }
                    hit = surf;
                    break;
                default:
                    hit = surf;
                    break;
            }
            this.hitSamples[n++] = hit - safeBaseline;
        }
        if (n < needed) {
            return Integer.MIN_VALUE;
        }
        Arrays.sort(this.hitSamples, 0, n);
        //Scanning downwards: highest Y where at least `needed` columns have hit >= Y -> (n - needed)-th sorted element
        //Scanning upwards: lowest Y where at least `needed` columns have hit <= Y -> (needed - 1)-th sorted element
        int res = ray.up ? this.hitSamples[needed - 1] : this.hitSamples[n - needed];
        if (!ray.up && res > curY) {
            res = curY;
        } else if (ray.up && res < curY) {
            res = curY;
        }
        return res >= 0 ? res : Integer.MIN_VALUE;
    }

    private static int robustAverage(int[] vals, int count) {
        int sum = 0;
        for (int i = 0; i < count; i++) {
            sum += vals[i];
        }
        int avg = sum / count;
        int distSum = 0;
        for (int i = 0; i < count; i++) {
            distSum += abs(vals[i] - avg);
        }
        int avgDist = distSum / count;
        int newSum = 0;
        int kept = 0;
        for (int i = 0; i < count; i++) {
            if (abs(vals[i] - avg) <= avgDist * 2) {
                newSum += vals[i];
                kept++;
            }
        }
        return kept > 0 ? (newSum / kept) : avg;
    }

    // ==================== RASTERIZATION INTO DENSITY & STATE OVERRIDE GRIDS ====================

    /**
     * Rasterizes all active Recurrent Complex structures into {@code densityMap} and {@code stateOverride}.
     *
     * @param surfaceYGrid  per-column terrain surface heights ({@code size * size}), or {@code null} (End)
     * @param vanillaBiomes per-column raw vanilla biome IDs ({@code size * size}), or {@code null} (End)
     */
    public void applyStructures(
            @NonNull double[] densityMap,
            @NonNull int[] stateOverride,
            double[] surfaceYGrid,
            int[] vanillaBiomes,
            int baseX, int baseY, int baseZ,
            int level, int size) {
        if (this.renderActive.isEmpty()) {
            return;
        }
        int step = 1 << level;
        int tileMaxY = baseY + ((size - 1) << level);
        if (!this.overlapsY(baseY, tileMaxY)) {
            return;
        }

        double solidD = (level >= 4) ? (step * 0.5d) : 1.0d;

        for (int i = 0, n = this.renderActive.size(); i < n; i++) {
            ResolvedStructure inst = this.renderActive.get(i);
            boolean clampAir = (surfaceYGrid == null) || (level >= 4) || inst.isFloating || (inst.maxY > 96);
            int pad = clampAir ? step : 0;
            int effMinY = inst.naturalSolidActive ? max(1, inst.minY - NATURAL_SKIRT_MAX_DEPTH) : inst.minY;
            if (inst.grid.hasDownwardsPillar) {
                effMinY = 1;
            }
            effMinY = max(0, effMinY - pad);
            int effMaxY = inst.grid.hasUpwardsPillar
                    ? min(this.snapshot.worldHeight - 1, inst.maxY + PILLAR_UPWARDS_MAX_HEIGHT)
                    : inst.maxY;
            effMaxY += pad;
            if (tileMaxY < effMinY || baseY > effMaxY) {
                continue;
            }
            this.rasterizeStructure(inst, densityMap, stateOverride, surfaceYGrid, vanillaBiomes, baseX, baseY, baseZ, level, step, size, solidD, clampAir);
        }
    }

    private void rasterizeStructure(
            ResolvedStructure inst,
            double[] densityMap, int[] stateOverride,
            double[] surfaceYGrid, int[] vanillaBiomes,
            int baseX, int baseY, int baseZ,
            int level, int step, int size, double solidD, boolean clampAir) {
        int tileMaxX = baseX + ((size - 1) << level);
        int tileMaxY = baseY + ((size - 1) << level);
        int tileMaxZ = baseZ + ((size - 1) << level);

        //Clamp extreme negative air densities (End, floating sky shrines, tall towers at L4+ heightField)
        //  within 1 voxel step of the structure so dual-contouring QEF gradients remain well-conditioned.
        if (clampAir) {
            int cxMin = max(0, (inst.minX - baseX - 1) >> level);
            int cxMax = min(size - 1, (inst.maxX + step - baseX) >> level);
            int cyMin = max(0, (inst.minY - baseY - 1) >> level);
            int cyMax = min(size - 1, (inst.maxY + step - baseY) >> level);
            int czMin = max(0, (inst.minZ - baseZ - 1) >> level);
            int czMax = min(size - 1, (inst.maxZ + step - baseZ) >> level);
            double negClamp = -solidD;
            for (int dx = cxMin; dx <= cxMax; dx++) {
                int xOff = dx * size;
                for (int dy = cyMin; dy <= cyMax; dy++) {
                    int xyOff = (xOff + dy) * size;
                    for (int dz = czMin; dz <= czMax; dz++) {
                        int idx = xyOff + dz;
                        if (densityMap[idx] < negClamp) {
                            densityMap[idx] = negClamp;
                        }
                    }
                }
            }
        }

        int dxMin = max(0, (inst.minX - baseX) >> level);
        int dxMax = min(size - 1, (inst.maxX - baseX) >> level);
        int dzMin = max(0, (inst.minZ - baseZ) >> level);
        int dzMax = min(size - 1, (inst.maxZ - baseZ) >> level);

        RCStructureVoxelGrid1_12 grid = inst.grid;
        if (dxMin <= dxMax && dzMin <= dzMax) {
            int[] pal = grid.palette;
            int mip = min(level, grid.maxMip);
            boolean allowCarve = !inst.isDecoration && level <= 2;
            boolean natSolidActive = inst.naturalSolidActive;
            boolean natAirActive = inst.naturalAirActive && allowCarve;
            boolean isEnd = this.snapshot.dimensionId == 1;
            int stoneCutY = this.snapshot.seaLevel - 3;
            int stoneState = this.snapshot.stoneState;
            int obsidianState = this.snapshot.obsidianState;

            int dyMin = max(0, (inst.minY - baseY) >> level);
            int dyMax = min(size - 1, (inst.maxY - baseY) >> level);

            for (int dx = dxMin; dx <= dxMax; dx++) {
                int wx = baseX + (dx << level);
                if (wx < inst.minX || wx > inst.maxX) {
                    continue;
                }
                for (int dz = dzMin; dz <= dzMax; dz++) {
                    int wz = baseZ + (dz << level);
                    if (wz < inst.minZ || wz > inst.maxZ) {
                        continue;
                    }
                    int lx = inst.worldToLocalX(wx, wz);
                    int lz = inst.worldToLocalZ(wx, wz);
                    if (lx < 0 || lx >= grid.sizeX || lz < 0 || lz >= grid.sizeZ) {
                        continue;
                    }

                    int colIdx = dx * size + dz;
                    int colBiome = vanillaBiomes != null ? vanillaBiomes[colIdx] : -1;
                    int topState = isEnd ? obsidianState : this.snapshot.biomeTopState(colBiome);
                    int fillerState = isEnd ? obsidianState : this.snapshot.biomeFillerState(colBiome);

                    //1. Natural hillside foundation skirt below lowest VOXEL_NATURAL_SOLID in this column
                    if (natSolidActive && surfaceYGrid != null) {
                        int natBaseLy = grid.naturalBaseY[lx * grid.sizeZ + lz];
                        if (natBaseLy < grid.sizeY) {
                            int baseWorldY = inst.minY + natBaseLy;
                            double surf = surfaceYGrid[colIdx];
                            if (surf > -500.0d) {
                                int groundY = (int) Math.floor(surf);
                                if (baseWorldY > groundY + 1) {
                                    int skirtBottom = max(groundY, baseWorldY - NATURAL_SKIRT_MAX_DEPTH);
                                    int sDyMin = max(0, (skirtBottom - baseY) >> level);
                                    int sDyMax = min(size - 1, (baseWorldY - 1 - baseY) >> level);
                                    for (int dy = sDyMin; dy <= sDyMax; dy++) {
                                        int wy = baseY + (dy << level);
                                        if (wy < skirtBottom || wy >= baseWorldY) {
                                            continue;
                                        }
                                        int idx = (dx * size + dy) * size + dz;
                                        densityMap[idx] = max(densityMap[idx], solidD);
                                        stateOverride[idx] = (wy < stoneCutY && !isEnd) ? stoneState : fillerState;
                                    }
                                }
                            }
                        }
                    }

                    //2. Main 3D voxel grid
                    if (dyMin <= dyMax) {
                        for (int dy = dyMin; dy <= dyMax; dy++) {
                            int wy = baseY + (dy << level);
                            int ly = wy - inst.minY;
                            if (ly < 0 || ly >= grid.sizeY) {
                                continue;
                            }
                            int code = grid.sampleCode(lx, ly, lz, mip);
                            if (code == RCStructureVoxelGrid1_12.VOXEL_UNCHANGED) {
                                continue;
                            }
                            int idx = (dx * size + dy) * size + dz;
                            if (code >= RCStructureVoxelGrid1_12.PALETTE_OFFSET) {
                                densityMap[idx] = max(densityMap[idx], solidD);
                                stateOverride[idx] = pal[code];
                            } else if (code == RCStructureVoxelGrid1_12.VOXEL_NATURAL_SOLID) {
                                if (natSolidActive) {
                                    int aboveLy = ly + step;
                                    int aboveCode = (aboveLy < grid.sizeY) ? grid.sampleCode(lx, aboveLy, lz, mip) : RCStructureVoxelGrid1_12.VOXEL_UNCHANGED;
                                    boolean covered = aboveCode >= RCStructureVoxelGrid1_12.PALETTE_OFFSET || aboveCode == RCStructureVoxelGrid1_12.VOXEL_NATURAL_SOLID;
                                    int st = isEnd ? obsidianState : (wy < stoneCutY ? stoneState : (covered ? fillerState : topState));
                                    densityMap[idx] = max(densityMap[idx], solidD);
                                    stateOverride[idx] = st;
                                }
                            } else if (code == RCStructureVoxelGrid1_12.VOXEL_AIR) {
                                if (allowCarve) {
                                    densityMap[idx] = min(densityMap[idx], -1.0d);
                                    stateOverride[idx] = 0;
                                }
                            } else if (code == RCStructureVoxelGrid1_12.VOXEL_NATURAL_AIR) {
                                if (natAirActive) {
                                    densityMap[idx] = min(densityMap[idx], -1.0d);
                                    stateOverride[idx] = 0;
                                }
                            }
                        }
                    }
                }
            }
        }

        //3. Optional TransformerPillar extensions (deterministically snapped to grid columns for tile-boundary symmetry)
        RCStructureVoxelGrid1_12.PillarCol[] pillars = grid.pillars;
        if (pillars.length > 0 && surfaceYGrid != null) {
            int halfStep = step >>> 1;
            for (int p = 0; p < pillars.length; p++) {
                RCStructureVoxelGrid1_12.PillarCol pc = pillars[p];
                int wx = inst.localToWorldX(pc.lx, pc.lz);
                int wz = inst.localToWorldZ(pc.lx, pc.lz);
                int gx = Math.floorDiv(wx + halfStep, step) * step;
                int gz = Math.floorDiv(wz + halfStep, step) * step;
                if (gx < baseX || gx > tileMaxX || gz < baseZ || gz > tileMaxZ) {
                    continue;
                }
                int dx = (gx - baseX) >> level;
                int dz = (gz - baseZ) >> level;
                if (dx < 0 || dx >= size || dz < 0 || dz >= size) {
                    continue;
                }
                int anchorY = inst.minY + pc.ly;
                double surf = surfaceYGrid[dx * size + dz];
                if (surf <= -500.0d) {
                    continue;
                }
                int groundY = (int) Math.floor(surf);
                int yLo;
                int yHi;
                if (pc.upwards) {
                    yLo = anchorY + 1;
                    yHi = min(this.snapshot.worldHeight - 2, anchorY + PILLAR_UPWARDS_MAX_HEIGHT);
                } else {
                    if (anchorY <= groundY) {
                        continue;
                    }
                    yLo = max(1, groundY);
                    yHi = anchorY - 1;
                }
                if (yHi < baseY || yLo > tileMaxY) {
                    continue;
                }
                int pDyMin = max(0, (yLo - baseY) >> level);
                int pDyMax = min(size - 1, (yHi - baseY) >> level);
                for (int dy = pDyMin; dy <= pDyMax; dy++) {
                    int wy = baseY + (dy << level);
                    if (wy < yLo || wy > yHi) {
                        continue;
                    }
                    int idx = (dx * size + dy) * size + dz;
                    densityMap[idx] = max(densityMap[idx], solidD);
                    stateOverride[idx] = pc.fp2StateId;
                }
            }
        }
    }

    // ==================== WEIGHTED SELECTION & HASH HELPERS ====================

    private static NaturalEntry selectNaturalWeighted(Random rand, NaturalEntry[] items, double totalWeight) {
        if (items.length == 0) {
            return null;
        }
        double r = rand.nextDouble() * totalWeight;
        int counted = 0;
        for (int i = 0; i < items.length; i++) {
            r -= items[i].weight;
            if (r <= 0.0d) {
                return items[i];
            }
            counted++;
        }
        return items[counted > 0 ? rand.nextInt(counted) : 0];
    }

    private static DecorationEntry selectDecWeighted(Random rand, DecorationEntry[] items, double totalWeight) {
        if (items.length == 0) {
            return null;
        }
        double r = rand.nextDouble() * totalWeight;
        int counted = 0;
        for (int i = 0; i < items.length; i++) {
            r -= items[i].weight;
            if (r <= 0.0d) {
                return items[i];
            }
            counted++;
        }
        return items[counted > 0 ? rand.nextInt(counted) : 0];
    }

    private static int hashSlot(long key, int mask) {
        return (int) ((key ^ (key >>> 33)) * 0xff51afd7ed558ccdL >>> 33) & mask;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    // ==================== RESOLVED STRUCTURE INSTANCE ====================

    private static final class ResolvedStructure {
        final StructureSpec spec;
        final RCStructureVoxelGrid1_12 grid;
        final int surfX;
        final int surfZ;
        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;
        final int exclMinX;
        final int exclMaxX;
        final int exclMinZ;
        final int exclMaxZ;
        final int rotation;
        final boolean mirrorX;
        final boolean isDecoration;
        final boolean isFloating;
        final boolean naturalSolidActive;
        final boolean naturalAirActive;

        ResolvedStructure(
                StructureSpec spec, RCStructureVoxelGrid1_12 grid,
                int surfX, int surfZ,
                int minX, int minY, int minZ,
                int maxX, int maxY, int maxZ,
                int exclMinX, int exclMaxX, int exclMinZ, int exclMaxZ,
                int rotation, boolean mirrorX,
                boolean isDecoration, boolean isFloating,
                boolean naturalSolidActive, boolean naturalAirActive) {
            this.spec = spec;
            this.grid = grid;
            this.surfX = surfX;
            this.surfZ = surfZ;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.exclMinX = exclMinX;
            this.exclMaxX = exclMaxX;
            this.exclMinZ = exclMinZ;
            this.exclMaxZ = exclMaxZ;
            this.rotation = rotation;
            this.mirrorX = mirrorX;
            this.isDecoration = isDecoration;
            this.isFloating = isFloating;
            this.naturalSolidActive = naturalSolidActive;
            this.naturalAirActive = naturalAirActive;
        }

        /**
         * Exact inverse of IvToolkit {@code AxisAlignedTransform2D.apply(BlockPos, size)} for X.
         */
        int worldToLocalX(int wx, int wz) {
            int tx = wx - this.minX;
            int tz = wz - this.minZ;
            int sx = this.grid.sizeX;
            int px;
            switch (this.rotation) {
                case 0:
                    px = tx;
                    break;
                case 1:
                    px = tz;
                    break;
                case 2:
                    px = sx - 1 - tx;
                    break;
                default: //3
                    px = sx - 1 - tz;
                    break;
            }
            return this.mirrorX ? (sx - 1 - px) : px;
        }

        /**
         * Exact inverse of IvToolkit {@code AxisAlignedTransform2D.apply(BlockPos, size)} for Z.
         */
        int worldToLocalZ(int wx, int wz) {
            int tx = wx - this.minX;
            int tz = wz - this.minZ;
            int sz = this.grid.sizeZ;
            switch (this.rotation) {
                case 0:
                    return tz;
                case 1:
                    return sz - 1 - tx;
                case 2:
                    return sz - 1 - tz;
                default: //3
                    return tx;
            }
        }

        /**
         * Forward IvToolkit {@code AxisAlignedTransform2D.apply(BlockPos, size)} for X.
         */
        int localToWorldX(int lx, int lz) {
            int px = this.mirrorX ? (this.grid.sizeX - 1 - lx) : lx;
            int tx;
            switch (this.rotation) {
                case 0:
                    tx = px;
                    break;
                case 1:
                    tx = this.grid.sizeZ - 1 - lz;
                    break;
                case 2:
                    tx = this.grid.sizeX - 1 - px;
                    break;
                default: //3
                    tx = lz;
                    break;
            }
            return this.minX + tx;
        }

        /**
         * Forward IvToolkit {@code AxisAlignedTransform2D.apply(BlockPos, size)} for Z.
         */
        int localToWorldZ(int lx, int lz) {
            int px = this.mirrorX ? (this.grid.sizeX - 1 - lx) : lx;
            int tz;
            switch (this.rotation) {
                case 0:
                    tz = lz;
                    break;
                case 1:
                    tz = px;
                    break;
                case 2:
                    tz = this.grid.sizeZ - 1 - lz;
                    break;
                default: //3
                    tz = this.grid.sizeX - 1 - px;
                    break;
            }
            return this.minZ + tz;
        }
    }
}
