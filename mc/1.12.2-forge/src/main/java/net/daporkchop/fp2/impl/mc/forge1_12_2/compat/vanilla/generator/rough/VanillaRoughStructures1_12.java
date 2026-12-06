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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough;

import lombok.NonNull;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRTerrainAccess1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.biome.IBiomeProvider;
import net.minecraft.init.Biomes;
import net.minecraft.world.biome.Biome;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.lang.Math.*;
import static net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.VanillaTerrainGenConstants1_12.*;

/**
 * Predicts vanilla 1.12.2 Overworld surface/visible structures from {@code worldSeed} and {@link IBiomeProvider}
 * and voxelizes approximate silhouettes into the rough dual-contouring density grid.
 * <p>
 * Not thread-safe (owned by a thread-local {@link VanillaRoughContext1_12}).
 */
public final class VanillaRoughStructures1_12 {
    //Structure kinds
    private static final int KIND_NONE = 0;
    private static final int KIND_VILLAGE = 1;
    private static final int KIND_DESERT_PYRAMID = 2;
    private static final int KIND_JUNGLE_TEMPLE = 3;
    private static final int KIND_WITCH_HUT = 4;
    private static final int KIND_IGLOO = 5;
    private static final int KIND_WOODLAND_MANSION = 6;
    private static final int KIND_OCEAN_MONUMENT = 7;

    //Vanilla 1.12.2 structure grid constants (verified against decompiled MapGen* classes)
    private static final int VILLAGE_SPACING = 32;
    private static final int VILLAGE_RANGE = 24; //32 - 8
    private static final int VILLAGE_SALT = 10387312;

    private static final int SCATTERED_SPACING = 32;
    private static final int SCATTERED_RANGE = 24; //32 - 8
    private static final int SCATTERED_SALT = 14357617;

    private static final int MONUMENT_SPACING = 32;
    private static final int MONUMENT_RANGE = 27; //32 - 5
    private static final int MONUMENT_SALT = 10387313;

    private static final int MANSION_SPACING = 80;
    private static final int MANSION_RANGE = 60; //80 - 20
    private static final int MANSION_SALT = 10387319;

    //Max structure footprint radius in blocks (used to expand region search bounds)
    private static final int VILLAGE_MAX_RADIUS = 64;
    private static final int SCATTERED_MAX_RADIUS = 24;
    private static final int MONUMENT_MAX_RADIUS = 32;
    private static final int MANSION_MAX_RADIUS = 44;

    //Padding beyond tile bounds when collecting structures so excludesTrees() agrees across adjacent tiles
    //  (VanillaRoughTrees1_12.MAX_CROWN_RADIUS = 7, plus TREE_EXCLUSION_PAD = 2)
    private static final int TREE_EXCLUSION_PAD = 2;
    private static final int EXCLUSION_SEARCH_PAD = 9;

    //Region lookup cache (direct-mapped per-context cache, power of two)
    private static final int CACHE_SLOTS = 128;
    private static final int CACHE_MASK = CACHE_SLOTS - 1;

    private final long worldSeed;
    private final int seaLevel;
    private final boolean useVillages;
    private final boolean useTemples;
    private final boolean useMonuments;
    private final boolean useMansions;
    private final boolean useMineshafts;
    private final VanillaRoughStates1_12 states;
    private final IBiomeProvider biomeProvider;
    private int exclusionSearchPad = EXCLUSION_SEARCH_PAD;

    public void setMinExclusionSearchPad(int minPad) {
        if (minPad > this.exclusionSearchPad) {
            this.exclusionSearchPad = minPad;
        }
    }

    private final Random scratchRand = new Random();
    private int[] biomeScratch = new int[256];

    //Cached biome ID sets (vanilla biome IDs)
    private final int idPlains;
    private final int idDesert;
    private final int idDesertHills;
    private final int idSavanna;
    private final int idTaiga;
    private final int idColdTaiga;
    private final int idIcePlains;
    private final int idJungle;
    private final int idJungleHills;
    private final int idSwampland;
    private final int idRoofedForest;
    private final int idMutatedRoofedForest;
    private final int idOcean;
    private final int idDeepOcean;
    private final int idRiver;
    private final int idFrozenOcean;
    private final int idFrozenRiver;

