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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.bop;

import lombok.NonNull;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRTerrainAccess1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaRoughStates1_12;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.lang.Math.*;

/**
 * Predicts surface/visible structures in Biomes O' Plenty Overworld worlds (villages with BOP custom village blocks,
 * {@code BOPMapGenScatteredFeature} temples/huts/igloos, ocean monuments, and woodland mansions) and voxelizes
 * approximate silhouettes into the rough dual-contouring density grid.
 * <p>
 * Not thread-safe (owned by a thread-local {@link BOPRoughContext1_12}).
 */
public final class BOPRoughStructures1_12 {
    //Scattered feature kinds (stored in BOPWorldSnapshot1_12.scatteredKind)
    public static final byte SCATTERED_NONE = 0;
    public static final byte SCATTERED_DESERT = 1;
    public static final byte SCATTERED_JUNGLE = 2;
    public static final byte SCATTERED_SWAMP = 3;
    public static final byte SCATTERED_ICE = 4;

    //Structure instance kinds
    private static final int KIND_NONE = 0;
    private static final int KIND_VILLAGE = 1;
    private static final int KIND_DESERT_PYRAMID = 2;
    private static final int KIND_JUNGLE_TEMPLE = 3;
    private static final int KIND_WITCH_HUT = 4;
    private static final int KIND_IGLOO = 5;
    private static final int KIND_WOODLAND_MANSION = 6;
    private static final int KIND_OCEAN_MONUMENT = 7;

    //Structure grid constants (verified against ChunkGeneratorOverworldBOP & BOPMapGenScatteredFeature)
    private static final int VILLAGE_SPACING = 32;
    private static final int VILLAGE_RANGE = 24;
    private static final int VILLAGE_SALT = 10387312;

    private static final int SCATTERED_SPACING = 32;
    private static final int SCATTERED_RANGE = 24;
    private static final int SCATTERED_SALT = 14357617;

    private static final int MONUMENT_SPACING = 32;
    private static final int MONUMENT_RANGE = 27;
    private static final int MONUMENT_SALT = 10387313;

    private static final int MANSION_SPACING = 80;
    private static final int MANSION_RANGE = 60;
    private static final int MANSION_SALT = 10387319;

    //Max footprint radii
    private static final int VILLAGE_MAX_RADIUS = 64;
    private static final int SCATTERED_MAX_RADIUS = 24;
    private static final int MONUMENT_MAX_RADIUS = 32;
    private static final int MANSION_MAX_RADIUS = 44;

    //Padding beyond tile bounds so excludesTrees() agrees across adjacent tiles even for giant trees
    private static final int TREE_EXCLUSION_PAD = 2;
    private static final int EXCLUSION_SEARCH_PAD = BOPRoughTrees1_12.GIANT_MAX_RADIUS + TREE_EXCLUSION_PAD;

    //Per-context direct-mapped region cache
    private static final int CACHE_SLOTS = 128;
    private static final int CACHE_MASK = CACHE_SLOTS - 1;

    private final BOPWorldSnapshot1_12 snapshot;
    private final VanillaRoughStates1_12 vStates;
    private final long worldSeed;
    private final int seaLevel;
    private final boolean useVillages;
    private final boolean useTemples;
    private final boolean useMonuments;
    private final boolean useMansions;
    private final boolean useMineshafts;
    private int exclusionSearchPad = EXCLUSION_SEARCH_PAD;

    public void setMinExclusionSearchPad(int minPad) {
        if (minPad > this.exclusionSearchPad) {
            this.exclusionSearchPad = minPad;
        }
    }

    private final Random scratchRand = new Random();

    //Per-context region cache
    private final long[] cacheKeys = new long[CACHE_SLOTS];
    private final boolean[] cacheValid = new boolean[CACHE_SLOTS];
    private final StructureInstance[] cacheValues = new StructureInstance[CACHE_SLOTS];

    //Active structures overlapping the currently initialized tile column
    private final List<StructureInstance> active = new ArrayList<>(4);
    private final List<StructureInstance> renderActive = new ArrayList<>(4);
    private int activeMinY = Integer.MAX_VALUE;
    private int activeMaxY = Integer.MIN_VALUE;
    private boolean renderHasSeaLanterns;

    public BOPRoughStructures1_12(@NonNull BOPWorldSnapshot1_12 snapshot) {
        this.snapshot = snapshot;
        this.vStates = snapshot.states.vanilla;
        this.worldSeed = snapshot.seed;
        this.seaLevel = snapshot.seaLevel;
        this.useVillages = snapshot.mapFeaturesEnabled && snapshot.useVillages;
        this.useTemples = snapshot.mapFeaturesEnabled && snapshot.useTemples;
        this.useMonuments = snapshot.mapFeaturesEnabled && snapshot.useMonuments;
        this.useMansions = snapshot.mapFeaturesEnabled && snapshot.useMansions;
        this.useMineshafts = snapshot.mapFeaturesEnabled && snapshot.useMineshafts;
    }

    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return !this.renderActive.isEmpty() && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

    public boolean hasSeaLanterns() {
        return this.renderHasSeaLanterns;
    }

    public boolean excludesTrees(int wx, int wz) {
        for (int i = 0, n = this.active.size(); i < n; i++) {
            StructureInstance s = this.active.get(i);
            if (wx >= s.minX - TREE_EXCLUSION_PAD && wx <= s.maxX + TREE_EXCLUSION_PAD
                    && wz >= s.minZ - TREE_EXCLUSION_PAD && wz <= s.maxZ + TREE_EXCLUSION_PAD) {
                return true;
            }
        }
        return false;
    }

    public void prepareForTile(int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, @NonNull BOPRoughContext1_12 ctx) {
        this.active.clear();
        this.renderActive.clear();
        this.activeMinY = Integer.MAX_VALUE;
        this.activeMaxY = Integer.MIN_VALUE;
        this.renderHasSeaLanterns = false;

        if (level > 4 || (!this.useVillages && !this.useTemples && !this.useMonuments && !this.useMansions)) {
            return;
        }

        if (this.useVillages && level <= 3) {
            this.collectGrid(KIND_VILLAGE, VILLAGE_SPACING, VILLAGE_MAX_RADIUS, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, ctx);
        }
        if (this.useTemples && level <= 3) {
            this.collectGrid(KIND_DESERT_PYRAMID, SCATTERED_SPACING, SCATTERED_MAX_RADIUS, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, ctx);
        }
        if (this.useMonuments && level <= 4) {
            this.collectGrid(KIND_OCEAN_MONUMENT, MONUMENT_SPACING, MONUMENT_MAX_RADIUS, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, ctx);
        }
        if (this.useMansions && level <= 4) {
            this.collectGrid(KIND_WOODLAND_MANSION, MANSION_SPACING, MANSION_MAX_RADIUS, tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, ctx);
        }
    }

