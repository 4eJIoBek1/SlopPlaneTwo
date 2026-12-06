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
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaRoughStates1_12;
import net.minecraft.init.Biomes;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.biome.Biome;

import java.util.HashMap;
import java.util.Map;

import static java.lang.Math.*;

/**
 * Procedural biome-aware trees, giant trees (Redwoods, Sacred Oaks, Mega Firs, Mega Umbrans), giant mushrooms,
 * giant flowers (Flower Island), and multi-color coarse-LOD forest canopy for the Biomes O' Plenty rough generator.
 * <p>
 * Not thread-safe (owned by a thread-local {@link BOPRoughContext1_12}); immutable {@link BiomeTreeProfile} tables
 * are built once per world in {@link BOPWorldSnapshot1_12} and shared across worker threads.
 */
public final class BOPRoughTrees1_12 {
    //Feature shapes
    public static final int SHAPE_OAK = 0;
    public static final int SHAPE_SPRUCE = 1;
    public static final int SHAPE_ACACIA = 2;
    public static final int SHAPE_JUNGLE = 3;
    public static final int SHAPE_REDWOOD = 4;
    public static final int SHAPE_SACRED_OAK = 5;
    public static final int SHAPE_PALM = 6;
    public static final int SHAPE_BAMBOO = 7;
    public static final int SHAPE_POPLAR = 8;
    public static final int SHAPE_PINE = 9;
    public static final int SHAPE_BAYOU = 10;
    public static final int SHAPE_BUSH = 11;
    public static final int SHAPE_DEAD = 12;
    public static final int SHAPE_MUSHROOM_RED = 13;
    public static final int SHAPE_MUSHROOM_BROWN = 14;
    public static final int SHAPE_BIG_FLOWER_RED = 15;
    public static final int SHAPE_BIG_FLOWER_YELLOW = 16;
    public static final int SHAPE_MANGROVE = 17;
    public static final int SHAPE_DARK_OAK = 18;

    //Normal tree/feature grid (L0..L2)
    static final int CELL_SIZE = 6;
    static final int MAX_CROWN_RADIUS = 7;

    //Dedicated giant-tree grid (L0..L2) for Redwoods (up to 60 tall), Sacred Oaks (up to 38 tall, R=12.8 + 9 bough lobes), Mega Firs, Mega Umbrans
    static final int GIANT_CELL_SIZE = 14;
    static final int GIANT_MAX_RADIUS = 20;

    private static final int MAX_ACTIVE_TREES = 384;
    private static final int SACRED_LOBE_COUNT = 9;

    private final long worldSeed;
    private final int seaLevel;
    private final BiomeTreeProfile[] profiles;

    //Reusable flat arrays for active trees/features in the current tile column (zero per-tree allocations)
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
    private final int[] treeTrunkWidth = new int[MAX_ACTIVE_TREES]; //1, 2, or 3

    //Reusable per-tree bough cluster geometry for SHAPE_SACRED_OAK (zero allocations inside applyTrees)
    private final double[] sacredLobeX = new double[SACRED_LOBE_COUNT];
    private final double[] sacredLobeY = new double[SACRED_LOBE_COUNT];
    private final double[] sacredLobeZ = new double[SACRED_LOBE_COUNT];
    private final double[] sacredLobeInvR2 = new double[SACRED_LOBE_COUNT];
    private final double[] sacredLobeInvRY2 = new double[SACRED_LOBE_COUNT];

    public BOPRoughTrees1_12(long worldSeed, int seaLevel, @NonNull BiomeTreeProfile[] profiles) {
        this.worldSeed = worldSeed;
        this.seaLevel = seaLevel;
        this.profiles = profiles;
    }

    private BiomeTreeProfile getProfile(int vanillaBiomeId) {
        if (vanillaBiomeId < 0 || vanillaBiomeId >= this.profiles.length) {
            return null;
        }
        return this.profiles[vanillaBiomeId];
    }

    // ==================== FINE LOD (LEVEL <= 2): INDIVIDUAL TREES & GIANT FEATURES ====================

    public void prepareForTile(
            int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ,
            int level,
            @NonNull BOPRoughContext1_12 ctx,
            @NonNull BOPRoughStructures1_12 structures) {
        this.treeCount = 0;
        this.activeMinY = Integer.MAX_VALUE;
        this.activeMaxY = Integer.MIN_VALUE;

        if (level > 2) {
            return;
        }

        //Pass 1: Giant trees (Redwoods, Sacred Oaks, Mega Firs, Mega Umbrans) on 14x14 cells
        //Placed first so towering landmarks always take priority in the active array.
        this.collectPass(tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, ctx, structures, true);

        //Pass 2: Regular trees, palms, bamboo, poplars, pines, bushes, giant mushrooms, and giant flowers on 6x6 cells
        this.collectPass(tileMinX, tileMaxX, tileMinZ, tileMaxZ, level, ctx, structures, false);
    }