    //Per-context region cache
    private final long[] cacheKeys = new long[CACHE_SLOTS];
    private final boolean[] cacheValid = new boolean[CACHE_SLOTS];
    private final StructureInstance[] cacheValues = new StructureInstance[CACHE_SLOTS];

    //Active structures overlapping the currently initialized tile column (including exclusion-zone neighbors)
    private final List<StructureInstance> active = new ArrayList<>(4);
    private final List<StructureInstance> renderActive = new ArrayList<>(4);
    private int activeMinY = Integer.MAX_VALUE;
    private int activeMaxY = Integer.MIN_VALUE;
    private boolean renderHasSeaLanterns;

    public VanillaRoughStructures1_12(
            long worldSeed,
            int seaLevel,
            boolean mapFeaturesEnabled,
            boolean useVillages,
            boolean useTemples,
            boolean useMonuments,
            boolean useMansions,
            boolean useMineshafts,
            @NonNull VanillaRoughStates1_12 states,
            @NonNull IBiomeProvider biomeProvider) {
        this.worldSeed = worldSeed;
        this.seaLevel = seaLevel;
        this.useVillages = mapFeaturesEnabled && useVillages;
        this.useTemples = mapFeaturesEnabled && useTemples;
        this.useMonuments = mapFeaturesEnabled && useMonuments;
        this.useMansions = mapFeaturesEnabled && useMansions;
        this.useMineshafts = mapFeaturesEnabled && useMineshafts;
        this.states = states;
        this.biomeProvider = biomeProvider;

        this.idPlains = biomeId(Biomes.PLAINS);
        this.idDesert = biomeId(Biomes.DESERT);
        this.idDesertHills = biomeId(Biomes.DESERT_HILLS);
        this.idSavanna = biomeId(Biomes.SAVANNA);
        this.idTaiga = biomeId(Biomes.TAIGA);
        this.idColdTaiga = biomeId(Biomes.COLD_TAIGA);
        this.idIcePlains = biomeId(Biomes.ICE_PLAINS);
        this.idJungle = biomeId(Biomes.JUNGLE);
        this.idJungleHills = biomeId(Biomes.JUNGLE_HILLS);
        this.idSwampland = biomeId(Biomes.SWAMPLAND);
        this.idRoofedForest = biomeId(Biomes.ROOFED_FOREST);
        this.idMutatedRoofedForest = biomeId(Biomes.MUTATED_ROOFED_FOREST);
        this.idOcean = biomeId(Biomes.OCEAN);
        this.idDeepOcean = biomeId(Biomes.DEEP_OCEAN);
        this.idRiver = biomeId(Biomes.RIVER);
        this.idFrozenOcean = biomeId(Biomes.FROZEN_OCEAN);
        this.idFrozenRiver = biomeId(Biomes.FROZEN_RIVER);
    }

    private static int biomeId(Biome biome) {
        return biome != null ? FastRegistry.getId(biome) : -1;
    }

    public boolean hasActiveStructures() {
        return !this.renderActive.isEmpty();
    }

    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return !this.renderActive.isEmpty() && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

    public boolean hasSeaLanterns() {
        return this.renderHasSeaLanterns;
    }

    /**
     * Returns {@code true} if {@code (wx, wz)} lies inside an active structure's tree-exclusion zone.
     */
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