    private void collectGrid(int gridKind, int spacingChunks, int maxRadius, int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, BOPRoughContext1_12 ctx) {
        int spacingBlocks = spacingChunks << 4;
        int exclPad = (level <= 2) ? this.exclusionSearchPad : EXCLUSION_SEARCH_PAD;
        int searchRadius = maxRadius + exclPad;
        int minRX = Math.floorDiv(tileMinX - searchRadius, spacingBlocks);
        int maxRX = Math.floorDiv(tileMaxX + searchRadius, spacingBlocks);
        int minRZ = Math.floorDiv(tileMinZ - searchRadius, spacingBlocks);
        int maxRZ = Math.floorDiv(tileMaxZ + searchRadius, spacingBlocks);

        for (int rx = minRX; rx <= maxRX; rx++) {
            for (int rz = minRZ; rz <= maxRZ; rz++) {
                int cx;
                int cz;
                if (gridKind == KIND_VILLAGE) {
                    this.setRegionSeed(rx, rz, VILLAGE_SALT);
                    cx = rx * VILLAGE_SPACING + this.scratchRand.nextInt(VILLAGE_RANGE);
                    cz = rz * VILLAGE_SPACING + this.scratchRand.nextInt(VILLAGE_RANGE);
                } else if (gridKind == KIND_DESERT_PYRAMID) {
                    this.setRegionSeed(rx, rz, SCATTERED_SALT);
                    cx = rx * SCATTERED_SPACING + this.scratchRand.nextInt(SCATTERED_RANGE);
                    cz = rz * SCATTERED_SPACING + this.scratchRand.nextInt(SCATTERED_RANGE);
                } else if (gridKind == KIND_OCEAN_MONUMENT) {
                    this.setRegionSeed(rx, rz, MONUMENT_SALT);
                    cx = rx * MONUMENT_SPACING + (this.scratchRand.nextInt(MONUMENT_RANGE) + this.scratchRand.nextInt(MONUMENT_RANGE)) / 2;
                    cz = rz * MONUMENT_SPACING + (this.scratchRand.nextInt(MONUMENT_RANGE) + this.scratchRand.nextInt(MONUMENT_RANGE)) / 2;
                } else {
                    this.setRegionSeed(rx, rz, MANSION_SALT);
                    cx = rx * MANSION_SPACING + (this.scratchRand.nextInt(MANSION_RANGE) + this.scratchRand.nextInt(MANSION_RANGE)) / 2;
                    cz = rz * MANSION_SPACING + (this.scratchRand.nextInt(MANSION_RANGE) + this.scratchRand.nextInt(MANSION_RANGE)) / 2;
                }

                int anchorX = (cx << 4) + 8;
                int anchorZ = (cz << 4) + 8;
                if (anchorX + searchRadius < tileMinX || anchorX - searchRadius > tileMaxX
                        || anchorZ + searchRadius < tileMinZ || anchorZ - searchRadius > tileMaxZ) {
                    continue;
                }

                StructureInstance inst = this.getOrResolve(gridKind, rx, rz, cx, cz, ctx);
                if (inst == null || inst.kind == KIND_NONE) {
                    continue;
                }
                if (level > inst.maxVisibleLevel) {
                    continue;
                }
                if (inst.maxX + exclPad < tileMinX || inst.minX - exclPad > tileMaxX
                        || inst.maxZ + exclPad < tileMinZ || inst.minZ - exclPad > tileMaxZ) {
                    continue;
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
                    if (inst.kind == KIND_OCEAN_MONUMENT) {
                        this.renderHasSeaLanterns = true;
                    }
                }
            }
        }
    }

    private void setRegionSeed(int rx, int rz, int salt) {
        long seed = (long) rx * 341873128712L + (long) rz * 132897987541L + this.worldSeed + (long) salt;
        this.scratchRand.setSeed(seed);
    }

    private static long regionKey(int gridKind, int rx, int rz) {
        return ((long) gridKind << 56) | (((long) rx & 0xFFFFFFFL) << 28) | ((long) rz & 0xFFFFFFFL);
    }

