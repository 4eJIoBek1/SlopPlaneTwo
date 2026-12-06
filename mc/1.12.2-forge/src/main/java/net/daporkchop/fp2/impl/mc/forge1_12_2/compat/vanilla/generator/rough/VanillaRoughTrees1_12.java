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
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.minecraft.init.Biomes;
import net.minecraft.world.biome.Biome;

import static java.lang.Math.*;

/**
 * Procedural biome-aware trees (for fine LODs {@code level <= 2}) and forest canopy (for coarse LODs {@code level >= 3})
 * for the vanilla Overworld rough generator.
 * <p>
 * Not thread-safe (owned by a thread-local {@link VanillaRoughContext1_12}).
 */
public final class VanillaRoughTrees1_12 {
    private static final int SHAPE_OAK = 0;
    private static final int SHAPE_SPRUCE = 1;
    private static final int SHAPE_ACACIA = 2;
    private static final int SHAPE_JUNGLE = 3;
    private static final int SHAPE_MUSHROOM = 4;
    private static final int SHAPE_DARK_OAK = 5;

    private static final int CELL_SIZE = 6;
    private static final int MAX_CROWN_RADIUS = 7;
    private static final int MAX_ACTIVE_TREES = 256;

    private final long worldSeed;
    private final int seaLevel;
    private final VanillaRoughStates1_12 states;
    private final TreeProfile[] profiles = new TreeProfile[256];
    private final boolean[] profileInitialized = new boolean[256];

    //Reusable flat arrays for active trees in the current tile column (zero per-tree allocations)
    private int treeCount;
    private int activeMinY;
    private int activeMaxY;
    private final int[] treeX = new int[MAX_ACTIVE_TREES];
    private final int[] treeY = new int[MAX_ACTIVE_TREES];
    private final int[] treeZ = new int[MAX_ACTIVE_TREES];
    private final int[] treeHeight = new int[MAX_ACTIVE_TREES];
    private final float[] treeCrownR = new float[MAX_ACTIVE_TREES];
    private final int[] treeShape = new int[MAX_ACTIVE_TREES];
    private final int[] treeLog = new int[MAX_ACTIVE_TREES];
    private final int[] treeLeaf = new int[MAX_ACTIVE_TREES];
    private final boolean[] treeMega = new boolean[MAX_ACTIVE_TREES];

    public VanillaRoughTrees1_12(long worldSeed, int seaLevel, @NonNull VanillaRoughStates1_12 states) {
        this.worldSeed = worldSeed;
        this.seaLevel = seaLevel;
        this.states = states;
        this.initVanillaProfiles();
    }