    /**
     * Collects all structures overlapping {@code [tileMinX, tileMaxX] x [tileMinZ, tileMaxZ]} at the given LOD level.
     */
    public void prepareForTile(int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, @NonNull VanillaRoughContext1_12 ctx) {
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

    private void collectGrid(int gridKind, int spacingChunks, int maxRadius, int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, VanillaRoughContext1_12 ctx) {
        int spacingBlocks = spacingChunks << 4;
        int exclPad = (level <= 2) ? this.exclusionSearchPad : EXCLUSION_SEARCH_PAD;
        int searchRadius = maxRadius + exclPad;
        int minRX = Math.floorDiv(tileMinX - searchRadius, spacingBlocks);
        int maxRX = Math.floorDiv(tileMaxX + searchRadius, spacingBlocks);
        int minRZ = Math.floorDiv(tileMinZ - searchRadius, spacingBlocks);
        int maxRZ = Math.floorDiv(tileMaxZ + searchRadius, spacingBlocks);

        for (int rx = minRX; rx <= maxRX; rx++) {
            for (int rz = minRZ; rz <= maxRZ; rz++) {
                //Fast AABB pre-check using pure math before touching biome provider or cache!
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

                //Only add to renderActive if the structure footprint actually overlaps this tile's XZ bounds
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

    private StructureInstance getOrResolve(int gridKind, int rx, int rz, int cx, int cz, VanillaRoughContext1_12 ctx) {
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

    private StructureInstance resolve(int gridKind, int cx, int cz, VanillaRoughContext1_12 ctx) {
        int anchorX = (cx << 4) + 8;
        int anchorZ = (cz << 4) + 8;

        if (gridKind == KIND_VILLAGE) {
            int centerBiome = this.sampleGenBiome(anchorX, anchorZ);
            if (!this.isVillageBiome(centerBiome)) {
                return StructureInstance.NONE;
            }
            return this.buildVillage(cx, cz, centerBiome, ctx);
        }

        if (gridKind == KIND_DESERT_PYRAMID) {
            //MapGenScatteredFeature checks exact block biome at (cx*16+8, cz*16+8)
            int biome = this.sampleExactBiome(anchorX, anchorZ);
            if (biome == this.idDesert || biome == this.idDesertHills) {
                return this.buildDesertPyramid(cx, cz);
            } else if (biome == this.idJungle || biome == this.idJungleHills) {
                return this.buildJungleTemple(cx, cz, ctx);
            } else if (biome == this.idSwampland) {
                return this.buildWitchHut(cx, cz, ctx);
            } else if (biome == this.idIcePlains || biome == this.idColdTaiga) {
                return this.buildIgloo(cx, cz, ctx);
            }
            return StructureInstance.NONE;
        }

        if (gridKind == KIND_OCEAN_MONUMENT) {
            if (!this.areGenBiomesViable(anchorX, anchorZ, 16, true, false, false)) {
                return StructureInstance.NONE;
            }
            if (!this.areGenBiomesViable(anchorX, anchorZ, 29, false, true, false)) {
                return StructureInstance.NONE;
            }
            return this.buildOceanMonument(cx, cz);
        }

        if (gridKind == KIND_WOODLAND_MANSION) {
            if (!this.areGenBiomesViable(anchorX, anchorZ, 32, false, false, true)) {
                return StructureInstance.NONE;
            }
            return this.buildWoodlandMansion(cx, cz, ctx);
        }

        return StructureInstance.NONE;
    }

    private int sampleGenBiome(int bx, int bz) {
        this.biomeProvider.generateBiomes(bx, bz, GTH_SHIFT, 1, this.biomeScratch);
        return this.biomeScratch[0];
    }

    private int sampleExactBiome(int bx, int bz) {
        this.biomeProvider.generateBiomes(bx, bz, 0, 1, this.biomeScratch);
        return this.biomeScratch[0];
    }

    private boolean areGenBiomesViable(int bx, int bz, int radius, boolean deepOceanOnly, boolean waterBiomes, boolean roofedForest) {
        int x0 = (bx - radius) >> GTH_SHIFT;
        int z0 = (bz - radius) >> GTH_SHIFT;
        int x1 = (bx + radius) >> GTH_SHIFT;
        int z1 = (bz + radius) >> GTH_SHIFT;
        int size = max(x1 - x0 + 1, z1 - z0 + 1);
        int count = size * size;
        if (this.biomeScratch.length < count) {
            this.biomeScratch = new int[count];
        }
        this.biomeProvider.generateBiomes(x0 << GTH_SHIFT, z0 << GTH_SHIFT, GTH_SHIFT, size, this.biomeScratch);
        for (int i = 0; i < count; i++) {
            int b = this.biomeScratch[i];
            if (deepOceanOnly) {
                if (b != this.idDeepOcean) {
                    return false;
                }
            } else if (waterBiomes) {
                if (b != this.idOcean && b != this.idDeepOcean && b != this.idRiver
                        && b != this.idFrozenOcean && b != this.idFrozenRiver) {
                    return false;
                }
            } else if (roofedForest) {
                if (b != this.idRoofedForest && b != this.idMutatedRoofedForest) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean isVillageBiome(int b) {
        return b == this.idPlains || b == this.idDesert || b == this.idSavanna || b == this.idTaiga;
    }

    private boolean isScatteredBiome(int b) {
        return b == this.idDesert || b == this.idDesertHills
                || b == this.idJungle || b == this.idJungleHills
                || b == this.idSwampland
                || b == this.idIcePlains || b == this.idColdTaiga;
    }

    /**
     * Thread-safe check matching CQR's {@code StructureHelper.isStructureInRange} for vanilla Overworld structures.
     */
    public boolean isVanillaStructureInRange(int chunkX, int chunkZ, int radiusChunks, int structureMask) {
        if (radiusChunks < 0 || structureMask == 0) {
            return false;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_VILLAGE) != 0 && this.useVillages
                && this.hasVanillaGridStructureInRange(KIND_VILLAGE, VILLAGE_SPACING, chunkX, chunkZ, radiusChunks)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_TEMPLE) != 0 && this.useTemples
                && this.hasVanillaGridStructureInRange(KIND_DESERT_PYRAMID, SCATTERED_SPACING, chunkX, chunkZ, radiusChunks)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_MONUMENT) != 0 && this.useMonuments
                && this.hasVanillaGridStructureInRange(KIND_OCEAN_MONUMENT, MONUMENT_SPACING, chunkX, chunkZ, radiusChunks)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_MANSION) != 0 && this.useMansions
                && this.hasVanillaGridStructureInRange(KIND_WOODLAND_MANSION, MANSION_SPACING, chunkX, chunkZ, radiusChunks)) {
            return true;
        }
        if ((structureMask & CQRTerrainAccess1_12.STRUCT_MINESHAFT) != 0 && this.useMineshafts) {
            for (int r = 0; r <= radiusChunks; r++) {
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
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private boolean hasVanillaGridStructureInRange(int gridKind, int spacing, int chunkX, int chunkZ, int r) {
        int minRX = Math.floorDiv(chunkX - r, spacing);
        int maxRX = Math.floorDiv(chunkX + r, spacing);
        int minRZ = Math.floorDiv(chunkZ - r, spacing);
        int maxRZ = Math.floorDiv(chunkZ + r, spacing);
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
                if (abs(cx - chunkX) > r || abs(cz - chunkZ) > r) {
                    continue;
                }
                int ax = (cx << 4) + 8;
                int az = (cz << 4) + 8;
                if (gridKind == KIND_VILLAGE) {
                    if (this.isVillageBiome(this.sampleGenBiome(ax, az))) {
                        return true;
                    }
                } else if (gridKind == KIND_DESERT_PYRAMID) {
                    if (this.isScatteredBiome(this.sampleExactBiome(ax, az))) {
                        return true;
                    }
                } else if (gridKind == KIND_OCEAN_MONUMENT) {
                    if (this.areGenBiomesViable(ax, az, 16, true, false, false)
                            && this.areGenBiomesViable(ax, az, 29, false, true, false)) {
                        return true;
                    }
                } else {
                    if (this.areGenBiomesViable(ax, az, 32, false, false, true)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ==================== STRUCTURE BUILDERS ====================

    private StructureInstance buildVillage(int cx, int cz, int biomeId, VanillaRoughContext1_12 ctx) {
        int wellX = (cx << 4) + 2;
        int wellZ = (cz << 4) + 2;
        double wellSurf = ctx.sampleExactSurfaceY(wellX + 3, wellZ + 3);
        if (wellSurf < this.seaLevel + 0.5d) {
            return StructureInstance.NONE;
        }

        //Material palette by biome
        final int wallState;
        final int roofState;
        final int trimState;
        final int foundationState;
        final int roadState;
        final boolean flatRoof;

        if (biomeId == this.idDesert) {
            wallState = this.states.sandstone;
            roofState = this.states.smoothSandstone;
            trimState = this.states.smoothSandstone;
            foundationState = this.states.sandstone;
            roadState = this.states.sandstone;
            flatRoof = true;
        } else if (biomeId == this.idSavanna) {
            wallState = this.states.acaciaPlanks;
            roofState = this.states.acaciaLog;
            trimState = this.states.acaciaLog;
            foundationState = this.states.cobblestone;
            roadState = this.states.grassPath;
            flatRoof = false;
        } else if (biomeId == this.idTaiga) {
            wallState = this.states.sprucePlanks;
            roofState = this.states.spruceLog;
            trimState = this.states.spruceLog;
            foundationState = this.states.cobblestone;
            roadState = this.states.grassPath;
            flatRoof = false;
        } else {
            wallState = this.states.oakPlanks;
            roofState = this.states.oakLog;
            trimState = this.states.oakLog;
            foundationState = this.states.cobblestone;
            roadState = this.states.grassPath;
            flatRoof = false;
        }

        Random r = new Random(this.worldSeed ^ ((long) cx * 341873128712L) ^ ((long) cz * 132897987541L) ^ 0x56494C4CL);
        List<VillageBox> boxes = new ArrayList<>(16);

        int wellY = (int) Math.floor(wellSurf);
        //Central well
        boxes.add(new VillageBox(wellX, wellZ, wellX + 5, wellZ + 5, wellY, 5, foundationState, roofState, trimState, foundationState, false, true, false));

        //Road lengths in 4 cardinal directions
        int roadNegX = 28 + r.nextInt(22);
        int roadPosX = 28 + r.nextInt(22);
        int roadNegZ = 28 + r.nextInt(22);
        int roadPosZ = 28 + r.nextInt(22);

        //Road strips (isRoad = true)
        boxes.add(new VillageBox(wellX - roadNegX, wellZ + 1, wellX + 5 + roadPosX, wellZ + 4, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));
        boxes.add(new VillageBox(wellX + 1, wellZ - roadNegZ, wellX + 4, wellZ + 5 + roadPosZ, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));
        //Cross-streets at +-20 for larger vanilla-like village footprint
        boxes.add(new VillageBox(wellX - 20, wellZ - 22, wellX - 17, wellZ + 26, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));
        boxes.add(new VillageBox(wellX + 20, wellZ - 22, wellX + 23, wellZ + 26, wellY, 0, roadState, roadState, roadState, roadState, false, false, true));

        //Place buildings along main axes and cross-streets
        boolean placedChurch = false;
        int[][] slots = {
                //Along X road (north & south sides)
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
                //Along Z road (west & east sides)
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
                //Along cross-streets (outer corners)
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

            //Allow coastal/dock buildings on shallow water edges just like vanilla villages
            int by = max(this.seaLevel, (int) Math.floor(surf));
            if (!placedChurch && placedHouses >= 1) {
                //Church / tall landmark tower
                boxes.add(new VillageBox(bx0, bz0, bx0 + 5, bz0 + 7, by, 11, foundationState, foundationState, trimState, foundationState, true, false, false));
                placedChurch = true;
            } else if (r.nextFloat() < 0.24f) {
                //Hay / farm plot
                boxes.add(new VillageBox(bx0, bz0, bx0 + w, bz0 + d, by, 2, this.states.hayBlock, this.states.hayBlock, trimState, foundationState, true, false, false));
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
        int baseY = 64; //Vanilla DesertPyramid hardcodes Y=64
        return new StructureInstance(KIND_DESERT_PYRAMID, x0, x0 + 20, baseY - 8, baseY + 15, z0, z0 + 20, baseY, 3);
    }

    private StructureInstance buildJungleTemple(int cx, int cz, VanillaRoughContext1_12 ctx) {
        int x0 = cx << 4;
        int z0 = cz << 4;
        double surf = ctx.sampleExactSurfaceY(x0 + 6, z0 + 7);
        int baseY = max(this.seaLevel, (int) Math.floor(surf));
        return new StructureInstance(KIND_JUNGLE_TEMPLE, x0, x0 + 11, baseY - 6, baseY + 10, z0, z0 + 14, baseY, 2);
    }

    private StructureInstance buildWitchHut(int cx, int cz, VanillaRoughContext1_12 ctx) {
        int x0 = cx << 4;
        int z0 = cz << 4;
        double surf = ctx.sampleExactSurfaceY(x0 + 3, z0 + 4);
        int baseY = max(this.seaLevel + 1, (int) Math.floor(surf) + 1);
        return new StructureInstance(KIND_WITCH_HUT, x0 - 1, x0 + 7, baseY - 6, baseY + 7, z0 - 1, z0 + 9, baseY, 2);
    }

    private StructureInstance buildIgloo(int cx, int cz, VanillaRoughContext1_12 ctx) {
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

    private StructureInstance buildWoodlandMansion(int cx, int cz, VanillaRoughContext1_12 ctx) {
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

    /**
     * Rasterizes all active structures into {@code densityMap} and {@code stateOverride}.
     */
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

        //Match fillHeightField's block-unit scale at HEIGHT_FIELD_LEVEL (level >= 4) so structures don't collapse against -step air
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
                    this.rasterizeDesertPyramid(s, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size);
                    break;
                case KIND_JUNGLE_TEMPLE:
                    this.rasterizeJungleTemple(s, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size);
                    break;
                case KIND_WITCH_HUT:
                    this.rasterizeWitchHut(s, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size);
                    break;
                case KIND_IGLOO:
                    this.rasterizeIgloo(s, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size);
                    break;
                case KIND_OCEAN_MONUMENT:
                    this.rasterizeOceanMonument(s, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size, solidD);
                    break;
                case KIND_WOODLAND_MANSION:
                    this.rasterizeWoodlandMansion(s, densityMap, stateOverride, baseX, baseY, baseZ, level, step, size, solidD);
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
                //Paint road flush onto the terrain surface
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
                            //Foundation down into terrain (only fill air / near-surface)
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
                            //Pitched gable roof along the shorter horizontal axis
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
            int baseX, int baseY, int baseZ, int level, int step, int size) {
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
                            stateOverride[idx] = this.states.sandstone;
                        }
                    } else if (inTower && ly <= 10) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        boolean accent = (ly == 4 || ly == 7) && (lx == 2 || lx == 18 || lz == 0);
                        stateOverride[idx] = accent ? this.states.orangeTerracotta
                                : (ly == 10 ? this.states.smoothSandstone : this.states.sandstone);
                    } else if (ly <= 10 && ly <= pyrInset) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        stateOverride[idx] = (ly == 10 || ly == pyrInset) ? this.states.smoothSandstone : this.states.sandstone;
                    }
                }
            }
        }
    }

    private void rasterizeJungleTemple(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int step, int size) {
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
                        stateOverride[idx] = (hash == 0) ? this.states.cobblestone : this.states.mossyCobblestone;
                    }
                }
            }
        }
    }

    private void rasterizeWitchHut(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int step, int size) {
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
                            stateOverride[idx] = this.states.oakLog;
                        }
                    } else if (ly <= 3 && lx >= 0 && lx <= 6 && lz >= 0 && lz <= 8) {
                        densityMap[idx] = max(densityMap[idx], 1.0d);
                        stateOverride[idx] = this.states.sprucePlanks;
                    } else if (ly >= 4 && ly <= 6 && lx >= -1 && lx <= 7 && lz >= -1 && lz <= 9) {
                        int inset = ly - 4;
                        if (lx >= -1 + inset && lx <= 7 - inset) {
                            densityMap[idx] = max(densityMap[idx], 1.0d);
                            stateOverride[idx] = this.states.spruceLog;
                        }
                    }
                }
            }
        }
    }

    private void rasterizeIgloo(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int step, int size) {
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
                            stateOverride[idx] = this.states.snowBlock;
                        }
                    } else if (ly <= 4) {
                        double maxR = 3.6d - ly * 0.65d;
                        boolean inDome = distSq <= maxR * maxR;
                        boolean inTunnel = ly <= 2 && abs(rx) <= 1.5d && rz >= 2.0d && rz <= 4.5d;
                        if (inDome || inTunnel) {
                            densityMap[idx] = max(densityMap[idx], 1.0d);
                            stateOverride[idx] = this.states.snowBlock;
                        }
                    }
                }
            }
        }
    }

    private void rasterizeOceanMonument(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int step, int size, double solidD) {
        int x0 = s.minX;
        int z0 = s.minZ;
        int y0 = s.baseY; //39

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
                            stateOverride[idx] = this.states.prismarine;
                        }
                    } else if (inPenthouse && ly >= penthouseMinY && ly <= 22) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        boolean lantern = (ly == 21 || (level >= 3 && ly == 17))
                                && (lx == 28 || lx == 29 || lz == 28 || lz == 29 || (level >= 3 && lx >= 24 && lx <= 33 && lz >= 24 && lz <= 33));
                        stateOverride[idx] = lantern ? this.states.seaLantern
                                : (ly == 22 ? this.states.darkPrismarine : this.states.prismarineBricks);
                    } else if (ly <= 18 && edgeDist >= ly) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        if ((ly == 18 || (level > 0 && ly == 17)) && (lx == 22 || lx == 35 || lz == 22 || lz == 35)) {
                            stateOverride[idx] = this.states.seaLantern;
                        } else if (edgeDist == ly) {
                            stateOverride[idx] = ((ly & 3) == 0) ? this.states.darkPrismarine : this.states.prismarineBricks;
                        } else {
                            stateOverride[idx] = this.states.prismarine;
                        }
                    } else if (inWing && ly <= 10) {
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = (ly == 10) ? this.states.darkPrismarine : this.states.prismarineBricks;
                    }
                }
            }
        }
    }

    private void rasterizeWoodlandMansion(
            StructureInstance s, double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ, int level, int step, int size, double solidD) {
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
                            stateOverride[idx] = this.states.cobblestone;
                        }
                    } else if (ly <= 7 && adx <= 30 && adz <= 34) {
                        //1st floor: cobblestone base + dark oak framing
                        densityMap[idx] = max(densityMap[idx], solidD);
                        stateOverride[idx] = (ly <= 3) ? this.states.cobblestone
                                : (pillar ? this.states.darkOakLog : this.states.darkOakPlanks);
                    } else if (ly >= 8 && ly <= 15 && adx <= 31 && adz <= 35) {
                        //2nd floor: dark oak planks + birch/wool window accents
                        densityMap[idx] = max(densityMap[idx], solidD);
                        boolean windowBand = (ly == 11 || ly == 12) && ((adx >= 30 && (adz & 7) == 4) || (adz >= 34 && (adx & 7) == 4));
                        stateOverride[idx] = pillar ? this.states.darkOakLog
                                : (windowBand ? this.states.whiteWool : this.states.darkOakPlanks);
                    } else if (ly >= 16 && ly <= 22) {
                        //Main roof + taller 3rd-floor central wing
                        int roofInset = (ly - 16) * 2;
                        boolean inMainRoof = adx <= 32 - roofInset && adz <= 36 - roofInset;
                        boolean inThirdFloor = adx <= 16 && adz <= 26 && ly <= 22;
                        if (inThirdFloor) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = (ly >= 21) ? this.states.darkOakLog : this.states.darkOakPlanks;
                        } else if (inMainRoof) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = this.states.darkOakLog;
                        }
                    } else if (ly >= 23 && ly <= 27) {
                        //3rd-floor pitched roof
                        int roofInset = (ly - 22) * 3;
                        if (adx <= 18 - roofInset && adz <= 28 - roofInset) {
                            densityMap[idx] = max(densityMap[idx], solidD);
                            stateOverride[idx] = this.states.darkOakLog;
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