    private static int cacheSlot(long key) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return (int) h & CACHE_MASK;
    }

    private StructureInstance getOrResolve(int gridKind, int rx, int rz, int cx, int cz, BOPRoughContext1_12 ctx) {
        long key = regionKey(gridKind, rx, rz);
        int slot = cacheSlot(key);
        if (this.cacheValid[slot] && this.cacheKeys[slot] == key) {
            return this.cacheValues[slot];
        }

        StructureInstance resolved = this.resolve(gridKind, cx, cz, ctx);
        this.cacheKeys[slot] = key;
        this.cacheValid[slot] = true;
        this.cacheValues[slot] = resolved;
        return resolved;
    }

    private StructureInstance resolve(int gridKind, int cx, int cz, BOPRoughContext1_12 ctx) {
        int anchorX = (cx << 4) + 8;
        int anchorZ = (cz << 4) + 8;

        if (gridKind == KIND_VILLAGE) {
            int genBiome = ctx.sampleGenBiome(anchorX, anchorZ);
            if (!this.snapshot.isVillageBiome(genBiome)) {
                return StructureInstance.NONE;
            }
            //StructureVillagePieces.Start queries exact biome at ((cx << 4) + 2, (cz << 4) + 2) for custom block materials
            int paletteBiome = ctx.sampleExactBiome((cx << 4) + 2, (cz << 4) + 2);
            if (!this.snapshot.hasVillagePalette(paletteBiome)) {
                paletteBiome = genBiome;
            }
            return this.buildVillage(cx, cz, paletteBiome, ctx);
        }

        if (gridKind == KIND_DESERT_PYRAMID) {
            //BOPMapGenScatteredFeature checks exact block biome at (cx*16+8, cz*16+8)
            int biome = ctx.sampleExactBiome(anchorX, anchorZ);
            byte scattered = this.snapshot.scatteredKind(biome);
            if (scattered == SCATTERED_DESERT) {
                return this.buildDesertPyramid(cx, cz);
            } else if (scattered == SCATTERED_JUNGLE) {
                return this.buildJungleTemple(cx, cz, ctx);
            } else if (scattered == SCATTERED_SWAMP) {
                return this.buildWitchHut(cx, cz, ctx);
            } else if (scattered == SCATTERED_ICE) {
                return this.buildIgloo(cx, cz, ctx);
            }
            return StructureInstance.NONE;
        }

        if (gridKind == KIND_OCEAN_MONUMENT) {
            if (!this.areGenBiomesViable(ctx, anchorX, anchorZ, 16, true, false, false)) {
                return StructureInstance.NONE;
            }
            if (!this.areGenBiomesViable(ctx, anchorX, anchorZ, 29, false, true, false)) {
                return StructureInstance.NONE;
            }
            return this.buildOceanMonument(cx, cz);
        }

        if (gridKind == KIND_WOODLAND_MANSION) {
            if (!this.areGenBiomesViable(ctx, anchorX, anchorZ, 32, false, false, true)) {
                return StructureInstance.NONE;
            }
            return this.buildWoodlandMansion(cx, cz, ctx);
        }

        return StructureInstance.NONE;
    }

    private boolean areGenBiomesViable(BOPRoughContext1_12 ctx, int bx, int bz, int radius, boolean deepOceanOnly, boolean waterBiomes, boolean roofedForest) {
        int x0 = (bx - radius) >> 2;
        int z0 = (bz - radius) >> 2;
        int x1 = (bx + radius) >> 2;
        int z1 = (bz + radius) >> 2;
        int w = x1 - x0 + 1;
        int h = z1 - z0 + 1;
        int[] ids = ctx.sampleGenBiomeRect(x0, z0, w, h);
        for (int i = 0, n = w * h; i < n; i++) {
            int b = ids[i];
            if (deepOceanOnly) {
                if (!this.snapshot.isMonumentSpawnBiome(b)) {
                    return false;
                }
            } else if (waterBiomes) {
                if (!this.snapshot.isMonumentWaterBiome(b)) {
                    return false;
                }
            } else if (roofedForest) {
                if (!this.snapshot.isMansionBiome(b)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Thread-safe check matching CQR's {@code StructureHelper.isStructureInRange} for Biomes O' Plenty Overworld.
     * <p>
     * Because {@code ChunkGeneratorOverworldBOP} implements {@code IChunkGenerator} directly (not {@code ChunkGeneratorOverworld}),
     * CQR's {@code StructureHelper} takes its fallback {@code getNearestStructurePos} branch and compares block deltas
     * {@code |sx - px| <= radius || |sz - pz| <= radius} against the nearest structure of each type.
     */
    public boolean isVanillaStructureInRange(int chunkX, int chunkZ, int radius, int structureMask, @NonNull BOPRoughContext1_12 ctx) {
        if (radius < 0 || structureMask == 0) {
            return false;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_VILLAGE) != 0 && this.useVillages
                && this.isNearestGridStructureOnStrip(KIND_VILLAGE, VILLAGE_SPACING, chunkX, chunkZ, radius, ctx)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_TEMPLE) != 0 && this.useTemples
                && this.isNearestGridStructureOnStrip(KIND_DESERT_PYRAMID, SCATTERED_SPACING, chunkX, chunkZ, radius, ctx)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_MONUMENT) != 0 && this.useMonuments
                && this.isNearestGridStructureOnStrip(KIND_OCEAN_MONUMENT, MONUMENT_SPACING, chunkX, chunkZ, radius, ctx)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_MANSION) != 0 && this.useMansions
                && this.isNearestGridStructureOnStrip(KIND_WOODLAND_MANSION, MANSION_SPACING, chunkX, chunkZ, radius, ctx)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_MINESHAFT) != 0 && this.useMineshafts) {
            //Exact spiral order of MapGenMineshaft.getNearestStructurePos; stops at the FIRST matching mineshaft chunk
            for (int r = 0; r <= 64; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    boolean edgeX = dx == -r || dx == r;
                    for (int dz = -r; dz <= r; dz++) {
                        if (!edgeX && dz != -r && dz != r) {
                            continue;
                        }
                        int cx2 = chunkX + dx;
                        int cz2 = chunkZ + dz;
                        this.scratchRand.setSeed((long) (cx2 ^ cz2) ^ this.worldSeed);
                        this.scratchRand.nextInt();
                        if (this.scratchRand.nextDouble() < 0.004d
                                && this.scratchRand.nextInt(80) < max(abs(cx2), abs(cz2))) {
                            return abs((cx2 - chunkX) << 4) <= radius || abs((cz2 - chunkZ) << 4) <= radius;
                        }
                    }
                }
            }
        }
        return false;
    }

    private boolean isNearestGridStructureOnStrip(int gridKind, int spacing, int chunkX, int chunkZ, int radiusBlocks, BOPRoughContext1_12 ctx) {
        int baseRX = Math.floorDiv(chunkX, spacing);
        int baseRZ = Math.floorDiv(chunkZ, spacing);
        for (int ring = 0; ring <= 6; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                boolean edgeX = dx == -ring || dx == ring;
                for (int dz = -ring; dz <= ring; dz++) {
                    if (!edgeX && dz != -ring && dz != ring) {
                        continue;
                    }
                    int rx = baseRX + dx;
                    int rz = baseRZ + dz;
                    int cx;
                    int cz;
                    if (gridKind == KIND_VILLAGE) {
                        this.setRegionSeed(rx, rz, VILLAGE_SALT);
                        cx = rx * VILLAGE_SPACING + this.scratchRand.nextInt(VILLAGE_RANGE);
                        cz = rz * VILLAGE_SPACING + this.scratchRand.nextInt(VILLAGE_RANGE);
                    } else if (gridKind == KIND_DESERT_PYRAMID) {
                        this.setRegionSeed(rx, rz, SCATTERED_SALT);
                        cx = rx * SCATTERED_SPACING + this.scratchRand.nextInt(SCATTERED_RANGE);
                        cz = rz * SCATTERED_SPACING + this.scratchRand.nextInt(SCATTERED_RANGE);
                    } else if (gridKind == KIND_OCEAN_MONUMENT) {
                        this.setRegionSeed(rx, rz, MONUMENT_SALT);
                        cx = rx * MONUMENT_SPACING + (this.scratchRand.nextInt(MONUMENT_RANGE) + this.scratchRand.nextInt(MONUMENT_RANGE)) / 2;
                        cz = rz * MONUMENT_SPACING + (this.scratchRand.nextInt(MONUMENT_RANGE) + this.scratchRand.nextInt(MONUMENT_RANGE)) / 2;
                    } else {
                        this.setRegionSeed(rx, rz, MANSION_SALT);
                        cx = rx * MANSION_SPACING + (this.scratchRand.nextInt(MANSION_RANGE) + this.scratchRand.nextInt(MANSION_RANGE)) / 2;
                        cz = rz * MANSION_SPACING + (this.scratchRand.nextInt(MANSION_RANGE) + this.scratchRand.nextInt(MANSION_RANGE)) / 2;
                    }
                    int ax = (cx << 4) + 8;
                    int az = (cz << 4) + 8;
                    boolean viable;
                    if (gridKind == KIND_VILLAGE) {
                        viable = this.snapshot.isVillageBiome(ctx.sampleGenBiome(ax, az));
                    } else if (gridKind == KIND_DESERT_PYRAMID) {
                        viable = this.snapshot.scatteredKind(ctx.sampleExactBiome(ax, az)) != SCATTERED_NONE;
                    } else if (gridKind == KIND_OCEAN_MONUMENT) {
                        viable = this.areGenBiomesViable(ctx, ax, az, 16, true, false, false)
                                && this.areGenBiomesViable(ctx, ax, az, 29, false, true, false);
                    } else {
                        viable = this.areGenBiomesViable(ctx, ax, az, 32, false, false, true);
                    }
                    if (viable) {
                        return abs((cx - chunkX) << 4) <= radiusBlocks || abs((cz - chunkZ) << 4) <= radiusBlocks;
                    }
                }
            }
        }
        return false;
    }

    // ==================== STRUCTURE BUILDERS ====================

    private StructureInstance buildVillage(int cx, int cz, int biomeId, BOPRoughContext1_12 ctx) {
        int wellX = (cx << 4) + 2;
        int wellZ = (cz << 4) + 2;
        double wellSurf = ctx.sampleExactSurfaceY(wellX + 3, wellZ + 3);
        if (wellSurf < this.seaLevel + 0.5d) {
            return StructureInstance.NONE;
        }

        BOPWorldSnapshot1_12 snap = this.snapshot;
        int idxB = snap.hasVillagePalette(biomeId) ? biomeId : snap.defaultVanillaBiomeId;
        final int wallState = snap.villageWallState[idxB];
        final int roofState = snap.villageRoofState[idxB];
        final int trimState = snap.villageTrimState[idxB];
        final int foundationState = snap.villageFoundationState[idxB];
        final int roadState = snap.villageRoadState[idxB];
        final boolean flatRoof = snap.villageFlatRoof[idxB];

        Random r = new Random(this.worldSeed ^ ((long) cx * 341873128712L) ^ ((long) cz * 132897987541L) ^ 0x56494C4CL);
        List<VillageBox> boxes = new ArrayList<>(16);

        int wellY = (int) Math.floor(wellSurf);
        boxes.add(new VillageBox(wellX, wellZ, wellX + 5, wellZ + 5, wellY, 5, foundationState, roofState, trimState, foundationState, false, true, false));

        int roadNegX = 28 + r.nextInt(22);
        int roadPosX = 28 + r.nextInt(22);
        int roadNegZ = 28 + r.nextInt(22);
        int roadPosZ = 28 + r.nextInt(22);

        boxes.add(new VillageBox(wellX - roadNegX, wellZ + 1, wellX + 5 + roadPosX, wellZ + 4, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));
        boxes.add(new VillageBox(wellX + 1, wellZ - roadNegZ, wellX + 4, wellZ + 5 + roadPosZ, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));
        boxes.add(new VillageBox(wellX - 20, wellZ - 22, wellX - 17, wellZ + 26, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));
        boxes.add(new VillageBox(wellX + 20, wellZ - 22, wellX + 23, wellZ + 26, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));

        boolean placedChurch = false;
        int[][] slots = {
                {wellX - 14, wellZ - 9, 7, 7},
                {wellX + 10, wellZ - 9, 7, 7},
                {wellX - 14, wellZ + 7, 7, 7},
                {wellX + 10, wellZ + 7, 7, 7},
                {wellX - 30, wellZ - 9, 7, 6},
                {wellX + 26, wellZ - 9, 7, 6},
                {wellX - 30, wellZ + 7, 7, 6},
                {wellX + 26, wellZ + 7, 7, 6},
                {wellX - 42, wellZ - 8, 6, 6},
                {wellX + 38, wellZ - 8, 6, 6},
                {wellX - 42, wellZ + 7, 6, 6},
                {wellX + 38, wellZ + 7, 6, 6},
                {wellX - 9, wellZ - 16, 7, 7},
                {wellX + 7, wellZ - 16, 7, 7},
                {wellX - 9, wellZ + 12, 7, 7},
                {wellX + 7, wellZ + 12, 7, 7},
                {wellX - 9, wellZ - 28, 7, 7},
                {wellX + 7, wellZ - 28, 7, 7},
                {wellX - 9, wellZ + 24, 7, 7},
                {wellX + 7, wellZ + 24, 7, 7},
                {wellX - 8, wellZ - 40, 6, 6},
                {wellX + 7, wellZ + 36, 6, 6},
                {wellX - 28, wellZ - 22, 7, 7},
                {wellX - 28, wellZ + 18, 7, 7},
                {wellX + 25, wellZ - 22, 7, 7},
                {wellX + 25, wellZ + 18, 7, 7}
        };

        int placedHouses = 0;
        for (int i = 0; i < slots.length; i++) {
            if (r.nextFloat() > 0.78f) {
                continue;
            }
            int bx0 = slots[i][0] + r.nextInt(3) - 1;
            int bz0 = slots[i][1] + r.nextInt(3) - 1;
            int w = slots[i][2];
            int d = slots[i][3];

            int midX = bx0 + (w >> 1);
            int midZ = bz0 + (d >> 1);
            double surf = ctx.sampleExactSurfaceY(midX, midZ);
            if (surf < this.seaLevel - 2.0d || abs(surf - wellSurf) > 18.0d) {
                continue;
            }

            int by = max(this.seaLevel, (int) Math.floor(surf));
            if (!placedChurch && placedHouses >= 1) {
                boxes.add(new VillageBox(bx0, bz0, bx0 + 5, bz0 + 7, by, 11, foundationState, foundationState, trimState, foundationState, true, false, false));
                placedChurch = true;
            } else if (r.nextFloat() < 0.24f) {
                boxes.add(new VillageBox(bx0, bz0, bx0 + w, bz0 + d, by, 2, this.vStates.hayBlock, this.vStates.hayBlock, trimState, foundationState, true, false, false));
            } else {
                int h = 5 + r.nextInt(3);
                boxes.add(new VillageBox(bx0, bz0, bx0 + w, bz0 + d, by, h, wallState, roofState, trimState, foundationState, flatRoof, false, false));
            }
            placedHouses++;
        }

        if (placedHouses < 2) {
            return StructureInstance.NONE;
        }

        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxZ = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int i = 0; i < boxes.size(); i++) {
            VillageBox b = boxes.get(i);
            minX = min(minX, b.x0);
            maxX = max(maxX, b.x1);
            minZ = min(minZ, b.z0);
            maxZ = max(maxZ, b.z1);
            minY = min(minY, b.baseY - 10);
            maxY = max(maxY, b.baseY + b.height + 4);
        }

        StructureInstance inst = new StructureInstance(KIND_VILLAGE, minX, maxX, minY, maxY, minZ, maxZ, wellY, 3);
        inst.villageBoxes = boxes.toArray(new VillageBox[0]);
        return inst;
    }

    private StructureInstance buildDesertPyramid(int cx, int cz) {
        int x0 = cx << 4;
        int z0 = cz << 4;
        int baseY = 64;
        return new StructureInstance(KIND_DESERT_PYRAMID, x0, x0 + 20, baseY - 8, baseY + 15, z0, z0 + 20, baseY, 3);
    }

    private StructureInstance buildJungleTemple(int cx, int cz, BOPRoughContext1_12 ctx) {
        int x0 = cx << 4;
        int z0 = cz << 4;
        double surf = ctx.sampleExactSurfaceY(x0 + 6, z0 + 7);
        int baseY = max(this.seaLevel, (int) Math.floor(surf));
        return new StructureInstance(KIND_JUNGLE_TEMPLE, x0, x0 + 11, baseY - 6, baseY + 10, z0, z0 + 14, baseY, 2);
    }

    private StructureInstance buildWitchHut(int cx, int cz, BOPRoughContext1_12 ctx) {
        int x0 = cx << 4;
        int z0 = cz << 4;
        double surf = ctx.sampleExactSurfaceY(x0 + 3, z0 + 4);
        int baseY = max(this.seaLevel + 1, (int) Math.floor(surf) + 1);
        return new StructureInstance(KIND_WITCH_HUT, x0 - 1, x0 + 7, baseY - 6, baseY + 7, z0 - 1, z0 + 9, baseY, 2);
    }

    private StructureInstance buildIgloo(int cx, int cz, BOPRoughContext1_12 ctx) {
        int x0 = cx << 4;
        int z0 = cz << 4;
        double surf = ctx.sampleExactSurfaceY(x0 + 3, z0 + 4);
        int baseY = max(this.seaLevel, (int) Math.floor(surf) - 1);
        return new StructureInstance(KIND_IGLOO, x0, x0 + 7, baseY - 3, baseY + 5, z0, z0 + 8, baseY, 2);
    }

    private StructureInstance buildOceanMonument(int cx, int cz) {
        int x0 = (cx << 4) + 8 - 29;
        int z0 = (cz << 4) + 8 - 29;
        int baseY = 39;
        return new StructureInstance(KIND_OCEAN_MONUMENT, x0, x0 + 57, baseY - 12, baseY + 23, z0, z0 + 57, baseY, 4);
    }

    private StructureInstance buildWoodlandMansion(int cx, int cz, BOPRoughContext1_12 ctx) {
        int centerX = (cx << 4) + 8;
        int centerZ = (cz << 4) + 8;
        double h0 = ctx.sampleExactSurfaceY(centerX, centerZ);
        double h1 = ctx.sampleExactSurfaceY(centerX + 5, centerZ);
        double h2 = ctx.sampleExactSurfaceY(centerX, centerZ + 5);
        double h3 = ctx.sampleExactSurfaceY(centerX + 5, centerZ + 5);
        int minGround = (int) Math.floor(min(min(h0, h1), min(h2, h3)));
        if (minGround < 60) {
            return StructureInstance.NONE;
        }
        int baseY = minGround + 1;
        return new StructureInstance(KIND_WOODLAND_MANSION, centerX - 32, centerX + 32, baseY - 16, baseY + 28, centerZ - 36, centerZ + 36, baseY, 4);
    }

    // ==================== VOXELIZATION INTO DENSITY GRID ====================

    public void applyStructures(
            @NonNull double[] densityMap,
            @NonNull int[] stateOverride,
            @NonNull double[] surfaceYGrid,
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

        for (int sIdx = 0, n = this.renderActive.size(); sIdx < n; sIdx++) {
            StructureInstance s = this.renderActive.get(sIdx);
            if (tileMaxY < s.minY || baseY > s.maxY) {
                continue;
            }

            switch (s.kind) {
                case KIND_VILLAGE:
                    this.rasterizeVillage(s, densityMap, stateOverride, surfaceYGrid, baseX, baseY, baseZ, level, step, size);
                    break;
                case KIND_DESERT_PYRAMID:
                    this.rasterizeDesertPyramid(s, densityMap, stateOverride, baseX, baseY, baseZ, level, size);
                    break;
                case KIND_JUNGLE_TEMPLE:
                    this.rasterizeJungleTemple(s, densityMap, stateOverride, baseX, baseY, baseZ, level, size);
                    break;
                case KIND_WITCH_HUT:
                    this.rasterizeWitchHut(s, densityMap, stateOverride, baseX, baseY, baseZ, level, size);
                    break;
                case KIND_IGLOO:
                    this.rasterizeIgloo(s, densityMap, stateOverride, baseX, baseY, baseZ, level, size);
                    break;
                case KIND_OCEAN_MONUMENT:
                    this.rasterizeOceanMonument(s, densityMap, stateOverride, baseX, baseY, baseZ, level, size, solidD);
                    break;
                case KIND_WOODLAND_MANSION:
                    this.rasterizeWoodlandMansion(s, densityMap, stateOverride, baseX, baseY, baseZ, level, size, solidD);
                    break;
            }
        }
    }

    private void rasterizeVillage(
            StructureInstance s, double[] densityMap, int[] stateOverride, double[] surfaceYGrid,
            int baseX, int baseY, int baseZ, int level, int step, int size) {
        VillageBox[] boxes = s.villageBoxes;
        if (boxes == null) {
            return;
        }
        int pad = max(1, step >> 1);
        for (int bi = 0; bi < boxes.length; bi++) {
            VillageBox b = boxes[bi];
            int dxMin = max(0, (b.x0 - pad - baseX) >> level);
            int dxMax = min(size - 1, (b.x1 + pad - baseX) >> level);
            int dzMin = max(0, (b.z0 - pad - baseZ) >> level);
            int dzMax = min(size - 1, (b.z1 + pad - baseZ) >> level);
            if (dxMin > dxMax || dzMin > dzMax) {
                continue;
            }

            if (b.isRoad) {
                for (int dx = dxMin; dx <= dxMax; dx++) {
                    int wx = baseX + (dx << level);
                    if (wx < b.x0 || wx > b.x1) {
                        continue;
                    }
                    for (int dz = dzMin; dz <= dzMax; dz++) {
                        int wz = baseZ + (dz << level);
                        if (wz < b.z0 || wz > b.z1) {
                            continue;
                        }
                        double surf = surfaceYGrid[dx * size + dz];
                        if (surf < this.seaLevel + 0.5d) {
                            continue;
                        }
                        int sy = (int) Math.floor(surf);
                        int dyMin = max(0, (sy - step - baseY) >> level);
                        int dyMax = min(size - 1, (sy + 1 - baseY) >> level);
                        for (int dy = dyMin; dy <= dyMax; dy++) {
                            int idx = (dx * size + dy) * size + dz;
                            if (densityMap[idx] > 0.0d && stateOverride[idx] == 0) {
                                stateOverride[idx] = b.wallState;
                            }
                        }
                    }
                }
                continue;
            }

            int roofExtra = b.flatRoof ? 0 : (min(b.x1 - b.x0, b.z1 - b.z0) >> 1) + 1;
            int dyMin = max(0, (b.baseY - 8 - baseY) >> level);
            int dyMax = min(size - 1, (b.baseY + b.height + roofExtra + pad - baseY) >> level);
            if (dyMin > dyMax) {
                continue;
            }

            double cx = 0.5d * (b.x0 + b.x1);
            double cz = 0.5d * (b.z0 + b.z1);
            double halfW = 0.5d * (b.x1 - b.x0) + 0.5d;
            double halfD = 0.5d * (b.z1 - b.z0) + 0.5d;

            for (int dx = dxMin; dx <= dxMax; dx++) {
                int wx = baseX + (dx << level);
                double adx = abs(wx - cx);
                if (adx > halfW + pad) {
                    continue;
                }
                for (int dz = dzMin; dz <= dzMax; dz++) {
                    int wz = baseZ + (dz << level);
                    double adz = abs(wz - cz);
                    if (adz > halfD + pad) {
                        continue;
                    }
                    double surf = surfaceYGrid[dx * size + dz];
                    boolean isCorner = adx >= halfW - 1.2d && adz >= halfD - 1.2d;

                    for (int dy = dyMin; dy <= dyMax; dy++) {
                        int wy = baseY + (dy << level);
                        int relY = wy - b.baseY;
                        int idx = (dx * size + dy) * size + dz;

                        if (relY < 0) {
                            if (wy < surf - 2.0d && densityMap[idx] > 0.0d) {
                                continue;
                            }
                            if (adx <= halfW && adz <= halfD) {
                                densityMap[idx] = max(densityMap[idx], 1.0d);
                                stateOverride[idx] = b.foundationState;
                            }
                            continue;
                        }

                        if (relY < b.height) {
                            if (adx <= halfW && adz <= halfD) {
                                densityMap[idx] = max(densityMap[idx], 1.0d);
                                if (relY == 0) {
                                    stateOverride[idx] = b.foundationState;
                                } else if (isCorner && !b.isWell) {
                                    stateOverride[idx] = b.trimState;
                                } else {
                                    stateOverride[idx] = b.wallState;
                                }
                            }
                        } else if (!b.flatRoof) {
                            int roofY = relY - b.height;
                            double inset = roofY;
                            boolean inRoof = (halfW <= halfD)
                                    ? (adx <= halfW + 0.5d - inset && adz <= halfD + 0.5d)
                                    : (adz <= halfD + 0.5d - inset && adx <= halfW + 0.5d);
                            if (inRoof) {
                                densityMap[idx] = max(densityMap[idx], 1.0d);
                                stateOverride[idx] = b.roofState;
                            }
                        }
                    }
                }
            }
        }
    }

    private void rasterizeDesertPyramid(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int size) {
        int x0 = s.minX;
        int z0 = s.minZ;
        int y0 = s.baseY;

        int dxMin = max(0, (x0 - baseX) >> level);
        int dxMax = min(size - 1, (s.maxX - baseX) >> level);
        int dyMin = max(0, (s.minY - baseY) >> level);
        int dyMax = min(size - 1, (s.maxY - baseY) >> level);
        int dzMin = max(0, (z0 - baseZ) >> level);
        int dzMax = min(size - 1, (s.maxZ - baseZ) >> level);

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int lx = (baseX + (dx << level)) - x0;
            if (lx < 0 || lx > 20) {
                continue;
            }
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int lz = (baseZ + (dz << level)) - z0;
                if (lz < 0 || lz > 20) {
                    continue;
                }
                boolean inTower = (lz <= 4) && (lx <= 4 || lx >= 16);
                int pyrInset = min(min(lx, 20 - lx), min(lz, 20 - lz));

                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int ly = (baseY + (dy << level)) - y0;
                    int idx = (dx * size + dy) * size + dz;

                    if (ly < 0) {
                        if (densityMap[idx] <= 0.0d) {
                            densityMap[idx] = 1.0d;
                            stateOverride[idx] = this.vStates.sandstone;
                        }
                    } else if (inTower && ly <= 10) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        boolean accent = (ly == 4 || ly == 7) && (lx == 2 || lx == 18 || lz == 0);
                        stateOverride[idx] = accent ? this.vStates.orangeTerracotta
                                : (ly == 10 ? this.vStates.smoothSandstone : this.vStates.sandstone);
                    } else if (ly <= 10 && ly <= pyrInset) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        stateOverride[idx] = (ly == 10 || ly == pyrInset) ? this.vStates.smoothSandstone : this.vStates.sandstone;
                    }
                }
            }
        }
    }

    private void rasterizeJungleTemple(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int size) {
        int x0 = s.minX;
        int z0 = s.minZ;
        int y0 = s.baseY;

        int dxMin = max(0, (x0 - baseX) >> level);
        int dxMax = min(size - 1, (s.maxX - baseX) >> level);
        int dyMin = max(0, (s.minY - baseY) >> level);
        int dyMax = min(size - 1, (s.maxY - baseY) >> level);
        int dzMin = max(0, (z0 - baseZ) >> level);
        int dzMax = min(size - 1, (s.maxZ - baseZ) >> level);

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int lx = (baseX + (dx << level)) - x0;
            if (lx < 0 || lx > 11) {
                continue;
            }
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int lz = (baseZ + (dz << level)) - z0;
                if (lz < 0 || lz > 14) {
                    continue;
                }
                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int ly = (baseY + (dy << level)) - y0;
                    int idx = (dx * size + dy) * size + dz;
                    boolean solid = (ly < 0 && densityMap[idx] <= 0.0d)
                            || (ly >= 0 && ly <= 5)
                            || (ly >= 6 && ly <= 9 && lx >= 2 && lx <= 9 && lz >= 2 && lz <= 12);
                    if (solid) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        int hash = (lx * 31 + ly * 17 + lz * 13) & 3;
                        stateOverride[idx] = (hash == 0) ? this.vStates.cobblestone : this.vStates.mossyCobblestone;
                    }
                }
            }
        }
    }

    private void rasterizeWitchHut(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int size) {
        int x0 = s.minX + 1;
        int z0 = s.minZ + 1;
        int y0 = s.baseY;

        int dxMin = max(0, (s.minX - baseX) >> level);
        int dxMax = min(size - 1, (s.maxX - baseX) >> level);
        int dyMin = max(0, (s.minY - baseY) >> level);
        int dyMax = min(size - 1, (s.maxY - baseY) >> level);
        int dzMin = max(0, (s.minZ - baseZ) >> level);
        int dzMax = min(size - 1, (s.maxZ - baseZ) >> level);

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int lx = (baseX + (dx << level)) - x0;
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int lz = (baseZ + (dz << level)) - z0;
                boolean stilt;
                if (level == 0) {
                    stilt = (lx == 1 || lx == 5) && (lz == 1 || lz == 7);
                } else if (level == 1) {
                    stilt = (lx == 2 || lx == 4) && (lz == 2 || lz == 6);
                } else {
                    stilt = lx >= 0 && lx <= 6 && lz >= 0 && lz <= 8;
                }

                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int ly = (baseY + (dy << level)) - y0;
                    int idx = (dx * size + dy) * size + dz;

                    if (ly < 0) {
                        if (stilt && densityMap[idx] <= 0.0d) {
                            densityMap[idx] = 1.0d;
                            stateOverride[idx] = this.vStates.oakLog;
                        }
                    } else if (ly <= 3 && lx >= 0 && lx <= 6 && lz >= 0 && lz <= 8) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        stateOverride[idx] = this.vStates.sprucePlanks;
                    } else if (ly >= 4 && ly <= 6 && lx >= -1 && lx <= 7 && lz >= -1 && lz <= 9) {
                        int inset = ly - 4;
                        if (lx >= -1 + inset && lx <= 7 - inset) {
                            densityMap[idx] = max(densityMap[idx], 1.0d);
                            stateOverride[idx] = this.vStates.spruceLog;
                        }
                    }
                }
            }
        }
    }

    private void rasterizeIgloo(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int size) {
        double cx = s.minX + 3.5d;
        double cz = s.minZ + 3.5d;
        int y0 = s.baseY;

        int dxMin = max(0, (s.minX - baseX) >> level);
        int dxMax = min(size - 1, (s.maxX - baseX) >> level);
        int dyMin = max(0, (s.minY - baseY) >> level);
        int dyMax = min(size - 1, (s.maxY - baseY) >> level);
        int dzMin = max(0, (s.minZ - baseZ) >> level);
        int dzMax = min(size - 1, (s.maxZ - baseZ) >> level);

        for (int dx = dxMin; dx <= dxMax; dx++) {
            double rx = (baseX + (dx << level)) - cx;
            for (int dz = dzMin; dz <= dzMax; dz++) {
                double rz = (baseZ + (dz << level)) - cz;
                double distSq = rx * rx + rz * rz;
                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int ly = (baseY + (dy << level)) - y0;
                    int idx = (dx * size + dy) * size + dz;
                    if (ly < 0) {
                        if (distSq <= 12.25d && densityMap[idx] <= 0.0d) {
                            densityMap[idx] = 1.0d;
                            stateOverride[idx] = this.vStates.snowBlock;
                        }
                    } else if (ly <= 4) {
                        double maxR = 3.6d - ly * 0.65d;
                        boolean inDome = distSq <= maxR * maxR;
                        boolean inTunnel = ly <= 2 && abs(rx) <= 1.5d && rz >= 2.0d && rz <= 4.5d;
                        if (inDome || inTunnel) {
                            densityMap[idx] = max(densityMap[idx], 1.0d);
                            stateOverride[idx] = this.vStates.snowBlock;
                        }
                    }
                }
            }
        }
    }

    private void rasterizeOceanMonument(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int size, double solidD) {
        int x0 = s.minX;
        int z0 = s.minZ;
        int y0 = s.baseY;

        int dxMin = max(0, (x0 - baseX) >> level);
        int dxMax = min(size - 1, (s.maxX - baseX) >> level);
        int dyMin = max(0, (s.minY - baseY) >> level);
        int dyMax = min(size - 1, (s.maxY - baseY) >> level);
        int dzMin = max(0, (z0 - baseZ) >> level);
        int dzMax = min(size - 1, (s.maxZ - baseZ) >> level);
        int penthouseMinY = level >= 3 ? 17 : 18;

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int lx = (baseX + (dx << level)) - x0;
            if (lx < 0 || lx > 57) {
                continue;
            }
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int lz = (baseZ + (dz << level)) - z0;
                if (lz < 0 || lz > 57) {
                    continue;
                }
                int edgeDist = min(min(lx, 57 - lx), min(lz, 57 - lz));
                boolean inWing = (lz <= 20) && (lx <= 18 || lx >= 39);
                boolean inPenthouse = lx >= 22 && lx <= 35 && lz >= 22 && lz <= 35;

                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int ly = (baseY + (dy << level)) - y0;
                    int idx = (dx * size + dy) * size + dz;

                    if (ly < 0) {
                        if (densityMap[idx] <= 0.0d && (level >= 3 || ((lx & 7) <= 2 && (lz & 7) <= 2))) {
                            densityMap[idx] = solidD;
                            stateOverride[idx] = this.vStates.prismarine;
                        }
                    } else if (inPenthouse && ly >= penthouseMinY && ly <= 22) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        boolean lantern = (ly == 21 || (level >= 3 && ly == 17))
                                && (lx == 28 || lx == 29 || lz == 28 || lz == 29 || (level >= 3 && lx >= 24 && lx <= 33 && lz >= 24 && lz <= 33));
                        stateOverride[idx] = lantern ? this.vStates.seaLantern
                                : (ly == 22 ? this.vStates.darkPrismarine : this.vStates.prismarineBricks);
                    } else if (ly <= 18 && edgeDist >= ly) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        if ((ly == 18 || (level > 0 && ly == 17)) && (lx == 22 || lx == 35 || lz == 22 || lz == 35)) {
                            stateOverride[idx] = this.vStates.seaLantern;
                        } else if (edgeDist == ly) {
                            stateOverride[idx] = ((ly & 3) == 0) ? this.vStates.darkPrismarine : this.vStates.prismarineBricks;
                        } else {
                            stateOverride[idx] = this.vStates.prismarine;
                        }
                    } else if (inWing && ly <= 10) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = (ly == 10) ? this.vStates.darkPrismarine : this.vStates.prismarineBricks;
                    }
                }
            }
        }
    }

    private void rasterizeWoodlandMansion(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int size, double solidD) {
        int cx = (s.minX + s.maxX) >> 1;
        int cz = (s.minZ + s.maxZ) >> 1;
        int y0 = s.baseY;

        int dxMin = max(0, (s.minX - baseX) >> level);
        int dxMax = min(size - 1, (s.maxX - baseX) >> level);
        int dyMin = max(0, (s.minY - baseY) >> level);
        int dyMax = min(size - 1, (s.maxY - baseY) >> level);
        int dzMin = max(0, (s.minZ - baseZ) >> level);
        int dzMax = min(size - 1, (s.maxZ - baseZ) >> level);

        for (int dx = dxMin; dx <= dxMax; dx++) {
            int wx = baseX + (dx << level);
            int adx = abs(wx - cx);
            if (adx > 32) {
                continue;
            }
            for (int dz = dzMin; dz <= dzMax; dz++) {
                int wz = baseZ + (dz << level);
                int adz = abs(wz - cz);
                if (adz > 36) {
                    continue;
                }
                boolean pillar = (adx >= 29 && ((adz & 7) <= 1)) || (adz >= 33 && ((adx & 7) <= 1));

                for (int dy = dyMin; dy <= dyMax; dy++) {
                    int wy = baseY + (dy << level);
                    int ly = wy - y0;
                    int idx = (dx * size + dy) * size + dz;

                    if (ly < 0) {
                        if (adx <= 30 && adz <= 34 && densityMap[idx] <= 0.0d) {
                            densityMap[idx] = solidD;
                            stateOverride[idx] = this.vStates.cobblestone;
                        }
                    } else if (ly <= 7 && adx <= 30 && adz <= 34) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = (ly <= 3) ? this.vStates.cobblestone
                                : (pillar ? this.vStates.darkOakLog : this.vStates.darkOakPlanks);
                    } else if (ly >= 8 && ly <= 15 && adx <= 31 && adz <= 35) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        boolean windowBand = (ly == 11 || ly == 12) && ((adx >= 30 && (adz & 7) == 4) || (adz >= 34 && (adx & 7) == 4));
                        stateOverride[idx] = pillar ? this.vStates.darkOakLog
                                : (windowBand ? this.vStates.whiteWool : this.vStates.darkOakPlanks);
                    } else if (ly >= 16 && ly <= 22) {
                        int roofInset = (ly - 16) * 2;
                        boolean inMainRoof = adx <= 32 - roofInset && adz <= 36 - roofInset;
                        boolean inThirdFloor = adx <= 16 && adz <= 26 && ly <= 22;
                        if (inThirdFloor) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = (ly >= 21) ? this.vStates.darkOakLog : this.vStates.darkOakPlanks;
                        } else if (inMainRoof) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = this.vStates.darkOakLog;
                        }
                    } else if (ly >= 23 && ly <= 27) {
                        int roofInset = (ly - 22) * 3;
                        if (adx <= 18 - roofInset && adz <= 28 - roofInset) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = this.vStates.darkOakLog;
                        }
                    }
                }
            }
        }
    }

    // ==================== DATA HOLDERS ====================

    private static final class VillageBox {
        final int x0, z0, x1, z1;
        final int baseY, height;
        final int wallState, roofState, trimState, foundationState;
        final boolean flatRoof, isWell, isRoad;

        VillageBox(int x0, int z0, int x1, int z1, int baseY, int height,
                   int wallState, int roofState, int trimState, int foundationState,
                   boolean flatRoof, boolean isWell, boolean isRoad) {
            this.x0 = x0;
            this.z0 = z0;
            this.x1 = x1;
            this.z1 = z1;
            this.baseY = baseY;
            this.height = height;
            this.wallState = wallState;
            this.roofState = roofState;
            this.trimState = trimState;
            this.foundationState = foundationState;
            this.flatRoof = flatRoof;
            this.isWell = isWell;
            this.isRoad = isRoad;
        }
    }

    private static final class StructureInstance {
        static final StructureInstance NONE = new StructureInstance(KIND_NONE, 0, 0, 0, 0, 0, 0, 0, -1);

        final int kind;
        final int minX, maxX, minY, maxY, minZ, maxZ;
        final int baseY;
        final int maxVisibleLevel;
        VillageBox[] villageBoxes;

        StructureInstance(int kind, int minX, int maxX, int minY, int maxY, int minZ, int maxZ, int baseY, int maxVisibleLevel) {
            this.kind = kind;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.maxZ = maxZ;
            this.baseY = baseY;
            this.maxVisibleLevel = maxVisibleLevel;
        }
    }
}
