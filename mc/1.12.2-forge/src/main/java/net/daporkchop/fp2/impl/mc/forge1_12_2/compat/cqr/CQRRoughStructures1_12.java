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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr;

import lombok.NonNull;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.CastleBuildResult;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.DungeonSpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.GridSpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.GuardedParams;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.LockedPosSpec;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.StrongholdParams;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.SupportRect;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12.VolcanoParams;
import net.minecraft.util.Mirror;
import net.minecraft.util.Rotation;
import net.minecraft.util.math.MathHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static java.lang.Math.*;

/**
 * Thread-local predictor and rough voxel rasterizer for Chocolate Quest Repoured (CQR) world structures:
 * <ul>
 *     <li>Template surface dungeons ({@code .nbt} castles, floating islands, ruins, snow fortresses, airships, ships, outposts, taverns, TheFinalPlace)</li>
 *     <li>Procedural {@code RandomizedCastle} dungeons</li>
 *     <li>Procedural {@code Volcano} dungeons</li>
 *     <li>{@code LinearStronghold} surface entrance structures</li>
 *     <li>{@code GuardedCastle} template clusters</li>
 *     <li>Support hills ({@code PlateauDungeonPart}) and cover blocks ({@code CoverDungeonPart})</li>
 *     <li>The Wall in the North ({@code WorldWallGenerator})</li>
 * </ul>
 * <p>
 * Not thread-safe (owned by a thread-local rough context). Shares immutable config & template caches via {@link CQRWorldSnapshot1_12}.
 */
public final class CQRRoughStructures1_12 {
    private static final int TREE_EXCLUSION_PAD = 2;

    //Direct-mapped per-context caches (power of two)
    private static final int SEL_CACHE_SLOTS = 1024;
    private static final int SEL_CACHE_MASK = SEL_CACHE_SLOTS - 1;
    private static final int INST_CACHE_SLOTS = 512;
    private static final int INST_CACHE_MASK = INST_CACHE_SLOTS - 1;

    private static final Rotation[] ROTATIONS = Rotation.values();
    private static final Mirror[] MIRRORS = Mirror.values();

    private final CQRWorldSnapshot1_12 snapshot;
    private final int exclusionSearchPad;
    private final PlateauKernel plateauKernel;

    //Track spawn chunk so cache invalidates automatically if spawn finishes initializing after WorldEvent.Load
    private int cachedSpawnX = Integer.MIN_VALUE;
    private int cachedSpawnZ = Integer.MIN_VALUE;
    private int spawnChunkX;
    private int spawnChunkZ;

    //Selection cache: (gridIdx, chunkX, chunkZ) -> DungeonSpec (or null)
    private final long[] selKeys = new long[SEL_CACHE_SLOTS];
    private final boolean[] selValid = new boolean[SEL_CACHE_SLOTS];
    private final DungeonSpec[] selValues = new DungeonSpec[SEL_CACHE_SLOTS];

    //Resolved instance cache: (gridIdx + 1, chunkX, chunkZ) -> ResolvedDungeon (or NONE)
    private final long[] instKeys = new long[INST_CACHE_SLOTS];
    private final boolean[] instValid = new boolean[INST_CACHE_SLOTS];
    private final ResolvedDungeon[] instValues = new ResolvedDungeon[INST_CACHE_SLOTS];

    //Reusable scratch buffers (zero hot-path allocations)
    private final Random gridRand = new Random();
    private final Random selRand = new Random();
    private final Random genRand = new Random();
    private final int[] heightScratch = new int[81];
    private final DungeonSpec[] eligibleScratch;

    //Active structures overlapping current tile column
    private final List<ResolvedDungeon> active = new ArrayList<>(4);
    private final List<ResolvedDungeon> renderActive = new ArrayList<>(4);
    private int activeMinY = Integer.MAX_VALUE;
    private int activeMaxY = Integer.MIN_VALUE;
    private boolean renderHasEmissive;
    private boolean wallTreeExclude;
    private boolean wallRenderActive;
    private int wallMinZ;
    private int wallMaxZ;

    public CQRRoughStructures1_12(@NonNull CQRWorldSnapshot1_12 snapshot, int exclusionSearchPad) {
        this.snapshot = snapshot;
        this.exclusionSearchPad = max(TREE_EXCLUSION_PAD, exclusionSearchPad);
        this.plateauKernel = PlateauKernel.create(snapshot.supportHillWallSize);
        int maxGridDungeons = 1;
        for (GridSpec g : snapshot.grids) {
            maxGridDungeons = max(maxGridDungeons, g.dungeons.length);
        }
        this.eligibleScratch = new DungeonSpec[maxGridDungeons];
    }

    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return (this.wallRenderActive || !this.renderActive.isEmpty())
                && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

    public boolean hasEmissive() {
        return this.renderHasEmissive;
    }

    public boolean excludesTrees(int wx, int wz) {
        if (this.wallTreeExclude && wz >= this.wallMinZ - TREE_EXCLUSION_PAD && wz <= this.wallMaxZ + TREE_EXCLUSION_PAD) {
            return true;
        }
        for (int i = 0, n = this.active.size(); i < n; i++) {
            ResolvedDungeon s = this.active.get(i);
            if (wx >= s.minX - TREE_EXCLUSION_PAD && wx <= s.maxX + TREE_EXCLUSION_PAD
                    && wz >= s.minZ - TREE_EXCLUSION_PAD && wz <= s.maxZ + TREE_EXCLUSION_PAD) {
                return true;
            }
        }
        return false;
    }

    /**
     * Collects all CQR dungeons and the Wall in the North overlapping {@code [tileMinX, tileMaxX] x [tileMinZ, tileMaxZ]}.
     */
    public void prepareForTile(int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, @NonNull CQRTerrainAccess1_12 terrain) {
        this.active.clear();
        this.renderActive.clear();
        this.activeMinY = Integer.MAX_VALUE;
        this.activeMaxY = Integer.MIN_VALUE;
        this.renderHasEmissive = false;
        this.wallTreeExclude = false;
        this.wallRenderActive = false;

        if (level > 6) {
            return;
        }

        //Refresh spawn coordinates (handles worlds where spawn is finalized right after WorldEvent.Load)
        int curSpawnX = this.snapshot.getSpawnX();
        int curSpawnZ = this.snapshot.getSpawnZ();
        if (curSpawnX != this.cachedSpawnX || curSpawnZ != this.cachedSpawnZ) {
            this.cachedSpawnX = curSpawnX;
            this.cachedSpawnZ = curSpawnZ;
            this.spawnChunkX = curSpawnX >> 4;
            this.spawnChunkZ = curSpawnZ >> 4;
            Arrays.fill(this.selValid, false);
            Arrays.fill(this.instValid, false);
        }

        //1. Wall in the North (Overworld, chunkZ == -wallDistance)
        if (this.snapshot.wallActiveInDim) {
            int wz0 = (-this.snapshot.wallDistance) << 4;
            int wz1 = wz0 + 15;
            this.wallMinZ = wz0;
            this.wallMaxZ = wz1;
            int step = 1 << level;
            int wallHalfPad = max(0, (step >> 1) + 1);
            if (wz1 + this.exclusionSearchPad >= tileMinZ && wz0 - this.exclusionSearchPad <= tileMaxZ) {
                this.wallTreeExclude = true;
            }
            if (wz1 + wallHalfPad >= tileMinZ && wz0 - wallHalfPad <= tileMaxZ) {
                this.wallRenderActive = true;
                this.activeMinY = min(this.activeMinY, 1);
                this.activeMaxY = max(this.activeMaxY, this.snapshot.wallTopY + 4);
            }
        }

        if (level > 5) {
            return;
        }

        //2. Locked-position dungeons
        if (this.snapshot.hasAnyLocked) {
            for (LockedPosSpec lp : this.snapshot.lockedPositions) {
                if (lp.dungeon.kind == CQRWorldSnapshot1_12.KIND_OTHER) {
                    continue;
                }
                int lx = lp.worldX(this.cachedSpawnX);
                int lz = lp.worldZ(this.cachedSpawnZ);
                int cx = lx >> 4;
                int cz = lz >> 4;
                int anchorX = (cx << 4) + 8;
                int anchorZ = (cz << 4) + 8;
                int searchR = lp.dungeon.maxRadius + this.exclusionSearchPad;
                if (anchorX + searchR < tileMinX || anchorX - searchR > tileMaxX
                        || anchorZ + searchR < tileMinZ || anchorZ - searchR > tileMaxZ) {
                    continue;
                }
                ResolvedDungeon inst = this.getOrBuildInstance(-1, cx, cz, lp.dungeon, terrain);
                this.considerInstance(inst, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level);
            }
        }

        //3. Grid dungeons
        if (this.snapshot.hasAnyGrid) {
            GridSpec[] grids = this.snapshot.grids;
            for (int gIdx = 0; gIdx < grids.length; gIdx++) {
                GridSpec grid = grids[gIdx];
                if (!grid.hasRenderableDungeons) {
                    continue;
                }
                this.collectGrid(gIdx, grid, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, terrain);
            }
        }
    }

    private void collectGrid(int gIdx, GridSpec grid, int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, CQRTerrainAccess1_12 terrain) {
        int searchR = grid.maxRadius + this.exclusionSearchPad;
        int minChunkX = (tileMinX - searchR) >> 4;
        int maxChunkX = (tileMaxX + searchR) >> 4;
        int minChunkZ = (tileMinZ - searchR) >> 4;
        int maxChunkZ = (tileMaxZ + searchR) >> 4;

        boolean behindWallBoost = this.snapshot.wallConfigEnabled && this.snapshot.moreDungeonsBehindWall;
        int wallChunkZ = -this.snapshot.wallDistance;

        //Pass 1: normal separation (chunkZ >= wallChunkZ, or everywhere if behindWallBoost is off)
        if (!behindWallBoost || maxChunkZ >= wallChunkZ) {
            int sep = grid.distance;
            int spread = min(grid.spread + 1, sep);
            this.collectGridBand(gIdx, grid, sep, spread, false, behindWallBoost, wallChunkZ,
                    minChunkX, maxChunkX, minChunkZ, maxChunkZ, searchR, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, terrain);
        }

        //Pass 2: denser separation behind the Wall in the North (chunkZ < wallChunkZ)
        if (behindWallBoost && minChunkZ < wallChunkZ) {
            int sep = max(1, MathHelper.ceil((double) grid.distance / this.snapshot.densityBehindWallFactor));
            int spread = min(grid.spread + 1, sep);
            this.collectGridBand(gIdx, grid, sep, spread, true, true, wallChunkZ,
                    minChunkX, maxChunkX, minChunkZ, maxChunkZ, searchR, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, terrain);
        }
    }