    private void initVanillaProfiles() {
        VanillaRoughStates1_12 s = this.states;

        //Forests (Oak + 20% Birch)
        TreeProfile forest = new TreeProfile(SHAPE_OAK, 0.72f, s.oakLog, s.oakLeaves, s.birchLog, s.birchLeaves, 0.20f, 5, 8, 2.6f, 0.0f, false, 0, 5.5f, 0.86f);
        this.reg(Biomes.FOREST, forest);
        this.reg(Biomes.FOREST_HILLS, forest);
        this.reg(Biomes.MUTATED_FOREST, forest);

        //Birch Forests
        TreeProfile birch = new TreeProfile(SHAPE_OAK, 0.72f, s.birchLog, s.birchLeaves, 0, 0, 0.0f, 5, 8, 2.6f, 0.0f, false, 0, 6.0f, 0.86f);
        TreeProfile tallBirch = new TreeProfile(SHAPE_OAK, 0.72f, s.birchLog, s.birchLeaves, 0, 0, 0.0f, 8, 12, 2.7f, 0.0f, false, 0, 7.5f, 0.86f);
        this.reg(Biomes.BIRCH_FOREST, birch);
        this.reg(Biomes.BIRCH_FOREST_HILLS, birch);
        this.reg(Biomes.MUTATED_BIRCH_FOREST, tallBirch);
        this.reg(Biomes.MUTATED_BIRCH_FOREST_HILLS, tallBirch);

        //Roofed Forest (Dark Oak + occasional Giant Mushrooms)
        TreeProfile roofed = new TreeProfile(SHAPE_DARK_OAK, 0.88f, s.darkOakLog, s.darkOakLeaves, s.mushroomStem, s.redMushroomCap, 0.06f, 6, 8, 3.7f, 0.0f, false, 0, 6.5f, 0.97f);
        this.reg(Biomes.ROOFED_FOREST, roofed);
        this.reg(Biomes.MUTATED_ROOFED_FOREST, roofed);

        //Taiga & Cold Taiga (Spruce cones)
        TreeProfile taiga = new TreeProfile(SHAPE_SPRUCE, 0.66f, s.spruceLog, s.spruceLeaves, 0, 0, 0.0f, 7, 12, 2.8f, 0.0f, false, 0, 6.5f, 0.82f);
        this.reg(Biomes.TAIGA, taiga);
        this.reg(Biomes.TAIGA_HILLS, taiga);
        this.reg(Biomes.COLD_TAIGA, taiga);
        this.reg(Biomes.COLD_TAIGA_HILLS, taiga);
        this.reg(Biomes.MUTATED_TAIGA, taiga);
        this.reg(Biomes.MUTATED_TAIGA_COLD, taiga);

        //Mega Taiga (Giant Spruce + normal Spruce)
        TreeProfile megaTaiga = new TreeProfile(SHAPE_SPRUCE, 0.62f, s.spruceLog, s.spruceLeaves, 0, 0, 0.0f, 8, 13, 3.0f, 0.35f, false, 0, 10.5f, 0.85f);
        this.reg(Biomes.REDWOOD_TAIGA, megaTaiga);
        this.reg(Biomes.REDWOOD_TAIGA_HILLS, megaTaiga);
        this.reg(Biomes.MUTATED_REDWOOD_TAIGA, megaTaiga);
        this.reg(Biomes.MUTATED_REDWOOD_TAIGA_HILLS, megaTaiga);

        //Jungle (Very dense, mega jungle trees + medium jungle trees)
        TreeProfile jungle = new TreeProfile(SHAPE_JUNGLE, 0.86f, s.jungleLog, s.jungleLeaves, s.oakLog, s.jungleLeaves, 0.15f, 7, 12, 3.4f, 0.28f, false, 0, 12.0f, 0.96f);
        this.reg(Biomes.JUNGLE, jungle);
        this.reg(Biomes.JUNGLE_HILLS, jungle);
        this.reg(Biomes.MUTATED_JUNGLE, jungle);

        //Jungle Edge (Sparse jungle)
        TreeProfile jungleEdge = new TreeProfile(SHAPE_JUNGLE, 0.26f, s.jungleLog, s.jungleLeaves, 0, 0, 0.0f, 6, 10, 2.8f, 0.0f, false, 0, 5.5f, 0.26f);
        this.reg(Biomes.JUNGLE_EDGE, jungleEdge);
        this.reg(Biomes.MUTATED_JUNGLE_EDGE, jungleEdge);

        //Swampland (Sparse wide oaks, allowed in shallow water)
        TreeProfile swamp = new TreeProfile(SHAPE_OAK, 0.25f, s.oakLog, s.oakLeaves, 0, 0, 0.0f, 5, 8, 3.1f, 0.0f, true, 0, 5.0f, 0.24f);
        this.reg(Biomes.SWAMPLAND, swamp);
        this.reg(Biomes.MUTATED_SWAMPLAND, swamp);

        //Savanna (Sparse flat-topped Acacia)
        TreeProfile savanna = new TreeProfile(SHAPE_ACACIA, 0.16f, s.acaciaLog, s.acaciaLeaves, 0, 0, 0.0f, 6, 9, 3.2f, 0.0f, false, 0, 4.5f, 0.16f);
        this.reg(Biomes.SAVANNA, savanna);
        this.reg(Biomes.SAVANNA_PLATEAU, savanna);
        this.reg(Biomes.MUTATED_SAVANNA, savanna);
        this.reg(Biomes.MUTATED_SAVANNA_ROCK, savanna);

        //Extreme Hills+ (grove/forest variant only; plain Extreme Hills has only rare lone trees)
        TreeProfile hillsTrees = new TreeProfile(SHAPE_SPRUCE, 0.36f, s.spruceLog, s.spruceLeaves, s.oakLog, s.oakLeaves, 0.35f, 6, 10, 2.5f, 0.0f, false, 0, 5.0f, 0.34f);
        this.reg(Biomes.EXTREME_HILLS_WITH_TREES, hillsTrees);
        this.reg(Biomes.MUTATED_EXTREME_HILLS_WITH_TREES, hillsTrees);

        //Mesa Plateau F (Oaks on high plateau only)
        TreeProfile mesaForest = new TreeProfile(SHAPE_OAK, 0.36f, s.oakLog, s.oakLeaves, 0, 0, 0.0f, 5, 8, 2.5f, 0.0f, false, 84, 5.0f, 0.35f);
        this.reg(Biomes.MESA_ROCK, mesaForest);
        this.reg(Biomes.MUTATED_MESA_ROCK, mesaForest);

        //Mushroom Island (Giant Mushrooms)
        TreeProfile mushroom = new TreeProfile(SHAPE_MUSHROOM, 0.14f, s.mushroomStem, s.redMushroomCap, s.mushroomStem, s.brownMushroomCap, 0.50f, 5, 8, 2.8f, 0.0f, false, 0, 0.0f, 0.0f);
        this.reg(Biomes.MUSHROOM_ISLAND, mushroom);
        this.reg(Biomes.MUSHROOM_ISLAND_SHORE, mushroom);

        //Explicitly treeless vanilla biomes (includes Plains/Ice Plains/Extreme Hills where lone trees don't match vanilla positions)
        Biome[] treeless = {
                Biomes.OCEAN, Biomes.DEEP_OCEAN, Biomes.FROZEN_OCEAN,
                Biomes.RIVER, Biomes.FROZEN_RIVER,
                Biomes.BEACH, Biomes.COLD_BEACH, Biomes.STONE_BEACH,
                Biomes.PLAINS, Biomes.MUTATED_PLAINS, Biomes.ICE_PLAINS,
                Biomes.EXTREME_HILLS, Biomes.EXTREME_HILLS_EDGE, Biomes.MUTATED_EXTREME_HILLS,
                Biomes.DESERT, Biomes.DESERT_HILLS, Biomes.MUTATED_DESERT,
                Biomes.MESA, Biomes.MESA_CLEAR_ROCK, Biomes.MUTATED_MESA, Biomes.MUTATED_MESA_CLEAR_ROCK,
                Biomes.ICE_MOUNTAINS, Biomes.MUTATED_ICE_FLATS
        };
        for (Biome b : treeless) {
            this.reg(b, null);
        }
    }