    private void collectPass(
            int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ,
            int level,
            BOPRoughContext1_12 ctx,
            BOPRoughStructures1_12 structures,
            boolean giantPass) {
        int cellSize = giantPass ? GIANT_CELL_SIZE : CELL_SIZE;
        int maxRad = giantPass ? GIANT_MAX_RADIUS : MAX_CROWN_RADIUS;
        long salt = giantPass ? 0x4749414E54545245L : 0x424F505452454553L;

        int minCX = Math.floorDiv(tileMinX - maxRad, cellSize);
        int maxCX = Math.floorDiv(tileMaxX + maxRad, cellSize);
        int minCZ = Math.floorDiv(tileMinZ - maxRad, cellSize);
        int maxCZ = Math.floorDiv(tileMaxZ + maxRad, cellSize);

        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                if (this.treeCount >= MAX_ACTIVE_TREES) {
                    return;
                }

                long h = hashCell(this.worldSeed ^ salt, cx, cz);
                int tx;
                int tz;
                if (giantPass) {
                    int ox = 2 + (int) ((h & 0xFL) % 10); //2..11 inside 14x14 cell
                    int oz = 2 + (int) (((h >>> 4) & 0xFL) % 10);
                    tx = cx * GIANT_CELL_SIZE + ox;
                    tz = cz * GIANT_CELL_SIZE + oz;
                } else {
                    int ox = 1 + (int) (h & 3L); //1..4 inside 6x6 cell
                    int oz = 1 + (int) ((h >>> 2) & 3L);
                    tx = cx * CELL_SIZE + ox;
                    tz = cz * CELL_SIZE + oz;
                }

                if (tx + maxRad < tileMinX || tx - maxRad > tileMaxX
                        || tz + maxRad < tileMinZ || tz - maxRad > tileMaxZ) {
                    continue;
                }

                int biomeId = ctx.sampleGenBiome(tx, tz);
                BiomeTreeProfile p = this.getProfile(biomeId);
                if (p == null) {
                    continue;
                }

                float prob = giantPass ? p.giantCellProb : p.cellProb;
                TreeVariant[] variants = giantPass ? p.giantVariants : p.variants;
                int totalWeight = giantPass ? p.giantTotalWeight : p.totalWeight;
                if (prob <= 0.0f || variants == null || totalWeight <= 0) {
                    continue;
                }

                boolean isVanillaMushroom = !giantPass && variants.length > 0
                        && (variants[0].shape == SHAPE_MUSHROOM_RED || variants[0].shape == SHAPE_MUSHROOM_BROWN);
                float effProb = prob * ctx.rcVanillaTreeKeepFactor(biomeId, isVanillaMushroom);
                float existRoll = ((h >>> 8) & 0xFFFFL) / 65536.0f;
                if (existRoll >= effProb) {
                    continue;
                }

                if (ctx.excludesTrees(tx, tz)) {
                    continue;
                }

                //Pick deterministic weighted variant
                int wPick = (int) (((h >>> 24) & 0x7FFFL) % totalWeight);
                TreeVariant v = variants[variants.length - 1];
                int acc = 0;
                for (int vi = 0; vi < variants.length; vi++) {
                    acc += variants[vi].weight;
                    if (wPick < acc) {
                        v = variants[vi];
                        break;
                    }
                }

                //Skip tiny bushes at L2 (step=4) so low shrubs don't bloat into 4-block cubes
                if (level >= 2 && v.shape == SHAPE_BUSH) {
                    continue;
                }

                double ground = ctx.sampleExactSurfaceY(tx, tz);
                double minWaterY = p.allowShallowWater ? (this.seaLevel - p.maxWaterDepth) : (this.seaLevel + 0.5d);
                if (ground < minWaterY || ground < p.minGroundY || ground > p.maxGroundY) {
                    continue;
                }

                //Reject sheer cliffs so trees only grow on natural slopes/terraces
                double gxPlus = ctx.sampleExactSurfaceY(tx + 4, tz);
                double gzPlus = ctx.sampleExactSurfaceY(tx, tz + 4);
                if (abs(gxPlus - ground) > 5.5d || abs(gzPlus - ground) > 5.5d) {
                    continue;
                }

                float heightRoll = ((h >>> 40) & 0xFFL) / 256.0f;
                float radRoll = ((h >>> 48) & 0xFFL) / 256.0f;

                int height = v.minHeight + (int) (heightRoll * (v.maxHeight - v.minHeight + 1));
                float crownR = v.crownRadius + (radRoll - 0.5f) * v.crownJitter;

                int ty = (int) Math.floor(ground);
                //If rooted in shallow water (mangrove / bayou / swamp), extend height above sea level so crowns stay dry
                if (ty < this.seaLevel) {
                    height += (this.seaLevel - ty);
                }

                int idx = this.treeCount++;
                this.treeX[idx] = tx;
                this.treeY[idx] = ty;
                this.treeZ[idx] = tz;
                this.treeHeight[idx] = height;
                this.treeCrownR[idx] = crownR;
                this.treeShape[idx] = v.shape;
                this.treeLog[idx] = v.logState;
                this.treeLeaf[idx] = v.leafState;
                this.treeTrunkWidth[idx] = v.trunkWidth;

                if (ty - 1 < this.activeMinY) {
                    this.activeMinY = ty - 1;
                }
                if (ty + height + 5 > this.activeMaxY) {
                    this.activeMaxY = ty + height + 5;
                }
            }
        }
    }

    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return this.treeCount > 0 && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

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
            int trunkW = this.treeTrunkWidth[i];
            boolean mega = trunkW >= 2;

            int treeTopY = ty + h + 3;
            if (tileMaxY < ty - 1 || baseY > treeTopY) {
                continue;
            }

            //Widen small crowns slightly at L1 (step=2) and L2 (step=4) so trees/flowers never alias away at any 3D grid phase
            float effCrownR;
            if (shape == SHAPE_DEAD) {
                effCrownR = (level == 2 && leafSt != 0) ? max(crownR, 3.9f) : max(crownR, 2.4f);
            } else if (shape == SHAPE_BUSH) {
                effCrownR = level == 1 ? max(crownR + 0.3f, 2.4f) : crownR;
            } else if (level == 2 && !mega) {
                effCrownR = max(crownR, 3.9f);
            } else if (level == 1 && !mega) {
                if (shape == SHAPE_BAMBOO) {
                    effCrownR = max(crownR + 0.25f, 2.3f);
                } else if (shape == SHAPE_POPLAR) {
                    effCrownR = max(crownR + 0.35f, 2.5f);
                } else if (shape == SHAPE_MUSHROOM_RED || shape == SHAPE_MUSHROOM_BROWN
                        || shape == SHAPE_BIG_FLOWER_RED || shape == SHAPE_BIG_FLOWER_YELLOW
                        || shape == SHAPE_ACACIA || shape == SHAPE_PALM || shape == SHAPE_MANGROVE) {
                    effCrownR = max(crownR, 2.85f);
                } else {
                    effCrownR = max(crownR + 0.35f, 2.85f);
                }
            } else {
                effCrownR = crownR;
            }

            if (shape == SHAPE_SACRED_OAK) {
                this.prepareSacredOakLobes(tx, tz, h, effCrownR);
            }

            int rCeil = (shape == SHAPE_SACRED_OAK)
                    ? ((int) Math.ceil(effCrownR * 1.30f) + step)
                    : ((int) Math.ceil(effCrownR) + step);
            int dxMin = max(0, (tx - rCeil - baseX) >> level);
            int dxMax = min(size - 1, (tx + rCeil - baseX) >> level);
            int dzMin = max(0, (tz - rCeil - baseZ) >> level);
            int dzMax = min(size - 1, (tz + rCeil - baseZ) >> level);
            int dyMin = max(0, (ty - 1 - baseY) >> level);
            int dyMax = min(size - 1, (treeTopY - baseY) >> level);
            if (dxMin > dxMax || dyMin > dyMax || dzMin > dzMax) {
                continue;
            }

            //Stop normal trunks cleanly below crowns at L1 so 2-block trunks don't poke through foliage/petals
            int trunkTopY;
            if (shape == SHAPE_BUSH) {
                trunkTopY = ty - 2; //no exposed trunk
            } else if (shape == SHAPE_BIG_FLOWER_RED) {
                trunkTopY = ty + 4;
            } else if (shape == SHAPE_BIG_FLOWER_YELLOW) {
                trunkTopY = ty + 4;
            } else if (shape == SHAPE_MUSHROOM_RED || shape == SHAPE_MUSHROOM_BROWN) {
                trunkTopY = ty + max(2, h - 2);
            } else if (shape == SHAPE_SACRED_OAK) {
                trunkTopY = ty + (int) (h * 0.65f);
            } else if (shape == SHAPE_DEAD) {
                trunkTopY = ty + h;
            } else if (shape == SHAPE_MANGROVE) {
                trunkTopY = (level == 1) ? ty + max(2, h - 2) : ty + h - 1;
            } else if (shape == SHAPE_DARK_OAK) {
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

                    for (int dy = dyMin; dy <= dyMax; dy++) {
                        int wy = baseY + (dy << level);
                        int relY = wy - ty;
                        int idx = (dx * size + dy) * size + dz;

                        //Crown SDF first so foliage/petals/caps always wrap the stem/trunk cleanly (including dying trees with deadLeaves)
                        if (leafSt != 0) {
                            double crownD = this.evaluateCrownDensity(shape, relY, h, effCrownR, rx, rz, adx, adz, horizDist, horizDistSq, invStep, mega, level);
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
                        }

                        //Dead tree bare trunk & horizontal branches (after crown SDF so leaves wrap cleanly on dying trees)
                        if (shape == SHAPE_DEAD) {
                            int deadMaxRelY = (level == 1 && leafSt != 0) ? max(2, h - 3) : h;
                            if (relY <= deadMaxRelY && isDeadTreeSolid(rx, rz, adx, adz, relY, h, level)) {
                                double d = (level == 1) ? 0.55d : 1.0d;
                                if (densityMap[idx] < d) {
                                    densityMap[idx] = d;
                                }
                                boolean paintLog = (level == 1 && leafSt != 0) ? (wy > ty) : (wy >= ty);
                                if (paintLog && stateOverride[idx] == 0) {
                                    stateOverride[idx] = logSt;
                                }
                            }
                            continue;
                        }

                        //Trunk / stem / buttress roots
                        if (wy >= ty - 1 && wy <= trunkTopY && isInTrunkXZ(shape, rx, rz, adx, adz, relY, h, trunkW, level)) {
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

    private static boolean isInTrunkXZ(int shape, double rx, double rz, double adx, double adz, int relY, int h, int trunkW, int level) {
        if (shape == SHAPE_BUSH) {
            return false;
        }
        //Giant Redwood tapered trunk (3x3 at base -> 2x2 middle -> 1x1 upper)
        if (shape == SHAPE_REDWOOD && trunkW >= 2) {
            double taper = 1.0d - max(0.0d, (double) relY) / max(1.0d, (double) h);
            if (level == 0) {
                double th = (trunkW == 3 ? (0.55d + 1.15d * taper) : (0.55d + 0.60d * taper));
                return adx <= th && adz <= th;
            } else if (level == 1) {
                double th = (trunkW == 3 && taper > 0.45d) ? 1.6d : 1.1d;
                return adx <= th && adz <= th;
            } else {
                return rx >= -2.0d && rx < 2.0d && rz >= -2.0d && rz < 2.0d;
            }
        }
        //Bayou / Mangrove root flare near ground at L0
        if ((shape == SHAPE_BAYOU || shape == SHAPE_MANGROVE) && level == 0 && relY <= 2) {
            if ((adx <= 1.2d && adz <= 0.55d) || (adz <= 1.2d && adx <= 0.55d)) {
                return true;
            }
        }

        boolean mega = trunkW >= 2;
        if (level == 0) {
            double th = mega ? 1.1d : 0.55d;
            return adx <= th && adz <= th;
        } else if (level == 1) {
            if (mega) {
                return adx <= 1.1d && adz <= 1.1d;
            }
            if (shape == SHAPE_SPRUCE || shape == SHAPE_POPLAR) {
                return false;
            }
            //Half-open [-1, 1) selects exactly 1 grid column (2x2 blocks) for normal trees/stems
            return rx >= -1.0d && rx < 1.0d && rz >= -1.0d && rz < 1.0d;
        } else {
            //L2 (step=4): only mega/giant trees have trunks
            return mega && rx >= -2.0d && rx < 2.0d && rz >= -2.0d && rz < 2.0d;
        }
    }

    private static boolean isDeadTreeSolid(double rx, double rz, double adx, double adz, int relY, int h, int level) {
        if (relY < -1 || relY > h) {
            return false;
        }
        if (level == 0) {
            if (adx <= 0.55d && adz <= 0.55d) {
                return true;
            }
            //Short horizontal dead branches near the top
            if (relY == h - 2 && ((adx <= 2.1d && adz <= 0.55d) || (adz <= 2.1d && adx <= 0.55d))) {
                return true;
            }
            if (relY == h - 1 && ((adx >= 1.5d && adx <= 2.5d && adz <= 0.55d) || (adz >= 1.5d && adz <= 2.5d && adx <= 0.55d))) {
                return true;
            }
            return false;
        } else if (level == 1) {
            return rx >= -1.0d && rx < 1.0d && rz >= -1.0d && rz < 1.0d;
        }
        return false;
    }

    private void prepareSacredOakLobes(int tx, int tz, int h, float crownR) {
        long sh = hashCell(0x5341435245444F4BL, tx, tz);
        long sh2 = hashCell(0x4F414B4C4F424553L, tx, tz);
        long sh3 = hashCell(0x5341435245444252L, tx, tz);
        double baseAngle = ((sh & 0xFFFFL) / 65536.0d) * (2.0d * PI);

        //Lower-mid ring (5 wide spreading bough clusters around the tree)
        for (int k = 0; k < 5; k++) {
            double j1 = (((sh >>> (16 + k * 9)) & 0xFFL) / 256.0d);
            double j2 = (((sh2 >>> (k * 10)) & 0xFFL) / 256.0d);
            double ang = baseAngle + k * (2.0d * PI / 5.0d) + (j1 - 0.5d) * 0.45d;
            double dist = crownR * (0.58d + 0.16d * j2);
            this.sacredLobeX[k] = cos(ang) * dist;
            this.sacredLobeZ[k] = sin(ang) * dist;
            this.sacredLobeY[k] = h * (0.44d + 0.14d * j1);
            double lr = crownR * (0.42d + 0.08d * j2);
            double lry = max(4.2d, h * (0.16d + 0.04d * j1));
            this.sacredLobeInvR2[k] = 1.0d / (lr * lr);
            this.sacredLobeInvRY2[k] = 1.0d / (lry * lry);
        }

        //Upper broad shoulder ring (4 wide crown clusters)
        for (int k = 5; k < SACRED_LOBE_COUNT; k++) {
            int u = k - 5;
            double j1 = (((sh3 >>> (u * 8)) & 0xFFL) / 256.0d);
            double j2 = (((sh3 >>> (32 + u * 8)) & 0xFFL) / 256.0d);
            double ang = baseAngle + (PI * 0.25d) + u * (PI * 0.5d) + (j1 - 0.5d) * 0.45d;
            double dist = crownR * (0.42d + 0.16d * j2);
            this.sacredLobeX[k] = cos(ang) * dist;
            this.sacredLobeZ[k] = sin(ang) * dist;
            this.sacredLobeY[k] = h * (0.74d + 0.10d * j1);
            double lr = crownR * (0.42d + 0.08d * j2);
            double lry = max(3.8d, h * (0.14d + 0.04d * j1));
            this.sacredLobeInvR2[k] = 1.0d / (lr * lr);
            this.sacredLobeInvRY2[k] = 1.0d / (lry * lry);
        }
    }

    private double evaluateCrownDensity(
            int shape, int relY, int h, float crownR, double rx, double rz, double adx, double adz, double horizDist, double horizDistSq,
            double invStep, boolean mega, int level) {
        switch (shape) {
            case SHAPE_SPRUCE: {
                int baseOff = mega ? max(5, h / 3) : (level >= 1 ? 1 : max(1, h / 5));
                int topOff = (level == 2 && !mega) ? (h + 2) : (h + 1);
                if (relY < baseOff || relY > topOff) {
                    return -1.0d;
                }
                double t = (double) (relY - baseOff) / max(1.0d, (double) (topOff - baseOff));
                double localR;
                if (level == 2 && !mega) {
                    localR = crownR * (1.0d - 0.65d * t) + 0.75d;
                } else if (level == 1) {
                    localR = crownR * (1.0d - 0.78d * t) + 0.65d;
                } else {
                    localR = crownR * (1.0d - 0.85d * t) + 0.45d;
                }
                return (localR - horizDist) * invStep;
            }
            case SHAPE_REDWOOD: {
                //High-set tiered conifer crown on top ~48% of a towering redwood
                int baseOff = (level == 2 && !mega) ? max(3, (int) (h * 0.42d)) : max(4, (int) (h * 0.48d));
                if (relY < baseOff || relY > h + 2) {
                    return -1.0d;
                }
                double t = (double) (relY - baseOff) / max(1.0d, (double) (h + 2 - baseOff));
                if (level == 2 && !mega) {
                    double localR = crownR * (1.0d - 0.65d * t) + 0.75d;
                    return (localR - horizDist) * invStep;
                }
                double baseTaper = min(1.0d, (relY - baseOff + 1) / 3.0d);
                double tier = (level <= 1) ? (1.0d + 0.10d * sin(relY * 1.35d)) : 1.0d;
                double localR = crownR * baseTaper * (1.0d - 0.82d * t) * tier + 0.65d;
                return (localR - horizDist) * invStep;
            }
            case SHAPE_SACRED_OAK: {
                //Broad sprawling 9-lobed Sacred Oak crown starting around ~24% height
                if (relY < max(5, (int) (h * 0.24d)) || relY > h + 3) {
                    return -1.0d;
                }
                double cy = h * 0.62d;
                double ry = max(6.0d, h * 0.33d);
                double coreR = crownR * 0.94d;
                double dyCore = (relY - cy) / ry;
                double best = 1.0d - sqrt(horizDistSq / (coreR * coreR) + dyCore * dyCore);
                for (int k = 0; k < SACRED_LOBE_COUNT; k++) {
                    double ldx = rx - this.sacredLobeX[k];
                    double ldz = rz - this.sacredLobeZ[k];
                    double ldy = relY - this.sacredLobeY[k];
                    double dLobe = 1.0d - sqrt((ldx * ldx + ldz * ldz) * this.sacredLobeInvR2[k] + ldy * ldy * this.sacredLobeInvRY2[k]);
                    if (dLobe > best) {
                        best = dLobe;
                    }
                }
                if (level <= 1) {
                    best += 0.06d * sin(rx * 0.80d + relY * 0.60d) * cos(rz * 0.80d - relY * 0.50d);
                }
                return best * 1.45d;
            }
            case SHAPE_PALM: {
                //Star/cross frond crown right at top of trunk
                int minY = level == 2 ? (h - 3) : (h - 2);
                if (relY < minY || relY > h + 2) {
                    return -1.0d;
                }
                if (level >= 1) {
                    //Smooth broad palm umbrella at L1/L2 so fronds never alias away
                    double localR = (relY == h + 2) ? crownR * 0.55d : (relY == h + 1 ? crownR * 0.85d : crownR);
                    return (localR - horizDist) * invStep;
                }
                //L0: crisp cardinal frond silhouette + central cap
                double capR = (relY >= h && relY <= h + 1) ? 1.8d : 0.8d;
                double capD = (capR - horizDist);
                double frondD = -1.0d;
                if (relY >= h - 1 && relY <= h + 1) {
                    double minAxis = min(adx, adz);
                    double maxAxis = max(adx, adz);
                    double reach = (relY == h) ? crownR : (crownR - 0.4d);
                    if (minAxis <= 1.05d && maxAxis <= reach) {
                        frondD = min(1.05d - minAxis, reach - maxAxis);
                    }
                    //Diagonal corner fronds at relY == h
                    if (relY == h && adx <= 2.3d && adz <= 2.3d && abs(adx - adz) <= 0.9d) {
                        frondD = max(frondD, 0.8d);
                    }
                }
                return max(capD, frondD) * invStep;
            }
            case SHAPE_BAMBOO: {
                //Tall slender stalk with narrow tufted upper spire (Bamboo & Tall Eucalyptus)
                int baseOff = (level == 2) ? max(2, h - max(4, (int) (h * 0.45d))) : max(3, (int) (h * 0.58d));
                if (relY < baseOff || relY > h + 1) {
                    return -1.0d;
                }
                double t = (double) (relY - baseOff) / max(1.0d, (double) (h + 1 - baseOff));
                double env = sin(min(1.0d, t * 0.85d + 0.15d) * PI);
                double localR = (level == 2)
                        ? (crownR * (0.75d + 0.35d * env) + 0.45d)
                        : (crownR * (0.45d + 0.65d * env) + (level == 1 ? 0.35d : 0.15d));
                return (localR - horizDist) * invStep;
            }
            case SHAPE_POPLAR: {
                //BOP GeneratorProfileTree.TreeProfile.POPLAR flame/teardrop silhouette
                int baseOff = max(2, h / 3);
                if (relY < baseOff || relY > h + 1) {
                    return -1.0d;
                }
                double x = (double) (relY - baseOff) / max(1.0d, (double) (h + 1 - baseOff));
                if (level == 2) {
                    //Keep poplars reliably visible across all 64 L2 3D grid phases while preserving taller taper
                    double localR = (x >= 0.85d) ? crownR * 0.82d : max(3.15d, crownR * (0.95d - 0.15d * x));
                    return (localR - horizDist) * invStep;
                }
                if (x <= 0.02d || x >= 0.99d) {
                    return (0.75d - horizDist) * invStep;
                }
                double profile = 0.6667d * x * (1.0d / (x * x + 0.08173d) - 0.9244d);
                double localR = max(0.55d, crownR * profile * 0.58d) + (level == 1 ? 0.55d : 0.25d);
                return (localR - horizDist) * invStep;
            }
            case SHAPE_PINE: {
                //Tall bare trunk + tiered conical-cylindrical crown (BOP Pine)
                int baseOff = (level == 2) ? max(2, (int) (h * 0.30d)) : max(3, (int) (h * 0.34d));
                if (relY < baseOff || relY > h + 1) {
                    return -1.0d;
                }
                double t = (double) (relY - baseOff) / max(1.0d, (double) (h + 1 - baseOff));
                if (level == 2) {
                    double localR = crownR * (1.0d - 0.55d * t) + 0.75d;
                    return (localR - horizDist) * invStep;
                }
                double tier = (level == 0 && ((relY & 1) == 0)) ? 1.15d : 0.92d;
                double localR = crownR * (1.0d - 0.65d * t) * tier + (level == 1 ? 0.55d : 0.35d);
                return (localR - horizDist) * invStep;
            }
            case SHAPE_MANGROVE: {
                //Flat wide mangrove umbrella disc
                int minY = (level == 2) ? (h - 3) : (h - 2);
                int maxY = (level >= 1) ? (h + 1) : h;
                if (relY < minY || relY > maxY) {
                    return -1.0d;
                }
                double localR;
                if (level == 0) {
                    localR = (relY == h) ? crownR * 0.85d : crownR;
                } else if (level == 1) {
                    localR = (relY == h + 1) ? crownR * 0.68d : crownR;
                } else {
                    localR = (relY == h + 1) ? crownR * 0.72d : crownR;
                }
                return (localR - horizDist) * invStep;
            }
            case SHAPE_BAYOU: {
                //Tall swamp/willow trunk with moderately rounded broad umbrella crown
                int baseOff = (level == 2)
                        ? max(2, h - max(4, (int) (h * 0.36d)))
                        : max(3, h - max(3, (int) (h * 0.30d)));
                int topOff = (level == 2) ? (h + 1) : h;
                if (relY < baseOff || relY > topOff) {
                    return -1.0d;
                }
                double t = (double) (relY - baseOff) / max(1.0d, (double) (topOff - baseOff));
                double localR = (level == 2)
                        ? (crownR * (1.0d - 0.25d * t * t) + 0.55d)
                        : (crownR * (1.0d - 0.28d * t * t) + (level == 1 ? 0.35d : 0.15d));
                return (localR - horizDist) * invStep;
            }
            case SHAPE_BUSH: {
                //Low leafy mound sitting on the ground
                double ry = max(1.4d, h * 0.85d);
                double cy = 0.6d;
                if (relY < -1 || relY > h + 1) {
                    return -1.0d;
                }
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                return (1.0d - norm) * 1.4d;
            }
            case SHAPE_ACACIA: {
                int minY = level == 2 ? (h - 3) : (h - 2);
                if (relY < minY || relY > h + 1) {
                    return -1.0d;
                }
                double localR = (relY == h + 1) ? crownR * 0.55d : crownR;
                return (localR - horizDist) * invStep;
            }
            case SHAPE_MUSHROOM_RED: {
                //Deep domed red mushroom cap (height ~4 blocks)
                int minY = level == 2 ? (h - 4) : (h - 3);
                if (relY < minY || relY > h + 2) {
                    return -1.0d;
                }
                double cy = h - 1.2d;
                double ry = level == 2 ? 3.25d : 2.3d;
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                return (1.0d - norm) * 1.45d;
            }
            case SHAPE_MUSHROOM_BROWN: {
                //Wide flat umbrella brown mushroom cap (diameter ~7)
                int minY = level == 2 ? (h - 3) : (level == 1 ? (h - 2) : (h - 1));
                if (relY < minY || relY > h + 1) {
                    return -1.0d;
                }
                double localR = (relY == h + 1) ? crownR * 0.45d : crownR;
                return (localR - horizDist) * invStep;
            }
            case SHAPE_BIG_FLOWER_RED: {
                //BOP Giant Red Flower: cup/tulip petal crown at relY = 4..8
                if (relY < 4 || relY > 8) {
                    return -1.0d;
                }
                if (level >= 1) {
                    //Full bright red tulip cup silhouette at L1/L2
                    double localR = (relY <= 4) ? crownR * (level == 2 ? 0.85d : 0.70d) : crownR;
                    return (localR - horizDist) * invStep;
                }
                //L0: exact tulip cup widening upward + 4 tall outer petal tips at relY=7..8
                if (relY == 4) {
                    return (1.45d - horizDist) * invStep;
                } else if (relY == 5) {
                    return (2.45d - horizDist) * invStep;
                } else if (relY == 6) {
                    return (2.75d - horizDist) * invStep;
                } else {
                    //relY == 7 or 8: 4 upturned petals along cardinal axes
                    double reach = (relY == 7) ? 2.55d : 3.35d;
                    double inner = (relY == 7) ? 1.45d : 2.25d;
                    if ((adx <= 0.85d && adz >= inner && adz <= reach)
                            || (adz <= 0.85d && adx >= inner && adx <= reach)) {
                        return 0.95d;
                    }
                    return -1.0d;
                }
            }
            case SHAPE_BIG_FLOWER_YELLOW: {
                //BOP Giant Yellow Flower: wide flat sunflower/daisy disc at relY = 4..6 (expanded at L2 so step=4 never skips it)
                int minY = level == 2 ? 3 : 4;
                int maxY = level == 2 ? 7 : 6;
                if (relY < minY || relY > maxY) {
                    return -1.0d;
                }
                if (level >= 1) {
                    double localR = (level == 2 || relY == 5) ? crownR : crownR * 0.85d;
                    return (localR - horizDist) * invStep;
                }
                //L0: crisp sunflower disc
                if (relY == 4) {
                    return (2.35d - horizDist) * invStep;
                } else if (relY == 5) {
                    return (2.95d - horizDist) * invStep;
                } else {
                    //relY == 6: center bud + 4 cardinal outer tips
                    if (horizDist <= 0.85d) {
                        return 0.95d;
                    }
                    if ((adx <= 0.75d && adz >= 2.25d && adz <= 3.35d)
                            || (adz <= 0.75d && adx >= 2.25d && adx <= 3.35d)) {
                        return 0.95d;
                    }
                    return -1.0d;
                }
            }
            case SHAPE_JUNGLE: {
                double cy = h - 1.0d;
                double ry = mega ? 3.5d : (level == 2 ? 3.25d : 2.5d);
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
            case SHAPE_DEAD: {
                //Only reached when dying_tree has dead leaves
                double ry = (level == 2) ? max(3.25d, crownR * 0.85d) : max(1.8d, crownR * 0.75d);
                double cy = h - 1.0d;
                if (relY < cy - ry - 1.0d || relY > cy + ry + 1.0d) {
                    return -1.0d;
                }
                double dy = (relY - cy) / ry;
                double norm = sqrt(horizDistSq / (crownR * crownR) + dy * dy);
                return (1.0d - norm) * 1.25d;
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
                //SHAPE_OAK
                double ry = (level == 2) ? max(3.25d, crownR * 0.90d) : max(level == 1 ? 2.6d : 2.2d, crownR * 0.90d);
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

    public double canopyHeight(int vanillaBiomeId, int wx, int wz, double surfY) {
        BiomeTreeProfile p = this.getProfile(vanillaBiomeId);
        if (p == null || p.canopyHeight <= 0.0f || p.canopyCoverage <= 0.0f) {
            return 0.0d;
        }
        double minWaterY = p.allowShallowWater ? (this.seaLevel - p.maxWaterDepth) : (this.seaLevel + 0.5d);
        if (surfY < minWaterY || surfY < p.minGroundY || surfY > p.maxGroundY) {
            return 0.0d;
        }

        double patch = valueNoise2D(this.worldSeed ^ 0x43414E4F5059L, wx * (1.0d / 28.0d), wz * (1.0d / 28.0d));
        if (patch > p.canopyCoverage) {
            return 0.0d;
        }
        //Smoothly taper canopy height near clearing edges so tall forests (Redwood, Sacred Springs) don't form sheer cliffs at L4+
        double edgeMargin = min(0.15d, p.canopyCoverage * 0.5d);
        double edgeT = edgeMargin > 0.0d ? min(1.0d, (p.canopyCoverage - patch) / edgeMargin) : 1.0d;
        double edgeFade = edgeT * edgeT * (3.0d - 2.0d * edgeT);

        double bump = valueNoise2D(this.worldSeed ^ 0x545245454255L, wx * (1.0d / 16.0d), wz * (1.0d / 16.0d));
        double h = p.canopyHeight * (0.65d + 0.55d * bump) * edgeFade;

        //Add towering canopy domes for giant-tree biomes (Redwood Forest, Sacred Springs, Coniferous Forest)
        //  Use 28-block period (> L4 step=16) to avoid single-vertex Nyquist spikes
        if (p.giantCanopyExtra > 0.0f) {
            double peak = valueNoise2D(this.worldSeed ^ 0x4749414E5443414EL, wx * (1.0d / 28.0d), wz * (1.0d / 28.0d));
            if (peak > 0.52d) {
                double pt = (peak - 0.52d) / 0.48d;
                h += p.giantCanopyExtra * (pt * pt * (3.0d - 2.0d * pt)) * edgeFade;
            }
        }
        return h;
    }

    public int canopyLeafState(int vanillaBiomeId, int wx, int wz) {
        BiomeTreeProfile p = this.getProfile(vanillaBiomeId);
        if (p == null || p.canopyLeaves == null || p.canopyLeaves.length == 0) {
            return 0;
        }
        if (p.canopyLeaves.length == 1) {
            return p.canopyLeaves[0];
        }
        double v = valueNoise2D(this.worldSeed ^ 0x414C544C4541L, wx * (1.0d / 20.0d), wz * (1.0d / 20.0d));
        int idx = min(p.canopyLeaves.length - 1, (int) (v * p.canopyLeaves.length));
        return p.canopyLeaves[idx];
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

    // ==================== IMMUTABLE BIOME PROFILE TABLE BUILDER ====================

    /**
     * Builds the immutable per-vanilla-biome-ID tree/feature profile table once at world initialization.
     * Covers every Biomes O' Plenty overworld biome and every vanilla biome that spawns in BOP worlds.
     */
    public static BiomeTreeProfile[] buildProfileTable(int arrayLen, @NonNull BOPRoughStates1_12 bop) {
        BiomeTreeProfile[] table = new BiomeTreeProfile[arrayLen];
        VanillaRoughStates1_12 v = bop.vanilla;

        // ---------- 1. VANILLA BIOMES (same tuned profiles as VanillaRoughTrees1_12 + BOP extensions) ----------
        BiomeTreeProfile vForest = profile(0.72f, new TreeVariant[]{
                variant(4, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 8, 2.6f, 0.6f, 1),
                variant(1, SHAPE_OAK, v.birchLog, v.birchLeaves, 5, 8, 2.6f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.5f, 0.86f, 0.0f, new int[]{v.oakLeaves, v.oakLeaves, v.oakLeaves, v.oakLeaves, v.birchLeaves});
        regVanilla(table, Biomes.FOREST, vForest);
        regVanilla(table, Biomes.FOREST_HILLS, vForest);

        //BOP BiomeExtFlowerForest adds Flowering Oak trees to Flower Forest (MUTATED_FOREST)
        BiomeTreeProfile vFlowerForest = profile(0.72f, new TreeVariant[]{
                variant(5, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 8, 2.6f, 0.6f, 1),
                variant(2, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 5, 8, 2.6f, 0.6f, 1),
                variant(2, SHAPE_OAK, v.birchLog, v.birchLeaves, 5, 8, 2.6f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.5f, 0.86f, 0.0f, new int[]{v.oakLeaves, v.oakLeaves, bop.floweringLeaves, v.birchLeaves});
        regVanilla(table, Biomes.MUTATED_FOREST, vFlowerForest);

        BiomeTreeProfile vBirch = profile(0.72f, new TreeVariant[]{
                variant(1, SHAPE_OAK, v.birchLog, v.birchLeaves, 5, 8, 2.6f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.0f, 0.86f, 0.0f, new int[]{v.birchLeaves});
        BiomeTreeProfile vTallBirch = profile(0.72f, new TreeVariant[]{
                variant(1, SHAPE_OAK, v.birchLog, v.birchLeaves, 8, 12, 2.7f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 7.5f, 0.86f, 0.0f, new int[]{v.birchLeaves});
        regVanilla(table, Biomes.BIRCH_FOREST, vBirch);
        regVanilla(table, Biomes.BIRCH_FOREST_HILLS, vBirch);
        regVanilla(table, Biomes.MUTATED_BIRCH_FOREST, vTallBirch);
        regVanilla(table, Biomes.MUTATED_BIRCH_FOREST_HILLS, vTallBirch);

        BiomeTreeProfile vRoofed = profile(0.88f, new TreeVariant[]{
                variant(13, SHAPE_DARK_OAK, v.darkOakLog, v.darkOakLeaves, 6, 8, 3.7f, 0.5f, 2),
                variant(1, SHAPE_MUSHROOM_RED, v.mushroomStem, v.redMushroomCap, 5, 7, 2.8f, 0.4f, 1),
                variant(1, SHAPE_MUSHROOM_BROWN, v.mushroomStem, v.brownMushroomCap, 5, 7, 3.2f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.5f, 0.97f, 0.0f, new int[]{v.darkOakLeaves});
        regVanilla(table, Biomes.ROOFED_FOREST, vRoofed);
        regVanilla(table, Biomes.MUTATED_ROOFED_FOREST, vRoofed);

        BiomeTreeProfile vTaiga = profile(0.66f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 7, 12, 2.8f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.5f, 0.82f, 0.0f, new int[]{v.spruceLeaves});
        regVanilla(table, Biomes.TAIGA, vTaiga);
        regVanilla(table, Biomes.TAIGA_HILLS, vTaiga);
        regVanilla(table, Biomes.COLD_TAIGA, vTaiga);
        regVanilla(table, Biomes.COLD_TAIGA_HILLS, vTaiga);
        regVanilla(table, Biomes.MUTATED_TAIGA, vTaiga);
        regVanilla(table, Biomes.MUTATED_TAIGA_COLD, vTaiga);

        BiomeTreeProfile vMegaTaiga = profile(0.54f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 8, 13, 3.0f, 0.6f, 1)
        }, 0.55f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 17, 26, 4.4f, 0.8f, 2)
        }, false, 0.0f, 0, 220, 10.5f, 0.85f, 6.0f, new int[]{v.spruceLeaves});
        regVanilla(table, Biomes.REDWOOD_TAIGA, vMegaTaiga);
        regVanilla(table, Biomes.REDWOOD_TAIGA_HILLS, vMegaTaiga);
        regVanilla(table, Biomes.MUTATED_REDWOOD_TAIGA, vMegaTaiga);
        regVanilla(table, Biomes.MUTATED_REDWOOD_TAIGA_HILLS, vMegaTaiga);

        BiomeTreeProfile vJungle = profile(0.80f, new TreeVariant[]{
                variant(5, SHAPE_JUNGLE, v.jungleLog, v.jungleLeaves, 7, 12, 3.4f, 0.7f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.jungleLeaves, 6, 9, 2.8f, 0.6f, 1)
        }, 0.55f, new TreeVariant[]{
                variant(1, SHAPE_JUNGLE, v.jungleLog, v.jungleLeaves, 18, 28, 5.0f, 0.9f, 2)
        }, false, 0.0f, 0, 220, 12.0f, 0.96f, 8.0f, new int[]{v.jungleLeaves});
        regVanilla(table, Biomes.JUNGLE, vJungle);
        regVanilla(table, Biomes.JUNGLE_HILLS, vJungle);
        regVanilla(table, Biomes.MUTATED_JUNGLE, vJungle);

        BiomeTreeProfile vJungleEdge = profile(0.26f, new TreeVariant[]{
                variant(1, SHAPE_JUNGLE, v.jungleLog, v.jungleLeaves, 6, 10, 2.8f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.5f, 0.26f, 0.0f, new int[]{v.jungleLeaves});
        regVanilla(table, Biomes.JUNGLE_EDGE, vJungleEdge);
        regVanilla(table, Biomes.MUTATED_JUNGLE_EDGE, vJungleEdge);

        //BOP BiomeExtSwampland adds Willow trees to vanilla Swampland
        BiomeTreeProfile vSwamp = profile(0.28f, new TreeVariant[]{
                variant(4, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 8, 3.1f, 0.6f, 1),
                variant(1, SHAPE_BAYOU, bop.willowLog, bop.willowLeaves, 8, 12, 3.3f, 0.6f, 1)
        }, 0.0f, null, true, 1.5f, 0, 220, 5.0f, 0.26f, 0.0f, new int[]{v.oakLeaves, v.oakLeaves, bop.willowLeaves});
        regVanilla(table, Biomes.SWAMPLAND, vSwamp);
        regVanilla(table, Biomes.MUTATED_SWAMPLAND, vSwamp);

        BiomeTreeProfile vSavanna = profile(0.16f, new TreeVariant[]{
                variant(1, SHAPE_ACACIA, v.acaciaLog, v.acaciaLeaves, 6, 9, 3.2f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 4.5f, 0.16f, 0.0f, new int[]{v.acaciaLeaves});
        regVanilla(table, Biomes.SAVANNA, vSavanna);
        regVanilla(table, Biomes.SAVANNA_PLATEAU, vSavanna);
        regVanilla(table, Biomes.MUTATED_SAVANNA, vSavanna);
        regVanilla(table, Biomes.MUTATED_SAVANNA_ROCK, vSavanna);

        BiomeTreeProfile vHillsTrees = profile(0.36f, new TreeVariant[]{
                variant(2, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 6, 10, 2.5f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 8, 2.5f, 0.5f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.0f, 0.34f, 0.0f, new int[]{v.spruceLeaves, v.spruceLeaves, v.oakLeaves});
        regVanilla(table, Biomes.EXTREME_HILLS_WITH_TREES, vHillsTrees);
        regVanilla(table, Biomes.MUTATED_EXTREME_HILLS_WITH_TREES, vHillsTrees);

        BiomeTreeProfile vMesaForest = profile(0.36f, new TreeVariant[]{
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 8, 2.5f, 0.5f, 1)
        }, 0.0f, null, false, 0.0f, 84, 220, 5.0f, 0.35f, 0.0f, new int[]{v.oakLeaves});
        regVanilla(table, Biomes.MESA_ROCK, vMesaForest);
        regVanilla(table, Biomes.MUTATED_MESA_ROCK, vMesaForest);

        BiomeTreeProfile vMushroom = profile(0.15f, new TreeVariant[]{
                variant(1, SHAPE_MUSHROOM_RED, v.mushroomStem, v.redMushroomCap, 5, 8, 2.8f, 0.4f, 1),
                variant(1, SHAPE_MUSHROOM_BROWN, v.mushroomStem, v.brownMushroomCap, 5, 8, 3.3f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 0.0f, 0.0f, 0.0f, null);
        regVanilla(table, Biomes.MUSHROOM_ISLAND, vMushroom);
        regVanilla(table, Biomes.MUSHROOM_ISLAND_SHORE, vMushroom);

        // ---------- 2. BIOMES O' PLENTY OVERWORLD BIOMES (by ResourceLocation path) ----------
        Map<String, BiomeTreeProfile> bopMap = new HashMap<>();

        //Bamboo Forest: very dense tall bamboo stalks + bamboo foliage
        bopMap.put("bamboo_forest", profile(0.90f, new TreeVariant[]{
                variant(3, SHAPE_BAMBOO, bop.bambooStem, bop.bambooLeaves, 11, 20, 2.0f, 0.4f, 1),
                variant(1, SHAPE_BAMBOO, bop.bambooStem, bop.bambooLeaves, 6, 11, 1.7f, 0.3f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 12.0f, 0.94f, 0.0f, new int[]{bop.bambooLeaves}));

        //Bayou: Willow trees rising from shallow water
        bopMap.put("bayou", profile(0.58f, new TreeVariant[]{
                variant(3, SHAPE_BAYOU, bop.willowLog, bop.willowLeaves, 7, 13, 3.1f, 0.6f, 1),
                variant(1, SHAPE_BAYOU, bop.willowLog, bop.willowLeaves, 11, 18, 3.7f, 0.7f, 1)
        }, 0.0f, null, true, 2.0f, 0, 220, 8.0f, 0.68f, 0.0f, new int[]{bop.willowLeaves}));

        //Bog: sparse dark oak / oak bog trees + Giant Brown Mushrooms
        bopMap.put("bog", profile(0.28f, new TreeVariant[]{
                variant(3, SHAPE_OAK, v.darkOakLog, v.darkOakLeaves, 4, 7, 2.4f, 0.5f, 1),
                variant(3, SHAPE_OAK, v.oakLog, v.oakLeaves, 4, 7, 2.4f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 9, 14, 3.4f, 0.6f, 1),
                variant(2, SHAPE_MUSHROOM_BROWN, v.mushroomStem, v.brownMushroomCap, 4, 6, 3.3f, 0.4f, 1)
        }, 0.0f, null, true, 1.5f, 0, 220, 4.5f, 0.28f, 0.0f, new int[]{v.darkOakLeaves, v.oakLeaves}));

        //Boreal Forest: Spruce + Yellow Autumn Birch + Oak
        bopMap.put("boreal_forest", profile(0.70f, new TreeVariant[]{
                variant(5, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 10, 18, 3.0f, 0.6f, 1),
                variant(4, SHAPE_OAK, v.birchLog, bop.yellowAutumnLeaves, 8, 13, 3.2f, 0.6f, 1),
                variant(3, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 9, 2.6f, 0.5f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 8.5f, 0.84f, 0.0f, new int[]{v.spruceLeaves, v.spruceLeaves, bop.yellowAutumnLeaves, v.oakLeaves}));

        //Brushland: Ebony trees + small Acacia + bushes
        bopMap.put("brushland", profile(0.45f, new TreeVariant[]{
                variant(3, SHAPE_OAK, bop.ebonyLog, bop.ebonyLeaves, 5, 10, 2.7f, 0.6f, 1),
                variant(2, SHAPE_ACACIA, v.acaciaLog, v.acaciaLeaves, 4, 6, 2.7f, 0.5f, 1),
                variant(2, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 4.5f, 0.42f, 0.0f, new int[]{bop.ebonyLeaves, v.acaciaLeaves, v.oakLeaves}));

        //Chaparral: low oak bushes/scrub
        bopMap.put("chaparral", profile(0.32f, new TreeVariant[]{
                variant(1, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 2.5f, 0.28f, 0.0f, new int[]{v.oakLeaves}));

        //Cherry Blossom Grove: iconic Pink & White Cherry trees
        bopMap.put("cherry_blossom_grove", profile(0.42f, new TreeVariant[]{
                variant(6, SHAPE_OAK, bop.cherryLog, bop.pinkCherryLeaves, 6, 11, 3.3f, 0.7f, 1),
                variant(4, SHAPE_OAK, bop.cherryLog, bop.whiteCherryLeaves, 6, 11, 3.3f, 0.7f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 7.0f, 0.58f, 0.0f, new int[]{bop.pinkCherryLeaves, bop.pinkCherryLeaves, bop.whiteCherryLeaves}));

        //Coniferous Forest: Fir + Mega Fir (up to 40 blocks tall!)
        bopMap.put("coniferous_forest", profile(0.58f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, bop.firLog, bop.firLeaves, 8, 22, 3.1f, 0.7f, 1)
        }, 0.62f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, bop.firLog, bop.firLeaves, 22, 38, 4.8f, 0.9f, 2)
        }, false, 0.0f, 0, 220, 13.0f, 0.86f, 10.0f, new int[]{bop.firLeaves}));

        //Snowy Coniferous Forest: Fir + Mega Fir (up to 40 blocks tall!)
        bopMap.put("snowy_coniferous_forest", profile(0.56f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, bop.firLog, bop.firLeaves, 8, 22, 3.1f, 0.7f, 1)
        }, 0.56f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, bop.firLog, bop.firLeaves, 22, 38, 4.8f, 0.9f, 2)
        }, false, 0.0f, 0, 220, 12.5f, 0.84f, 10.0f, new int[]{bop.firLeaves}));

        //Dead Forest: Dying trees (dead leaves) + Spruce + bare Dead trees
        bopMap.put("dead_forest", profile(0.38f, new TreeVariant[]{
                variant(5, SHAPE_DEAD, v.oakLog, bop.deadLeaves, 6, 12, 2.6f, 0.6f, 1),
                variant(3, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 7, 15, 2.7f, 0.5f, 1),
                variant(3, SHAPE_OAK, v.oakLog, bop.deadLeaves, 5, 8, 2.5f, 0.5f, 1),
                variant(1, SHAPE_DEAD, bop.deadLog, 0, 6, 12, 2.2f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.0f, 0.45f, 0.0f, new int[]{bop.deadLeaves, bop.deadLeaves, v.spruceLeaves}));

        //Eucalyptus Forest: towering Eucalyptus (15..30 tall) over dense Oak bush understory!
        bopMap.put("eucalyptus_forest", profile(0.72f, new TreeVariant[]{
                variant(1, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.2f, 0.5f, 1)
        }, 0.68f, new TreeVariant[]{
                variant(1, SHAPE_BAMBOO, bop.eucalyptusLog, bop.eucalyptusLeaves, 16, 30, 3.4f, 0.7f, 1)
        }, false, 0.0f, 0, 220, 9.0f, 0.82f, 12.0f, new int[]{v.oakLeaves, bop.eucalyptusLeaves, bop.eucalyptusLeaves}));

        //Fen: Dark Oak bog forest + dead-leaf oaks
        bopMap.put("fen", profile(0.56f, new TreeVariant[]{
                variant(7, SHAPE_OAK, v.darkOakLog, v.darkOakLeaves, 7, 12, 3.2f, 0.6f, 1),
                variant(1, SHAPE_OAK, v.oakLog, bop.deadLeaves, 5, 9, 2.4f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.birchLog, v.birchLeaves, 4, 7, 2.2f, 0.4f, 1)
        }, 0.0f, null, true, 1.5f, 0, 220, 7.0f, 0.68f, 0.0f, new int[]{v.darkOakLeaves, v.darkOakLeaves, bop.deadLeaves}));

        //Flower Island: Iconic GIANT RED & YELLOW FLOWERS + flowering bushes!
        bopMap.put("flower_island", profile(0.32f, new TreeVariant[]{
                variant(2, SHAPE_BIG_FLOWER_RED, bop.giantFlowerStem, bop.redBigFlowerPetal, 8, 8, 2.9f, 0.2f, 1),
                variant(2, SHAPE_BIG_FLOWER_YELLOW, bop.giantFlowerStem, bop.yellowBigFlowerPetal, 6, 6, 3.0f, 0.2f, 1),
                variant(2, SHAPE_BUSH, v.oakLog, bop.floweringLeaves, 2, 3, 2.1f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 0.0f, 0.0f, 0.0f, null));

        //Grove: Tall narrow Birch & Dark Oak Poplars + flowering bushes
        bopMap.put("grove", profile(0.42f, new TreeVariant[]{
                variant(2, SHAPE_POPLAR, v.birchLog, v.birchLeaves, 9, 18, 2.6f, 0.5f, 1),
                variant(2, SHAPE_POPLAR, v.darkOakLog, v.darkOakLeaves, 7, 14, 2.5f, 0.5f, 1),
                variant(1, SHAPE_BUSH, v.oakLog, bop.floweringLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 8.0f, 0.52f, 0.0f, new int[]{v.birchLeaves, v.darkOakLeaves}));

        //Land of Lakes: Very dense Oak / Spruce / Birch forest
        bopMap.put("land_of_lakes", profile(0.84f, new TreeVariant[]{
                variant(5, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 9, 2.7f, 0.6f, 1),
                variant(3, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 7, 13, 2.8f, 0.6f, 1),
                variant(1, SHAPE_OAK, v.birchLog, v.birchLeaves, 5, 9, 2.6f, 0.5f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 7.0f, 0.90f, 0.0f, new int[]{v.oakLeaves, v.oakLeaves, v.spruceLeaves, v.birchLeaves}));

        //Lavender Fields: light purple Jacaranda & Flowering Oak groves (like Savanna density)
        bopMap.put("lavender_fields", profile(0.15f, new TreeVariant[]{
                variant(3, SHAPE_OAK, bop.jacarandaLog, bop.jacarandaLeaves, 5, 8, 2.6f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 6, 10, 3.0f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 4.5f, 0.16f, 0.0f, new int[]{bop.jacarandaLeaves, bop.jacarandaLeaves, bop.floweringLeaves}));

        //Lush Desert: Acacia big trees + low oak bushes strictly in low oasis valleys (Y=62..68 in BOP, not on high clay mesas!)
        bopMap.put("lush_desert", profile(0.32f, new TreeVariant[]{
                variant(3, SHAPE_ACACIA, v.acaciaLog, v.acaciaLeaves, 6, 11, 3.3f, 0.6f, 1),
                variant(3, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.0f, 0.4f, 1),
                variant(1, SHAPE_DEAD, bop.deadLog, 0, 5, 9, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 62, 69, 4.5f, 0.30f, 0.0f, new int[]{v.acaciaLeaves, v.oakLeaves}));

        //Lush Swamp: Tall broad swamp oaks in shallow water
        bopMap.put("lush_swamp", profile(0.52f, new TreeVariant[]{
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 8, 12, 3.3f, 0.6f, 1)
        }, 0.0f, null, true, 2.0f, 0, 220, 7.5f, 0.64f, 0.0f, new int[]{v.oakLeaves}));

        //Mangrove: Flat-topped Mangrove trees standing in shallow water
        bopMap.put("mangrove", profile(0.55f, new TreeVariant[]{
                variant(1, SHAPE_MANGROVE, bop.mangroveLog, bop.mangroveLeaves, 7, 10, 2.9f, 0.4f, 1)
        }, 0.0f, null, true, 3.5f, 0, 220, 7.0f, 0.65f, 0.0f, new int[]{bop.mangroveLeaves}));

        //Maple Woods: Dense crimson Maple forest + occasional Spruce
        bopMap.put("maple_woods", profile(0.80f, new TreeVariant[]{
                variant(5, SHAPE_OAK, v.oakLog, bop.mapleLeaves, 5, 10, 2.9f, 0.6f, 1),
                variant(1, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 10, 18, 2.9f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 7.5f, 0.88f, 0.0f, new int[]{bop.mapleLeaves, bop.mapleLeaves, bop.mapleLeaves, v.spruceLeaves}));

        //Meadow: Moderate Spruce groves + Oak bushes
        bopMap.put("meadow", profile(0.24f, new TreeVariant[]{
                variant(2, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 7, 13, 2.7f, 0.5f, 1),
                variant(1, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.0f, 0.24f, 0.0f, new int[]{v.spruceLeaves}));

        //Mountain & Mountain Foothills: BOP Pine + Oak (strictly below Y=140 just like BOP!)
        BiomeTreeProfile mountainProfile = profile(0.38f, new TreeVariant[]{
                variant(2, SHAPE_PINE, bop.pineLog, bop.pineLeaves, 7, 17, 2.8f, 0.6f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 9, 2.6f, 0.5f, 1)
        }, 0.0f, null, false, 0.0f, 64, 140, 6.5f, 0.42f, 0.0f, new int[]{bop.pineLeaves, bop.pineLeaves, v.oakLeaves});
        bopMap.put("mountain", mountainProfile);
        bopMap.put("mountain_foothills", mountainProfile);

        //Mystic Grove: Blue Magic trees + Purple Jacaranda + Flowering Oak + GIANT RED MUSHROOMS!
        bopMap.put("mystic_grove", profile(0.76f, new TreeVariant[]{
                variant(17, SHAPE_OAK, bop.magicLog, bop.magicLeaves, 5, 9, 2.8f, 0.6f, 1),
                variant(9, SHAPE_OAK, bop.jacarandaLog, bop.jacarandaLeaves, 5, 8, 2.6f, 0.5f, 1),
                variant(8, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 7, 11, 3.2f, 0.6f, 1),
                variant(7, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 9, 2.8f, 0.5f, 1),
                variant(3, SHAPE_MUSHROOM_RED, v.mushroomStem, v.redMushroomCap, 5, 8, 2.9f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 7.0f, 0.85f, 0.0f, new int[]{bop.magicLeaves, bop.magicLeaves, bop.jacarandaLeaves, bop.floweringLeaves}));

        //Oasis: Palm trees + low jungle shrubs
        bopMap.put("oasis", profile(0.36f, new TreeVariant[]{
                variant(3, SHAPE_PALM, bop.palmLog, bop.palmLeaves, 10, 14, 3.1f, 0.4f, 1),
                variant(2, SHAPE_BUSH, v.jungleLog, v.jungleLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.5f, 0.36f, 0.0f, new int[]{bop.palmLeaves, v.jungleLeaves}));

        //Ominous Woods: Dark purple Umbran & Mega Umbran conifers + Willow + bare Dead trees
        bopMap.put("ominous_woods", profile(0.68f, new TreeVariant[]{
                variant(4, SHAPE_SPRUCE, bop.umbranLog, bop.umbranLeaves, 9, 19, 3.0f, 0.6f, 1),
                variant(3, SHAPE_OAK, bop.willowLog, bop.willowLeaves, 6, 10, 2.9f, 0.5f, 1),
                variant(2, SHAPE_DEAD, bop.deadLog, 0, 6, 12, 2.2f, 0.4f, 1),
                variant(1, SHAPE_DEAD, bop.deadLog, bop.deadLeaves, 6, 12, 2.5f, 0.5f, 1)
        }, 0.60f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, bop.umbranLog, bop.umbranLeaves, 20, 30, 4.4f, 0.8f, 2)
        }, false, 0.0f, 0, 220, 11.0f, 0.86f, 8.0f, new int[]{bop.umbranLeaves, bop.umbranLeaves, bop.willowLeaves}));

        //Orchard: Flowering Oak trees
        bopMap.put("orchard", profile(0.45f, new TreeVariant[]{
                variant(2, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 5, 8, 2.7f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 8, 12, 3.4f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.0f, 0.52f, 0.0f, new int[]{bop.floweringLeaves, v.oakLeaves}));

        //Origin Island: Classic bright-green Origin trees
        bopMap.put("origin_island", profile(0.55f, new TreeVariant[]{
                variant(1, SHAPE_OAK, v.oakLog, bop.originLeaves, 5, 8, 2.6f, 0.5f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.5f, 0.65f, 0.0f, new int[]{bop.originLeaves}));

        //Outback: low sparse acacia scrub bushes
        bopMap.put("outback", profile(0.22f, new TreeVariant[]{
                variant(1, SHAPE_BUSH, v.acaciaLog, v.acaciaLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 0.0f, 0.0f, 0.0f, null));

        //Overgrown Cliffs: dense bushes + Mahogany trees on flat terraces
        bopMap.put("overgrown_cliffs", profile(0.75f, new TreeVariant[]{
                variant(6, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.2f, 0.5f, 1),
                variant(2, SHAPE_BUSH, v.jungleLog, v.jungleLeaves, 2, 3, 2.1f, 0.4f, 1),
                variant(2, SHAPE_OAK, bop.mahoganyLog, bop.mahoganyLeaves, 6, 11, 3.0f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.0f, 0.78f, 0.0f, new int[]{v.oakLeaves, bop.mahoganyLeaves, v.jungleLeaves}));

        //Rainforest: Tall Flowering/Oak + Large Oak + Tall Palm (15..20!) + Jungle
        bopMap.put("rainforest", profile(0.78f, new TreeVariant[]{
                variant(7, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 8, 12, 3.1f, 0.6f, 1),
                variant(4, SHAPE_OAK, v.oakLog, v.oakLeaves, 9, 14, 3.5f, 0.7f, 1),
                variant(3, SHAPE_PALM, bop.palmLog, bop.palmLeaves, 15, 20, 3.3f, 0.4f, 1),
                variant(1, SHAPE_JUNGLE, v.jungleLog, v.jungleLeaves, 8, 12, 3.1f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 10.0f, 0.90f, 0.0f, new int[]{v.oakLeaves, bop.floweringLeaves, bop.palmLeaves}));

        //Redwood Forest: MASSIVE GIANT REDWOODS (45..60 tall, 3x3 tapered trunk!) + Medium/Small Redwoods + understory!
        bopMap.put("redwood_forest", profile(0.45f, new TreeVariant[]{
                variant(3, SHAPE_REDWOOD, bop.redwoodLog, bop.redwoodLeaves, 12, 26, 3.6f, 0.7f, 1),
                variant(2, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.1f, 0.4f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 9, 2.6f, 0.5f, 1)
        }, 0.78f, new TreeVariant[]{
                variant(6, SHAPE_REDWOOD, bop.redwoodLog, bop.redwoodLeaves, 44, 60, 6.4f, 1.2f, 3),
                variant(4, SHAPE_REDWOOD, bop.redwoodLog, bop.redwoodLeaves, 26, 40, 5.2f, 1.0f, 2)
        }, false, 0.0f, 0, 220, 24.0f, 0.90f, 22.0f, new int[]{bop.redwoodLeaves}));

        //Redwood Forest Edge: Small & Medium Redwoods + bushes
        bopMap.put("redwood_forest_edge", profile(0.48f, new TreeVariant[]{
                variant(6, SHAPE_REDWOOD, bop.redwoodLog, bop.redwoodLeaves, 12, 26, 3.5f, 0.7f, 1),
                variant(2, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.1f, 0.4f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 9, 2.6f, 0.5f, 1)
        }, 0.25f, new TreeVariant[]{
                variant(1, SHAPE_REDWOOD, bop.redwoodLog, bop.redwoodLeaves, 25, 38, 5.0f, 0.9f, 2)
        }, false, 0.0f, 0, 220, 14.0f, 0.74f, 10.0f, new int[]{bop.redwoodLeaves, bop.redwoodLeaves, v.oakLeaves}));

        //Sacred Springs: GIANT SACRED OAKS (32..38 tall, wide lush 9-lobed organic crown!) + Flowering Large Oaks + dense bush floor!
        bopMap.put("sacred_springs", profile(0.76f, new TreeVariant[]{
                variant(4, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.2f, 0.5f, 1),
                variant(3, SHAPE_OAK, v.oakLog, bop.floweringLeaves, 9, 14, 3.8f, 0.7f, 1)
        }, 0.32f, new TreeVariant[]{
                variant(1, SHAPE_SACRED_OAK, bop.sacredOakLog, bop.sacredOakLeaves, 32, 38, 12.8f, 1.6f, 2)
        }, false, 0.0f, 0, 220, 14.0f, 0.88f, 20.0f, new int[]{bop.sacredOakLeaves, bop.floweringLeaves, v.oakLeaves}));

        //Seasonal Forest: Rich autumn palette (Orange Autumn, Yellow Autumn, Red Maple, Dying, Oak)
        bopMap.put("seasonal_forest", profile(0.76f, new TreeVariant[]{
                variant(5, SHAPE_OAK, v.darkOakLog, bop.orangeAutumnLeaves, 5, 9, 2.8f, 0.6f, 1),
                variant(4, SHAPE_OAK, v.birchLog, bop.yellowAutumnLeaves, 5, 9, 2.8f, 0.6f, 1),
                variant(4, SHAPE_OAK, v.oakLog, bop.mapleLeaves, 5, 9, 2.8f, 0.6f, 1),
                variant(2, SHAPE_DEAD, v.oakLog, bop.deadLeaves, 6, 11, 2.5f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 8, 12, 3.3f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.5f, 0.88f, 0.0f, new int[]{bop.orangeAutumnLeaves, bop.yellowAutumnLeaves, bop.mapleLeaves, bop.orangeAutumnLeaves}));

        //Shield: Spruce + BOP Pine + Oak bushes
        bopMap.put("shield", profile(0.68f, new TreeVariant[]{
                variant(4, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 7, 13, 2.8f, 0.6f, 1),
                variant(2, SHAPE_PINE, bop.pineLog, bop.pineLeaves, 8, 17, 2.9f, 0.6f, 1),
                variant(3, SHAPE_BUSH, v.oakLog, v.oakLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 7.5f, 0.78f, 0.0f, new int[]{v.spruceLeaves, v.spruceLeaves, bop.pineLeaves}));

        //Snowy Forest: Dead-leaf oaks in snowy woods
        bopMap.put("snowy_forest", profile(0.42f, new TreeVariant[]{
                variant(3, SHAPE_OAK, v.oakLog, bop.deadLeaves, 5, 8, 2.6f, 0.5f, 1),
                variant(1, SHAPE_OAK, v.oakLog, bop.deadLeaves, 7, 12, 3.1f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 5.5f, 0.48f, 0.0f, new int[]{bop.deadLeaves}));

        //Temperate Rainforest: Very dense tall Redwood-conifers (up to 35!) + Tall Swamp Oaks
        bopMap.put("temperate_rainforest", profile(0.84f, new TreeVariant[]{
                variant(6, SHAPE_OAK, v.oakLog, v.oakLeaves, 7, 14, 3.1f, 0.6f, 1),
                variant(4, SHAPE_SPRUCE, bop.redwoodLog, bop.redwoodLeaves, 8, 16, 2.9f, 0.6f, 1)
        }, 0.60f, new TreeVariant[]{
                variant(1, SHAPE_SPRUCE, bop.redwoodLog, bop.redwoodLeaves, 20, 35, 4.4f, 0.8f, 2)
        }, false, 0.0f, 0, 220, 14.0f, 0.94f, 10.0f, new int[]{bop.redwoodLeaves, bop.redwoodLeaves, v.oakLeaves}));

        //Tropical Island: Dense Palm trees + Jungle shrubs
        bopMap.put("tropical_island", profile(0.76f, new TreeVariant[]{
                variant(4, SHAPE_PALM, bop.palmLog, bop.palmLeaves, 10, 14, 3.1f, 0.4f, 1),
                variant(2, SHAPE_BUSH, v.jungleLog, v.jungleLeaves, 2, 3, 2.0f, 0.4f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 8.5f, 0.82f, 0.0f, new int[]{bop.palmLeaves, bop.palmLeaves, v.jungleLeaves}));

        //Tropical Rainforest: Dense Mahogany + Jungle trees
        bopMap.put("tropical_rainforest", profile(0.82f, new TreeVariant[]{
                variant(6, SHAPE_OAK, bop.mahoganyLog, bop.mahoganyLeaves, 10, 15, 3.4f, 0.7f, 1),
                variant(2, SHAPE_JUNGLE, v.jungleLog, v.jungleLeaves, 8, 12, 3.2f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 11.0f, 0.92f, 0.0f, new int[]{bop.mahoganyLeaves, bop.mahoganyLeaves, v.jungleLeaves}));

        //Wetland: Dense Spruce + Willow swamp forest
        bopMap.put("wetland", profile(0.72f, new TreeVariant[]{
                variant(5, SHAPE_SPRUCE, v.spruceLog, v.spruceLeaves, 7, 13, 2.8f, 0.5f, 1),
                variant(3, SHAPE_BAYOU, bop.willowLog, bop.willowLeaves, 8, 12, 3.2f, 0.6f, 1)
        }, 0.0f, null, true, 1.5f, 0, 220, 8.0f, 0.82f, 0.0f, new int[]{v.spruceLeaves, v.spruceLeaves, bop.willowLeaves}));

        //Woodland: Dense Oak forest
        bopMap.put("woodland", profile(0.76f, new TreeVariant[]{
                variant(1, SHAPE_OAK, v.oakLog, v.oakLeaves, 5, 8, 2.7f, 0.6f, 1)
        }, 0.0f, null, false, 0.0f, 0, 220, 6.0f, 0.88f, 0.0f, new int[]{v.oakLeaves}));

        //Explicitly treeless BOP biomes (no stray lone trees on open plains/mountains/barren terrain):
        //  alps, alps_foothills, cold_desert, coral_reef, crag, dead_swamp, flower_field, glacier,
        //  grassland, gravel_beach, highland, kelp_forest, marsh, moor, origin_beach, pasture,
        //  prairie, quagmire, shrubland, steppe, tundra, snowy_tundra, volcanic_island, wasteland,
        //  white_beach, xeric_shrubland -> stay null!

        for (Biome biome : Biome.REGISTRY) {
            if (biome == null) {
                continue;
            }
            int id = Biome.getIdForBiome(biome);
            if (id < 0 || id >= arrayLen || table[id] != null) {
                continue;
            }
            ResourceLocation rl = biome.getRegistryName();
            if (rl != null && "biomesoplenty".equals(rl.getNamespace())) {
                BiomeTreeProfile bp = bopMap.get(rl.getPath());
                if (bp != null) {
                    table[id] = bp;
                }
            }
        }

        return table;
    }

    private static void regVanilla(BiomeTreeProfile[] table, Biome biome, BiomeTreeProfile profile) {
        if (biome == null) {
            return;
        }
        int id = Biome.getIdForBiome(biome);
        if (id >= 0 && id < table.length) {
            table[id] = profile;
        }
    }

    private static TreeVariant variant(int weight, int shape, int logState, int leafState, int minH, int maxH, float crownR, float crownJitter, int trunkW) {
        return new TreeVariant(weight, shape, logState, leafState, minH, maxH, crownR, crownJitter, trunkW);
    }

    private static BiomeTreeProfile profile(
            float cellProb, TreeVariant[] variants,
            float giantCellProb, TreeVariant[] giantVariants,
            boolean allowShallowWater, float maxWaterDepth,
            int minGroundY, int maxGroundY,
            float canopyHeight, float canopyCoverage, float giantCanopyExtra, int[] canopyLeaves) {
        return new BiomeTreeProfile(
                cellProb, variants, giantCellProb, giantVariants,
                allowShallowWater, maxWaterDepth, minGroundY, maxGroundY,
                canopyHeight, canopyCoverage, giantCanopyExtra, canopyLeaves);
    }

    // ==================== IMMUTABLE DATA HOLDERS ====================

    public static final class TreeVariant {
        final int weight;
        final int shape;
        final int logState;
        final int leafState;
        final int minHeight;
        final int maxHeight;
        final float crownRadius;
        final float crownJitter;
        final int trunkWidth;

        TreeVariant(int weight, int shape, int logState, int leafState, int minHeight, int maxHeight,
                    float crownRadius, float crownJitter, int trunkWidth) {
            this.weight = weight;
            this.shape = shape;
            this.logState = logState;
            this.leafState = leafState;
            this.minHeight = minHeight;
            this.maxHeight = maxHeight;
            this.crownRadius = crownRadius;
            this.crownJitter = crownJitter;
            this.trunkWidth = trunkWidth;
        }
    }

    public static final class BiomeTreeProfile {
        final float cellProb;
        final TreeVariant[] variants;
        final int totalWeight;

        final float giantCellProb;
        final TreeVariant[] giantVariants;
        final int giantTotalWeight;

        final boolean allowShallowWater;
        final float maxWaterDepth;
        final int minGroundY;
        final int maxGroundY;

        final float canopyHeight;
        final float canopyCoverage;
        final float giantCanopyExtra;
        final int[] canopyLeaves;

        BiomeTreeProfile(
                float cellProb, TreeVariant[] variants,
                float giantCellProb, TreeVariant[] giantVariants,
                boolean allowShallowWater, float maxWaterDepth,
                int minGroundY, int maxGroundY,
                float canopyHeight, float canopyCoverage, float giantCanopyExtra, int[] canopyLeaves) {
            this.cellProb = cellProb;
            this.variants = variants;
            int tw = 0;
            if (variants != null) {
                for (TreeVariant v : variants) {
                    tw += v.weight;
                }
            }
            this.totalWeight = tw;

            this.giantCellProb = giantCellProb;
            this.giantVariants = giantVariants;
            int gtw = 0;
            if (giantVariants != null) {
                for (TreeVariant v : giantVariants) {
                    gtw += v.weight;
                }
            }
            this.giantTotalWeight = gtw;

            this.allowShallowWater = allowShallowWater;
            this.maxWaterDepth = maxWaterDepth;
            this.minGroundY = minGroundY;
            this.maxGroundY = maxGroundY;

            this.canopyHeight = canopyHeight;
            this.canopyCoverage = canopyCoverage;
            this.giantCanopyExtra = giantCanopyExtra;
            this.canopyLeaves = canopyLeaves;
        }
    }
}