    private void collectGridBand(
            int gIdx, GridSpec grid, int sep, int spread,
            boolean wantBehindWall, boolean checkWallSplit, int wallChunkZ,
            int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ,
            int searchR, int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ,
            int level, CQRTerrainAccess1_12 terrain) {
        int minGx = Math.floorDiv(minChunkX + grid.offset - this.spawnChunkX, sep) - 1;
        int maxGx = Math.floorDiv(maxChunkX + grid.offset - this.spawnChunkX, sep);
        int minGz = Math.floorDiv(minChunkZ + grid.offset - this.spawnChunkZ, sep) - 1;
        int maxGz = Math.floorDiv(maxChunkZ + grid.offset - this.spawnChunkZ, sep);

        for (int gx = minGx; gx <= maxGx; gx++) {
            for (int gz = minGz; gz <= maxGz; gz++) {
                int candCx;
                int candCz;
                if (spread <= 1) {
                    candCx = gx * sep;
                    candCz = gz * sep;
                } else {
                    setWorldRandomSeed(this.gridRand, this.snapshot.worldSeed, gx, gz, grid.seed);
                    candCx = gx * sep + this.gridRand.nextInt(spread);
                    candCz = gz * sep + this.gridRand.nextInt(spread);
                }
                int chunkX = candCx - grid.offset + this.spawnChunkX;
                int chunkZ = candCz - grid.offset + this.spawnChunkZ;

                if (checkWallSplit) {
                    boolean isBehind = chunkZ < wallChunkZ;
                    if (isBehind != wantBehindWall) {
                        continue;
                    }
                }

                int anchorX = (chunkX << 4) + 8;
                int anchorZ = (chunkZ << 4) + 8;
                if (anchorX + searchR < tileMinX || anchorX - searchR > tileMaxX
                        || anchorZ + searchR < tileMinZ || anchorZ - searchR > tileMaxZ) {
                    continue;
                }

                //Quick locked-position shadow check (WorldDungeonGenerator returns locationSpecificDungeon before grids)
                if (this.hasLockedInChunk(chunkX, chunkZ)) {
                    continue;
                }

                DungeonSpec selected = this.selectGridDungeon(gIdx, chunkX, chunkZ, terrain);
                if (selected == null || selected.kind == CQRWorldSnapshot1_12.KIND_OTHER) {
                    continue;
                }

                ResolvedDungeon inst = this.getOrBuildInstance(gIdx, chunkX, chunkZ, selected, terrain);
                this.considerInstance(inst, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level);
            }
        }
    }

    private void considerInstance(ResolvedDungeon inst, int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level) {
        if (inst == null || inst == ResolvedDungeon.NONE || level > inst.maxVisibleLevel) {
            return;
        }
        if (inst.maxX + this.exclusionSearchPad < tileMinX || inst.minX - this.exclusionSearchPad > tileMaxX
                || inst.maxZ + this.exclusionSearchPad < tileMinZ || inst.minZ - this.exclusionSearchPad > tileMaxZ) {
            return;
        }
        this.active.add(inst);
        if (inst.maxX >= tileMinX && inst.minX <= tileMaxX && inst.maxZ >= tileMinZ && inst.minZ <= tileMaxZ) {
            this.renderActive.add(inst);
            if (inst.minY < this.activeMinY) {
                this.activeMinY = inst.minY;
            }
            if (inst.maxY > this.activeMaxY) {
                this.activeMaxY = inst.maxY;
            }
            if (inst.hasEmissive) {
                this.renderHasEmissive = true;
            }
        }
    }

    // ==================== EXACT CQR GRID SELECTION ====================

    private DungeonSpec selectGridDungeon(int gIdx, int chunkX, int chunkZ, CQRTerrainAccess1_12 terrain) {
        long key = chunkKey(gIdx, chunkX, chunkZ);
        int slot = hashSlot(key, SEL_CACHE_MASK);
        if (this.selValid[slot] && this.selKeys[slot] == key) {
            return this.selValues[slot];
        }

        DungeonSpec chosen = this.computeGridDungeon(gIdx, chunkX, chunkZ, terrain);
        this.selKeys[slot] = key;
        this.selValid[slot] = true;
        this.selValues[slot] = chosen;
        return chosen;
    }

    private DungeonSpec computeGridDungeon(int gIdx, int chunkX, int chunkZ, CQRTerrainAccess1_12 terrain) {
        GridSpec grid = this.snapshot.grids[gIdx];

        //1. Distance from spawn (DungeonGenUtils.isFarAwayEnoughFromSpawn)
        if (this.snapshot.canRespawnHere) {
            int dx = chunkX - this.spawnChunkX;
            int dz = chunkZ - this.spawnChunkZ;
            int minDist = this.snapshot.dungeonSpawnDistance;
            if (dx * dx + dz * dz < minDist * minDist) {
                return null;
            }
        }

        //2. Grid chance roll (exact CQR RNG sequence)
        this.selRand.setSeed(cqrCoordSeed(this.snapshot.worldSeed, chunkX, chunkZ));
        if (!percentageRandomInt(grid.chance, this.selRand)) {
            return null;
        }

        //3. Other structure nearby check (Wall range, locked positions, higher-priority grids)
        if (this.isOtherCqrStructureNearby(gIdx, grid, chunkX, chunkZ, terrain)) {
            return null;
        }

        //4. Biome & per-dungeon filter -> weighted selection
        int anchorX = (chunkX << 4) + 8;
        int anchorZ = (chunkZ << 4) + 8;
        int biomeId = terrain.sampleExactBiome(anchorX, anchorZ);

        DungeonSpec[] all = grid.dungeons;
        DungeonSpec[] eligible = this.eligibleScratch;
        int eligibleCount = 0;
        int totalWeight = 0;
        boolean wallBehindOk = this.snapshot.wallConfigEnabled && chunkZ < -this.snapshot.wallDistance;

        for (int i = 0; i < all.length; i++) {
            DungeonSpec d = all[i];
            if (d.spawnOnlyBehindWall && this.snapshot.dimensionId == 0 && !wallBehindOk) {
                continue;
            }
            if (!d.isValidBiome(biomeId)) {
                continue;
            }
            if (this.snapshot.respectOtherStructures && d.preventingStructuresMask != 0
                    && terrain.isVanillaStructureInRange(chunkX, chunkZ, d.structureCheckRadius, d.preventingStructuresMask)) {
                continue;
            }
            eligible[eligibleCount++] = d;
            totalWeight += d.weight;
        }

        if (eligibleCount == 0) {
            return null;
        }

        DungeonSpec chosen;
        if (totalWeight > 0) {
            int pick = this.selRand.nextInt(totalWeight);
            int acc = 0;
            chosen = null;
            for (int i = 0; i < eligibleCount; i++) {
                acc += eligible[i].weight;
                if (acc > pick) {
                    chosen = eligible[i];
                    break;
                }
            }
            if (chosen == null) {
                return null;
            }
        } else {
            chosen = eligible[0];
        }

        //5. Specific dungeon chance check with rarityFactor
        double chanceMod = 1.0d / Math.pow((double) chosen.weight / (double) totalWeight, grid.rarityFactor);
        if (!percentageRandomDouble((double) chosen.chance / 100.0d * chanceMod, this.selRand)) {
            return null;
        }
        return chosen;
    }