    private void reg(Biome biome, TreeProfile profile) {
        if (biome == null) {
            return;
        }
        int id = FastRegistry.getId(biome);
        if (id >= 0 && id < this.profiles.length) {
            this.profiles[id] = profile;
            this.profileInitialized[id] = true;
        }
    }

    private TreeProfile getProfile(int vanillaBiomeId) {
        if (vanillaBiomeId < 0 || vanillaBiomeId >= this.profiles.length) {
            return null;
        }
        if (!this.profileInitialized[vanillaBiomeId]) {
            this.profileInitialized[vanillaBiomeId] = true;
            Biome b = FastRegistry.getBiome(vanillaBiomeId);
            if (b != null && b.decorator != null && b.decorator.treesPerChunk > 0) {
                int tpc = b.decorator.treesPerChunk;
                float prob = min(0.80f, max(0.05f, tpc * 0.075f));
                float cov = tpc >= 3 ? min(0.90f, tpc * 0.085f) : 0.0f;
                float ch = cov > 0.0f ? 5.5f : 0.0f;
                this.profiles[vanillaBiomeId] = new TreeProfile(
                        SHAPE_OAK, prob, this.states.oakLog, this.states.oakLeaves,
                        0, 0, 0.0f, 5, 8, 2.6f, 0.0f, false, 0, ch, cov);
            }
        }
        return this.profiles[vanillaBiomeId];
    }

    // ==================== FINE LOD (LEVEL <= 2): INDIVIDUAL TREES ====================