    private boolean isOtherCqrStructureNearby(int gIdx, GridSpec grid, int chunkX, int chunkZ, CQRTerrainAccess1_12 terrain) {
        //Wall in the North exclusion band (+-12 chunks around -wallDistance)
        if (this.snapshot.wallExcludeInDim) {
            int wallZ = -this.snapshot.wallDistance;
            if (chunkZ >= wallZ - 12 && chunkZ <= wallZ + 12) {
                return true;
            }
        }

        //Locked positions within 4 chunks (or checkRadiusInChunks via getDungeonAt)
        int r = grid.checkRadiusInChunks;
        int rSq = r > 0 ? r * r : 0;
        if (this.snapshot.hasAnyLocked) {
            int lockCheckSq = max(16, rSq);
            for (LockedPosSpec lp : this.snapshot.lockedPositions) {
                int lx = lp.worldX(this.cachedSpawnX) >> 4;
                int lz = lp.worldZ(this.cachedSpawnZ) >> 4;
                int dx = chunkX - lx;
                int dz = chunkZ - lz;
                int dSq = dx * dx + dz * dz;
                if (dSq < 16 || (r >= 0 && dSq <= lockCheckSq)) {
                    return true;
                }
            }
        }

        //Higher-priority grids (priority < grid.priority) within checkRadiusInChunks,
        //  plus earlier equal-priority grids landing on the exact same chunk (WorldDungeonGenerator.findFirst())
        GridSpec[] grids = this.snapshot.grids;
        boolean behindWallBoost = this.snapshot.wallConfigEnabled && this.snapshot.moreDungeonsBehindWall;
        int wallChunkZ = -this.snapshot.wallDistance;

        for (int otherIdx = 0; otherIdx < gIdx; otherIdx++) {
            GridSpec other = grids[otherIdx];
            if (other.priority < grid.priority) {
                if (r >= 0 && this.hasGridDungeonInRadius(otherIdx, other, chunkX, chunkZ, r, rSq, behindWallBoost, wallChunkZ, terrain)) {
                    return true;
                }
            } else if (other.priority == grid.priority) {
                if (this.isChunkOnGrid(other, chunkX, chunkZ, behindWallBoost, wallChunkZ)
                        && this.selectGridDungeonSafe(otherIdx, chunkX, chunkZ, terrain) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isChunkOnGrid(GridSpec grid, int chunkX, int chunkZ, boolean behindWallBoost, int wallChunkZ) {
        int sep = grid.distance;
        if (behindWallBoost && chunkZ < wallChunkZ) {
            sep = max(1, MathHelper.ceil((double) sep / this.snapshot.densityBehindWallFactor));
        }
        int spread = min(grid.spread + 1, sep);
        int cx = chunkX + grid.offset - this.spawnChunkX;
        int cz = chunkZ + grid.offset - this.spawnChunkZ;
        if (spread <= 1) {
            return Math.floorMod(cx, sep) == 0 && Math.floorMod(cz, sep) == 0;
        }
        int gx = Math.floorDiv(cx, sep);
        int gz = Math.floorDiv(cz, sep);
        setWorldRandomSeed(this.gridRand, this.snapshot.worldSeed, gx, gz, grid.seed);
        return gx * sep + this.gridRand.nextInt(spread) == cx
                && gz * sep + this.gridRand.nextInt(spread) == cz;
    }

    private boolean hasGridDungeonInRadius(
            int otherIdx, GridSpec other, int centerCX, int centerCZ, int r, int rSq,
            boolean behindWallBoost, int wallChunkZ, CQRTerrainAccess1_12 terrain) {
        int minCX = centerCX - r;
        int maxCX = centerCX + r;
        int minCZ = centerCZ - r;
        int maxCZ = centerCZ + r;

        if (!behindWallBoost || maxCZ >= wallChunkZ) {
            int sep = other.distance;
            int spread = min(other.spread + 1, sep);
            if (this.checkGridBandForConflict(otherIdx, other, sep, spread, false, behindWallBoost, wallChunkZ,
                    centerCX, centerCZ, minCX, maxCX, minCZ, maxCZ, rSq, terrain)) {
                return true;
            }
        }
        if (behindWallBoost && minCZ < wallChunkZ) {
            int sep = max(1, MathHelper.ceil((double) other.distance / this.snapshot.densityBehindWallFactor));
            int spread = min(other.spread + 1, sep);
            if (this.checkGridBandForConflict(otherIdx, other, sep, spread, true, true, wallChunkZ,
                    centerCX, centerCZ, minCX, maxCX, minCZ, maxCZ, rSq, terrain)) {
                return true;
            }
        }
        return false;
    }

    private boolean checkGridBandForConflict(
            int otherIdx, GridSpec other, int sep, int spread,
            boolean wantBehindWall, boolean checkWallSplit, int wallChunkZ,
            int centerCX, int centerCZ, int minCX, int maxCX, int minCZ, int maxCZ, int rSq,
            CQRTerrainAccess1_12 terrain) {
        int minGx = Math.floorDiv(minCX + other.offset - this.spawnChunkX, sep) - 1;
        int maxGx = Math.floorDiv(maxCX + other.offset - this.spawnChunkX, sep);
        int minGz = Math.floorDiv(minCZ + other.offset - this.spawnChunkZ, sep) - 1;
        int maxGz = Math.floorDiv(maxCZ + other.offset - this.spawnChunkZ, sep);

        for (int gx = minGx; gx <= maxGx; gx++) {
            for (int gz = minGz; gz <= maxGz; gz++) {
                int candCx;
                int candCz;
                if (spread <= 1) {
                    candCx = gx * sep;
                    candCz = gz * sep;
                } else {
                    setWorldRandomSeed(this.gridRand, this.snapshot.worldSeed, gx, gz, other.seed);
                    candCx = gx * sep + this.gridRand.nextInt(spread);
                    candCz = gz * sep + this.gridRand.nextInt(spread);
                }
                int cx = candCx - other.offset + this.spawnChunkX;
                int cz = candCz - other.offset + this.spawnChunkZ;
                if (checkWallSplit && ((cz < wallChunkZ) != wantBehindWall)) {
                    continue;
                }
                int dx = cx - centerCX;
                int dz = cz - centerCZ;
                if (dx * dx + dz * dz > rSq) {
                    continue;
                }
                if (this.hasLockedInChunk(cx, cz)) {
                    return true;
                }
                //Save/restore selRand isn't needed because selectGridDungeon resets selRand seed on entry,
                //  and computeGridDungeon finishes using selRand before calling isOtherCqrStructureNearby?
                //  WAIT: computeGridDungeon DOES use selRand AFTER isOtherCqrStructureNearby!
                //  Therefore use a fresh Random in recursive conflict selection via selectGridDungeonNonClobbering!
                if (this.selectGridDungeonSafe(otherIdx, cx, cz, terrain) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Non-reentrant-safe wrapper for higher-priority conflict checks so the caller's {@link #selRand} and
     * {@link #eligibleScratch} are never clobbered mid-selection.
     */
    private DungeonSpec selectGridDungeonSafe(int gIdx, int chunkX, int chunkZ, CQRTerrainAccess1_12 terrain) {
        long key = chunkKey(gIdx, chunkX, chunkZ);
        int slot = hashSlot(key, SEL_CACHE_MASK);
        if (this.selValid[slot] && this.selKeys[slot] == key) {
            return this.selValues[slot];
        }

        GridSpec grid = this.snapshot.grids[gIdx];
        if (this.snapshot.canRespawnHere) {
            int dx = chunkX - this.spawnChunkX;
            int dz = chunkZ - this.spawnChunkZ;
            int minDist = this.snapshot.dungeonSpawnDistance;
            if (dx * dx + dz * dz < minDist * minDist) {
                return this.cacheSelection(slot, key, null);
            }
        }

        Random localRand = new Random(cqrCoordSeed(this.snapshot.worldSeed, chunkX, chunkZ));
        if (!percentageRandomInt(grid.chance, localRand)) {
            return this.cacheSelection(slot, key, null);
        }
        if (this.isOtherCqrStructureNearby(gIdx, grid, chunkX, chunkZ, terrain)) {
            return this.cacheSelection(slot, key, null);
        }

        int anchorX = (chunkX << 4) + 8;
        int anchorZ = (chunkZ << 4) + 8;
        int biomeId = terrain.sampleExactBiome(anchorX, anchorZ);

        DungeonSpec[] all = grid.dungeons;
        DungeonSpec[] localEligible = new DungeonSpec[all.length];
        int count = 0;
        int totalWeight = 0;
        boolean wallBehindOk = this.snapshot.wallConfigEnabled && chunkZ < -this.snapshot.wallDistance;

        for (int i = 0; i < all.length; i++) {
            DungeonSpec d = all[i];
            if (d.spawnOnlyBehindWall && this.snapshot.dimensionId == 0 && !wallBehindOk) {
                continue;
            }
            if (!d.isValidBiome(biomeId)) {
                continue;
            }
            if (this.snapshot.respectOtherStructures && d.preventingStructuresMask != 0
                    && terrain.isVanillaStructureInRange(chunkX, chunkZ, d.structureCheckRadius, d.preventingStructuresMask)) {
                continue;
            }
            localEligible[count++] = d;
            totalWeight += d.weight;
        }
        if (count == 0) {
            return this.cacheSelection(slot, key, null);
        }

        DungeonSpec chosen = null;
        if (totalWeight > 0) {
            int pick = localRand.nextInt(totalWeight);
            int acc = 0;
            for (int i = 0; i < count; i++) {
                acc += localEligible[i].weight;
                if (acc > pick) {
                    chosen = localEligible[i];
                    break;
                }
            }
            if (chosen == null) {
                return this.cacheSelection(slot, key, null);
            }
        } else {
            chosen = localEligible[0];
        }

        double chanceMod = 1.0d / Math.pow((double) chosen.weight / (double) totalWeight, grid.rarityFactor);
        if (!percentageRandomDouble((double) chosen.chance / 100.0d * chanceMod, localRand)) {
            return this.cacheSelection(slot, key, null);
        }
        return this.cacheSelection(slot, key, chosen);
    }

    private DungeonSpec cacheSelection(int slot, long key, DungeonSpec val) {
        this.selKeys[slot] = key;
        this.selValid[slot] = true;
        this.selValues[slot] = val;
        return val;
    }

    private boolean hasLockedInChunk(int chunkX, int chunkZ) {
        if (!this.snapshot.hasAnyLocked) {
            return false;
        }
        for (LockedPosSpec lp : this.snapshot.lockedPositions) {
            if ((lp.worldX(this.cachedSpawnX) >> 4) == chunkX && (lp.worldZ(this.cachedSpawnZ) >> 4) == chunkZ) {
                return true;
            }
        }
        return false;
    }

    // ==================== STRUCTURE INSTANCE RESOLUTION ====================

    private ResolvedDungeon getOrBuildInstance(int gridTag, int chunkX, int chunkZ, DungeonSpec spec, CQRTerrainAccess1_12 terrain) {
        long key = chunkKey(gridTag + 1, chunkX, chunkZ);
        int slot = hashSlot(key, INST_CACHE_MASK);
        if (this.instValid[slot] && this.instKeys[slot] == key) {
            return this.instValues[slot];
        }
        ResolvedDungeon built = this.buildInstance(chunkX, chunkZ, spec, terrain);
        this.instKeys[slot] = key;
        this.instValid[slot] = true;
        this.instValues[slot] = built;
        return built;
    }

    private ResolvedDungeon buildInstance(int chunkX, int chunkZ, DungeonSpec spec, CQRTerrainAccess1_12 terrain) {
        int anchorX = (chunkX << 4) + 8;
        int anchorZ = (chunkZ << 4) + 8;
        this.genRand.setSeed(cqrCoordSeed(this.snapshot.worldSeed, anchorX, anchorZ));

        int anchorY = this.computeAnchorY(spec, anchorX, anchorZ, this.genRand, terrain);

        switch (spec.kind) {
            case CQRWorldSnapshot1_12.KIND_TEMPLATE_SURFACE:
                return this.buildTemplateSurface(spec, anchorX, anchorY, anchorZ, this.genRand);
            case CQRWorldSnapshot1_12.KIND_RANDOMIZED_CASTLE:
                return this.buildRandomizedCastle(chunkX, chunkZ, spec, anchorX, anchorY, anchorZ, this.genRand);
            case CQRWorldSnapshot1_12.KIND_VOLCANO:
                return this.buildVolcano(spec, anchorX, anchorY, anchorZ, this.genRand);
            case CQRWorldSnapshot1_12.KIND_LINEAR_STRONGHOLD:
                return this.buildLinearStronghold(spec, anchorX, anchorY, anchorZ, this.genRand);
            case CQRWorldSnapshot1_12.KIND_GUARDED_CASTLE:
                return this.buildGuardedCastle(spec, anchorX, anchorY, anchorZ, this.genRand, terrain);
            default:
                return ResolvedDungeon.NONE;
        }
    }

    private int computeAnchorY(DungeonSpec spec, int anchorX, int anchorZ, Random rand, CQRTerrainAccess1_12 terrain) {
        int y;
        if (!spec.fixedY) {
            //Sample 9x9 grid at 4-block intervals covering [-16..+16] (matches 4-block terrain lattice) and take 60th percentile
            int idx = 0;
            for (int ix = -16; ix <= 16; ix += 4) {
                for (int iz = -16; iz <= 16; iz += 4) {
                    double h = terrain.sampleExactSurfaceY(anchorX + ix, anchorZ + iz);
                    int sy = h > -500.0d ? ((int) Math.floor(h) + 1) : this.snapshot.seaLevel;
                    if (!spec.treatWaterAsAir && sy < this.snapshot.seaLevel) {
                        sy = this.snapshot.seaLevel;
                    }
                    this.heightScratch[idx++] = sy;
                }
            }
            Arrays.sort(this.heightScratch, 0, idx);
            y = this.heightScratch[(int) (idx * 0.6d)];
            y += randomBetween(spec.yOffsetMin, spec.yOffsetMax, rand);
        } else {
            y = randomBetween(spec.yOffsetMin, spec.yOffsetMax, rand);
        }
        return y - spec.underGroundOffset;
    }

    private ResolvedDungeon buildTemplateSurface(DungeonSpec spec, int anchorX, int anchorY, int anchorZ, Random rand) {
        File[] files = spec.nbtFiles;
        if (files == null || files.length == 0) {
            return ResolvedDungeon.NONE;
        }
        File file = files[rand.nextInt(files.length)];
        CQRTemplateVoxelGrid1_12 grid = this.snapshot.getOrLoadTemplate(file);
        if (grid == null || !grid.hasSolid) {
            return ResolvedDungeon.NONE;
        }

        Rotation rot = Rotation.NONE;
        Mirror mir = Mirror.NONE;
        if (spec.rotateDungeon) {
            rot = ROTATIONS[rand.nextInt(ROTATIONS.length)];
            mir = MIRRORS[rand.nextInt(MIRRORS.length)];
        }

        TemplatePlacement tp = createTemplatePlacement(grid, anchorX, anchorY, anchorZ, mir, rot);
        SupportRect[] supports = null;
        int minX = tp.minX;
        int maxX = tp.maxX;
        int minY = tp.minY;
        int maxY = tp.maxY;
        int minZ = tp.minZ;
        int maxZ = tp.maxZ;
        int wallSize = this.snapshot.supportHillWallSize;
        if (spec.buildSupportPlatform) {
            int platTopY = anchorY + spec.underGroundOffset - 1;
            supports = new SupportRect[]{new SupportRect(tp.minX, tp.minZ, tp.maxX, tp.maxZ, platTopY)};
            minX -= wallSize;
            maxX += wallSize;
            minZ -= wallSize;
            maxZ += wallSize;
            //PlateauDungeonPart extends down to ground level (LOWEST_WORLD_Y = 0) even over cliffs/deep valleys
            minY = min(minY, 1);
            maxY = max(maxY, platTopY + 2);
        }

        int maxVis = computeMaxVisibleLevel(maxX - minX, maxY - minY, maxZ - minZ);
        return ResolvedDungeon.forTemplates(spec, minX, maxX, minY, maxY, minZ, maxZ, maxVis, grid.hasEmissive,
                new TemplatePlacement[]{tp}, supports, true);
    }

    private ResolvedDungeon buildRandomizedCastle(int chunkX, int chunkZ, DungeonSpec spec, int anchorX, int anchorY, int anchorZ, Random rand) {
        CastleBuildResult res = this.snapshot.getOrBuildRandomizedCastle(chunkX, chunkZ, spec, anchorX, anchorY, anchorZ, rand);
        if (res == null || res.grid == null || !res.grid.hasSolid) {
            return ResolvedDungeon.NONE;
        }
        CQRTemplateVoxelGrid1_12 grid = res.grid;
        TemplatePlacement tp = new TemplatePlacement(
                grid, res.originX, res.originY, res.originZ, Mirror.NONE, Rotation.NONE,
                res.originX, res.originX + grid.sizeX - 1,
                res.originY, res.originY + grid.sizeY - 1,
                res.originZ, res.originZ + grid.sizeZ - 1);

        int minX = tp.minX;
        int maxX = tp.maxX;
        int minY = tp.minY;
        int maxY = tp.maxY;
        int minZ = tp.minZ;
        int maxZ = tp.maxZ;
        int wallSize = this.snapshot.supportHillWallSize;
        if (res.supportRects != null && res.supportRects.length > 0) {
            for (SupportRect sr : res.supportRects) {
                minX = min(minX, sr.minX - wallSize);
                maxX = max(maxX, sr.maxX + wallSize);
                minZ = min(minZ, sr.minZ - wallSize);
                maxZ = max(maxZ, sr.maxZ + wallSize);
                minY = min(minY, 1);
                maxY = max(maxY, sr.topY + 2);
            }
        }
        int maxVis = computeMaxVisibleLevel(maxX - minX, maxY - minY, maxZ - minZ);
        return ResolvedDungeon.forTemplates(spec, minX, maxX, minY, maxY, minZ, maxZ, maxVis, grid.hasEmissive,
                new TemplatePlacement[]{tp}, res.supportRects, false);
    }

    private ResolvedDungeon buildVolcano(DungeonSpec spec, int anchorX, int anchorY, int anchorZ, Random rand) {
        VolcanoParams vp = spec.volcano;
        if (vp == null) {
            return ResolvedDungeon.NONE;
        }
        int volcanoHeight = randomBetween(vp.minHeight, vp.maxHeight, rand);
        int caveDepth = 30;
        int caveHeight = (int) (volcanoHeight * 0.6d);
        int totalH = volcanoHeight + caveDepth;
        int[] outerR = new int[totalH];
        int[] innerR = new int[totalH];

        double d = Math.cbrt((volcanoHeight + 80.0d) / vp.steepness);
        int baseRadius = vp.innerRadius * 2 + (int) (d - Math.cbrt(60.0d / vp.steepness));
        for (int iY = -caveDepth; iY < volcanoHeight; iY++) {
            int arrY = iY + caveDepth;
            outerR[arrY] = iY > -20
                    ? vp.innerRadius * 2 + (int) (d - Math.cbrt((iY + 80.0d) / vp.steepness))
                    : baseRadius + (-20 - iY) / 5;
            double term = ((double) caveHeight - (double) iY) / (3000.0d * vp.steepness);
            innerR[arrY] = vp.innerRadius + (term > 0.0d ? (int) Math.sqrt(term) : 0);
        }

        int r = outerR[0];
        int baseY = anchorY - caveDepth;
        int topY = anchorY + volcanoHeight - 1;
        int wallSize = spec.buildSupportPlatform ? this.snapshot.supportHillWallSize : 0;
        int minX = anchorX - r - wallSize;
        int maxX = anchorX + r + wallSize;
        int minZ = anchorZ - r - wallSize;
        int maxZ = anchorZ + r + wallSize;
        int minY = spec.buildSupportPlatform ? 1 : max(1, baseY);
        int maxY = min(255, topY + 2);

        SupportRect[] supports = spec.buildSupportPlatform
                ? new SupportRect[]{new SupportRect(anchorX - r, anchorZ - r, anchorX + r, anchorZ + r, baseY)}
                : null;

        VolcanoData vd = new VolcanoData(anchorX, baseY, anchorZ, r, outerR, innerR, vp);
        return ResolvedDungeon.forVolcano(spec, minX, maxX, minY, maxY, minZ, maxZ, 5, vd, supports);
    }

    private ResolvedDungeon buildLinearStronghold(DungeonSpec spec, int anchorX, int anchorY, int anchorZ, Random rand) {
        StrongholdParams sp = spec.stronghold;
        if (sp == null || sp.entranceFiles == null || sp.entranceFiles.length == 0) {
            return ResolvedDungeon.NONE;
        }

        //Exact RNG sequence of GeneratorStronghold.preProcess() + buildStructure()
        int floorCount = randomBetween(sp.minFloors, sp.maxFloors, rand);
        randomBetween(sp.minFloorSize, sp.maxFloorSize, rand); //getFloorSize
        rand.nextInt(4); //ESkyDirection exitDir

        int stairHeight = 14;
        if (sp.stairRoomFiles != null && sp.stairRoomFiles.length > 0) {
            int stairIdx = rand.nextInt(sp.stairRoomFiles.length);
            stairHeight = sp.stairRoomHeights[stairIdx];
        }
        File entranceFile = sp.entranceFiles[rand.nextInt(sp.entranceFiles.length)];

        int y = anchorY;
        if (sp.useStairSegments && sp.stairSegFiles != null && sp.stairSegFiles.length > 0) {
            int ySurface = y;
            int yTmp = 3 + (floorCount - 1) * sp.roomSizeY + stairHeight;
            if (yTmp < ySurface) {
                int segIdx = rand.nextInt(sp.stairSegFiles.length);
                int segH = max(1, sp.stairSegHeights[segIdx]);
                for (y = yTmp; y < ySurface; y += segH) {
                    //advance y just like GeneratorStronghold
                }
            }
        }

        CQRTemplateVoxelGrid1_12 grid = this.snapshot.getOrLoadTemplate(entranceFile);
        if (grid == null || !grid.hasSolid) {
            return ResolvedDungeon.NONE;
        }
        TemplatePlacement tp = createTemplatePlacement(grid, anchorX, y, anchorZ, Mirror.NONE, Rotation.NONE);

        int minX = tp.minX;
        int maxX = tp.maxX;
        int minY = tp.minY;
        int maxY = tp.maxY;
        int minZ = tp.minZ;
        int maxZ = tp.maxZ;
        SupportRect[] supports = null;
        if (spec.buildSupportPlatform) {
            int sx0 = anchorX - 4 - (grid.sizeX / 2);
            int sx1 = anchorX + 4 + (grid.sizeX / 2);
            int sz0 = anchorZ - 4 - (grid.sizeZ / 2);
            int sz1 = anchorZ + 4 + (grid.sizeZ / 2);
            int platTopY = y + spec.underGroundOffset - 1;
            supports = new SupportRect[]{new SupportRect(sx0, sz0, sx1, sz1, platTopY)};
            int wallSize = this.snapshot.supportHillWallSize;
            minX = min(minX, sx0 - wallSize);
            maxX = max(maxX, sx1 + wallSize);
            minZ = min(minZ, sz0 - wallSize);
            maxZ = max(maxZ, sz1 + wallSize);
            minY = min(minY, 1);
            maxY = max(maxY, platTopY + 2);
        }

        int maxVis = computeMaxVisibleLevel(maxX - minX, maxY - minY, maxZ - minZ);
        return ResolvedDungeon.forTemplates(spec, minX, maxX, minY, maxY, minZ, maxZ, maxVis, grid.hasEmissive,
                new TemplatePlacement[]{tp}, supports, false);
    }

    private ResolvedDungeon buildGuardedCastle(DungeonSpec spec, int anchorX, int anchorY, int anchorZ, Random rand, CQRTerrainAccess1_12 terrain) {
        GuardedParams gp = spec.guarded;
        if (gp == null || gp.centerFiles == null || gp.centerFiles.length == 0
                || gp.structureFiles == null || gp.structureFiles.length == 0) {
            return ResolvedDungeon.NONE;
        }
        int buildings = randomBetween(gp.minBuildings, gp.maxBuildings, rand);
        if (buildings <= 0) {
            return ResolvedDungeon.NONE;
        }
        double degrees = 360.0d / (double) buildings;
        List<TemplatePlacement> placements = new ArrayList<>(buildings + 1);
        List<SupportRect> supports = spec.buildSupportPlatform ? new ArrayList<>(buildings + 1) : null;
        boolean hasEmissive = false;

        File currentFile = gp.centerFiles[rand.nextInt(gp.centerFiles.length)];
        int px = anchorX;
        int py = anchorY;
        int pz = anchorZ;

        for (int i = 0; i <= buildings; i++) {
            CQRTemplateVoxelGrid1_12 grid = this.snapshot.getOrLoadTemplate(currentFile);
            Mirror mir = Mirror.NONE;
            Rotation rot = Rotation.NONE;
            if (gp.rotate) {
                mir = MIRRORS[rand.nextInt(MIRRORS.length)];
                rot = ROTATIONS[rand.nextInt(ROTATIONS.length)];
            }
            if (grid != null && grid.hasSolid) {
                TemplatePlacement tp = createTemplatePlacement(grid, px, py, pz, mir, rot);
                placements.add(tp);
                hasEmissive |= grid.hasEmissive;
                if (supports != null) {
                    supports.add(new SupportRect(tp.minX, tp.minZ, tp.maxX, tp.maxZ, py + spec.underGroundOffset - 1));
                }
            }
            if (i == buildings) {
                break;
            }
            currentFile = gp.structureFiles[rand.nextInt(gp.structureFiles.length)];
            int dist = randomBetween(gp.minDistance, gp.maxDistance, rand);
            double rad = Math.toRadians(degrees * i);
            int ox = (int) Math.round(dist * Math.cos(rad));
            int oz = (int) Math.round(dist * Math.sin(rad));
            px = anchorX + ox;
            pz = anchorZ + oz;
            py = this.computeAnchorY(spec, px, pz, rand, terrain);
        }

        if (placements.isEmpty()) {
            return ResolvedDungeon.NONE;
        }
        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxZ = Integer.MIN_VALUE;
        int wallSize = spec.buildSupportPlatform ? this.snapshot.supportHillWallSize : 0;
        for (TemplatePlacement tp : placements) {
            minX = min(minX, tp.minX - wallSize);
            maxX = max(maxX, tp.maxX + wallSize);
            minY = min(minY, tp.minY);
            maxY = max(maxY, tp.maxY);
            minZ = min(minZ, tp.minZ - wallSize);
            maxZ = max(maxZ, tp.maxZ + wallSize);
        }
        if (supports != null && !supports.isEmpty()) {
            minY = min(minY, 1);
            for (SupportRect sr : supports) {
                maxY = max(maxY, sr.topY + 2);
            }
        }
        int maxVis = computeMaxVisibleLevel(maxX - minX, maxY - minY, maxZ - minZ);
        return ResolvedDungeon.forTemplates(spec, minX, maxX, minY, maxY, minZ, maxZ, maxVis, hasEmissive,
                placements.toArray(new TemplatePlacement[0]),
                supports != null ? supports.toArray(new SupportRect[0]) : null,
                false);
    }

    private static int computeMaxVisibleLevel(int spanX, int spanY, int spanZ) {
        int maxHoriz = max(spanX, spanZ);
        if (maxHoriz >= 90 || spanY >= 70) {
            return 5;
        }
        if (maxHoriz >= 40 || spanY >= 35) {
            return 4;
        }
        return 3;
    }

    // ==================== RASTERIZATION INTO DENSITY GRID ====================

    /**
     * Rasterizes all active CQR structures and the Wall in the North into {@code densityMap} and {@code stateOverride}.
     *
     * @param surfaceYGrid  per-column terrain surface heights ({@code size * size}), or {@code null} (e.g. End)
     * @param vanillaBiomes per-column raw vanilla biome IDs ({@code size * size}), or {@code null} (e.g. End)
     */
    public void applyStructures(
            @NonNull double[] densityMap,
            @NonNull int[] stateOverride,
            double[] surfaceYGrid,
            int[] vanillaBiomes,
            int baseX, int baseY, int baseZ,
            int level, int size) {
        if (!this.wallRenderActive && this.renderActive.isEmpty()) {
            return;
        }
        int step = 1 << level;
        int tileMaxY = baseY + ((size - 1) << level);
        if (!this.overlapsY(baseY, tileMaxY)) {
            return;
        }

        double solidD = (level >= 4) ? (step * 0.5d) : 1.0d;

        if (this.wallRenderActive) {
            this.rasterizeWallInTheNorth(densityMap, stateOverride, surfaceYGrid, baseX, baseY, baseZ, level, step, size, solidD);
        }

        for (int i = 0, n = this.renderActive.size(); i < n; i++) {
            ResolvedDungeon inst = this.renderActive.get(i);
            if (tileMaxY < inst.minY || baseY > inst.maxY) {
                continue;
            }

            //1. Support platform first (so dungeon cellars/courtyards carve cleanly into it)
            if (inst.supports != null && inst.supports.length > 0 && surfaceYGrid != null) {
                this.rasterizeSupportPlatforms(inst, densityMap, stateOverride, surfaceYGrid, vanillaBiomes, baseX, baseY, baseZ, level, step, size, solidD);
            }

            //2. Structure geometry
            if (inst.volcano != null) {
                this.rasterizeVolcano(inst, inst.volcano, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size, solidD);
            } else if (inst.templates != null) {
                boolean clampAir = surfaceYGrid == null;
                for (int t = 0; t < inst.templates.length; t++) {
                    this.rasterizeTemplate(inst, inst.templates[t], densityMap, stateOverride, baseX, baseY, baseZ, level, step, size, solidD, clampAir);
                }
            }
        }
    }

    private void rasterizeWallInTheNorth(
            double[] densityMap, int[] stateOverride, double[] surfaceYGrid,
            int baseX, int baseY, int baseZ, int level, int step, int size, double solidD) {
        int wallZ0 = this.wallMinZ;
        int topY = this.snapshot.wallTopY;
        int wallTopY = topY - 7;
        int railBaseY = topY - 12;
        int towerDist = this.snapshot.wallTowerDistance;

        int brick = this.snapshot.stoneBrickState;
        int andesite = this.snapshot.polishedAndesiteState;
        int slab = this.snapshot.doubleStoneSlabState;
        int core = this.snapshot.wallObsidianCore ? this.snapshot.obsidianState : brick;

        int padZ = level >= 4 ? (step >> 1) : 0;
        int dzMin = max(0, (wallZ0 - padZ - baseZ) >> level);
        int dzMax = min(size - 1, (wallZ0 + 15 + padZ - baseZ) >> level);
        int dyMin = max(0, (1 - baseY) >> level);
        int dyMax = min(size - 1, (topY + padZ - baseY) >> level);
        if (dzMin > dzMax || dyMin > dyMax) {
            return;
        }

        double wallCenterZ = wallZ0 + 7.5d;
        double coarseHalfZ = max(8.0d, step * 0.55d);

        for (int dz = dzMin; dz <= dzMax; dz++) {
            int wz = baseZ + (dz << level);
            int lz = wz - wallZ0;
            if (level < 4) {
                if (lz < 0 || lz > 15) {
                    continue;
                }
            } else if (abs(wz - wallCenterZ) > coarseHalfZ) {
                continue;
            }

            for (int dx = 0; dx < size; dx++) {
                int wx = baseX + (dx << level);
                //WallPart* uses startX = chunkX * 16 + 8 -> shifted chunk index = floorDiv(wx - 8, 16)
                int wallChunkX = Math.floorDiv(wx - 8, 16);
                int lx = wx - (wallChunkX * 16 + 8); //0..15
                boolean isTowerChunk;
                if (level >= 4) {
                    //At L5+ (step >= 32), wx is a multiple of 32 so wallChunkX is always odd and would miss all even towerDist values.
                    //Match whether any tower shaft center (chunkX*16 + 15.5) falls inside this coarse voxel's X span.
                    int period = 16 * towerDist;
                    int nearestTowerChunk = (int) Math.round((wx - 15.5d) / (double) period) * towerDist;
                    double towerCenterX = nearestTowerChunk * 16.0d + 15.5d;
                    isTowerChunk = abs(wx - towerCenterX) <= max(4.0d, step * 0.5d);
                } else {
                    isTowerChunk = (Math.floorMod(wallChunkX, towerDist) == 0);
                }

                double surf = surfaceYGrid != null ? surfaceYGrid[dx * size + dz] : 60.0d;
                int groundFloor = surf > -500.0d ? max(1, (int) Math.floor(surf) - 4) : 1;

                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int wy = baseY + (dy << level);
                    if (wy < groundFloor) {
                        continue;
                    }
                    int idx = (dx * size + dy) * size + dz;

                    if (level >= 4) {
                        //Coarse LOD: unbroken stone-brick wall with taller polished-andesite towers
                        int colTop = isTowerChunk ? topY : wallTopY;
                        if (wy <= colTop) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = (isTowerChunk && wy > wallTopY - step) ? andesite : brick;
                        }
                        continue;
                    }

                    //Exact WallPartWall / WallPartTower / WallPartRailing* geometry at L0..L3
                    int state = 0;
                    boolean carvedAir = false;

                    if (isTowerChunk) {
                        if (wy <= topY && lx >= 4 && lx <= 11) {
                            //Tower shaft: keep obsidian core at L0 only (at L1+ coarse sampling exposes internal core layers)
                            boolean isObs = (level == 0) && ((lz >= 6 && lz <= 9 && wy <= topY - 8)
                                    || (lx >= 6 && lx <= 9 && lz >= 2 && lz <= 13 && wy < topY - 7));
                            state = isObs ? core : andesite;
                        } else if (wy <= wallTopY && lz >= 4 && lz <= 11) {
                            boolean isObs = (level == 0) && lz >= 6 && lz <= 9 && wy < wallTopY;
                            state = isObs ? core : brick;
                        }

                        //Railing & arched passage on tower chunks
                        int ry = wy - railBaseY;
                        if (ry >= 0 && ry < 8 && (lx <= 3 || lx >= 12) && (lz == 2 || lz == 3 || lz == 12 || lz == 13)) {
                            int pairX = lx >> 1;
                            boolean bigger = (pairX & 1) == 0;
                            if (bigger) {
                                if (ry >= 3 || lz == 3 || lz == 12) {
                                    state = slab;
                                }
                            } else if (ry >= 4 && ry <= 6 && (lz == 3 || lz == 12)) {
                                state = slab;
                            }
                        }
                        if (level <= 1 && ry >= 6 && ry <= 9 && lx >= 4 && lx <= 11 && lz >= 6 && lz <= 9) {
                            if (ry < 9 || lz == 7 || lz == 8) {
                                state = 0;
                                carvedAir = true;
                            }
                        }
                    } else {
                        if (wy <= wallTopY && lz >= 4 && lz <= 11) {
                            boolean isObs = (level == 0) && lz >= 6 && lz <= 9 && wy < wallTopY;
                            state = isObs ? core : brick;
                        }
                        int ry = wy - railBaseY;
                        if (ry >= 0 && ry < 8 && (lz == 2 || lz == 3 || lz == 12 || lz == 13)) {
                            int pairX = lx >> 1;
                            boolean bigger = (pairX & 1) == 0;
                            if (bigger) {
                                if (ry >= 3 || lz == 3 || lz == 12) {
                                    state = slab;
                                }
                            } else if (ry >= 4 && ry <= 6 && (lz == 3 || lz == 12)) {
                                state = slab;
                            }
                        }
                    }

                    if (carvedAir) {
                        densityMap[idx] = min(densityMap[idx], -1.0d);
                        stateOverride[idx] = 0;
                    } else if (state != 0) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = state;
                    }
                }
            }
        }
    }

    private void rasterizeSupportPlatforms(
            ResolvedDungeon inst,
            double[] densityMap, int[] stateOverride,
            double[] surfaceYGrid, int[] vanillaBiomes,
            int baseX, int baseY, int baseZ,
            int level, int step, int size, double solidD) {
        int wallSize = this.snapshot.supportHillWallSize;
        DungeonSpec spec = inst.spec;
        TemplatePlacement maskTp = (inst.useTemplateGroundMask && inst.templates != null && inst.templates.length == 1)
                ? inst.templates[0] : null;
        int maxLocalGroundY = spec.underGroundOffset;

        PlateauKernel kernel = this.plateauKernel;

        for (int rIdx = 0; rIdx < inst.supports.length; rIdx++) {
            SupportRect sr = inst.supports[rIdx];
            int sx0 = sr.minX;
            int sx1 = sr.maxX;
            int sz0 = sr.minZ;
            int sz1 = sr.maxZ;
            int platTop = sr.topY + 1;

            int dxMin = max(0, (sx0 - wallSize - baseX) >> level);
            int dxMax = min(size - 1, (sx1 + wallSize - baseX) >> level);
            int dzMin = max(0, (sz0 - wallSize - baseZ) >> level);
            int dzMax = min(size - 1, (sz1 + wallSize - baseZ) >> level);
            int dyMax = min(size - 1, (platTop - baseY) >> level);
            if (dxMin > dxMax || dzMin > dzMax || dyMax < 0) {
                continue;
            }

            for (int dx = dxMin; dx <= dxMax; dx++) {
                int wx = baseX + (dx << level);
                int ox = wx < sx0 ? (sx0 - wx) : (wx > sx1 ? (wx - sx1) : 0);
                if (ox > wallSize) {
                    continue;
                }
                int effOx = ox > 0 ? ox - 1 : 0;

                for (int dz = dzMin; dz <= dzMax; dz++) {
                    int wz = baseZ + (dz << level);
                    int oz = wz < sz0 ? (sz0 - wz) : (wz > sz1 ? (wz - sz1) : 0);
                    if (oz > wallSize) {
                        continue;
                    }
                    int colIdx = dx * size + dz;
                    double surf = surfaceYGrid[colIdx];
                    if (surf <= -500.0d) {
                        continue;
                    }
                    int groundY = (int) Math.floor(surf) + 1;
                    if (groundY >= platTop) {
                        continue;
                    }

                    int endY;
                    if (maskTp == null) {
                        //Uniform rectangular support (RandomizedCastle, Volcano, LinearStronghold, GuardedCastle)
                        int effOz = oz > 0 ? oz - 1 : 0;
                        double factor;
                        if (effOx == 0 && effOz == 0) {
                            factor = 1.0d;
                        } else if (wallSize <= 0) {
                            continue;
                        } else {
                            double dist = Math.sqrt(effOx * effOx + effOz * effOz);
                            factor = 1.0d - dist / (double) wallSize;
                            if (factor <= 0.0d) {
                                continue;
                            }
                        }
                        endY = (int) Math.round(groundY + (platTop - groundY) * factor);
                    } else {
                        //Exact PlateauDungeonPart.markGround + interpolatedHeight for masked templates
                        if (ox == 0 && oz == 0 && maskTp.groundTopY(wx, wz, maxLocalGroundY, platTop) == platTop) {
                            //O(1) fast path for full-height interior columns
                            endY = platTop;
                        } else {
                            endY = groundY;
                            int[] kdx = kernel.dx;
                            int[] kdz = kernel.dz;
                            double[] kf = kernel.factor;
                            int deltaMax = platTop - groundY;
                            for (int k = 0, kn = kf.length; k < kn; k++) {
                                double f = kf[k];
                                if ((int) Math.round(groundY + deltaMax * f) <= endY) {
                                    break; //descending factor order: no remaining neighbor can beat endY
                                }
                                int nx = wx + kdx[k];
                                int nz = wz + kdz[k];
                                if (nx < sx0 || nx > sx1 || nz < sz0 || nz > sz1) {
                                    continue;
                                }
                                int g = maskTp.groundTopY(nx, nz, maxLocalGroundY, platTop);
                                if (g <= groundY) {
                                    continue;
                                }
                                int cand = (int) Math.round(groundY + (g - groundY) * f);
                                if (cand > endY) {
                                    endY = cand;
                                }
                            }
                        }
                    }

                    if (endY <= groundY) {
                        continue;
                    }

                    int dyMin = max(0, (groundY - step - baseY) >> level);
                    int colDyMax = min(dyMax, (endY - 1 - baseY) >> level);
                    if (dyMin > colDyMax) {
                        continue;
                    }

                    int fillState = spec.supportBlockId;
                    int topState = spec.supportTopBlockId;
                    if (fillState == 0 || topState == 0) {
                        int rawBiome = vanillaBiomes != null ? vanillaBiomes[colIdx] : -1;
                        if (fillState == 0) {
                            fillState = this.snapshot.biomeFillerState(rawBiome);
                        }
                        if (topState == 0) {
                            topState = this.snapshot.biomeTopState(rawBiome);
                        }
                    }

                    for (int dy = dyMin; dy <= colDyMax; dy++) {
                        int wy = baseY + (dy << level);
                        if (wy >= endY) {
                            continue;
                        }
                        int idx = (dx * size + dy) * size + dz;
                        if (wy < groundY - 2 && densityMap[idx] > 0.0d) {
                            continue;
                        }
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = (wy >= endY - step) ? topState : fillState;
                    }
                }
            }
        }
    }

    private void rasterizeTemplate(
            ResolvedDungeon inst, TemplatePlacement tp,
            double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ,
            int level, int step, int size, double solidD, boolean clampExtremeAir) {
        int tileMaxX = baseX + ((size - 1) << level);
        int tileMaxY = baseY + ((size - 1) << level);
        int tileMaxZ = baseZ + ((size - 1) << level);
        int pad = clampExtremeAir ? step : 0;
        if (tp.maxX + pad < baseX || tp.minX - pad > tileMaxX
                || tp.maxY + pad < baseY || tp.minY - pad > tileMaxY
                || tp.maxZ + pad < baseZ || tp.minZ - pad > tileMaxZ) {
            return;
        }

        //In the End (surfaceYGrid == null), vanilla air density drops to -300..-3000 above Y=80;
        //  clamp negative air near the template to -solidD so dual-contouring QEF gradients remain well-conditioned.
        if (clampExtremeAir) {
            int cxMin = max(0, (tp.minX - step - baseX) >> level);
            int cxMax = min(size - 1, (tp.maxX + step - baseX) >> level);
            int cyMin = max(0, (tp.minY - step - baseY) >> level);
            int cyMax = min(size - 1, (tp.maxY + step - baseY) >> level);
            int czMin = max(0, (tp.minZ - step - baseZ) >> level);
            int czMax = min(size - 1, (tp.maxZ + step - baseZ) >> level);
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

        int dxMin = max(0, (tp.minX - baseX) >> level);
        int dxMax = min(size - 1, (tp.maxX - baseX) >> level);
        int dyMin = max(0, (tp.minY - baseY) >> level);
        int dyMax = min(size - 1, (tp.maxY - baseY) >> level);
        int dzMin = max(0, (tp.minZ - baseZ) >> level);
        int dzMax = min(size - 1, (tp.maxZ - baseZ) >> level);
        if (dxMin > dxMax || dyMin > dyMax || dzMin > dzMax) {
            return;
        }

        CQRTemplateVoxelGrid1_12 grid = tp.grid;
        int[] pal = grid.palette;
        int mip = min(level, grid.maxMip);
        boolean allowCarve = level <= 2;
        //Match CQR: only GeneratorTemplateSurface and GeneratorGuardedStructure emit CoverDungeonPart (NOT RandomizedCastle / Stronghold)
        boolean applyCover = inst.spec.useCoverBlock && inst.spec.coverBlockId > 0
                && (inst.spec.kind == CQRWorldSnapshot1_12.KIND_TEMPLATE_SURFACE
                || inst.spec.kind == CQRWorldSnapshot1_12.KIND_GUARDED_CASTLE);
        int coverId = inst.spec.coverBlockId;

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int wx = baseX + (dx << level);
            if (wx < tp.minX || wx > tp.maxX) {
                continue;
            }
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int wz = baseZ + (dz << level);
                if (wz < tp.minZ || wz > tp.maxZ) {
                    continue;
                }
                int lx = tp.worldToLocalX(wx, wz);
                int lz = tp.worldToLocalZ(wx, wz);
                if (lx < 0 || lx >= grid.sizeX || lz < 0 || lz >= grid.sizeZ) {
                    continue;
                }

                int highestSolidDy = -1;
                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int wy = baseY + (dy << level);
                    int ly = wy - tp.partPosY;
                    if (ly < 0 || ly >= grid.sizeY) {
                        continue;
                    }
                    int code = grid.sampleCode(lx, ly, lz, mip);
                    if (code == CQRTemplateVoxelGrid1_12.VOXEL_UNCHANGED) {
                        continue;
                    }
                    int idx = (dx * size + dy) * size + dz;
                    if (code >= 2) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = pal[code];
                        highestSolidDy = dy;
                    } else if (allowCarve) {
                        //VOXEL_AIR: carve terrain inside courtyards/ravines/cellars at fine LODs
                        densityMap[idx] = min(densityMap[idx], -1.0d);
                        stateOverride[idx] = 0;
                    }
                }

                //Optional cover block (e.g. snow on top exposed surface of snow dungeons)
                if (applyCover && highestSolidDy >= 0) {
                    int topLy = (baseY + (highestSolidDy << level)) - tp.partPosY;
                    int aboveLy = topLy + step;
                    if (aboveLy >= grid.sizeY || grid.sampleCode(lx, aboveLy, lz, mip) < 2) {
                        stateOverride[(dx * size + highestSolidDy) * size + dz] = coverId;
                    }
                }
            }
        }
    }

    private void rasterizeVolcano(
            ResolvedDungeon inst, VolcanoData vd,
            double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ,
            int level, int step, int size, double solidD) {
        int r = vd.maxRadius;
        int totalH = vd.outerR.length;
        int vMinX = vd.centerX - r;
        int vMaxX = vd.centerX + r;
        int vMinZ = vd.centerZ - r;
        int vMaxZ = vd.centerZ + r;
        int vMinY = vd.baseY;
        int vMaxY = vd.baseY + totalH - 1;

        int dxMin = max(0, (vMinX - baseX) >> level);
        int dxMax = min(size - 1, (vMaxX - baseX) >> level);
        int dyMin = max(0, (vMinY - baseY) >> level);
        int dyMax = min(size - 1, (vMaxY - baseY) >> level);
        int dzMin = max(0, (vMinZ - baseZ) >> level);
        int dzMax = min(size - 1, (vMaxZ - baseZ) >> level);
        if (dxMin > dxMax || dyMin > dyMax || dzMin > dzMax) {
            return;
        }

        VolcanoParams vp = vd.params;
        int totalWithLava = vp.totalBlockWeight + vp.lavaWeight;
        //Keep exact 2-block caldera lava floor at fine LODs, and thicken within the underground shaft (<= 30) at coarse LODs so it isn't skipped by step=8..32
        int lavaDepth = level >= 3 ? min(30, step) : 2;
        boolean applyCover = inst.spec.useCoverBlock && inst.spec.coverBlockId > 0;
        int coverId = inst.spec.coverBlockId;

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int wx = baseX + (dx << level);
            int rx = wx - vd.centerX;
            int rx2 = rx * rx;
            if (rx2 > r * r) {
                continue;
            }
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int wz = baseZ + (dz << level);
                int rz = wz - vd.centerZ;
                int distSq = rx2 + rz * rz;
                if (distSq > r * r) {
                    continue;
                }

                int highestSolidDy = -1;
                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int wy = baseY + (dy << level);
                    int ry = wy - vd.baseY;
                    if (ry < 0 || ry >= totalH) {
                        continue;
                    }
                    int or = vd.outerR[ry];
                    if (distSq >= or * or) {
                        continue;
                    }
                    int ir = vd.innerR[ry];
                    int idx = (dx * size + dy) * size + dz;
                    if (distSq < ir * ir) {
                        if (ry < lavaDepth) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = vp.lavaBlockId;
                        } else {
                            //Carve open volcano crater
                            densityMap[idx] = min(densityMap[idx], -solidD);
                            stateOverride[idx] = 0;
                        }
                    } else {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        boolean allowLava = distSq >= (ir + 2) * (ir + 2) && vp.lavaWeight > 0;
                        stateOverride[idx] = pickVolcanoState(vp, allowLava ? totalWithLava : vp.totalBlockWeight, wx, wy, wz);
                        highestSolidDy = dy;
                    }
                }
                if (applyCover && highestSolidDy >= 0) {
                    int aboveRy = (baseY + (highestSolidDy << level)) + step - vd.baseY;
                    if (aboveRy >= totalH || distSq >= vd.outerR[aboveRy] * vd.outerR[aboveRy]) {
                        stateOverride[(dx * size + highestSolidDy) * size + dz] = coverId;
                    }
                }
            }
        }
    }

    private static int pickVolcanoState(VolcanoParams vp, int totalWeight, int wx, int wy, int wz) {
        if (totalWeight <= 1) {
            return vp.blockIds[0];
        }
        long h = wx * 0x9E3779B97F4A7C15L ^ wy * 0xBF58476D1CE4E5B9L ^ wz * 0x94D049BB133111EBL;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        int roll = (int) ((h & 0x7FFFFFFFL) % totalWeight);
        int acc = 0;
        for (int i = 0; i < vp.blockIds.length; i++) {
            acc += vp.blockWeights[i];
            if (roll < acc) {
                return vp.blockIds[i];
            }
        }
        return vp.lavaBlockId;
    }

    // ==================== EXACT CQR MATH & TRANSFORM HELPERS ====================

    /**
     * Exact match to {@code WorldDungeonGenerator.getSeed(world, x, z)}.
     */
    static long cqrCoordSeed(long worldSeed, int x, int z) {
        long mix = xorShift64(x) + Long.rotateLeft(xorShift64(z), 32) + -1094792450L;
        return worldSeed + xorShift64(mix);
    }

    private static long xorShift64(long x) {
        x ^= x << 21;
        x ^= x >>> 35;
        x ^= x << 4;
        return x;
    }

    private static void setWorldRandomSeed(Random rand, long worldSeed, int gx, int gz, int salt) {
        rand.setSeed((long) gx * 341873128712L + (long) gz * 132897987541L + worldSeed + (long) salt);
    }

    private static boolean percentageRandomInt(int chance, Random rand) {
        if (chance <= 0) {
            return false;
        }
        if (chance >= 100) {
            return true;
        }
        return rand.nextInt(100) < chance;
    }

    private static boolean percentageRandomDouble(double chance, Random rand) {
        if (chance <= 0.0d) {
            return false;
        }
        if (chance >= 1.0d) {
            return true;
        }
        return rand.nextDouble() < chance;
    }

    private static int randomBetween(int min, int max, Random rand) {
        if (min >= max) {
            return min;
        }
        return min + rand.nextInt(max - min + 1);
    }

    private static long chunkKey(int tag, int cx, int cz) {
        return ((long) tag << 54) | (((long) cx & 0x7FFFFFFL) << 27) | ((long) cz & 0x7FFFFFFL);
    }

    private static int hashSlot(long key, int mask) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return (int) h & mask;
    }

    /**
     * Computes exact {@code Offset.CENTER} placement & world AABB matching {@code Offset.java} and {@code DungeonPlacement.java}.
     */
    static TemplatePlacement createTemplatePlacement(
            CQRTemplateVoxelGrid1_12 grid,
            int anchorX, int anchorY, int anchorZ,
            Mirror mirror, Rotation rotation) {
        int px = transformX(grid.sizeX, grid.sizeZ, mirror, rotation);
        int pz = transformZ(grid.sizeX, grid.sizeZ, mirror, rotation);
        int partPosX = anchorX - (px >> 1);
        int partPosY = anchorY;
        int partPosZ = anchorZ - (pz >> 1);

        int c1x = partPosX + transformX(grid.sizeX - 1, grid.sizeZ - 1, mirror, rotation);
        int c1z = partPosZ + transformZ(grid.sizeX - 1, grid.sizeZ - 1, mirror, rotation);

        int minX = min(partPosX, c1x);
        int maxX = max(partPosX, c1x);
        int minZ = min(partPosZ, c1z);
        int maxZ = max(partPosZ, c1z);
        int minY = partPosY;
        int maxY = partPosY + grid.sizeY - 1;

        return new TemplatePlacement(grid, partPosX, partPosY, partPosZ, mirror, rotation, minX, maxX, minY, maxY, minZ, maxZ);
    }

    static int transformX(int x, int z, Mirror mirror, Rotation rotation) {
        if (mirror == Mirror.LEFT_RIGHT) {
            z = -z;
        } else if (mirror == Mirror.FRONT_BACK) {
            x = -x;
        }
        switch (rotation) {
            case COUNTERCLOCKWISE_90:
                return z;
            case CLOCKWISE_90:
                return -z;
            case CLOCKWISE_180:
                return -x;
            default:
                return x;
        }
    }

    static int transformZ(int x, int z, Mirror mirror, Rotation rotation) {
        if (mirror == Mirror.LEFT_RIGHT) {
            z = -z;
        } else if (mirror == Mirror.FRONT_BACK) {
            x = -x;
        }
        switch (rotation) {
            case COUNTERCLOCKWISE_90:
                return -x;
            case CLOCKWISE_90:
                return x;
            case CLOCKWISE_180:
                return -z;
            default:
                return z;
        }
    }

    // ==================== INTERNAL DATA STRUCTURES ====================

    static final class TemplatePlacement {
        final CQRTemplateVoxelGrid1_12 grid;
        final int partPosX;
        final int partPosY;
        final int partPosZ;
        final Mirror mirror;
        final Rotation rotation;
        final int minX;
        final int maxX;
        final int minY;
        final int maxY;
        final int minZ;
        final int maxZ;

        TemplatePlacement(
                CQRTemplateVoxelGrid1_12 grid,
                int partPosX, int partPosY, int partPosZ,
                Mirror mirror, Rotation rotation,
                int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
            this.grid = grid;
            this.partPosX = partPosX;
            this.partPosY = partPosY;
            this.partPosZ = partPosZ;
            this.mirror = mirror;
            this.rotation = rotation;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.maxZ = maxZ;
        }

        int worldToLocalX(int wx, int wz) {
            int dx = wx - this.partPosX;
            int dz = wz - this.partPosZ;
            int rx;
            switch (this.rotation) {
                case COUNTERCLOCKWISE_90:
                    rx = -dz;
                    break;
                case CLOCKWISE_90:
                    rx = dz;
                    break;
                case CLOCKWISE_180:
                    rx = -dx;
                    break;
                default:
                    rx = dx;
                    break;
            }
            return this.mirror == Mirror.FRONT_BACK ? -rx : rx;
        }

        int worldToLocalZ(int wx, int wz) {
            int dx = wx - this.partPosX;
            int dz = wz - this.partPosZ;
            int rz;
            switch (this.rotation) {
                case COUNTERCLOCKWISE_90:
                    rz = dx;
                    break;
                case CLOCKWISE_90:
                    rz = -dx;
                    break;
                case CLOCKWISE_180:
                    rz = -dz;
                    break;
                default:
                    rz = dz;
                    break;
            }
            return this.mirror == Mirror.LEFT_RIGHT ? -rz : rz;
        }

        boolean hasGroundSupportAt(int wx, int wz, int maxLocalY) {
            return this.grid.hasGroundSupportAt(this.worldToLocalX(wx, wz), this.worldToLocalZ(wx, wz), maxLocalY);
        }

        /**
         * Returns the exact {@code PlateauDungeonPart.ground} height for world column {@code (wx, wz)},
         * or {@code -1} if the column has no non-empty blocks at or below {@code maxLocalY}.
         */
        int groundTopY(int wx, int wz, int maxLocalY, int platTopY) {
            int hy = this.grid.highestNonEmptyY(this.worldToLocalX(wx, wz), this.worldToLocalZ(wx, wz), maxLocalY);
            if (hy < 0) {
                return -1;
            }
            return min(this.partPosY + hy + 2, platTopY);
        }
    }

    /**
     * Precomputed neighbor offsets for {@code PlateauDungeonPart.interpolatedHeight}, sorted by descending slope factor
     * so masked support-platform queries terminate immediately once no remaining neighbor can raise {@code endY}.
     */
    private static final class PlateauKernel {
        final int[] dx;
        final int[] dz;
        final double[] factor;

        private PlateauKernel(int[] dx, int[] dz, double[] factor) {
            this.dx = dx;
            this.dz = dz;
            this.factor = factor;
        }

        static PlateauKernel create(int wallSize) {
            if (wallSize <= 0) {
                return new PlateauKernel(new int[]{0}, new int[]{0}, new double[]{1.0d});
            }
            int r = wallSize + 1;
            int maxEntries = (2 * r + 1) * (2 * r + 1);
            int[] tmpX = new int[maxEntries];
            int[] tmpZ = new int[maxEntries];
            double[] tmpF = new double[maxEntries];
            int count = 0;
            for (int x1 = -r; x1 <= r; x1++) {
                int x2 = abs(x1);
                if (x2 > 0) {
                    x2--;
                }
                for (int z1 = -r; z1 <= r; z1++) {
                    int z2 = abs(z1);
                    if (z2 > 0) {
                        z2--;
                    }
                    double f = 1.0d - Math.sqrt(x2 * x2 + z2 * z2) / (double) wallSize;
                    if (f > 0.0d) {
                        tmpX[count] = x1;
                        tmpZ[count] = z1;
                        tmpF[count] = f;
                        count++;
                    }
                }
            }
            //Sort descending by factor (insertion sort — count <= ~350 for typical wallSize <= 10)
            for (int i = 1; i < count; i++) {
                int cx = tmpX[i];
                int cz = tmpZ[i];
                double cf = tmpF[i];
                int j = i - 1;
                while (j >= 0 && tmpF[j] < cf) {
                    tmpX[j + 1] = tmpX[j];
                    tmpZ[j + 1] = tmpZ[j];
                    tmpF[j + 1] = tmpF[j];
                    j--;
                }
                tmpX[j + 1] = cx;
                tmpZ[j + 1] = cz;
                tmpF[j + 1] = cf;
            }
            return new PlateauKernel(Arrays.copyOf(tmpX, count), Arrays.copyOf(tmpZ, count), Arrays.copyOf(tmpF, count));
        }
    }

    private static final class VolcanoData {
        final int centerX;
        final int baseY;
        final int centerZ;
        final int maxRadius;
        final int[] outerR;
        final int[] innerR;
        final VolcanoParams params;

        VolcanoData(int centerX, int baseY, int centerZ, int maxRadius, int[] outerR, int[] innerR, VolcanoParams params) {
            this.centerX = centerX;
            this.baseY = baseY;
            this.centerZ = centerZ;
            this.maxRadius = maxRadius;
            this.outerR = outerR;
            this.innerR = innerR;
            this.params = params;
        }
    }

    private static final class ResolvedDungeon {
        static final ResolvedDungeon NONE = new ResolvedDungeon(null, 0, -1, 0, -1, 0, -1, -1, false, null, null, null, false);

        final DungeonSpec spec;
        final int minX;
        final int maxX;
        final int minY;
        final int maxY;
        final int minZ;
        final int maxZ;
        final int maxVisibleLevel;
        final boolean hasEmissive;
        final TemplatePlacement[] templates;
        final VolcanoData volcano;
        final SupportRect[] supports;
        final boolean useTemplateGroundMask;

        private ResolvedDungeon(
                DungeonSpec spec,
                int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                int maxVisibleLevel, boolean hasEmissive,
                TemplatePlacement[] templates, VolcanoData volcano, SupportRect[] supports,
                boolean useTemplateGroundMask) {
            this.spec = spec;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.maxZ = maxZ;
            this.maxVisibleLevel = maxVisibleLevel;
            this.hasEmissive = hasEmissive;
            this.templates = templates;
            this.volcano = volcano;
            this.supports = supports;
            this.useTemplateGroundMask = useTemplateGroundMask;
        }

        static ResolvedDungeon forTemplates(
                DungeonSpec spec, int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                int maxVisibleLevel, boolean hasEmissive,
                TemplatePlacement[] templates, SupportRect[] supports, boolean useTemplateGroundMask) {
            return new ResolvedDungeon(spec, minX, maxX, minY, maxY, minZ, maxZ,
                    maxVisibleLevel, hasEmissive, templates, null, supports, useTemplateGroundMask);
        }

        static ResolvedDungeon forVolcano(
                DungeonSpec spec, int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                int maxVisibleLevel, VolcanoData volcano, SupportRect[] supports) {
            return new ResolvedDungeon(spec, minX, maxX, minY, maxY, minZ, maxZ,
                    maxVisibleLevel, true, null, volcano, supports, false);
        }
    }
}