    /**
     * Collects all deterministic trees overlapping {@code [tileMinX, tileMaxX] x [tileMinZ, tileMaxZ]}.
     * Called once per {@code (baseX, baseZ, level)} in {@link VanillaRoughContext1_12#init}.
     */
    public void prepareForTile(
            int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ,
            int level,
            @NonNull VanillaRoughContext1_12 ctx,
            @NonNull VanillaRoughStructures1_12 structures) {
        this.treeCount = 0;
        this.activeMinY = Integer.MAX_VALUE;
        this.activeMaxY = Integer.MIN_VALUE;

        if (level > 2) {
            return;
        }

        int minCX = Math.floorDiv(tileMinX - MAX_CROWN_RADIUS, CELL_SIZE);
        int maxCX = Math.floorDiv(tileMaxX + MAX_CROWN_RADIUS, CELL_SIZE);
        int minCZ = Math.floorDiv(tileMinZ - MAX_CROWN_RADIUS, CELL_SIZE);
        int maxCZ = Math.floorDiv(tileMaxZ + MAX_CROWN_RADIUS, CELL_SIZE);

        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                if (this.treeCount >= MAX_ACTIVE_TREES) {
                    return;
                }

                long h = hashCell(this.worldSeed, cx, cz);
                int ox = 1 + (int) (h & 3L); //1..4 inside 6x6 cell
                int oz = 1 + (int) ((h >>> 2) & 3L);
                int tx = cx * CELL_SIZE + ox;
                int tz = cz * CELL_SIZE + oz;

                if (tx + MAX_CROWN_RADIUS < tileMinX || tx - MAX_CROWN_RADIUS > tileMaxX
                        || tz + MAX_CROWN_RADIUS < tileMinZ || tz - MAX_CROWN_RADIUS > tileMaxZ) {
                    continue;
                }

                int biomeId = ctx.sampleNodeBiome(tx, tz);
                TreeProfile p = this.getProfile(biomeId);
                if (p == null) {
                    continue;
                }

                float effProb = p.cellProb * ctx.rcVanillaTreeKeepFactor(biomeId, p.shape == SHAPE_MUSHROOM);
                float existRoll = ((h >>> 8) & 0xFFFFL) / 65536.0f;
                if (existRoll >= effProb) {
                    continue;
                }

                if (ctx.excludesTrees(tx, tz)) {
                    continue;
                }

                double ground = ctx.sampleExactSurfaceY(tx, tz);
                double minWaterY = p.allowShallowWater ? (this.seaLevel - 1.5d) : (this.seaLevel + 0.5d);
                if (ground < minWaterY || ground < p.minGroundY || ground > 220.0d) {
                    continue;
                }

                //Reject sheer cliffs so trees only grow on natural soil/grass slopes
                double gxPlus = ctx.sampleExactSurfaceY(tx + 4, tz);
                double gzPlus = ctx.sampleExactSurfaceY(tx, tz + 4);
                if (abs(gxPlus - ground) > 5.5d || abs(gzPlus - ground) > 5.5d) {
                    continue;
                }

                int idx = this.treeCount++;
                float altRoll = ((h >>> 24) & 0xFFL) / 256.0f;
                float megaRoll = ((h >>> 32) & 0xFFL) / 256.0f;
                float heightRoll = ((h >>> 40) & 0xFFL) / 256.0f;
                float radRoll = ((h >>> 48) & 0xFFL) / 256.0f;

                boolean useAlt = p.altChance > 0.0f && altRoll < p.altChance;
                boolean isMega = !useAlt && p.megaChance > 0.0f && megaRoll < p.megaChance;

                int logSt = useAlt ? p.altLogState : p.logState;
                int leafSt = useAlt ? p.altLeafState : p.leafState;
                int shape = (useAlt && leafSt == this.states.redMushroomCap) ? SHAPE_MUSHROOM : p.shape;

                int height;
                float crownR;
                if (isMega) {
                    height = 15 + (int) (heightRoll * 11.0f); //15..25
                    crownR = p.crownRadius + 1.4f + radRoll * 0.8f;
                } else {
                    height = p.minHeight + (int) (heightRoll * (p.maxHeight - p.minHeight + 1));
                    crownR = p.crownRadius + (radRoll - 0.5f) * 0.6f;
                }

                int ty = (int) Math.floor(ground);
                this.treeX[idx] = tx;
                this.treeY[idx] = ty;
                this.treeZ[idx] = tz;
                this.treeHeight[idx] = height;
                this.treeCrownR[idx] = crownR;
                this.treeShape[idx] = shape;
                this.treeLog[idx] = logSt;
                this.treeLeaf[idx] = leafSt;
                this.treeMega[idx] = isMega;

                if (ty - 1 < this.activeMinY) {
                    this.activeMinY = ty - 1;
                }
                if (ty + height + 3 > this.activeMaxY) {
                    this.activeMaxY = ty + height + 3;
                }
            }
        }
    }

    /**
     * Returns {@code true} if at least one active tree overlaps the given vertical range.
     */
    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return this.treeCount > 0 && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

    /**
     * Rasterizes active individual trees into {@code densityMap} and {@code stateOverride} for {@code level <= 2}.
     */
    public void applyTrees(
            @NonNull double[] densityMap,
            @NonNull int[] stateOverride,
            int baseX, int baseY, int baseZ,
            int level, int size) {
        if (this.treeCount == 0 || level > 2) {
            return;
        }
        int step = 1 << level;
        int tileMaxY = baseY + ((size - 1) << level);
        if (tileMaxY < this.activeMinY || baseY > this.activeMaxY) {
            return;
        }

        double invStep = 1.0d / max(1.0d, step * 0.5d);

        for (int i = 0; i < this.treeCount; i++) {
            int tx = this.treeX[i];
            int ty = this.treeY[i];
            int tz = this.treeZ[i];
            int h = this.treeHeight[i];
            float crownR = this.treeCrownR[i];
            int shape = this.treeShape[i];
            int logSt = this.treeLog[i];
            int leafSt = this.treeLeaf[i];
            boolean mega = this.treeMega[i];

            int treeTopY = ty + h + 2;
            if (tileMaxY < ty - 1 || baseY > treeTopY) {
                continue;
            }

            //Slightly widen small crowns at L1 (step=2) and L2 (step=4) so trees keep fuller foliage around trunks
            float effCrownR;
            if (level == 2 && !mega) {
                effCrownR = max(crownR, 3.2f);
            } else if (level == 1 && !mega) {
                effCrownR = (shape == SHAPE_MUSHROOM || shape == SHAPE_ACACIA) ? max(crownR, 2.8f) : max(crownR + 0.35f, 2.85f);
            } else {
                effCrownR = crownR;
            }

            int rCeil = (int) Math.ceil(effCrownR) + step;
            int dxMin = max(0, (tx - rCeil - baseX) >> level);
            int dxMax = min(size - 1, (tx + rCeil - baseX) >> level);
            int dzMin = max(0, (tz - rCeil - baseZ) >> level);
            int dzMax = min(size - 1, (tz + rCeil - baseZ) >> level);
            int dyMin = max(0, (ty - 1 - baseY) >> level);
            int dyMax = min(size - 1, (treeTopY - baseY) >> level);
            if (dxMin > dxMax || dyMin > dyMax || dzMin > dzMax) {
                continue;
            }

            //At L1 (step=2) stop normal tree trunks below the canopy so 2-block trunks don't eat the leaf crown
            int trunkTopY;
            if (shape == SHAPE_MUSHROOM || shape == SHAPE_DARK_OAK) {
                trunkTopY = ty + h - 2;
            } else if (level == 1 && !mega) {
                trunkTopY = ty + max(2, h - 3);
            } else {
                trunkTopY = ty + h - 1;
            }

            for (int dx = dxMin; dx <= dxMax; dx++) {
                double rx = (baseX + (dx << level)) - tx;
                double adx = abs(rx);
                for (int dz = dzMin; dz <= dzMax; dz++) {
                    double rz = (baseZ + (dz << level)) - tz;
                    double adz = abs(rz);
                    double horizDistSq = rx * rx + rz * rz;
                    double horizDist = sqrt(horizDistSq);

                    boolean inTrunkXZ;
                    if (level == 0) {
                        double th = (mega || shape == SHAPE_DARK_OAK) ? 1.05d : 0.55d;
                        inTrunkXZ = adx <= th && adz <= th;
                    } else if (level == 1) {
                        if (mega) {
                            inTrunkXZ = adx <= 1.1d && adz <= 1.1d;
                        } else if (shape == SHAPE_SPRUCE) {
                            inTrunkXZ = false;
                        } else {
                            //Half-open [-1, 1) selects exactly 1 grid column (2x2 blocks) for normal trees, never 4x4
                            inTrunkXZ = rx >= -1.0d && rx < 1.0d && rz >= -1.0d && rz < 1.0d;
                        }
                    } else {
                        //L2 (step=4): only mega trees have a trunk (half-open [-2, 2) -> exactly 1 grid column)
                        inTrunkXZ = mega && rx >= -2.0d && rx < 2.0d && rz >= -2.0d && rz < 2.0d;
                    }

                    for (int dy = dyMin; dy <= dyMax; dy++) {
                        int wy = baseY + (dy << level);
                        int relY = wy - ty;
                        int idx = (dx * size + dy) * size + dz;

                        //Crown SDF first so foliage always wraps the trunk and never exposes bare logs inside the canopy
                        double crownD = evaluateCrownDensity(shape, relY, h, effCrownR, horizDist, horizDistSq, invStep, mega, level);
                        if (crownD > 0.0d) {
                            double clamped = min(crownD, 1.2d);
                            if (clamped > densityMap[idx]) {
                                densityMap[idx] = clamped;
                            }
                            if (stateOverride[idx] == 0) {
                                stateOverride[idx] = leafSt;
                            }
                            continue;
                        }

                        //Trunk (only below the crown)
                        if (inTrunkXZ && wy >= ty - 1 && wy <= trunkTopY) {
                            double trunkD = (level == 1 && !mega) ? 0.45d : 1.0d;
                            if (densityMap[idx] < trunkD) {
                                densityMap[idx] = trunkD;
                            }
                            boolean paintLog = (level == 1 && !mega) ? (wy > ty) : (wy >= ty);
                            if (paintLog && stateOverride[idx] == 0) {
                                stateOverride[idx] = logSt;
                            }
                        }
                    }
                }
            }
        }
    }

    private static double evaluateCrownDensity(
            int shape, int relY, int h, float crownR, double horizDist, double horizDistSq, double invStep, boolean mega, int level) {
        switch (shape) {
            case SHAPE_SPRUCE: {
                int baseOff = mega ? max(4, h / 3) : (level >= 1 ? 1 : max(1, h / 5));
                if (relY < baseOff || relY > h + 1) {
                    return -1.0d;
                }
                double t = (double) (relY - baseOff) / max(1.0d, (double) (h + 1 - baseOff));
                double localR = (level == 1)
                        ? (crownR * (1.0d - 0.78d * t) + 0.65d)
                        : (crownR * (1.0d - 0.85d * t) + 0.45d);
                return (localR - horizDist) * invStep;
            }
            case SHAPE_ACACIA: {
                int minY = level == 2 ? (h - 3) : (h - 2);
                if (relY < minY || relY > h + 1) {
                    return -1.0d;
                }
                double localR = (relY == h + 1) ? crownR * 0.55d : crownR;
                return (localR - horizDist) * invStep;
            }
            case SHAPE_MUSHROOM: {
                int minY = level == 2 ? (h - 3) : (h - 2);
                if (relY < minY || relY > h + 1) {
                    return -1.0d;
                }
                double cy = h - 0.5d;
                double ry = level == 2 ? 2.6d : 2.0d;
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                return (1.0d - norm) * 1.4d;
            }
            case SHAPE_JUNGLE: {
                //Tall canopy dome at top + optional lower foliage cluster on mega trees
                double cy = h - 1.0d;
                double ry = mega ? 3.5d : (level == 2 ? 2.8d : 2.5d);
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                double d = (1.0d - norm) * 1.4d;
                if (mega && relY >= h - 7 && relY <= h - 3) {
                    double dy2 = (relY - (h - 5.0d)) / 2.0d;
                    double r2 = crownR * 0.75d;
                    double d2 = (1.0d - sqrt(horizDistSq / (r2 * r2) + dy2 * dy2)) * 1.2d;
                    if (d2 > d) {
                        d = d2;
                    }
                }
                return d;
            }
            case SHAPE_DARK_OAK: {
                //Wide flattened canopy characteristic of Dark Oak trees in Roofed Forest
                double ry = (level == 2) ? 2.4d : (level == 1 ? 2.0d : 1.85d);
                double cy = h - 0.8d;
                if (relY < cy - ry - 1.0d || relY > cy + ry + 1.0d) {
                    return -1.0d;
                }
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                return (1.0d - norm) * 1.4d;
            }
            default: {
                //SHAPE_OAK (Oak, Birch, Swamp Oak)
                double ry = max(level >= 1 ? 2.6d : 2.2d, crownR * 0.90d);
                double cy = h - ry * 0.58d;
                if (relY < cy - ry - 1.0d || relY > cy + ry + 1.0d) {
                    return -1.0d;
                }
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                return (1.0d - norm) * 1.4d;
            }
        }
    }

    // ==================== COARSE LOD (LEVEL >= 3): FOREST CANOPY ====================

    /**
     * Computes the forest canopy height offset (in blocks) for a column at coarse LOD ({@code level >= 3}).
     * Returns {@code 0.0} if no canopy should be drawn at this column.
     */
    public double canopyHeight(int vanillaBiomeId, int wx, int wz, double surfY) {
        TreeProfile p = this.getProfile(vanillaBiomeId);
        if (p == null || p.canopyHeight <= 0.0f || p.canopyCoverage <= 0.0f) {
            return 0.0d;
        }
        double minWaterY = p.allowShallowWater ? (this.seaLevel - 1.0d) : (this.seaLevel + 0.5d);
        if (surfY < minWaterY || surfY < p.minGroundY || surfY > 220.0d) {
            return 0.0d;
        }

        double patch = valueNoise2D(this.worldSeed ^ 0x43414E4F5059L, wx * (1.0d / 28.0d), wz * (1.0d / 28.0d));
        if (patch > p.canopyCoverage) {
            return 0.0d;
        }
        double bump = valueNoise2D(this.worldSeed ^ 0x545245454255L, wx * (1.0d / 12.0d), wz * (1.0d / 12.0d));
        return p.canopyHeight * (0.65d + 0.55d * bump);
    }

    /**
     * Returns the FP2 leaf state ID for a canopy column at {@code (wx, wz)}.
     */
    public int canopyLeafState(int vanillaBiomeId, int wx, int wz) {
        TreeProfile p = this.getProfile(vanillaBiomeId);
        if (p == null) {
            return 0;
        }
        if (p.altChance > 0.0f && p.altLeafState != 0 && p.altLeafState != this.states.redMushroomCap) {
            double v = valueNoise2D(this.worldSeed ^ 0x414C544C4541L, wx * (1.0d / 20.0d), wz * (1.0d / 20.0d));
            if (v < p.altChance) {
                return p.altLeafState;
            }
        }
        return p.leafState;
    }

    // ==================== DETERMINISTIC HASHING & VALUE NOISE ====================

    private static long hashCell(long seed, int x, int z) {
        long h = seed ^ ((long) x * 0x9E3779B97F4A7C15L) ^ ((long) z * 0xBF58476D1CE4E5B9L);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    private static double hash01(long seed, int x, int z) {
        return ((hashCell(seed, x, z) >>> 11) * (1.0d / (1L << 53)));
    }

    private static double valueNoise2D(long seed, double x, double z) {
        int x0 = (int) Math.floor(x);
        int z0 = (int) Math.floor(z);
        double tx = x - x0;
        double tz = z - z0;
        tx = tx * tx * (3.0d - 2.0d * tx);
        tz = tz * tz * (3.0d - 2.0d * tz);

        double v00 = hash01(seed, x0, z0);
        double v10 = hash01(seed, x0 + 1, z0);
        double v01 = hash01(seed, x0, z0 + 1);
        double v11 = hash01(seed, x0 + 1, z0 + 1);

        double v0 = v00 + (v10 - v00) * tx;
        double v1 = v01 + (v11 - v01) * tx;
        return v0 + (v1 - v0) * tz;
    }

    private static final class TreeProfile {
        final int shape;
        final float cellProb;
        final int logState;
        final int leafState;
        final int altLogState;
        final int altLeafState;
        final float altChance;
        final int minHeight;
        final int maxHeight;
        final float crownRadius;
        final float megaChance;
        final boolean allowShallowWater;
        final int minGroundY;
        final float canopyHeight;
        final float canopyCoverage;

        TreeProfile(int shape, float cellProb, int logState, int leafState, int altLogState, int altLeafState, float altChance,
                    int minHeight, int maxHeight, float crownRadius, float megaChance, boolean allowShallowWater, int minGroundY,
                    float canopyHeight, float canopyCoverage) {
            this.shape = shape;
            this.cellProb = cellProb;
            this.logState = logState;
            this.leafState = leafState;
            this.altLogState = altLogState;
            this.altLeafState = altLeafState;
            this.altChance = altChance;
            this.minHeight = minHeight;
            this.maxHeight = maxHeight;
            this.crownRadius = crownRadius;
            this.megaChance = megaChance;
            this.allowShallowWater = allowShallowWater;
            this.minGroundY = minGroundY;
            this.canopyHeight = canopyHeight;
            this.canopyCoverage = canopyCoverage;
        }
    }
}
