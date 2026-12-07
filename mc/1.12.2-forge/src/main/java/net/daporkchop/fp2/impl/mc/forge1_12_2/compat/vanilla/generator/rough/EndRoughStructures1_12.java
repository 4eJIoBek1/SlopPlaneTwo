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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough;

import lombok.NonNull;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.minecraft.block.Block;
import net.minecraft.block.BlockSlab;
import net.minecraft.block.BlockStainedGlass;
import net.minecraft.block.BlockStairs;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Rotation;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static java.lang.Math.*;

/**
 * Predicts vanilla 1.12.2 End Cities ({@code MapGenEndCity} + {@code StructureEndCityPieces}) from
 * {@code worldSeed} and End island density, and voxelizes the real vanilla {@code endcity/*.nbt}
 * structure templates (with 3D mipmaps) into the rough dual-contouring density grid.
 * <p>
 * Not thread-safe (owned by a thread-local {@link EndRoughContext1_12}). Shares immutable
 * {@link Templates} across all worker threads.
 */
public final class EndRoughStructures1_12 {
    //Vanilla 1.12.2 MapGenEndCity grid constants
    private static final int CITY_SPACING = 20;
    private static final int CITY_RANGE = 9; //citySpacing(20) - minCitySeparation(11)
    private static final int CITY_SALT = 10387313;
    private static final int MIN_CITY_Y = 60;

    //Max horizontal reach of an End City (including an extreme 8-deep bridge chain + ship at -70..-99 blocks)
    private static final int MAX_CITY_RADIUS = 256;
    private static final int MAX_VISIBLE_LEVEL = 4;

    //Direct-mapped per-context region cache (power of two)
    private static final int CACHE_SLOTS = 128;
    private static final int CACHE_MASK = CACHE_SLOTS - 1;

    //Voxel grid codes
    private static final int VOXEL_UNCHANGED = 0;
    private static final int VOXEL_AIR = 1;
    private static final int MAX_MIP_LEVEL = 4;

    //Generator kinds for recursive End City construction
    private static final int GEN_HOUSE_TOWER = 0;
    private static final int GEN_TOWER = 1;
    private static final int GEN_TOWER_BRIDGE = 2;
    private static final int GEN_FAT_TOWER = 3;

    private static final Rotation[] ROTATIONS = Rotation.values();

    //Bridge attachment offsets (exact match to StructureEndCityPieces.TOWER_BRIDGES / FAT_TOWER_BRIDGES)
    private static final Rotation[] BRIDGE_ROTS = {
            Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.COUNTERCLOCKWISE_90, Rotation.CLOCKWISE_180
    };
    private static final int[] TOWER_BRIDGE_X = {1, 6, 0, 5};
    private static final int[] TOWER_BRIDGE_Y = {-1, -1, -1, -1};
    private static final int[] TOWER_BRIDGE_Z = {0, 1, 5, 6};

    private static final int[] FAT_TOWER_BRIDGE_X = {4, 12, 0, 8};
    private static final int[] FAT_TOWER_BRIDGE_Y = {-1, -1, -1, -1};
    private static final int[] FAT_TOWER_BRIDGE_Z = {0, 4, 8, 12};

    //All 19 End City templates referenced by StructureEndCityPieces
    private static final String[] PIECE_NAMES = {
            "base_floor",
            "base_roof",
            "second_floor",
            "second_floor_2",
            "second_roof",
            "third_floor",
            "third_floor_c",
            "third_roof",
            "tower_base",
            "tower_piece",
            "tower_top",
            "bridge_end",
            "bridge_piece",
            "bridge_steep_stairs",
            "bridge_gentle_stairs",
            "ship",
            "fat_tower_base",
            "fat_tower_middle",
            "fat_tower_top"
    };

    private static final int ID_BASE_FLOOR = 0;
    private static final int ID_BASE_ROOF = 1;
    private static final int ID_SECOND_FLOOR = 2;
    private static final int ID_SECOND_FLOOR_2 = 3;
    private static final int ID_SECOND_ROOF = 4;
    private static final int ID_THIRD_FLOOR = 5;
    private static final int ID_THIRD_FLOOR_C = 6;
    private static final int ID_THIRD_ROOF = 7;
    private static final int ID_TOWER_BASE = 8;
    private static final int ID_TOWER_PIECE = 9;
    private static final int ID_TOWER_TOP = 10;
    private static final int ID_BRIDGE_END = 11;
    private static final int ID_BRIDGE_PIECE = 12;
    private static final int ID_BRIDGE_STEEP_STAIRS = 13;
    private static final int ID_BRIDGE_GENTLE_STAIRS = 14;
    private static final int ID_SHIP = 15;
    private static final int ID_FAT_TOWER_BASE = 16;
    private static final int ID_FAT_TOWER_MIDDLE = 17;
    private static final int ID_FAT_TOWER_TOP = 18;

    private final long worldSeed;
    private final long chunkSeedMulX;
    private final long chunkSeedMulZ;
    private final boolean enabled;
    private final Templates templates;

    private final Random regionRand = new Random();
    private final Random rotRand = new Random();
    private final Random cityRand = new Random();

    //Per-context region cache
    private final long[] cacheKeys = new long[CACHE_SLOTS];
    private final boolean[] cacheValid = new boolean[CACHE_SLOTS];
    private final EndCityInstance[] cacheValues = new EndCityInstance[CACHE_SLOTS];

    //Active End Cities overlapping the currently initialized tile column
    private final List<EndCityInstance> renderActive = new ArrayList<>(2);
    private int activeMinY = Integer.MAX_VALUE;
    private int activeMaxY = Integer.MIN_VALUE;

    //Per-city mutable flag matching StructureEndCityPieces.TOWER_BRIDGE_GENERATOR.shipCreated (thread-local here)
    private boolean shipCreated;

    public EndRoughStructures1_12(long worldSeed, boolean mapFeaturesEnabled, Templates templates) {
        this.worldSeed = worldSeed;
        this.templates = templates;
        this.enabled = mapFeaturesEnabled && templates != null;

        Random seedInit = new Random(worldSeed);
        this.chunkSeedMulX = seedInit.nextLong();
        this.chunkSeedMulZ = seedInit.nextLong();
    }

    /**
     * Loads and pre-mipmaps all 19 vanilla End City {@code .nbt} templates once for sharing across
     * all rough-generation worker threads. Returns {@code null} if any template cannot be loaded.
     */
    public static Templates loadTemplates(@NonNull FGameRegistry registry) {
        PieceGrid[] grids = new PieceGrid[PIECE_NAMES.length];
        for (int i = 0; i < PIECE_NAMES.length; i++) {
            PieceGrid grid = loadPieceGrid(PIECE_NAMES[i], registry);
            if (grid == null) {
                return null;
            }
            grids[i] = grid;
        }
        return new Templates(grids);
    }

    private static PieceGrid loadPieceGrid(String name, FGameRegistry registry) {
        String path = "/assets/minecraft/structures/endcity/" + name + ".nbt";
        InputStream in = MinecraftServer.class.getResourceAsStream(path);
        if (in == null) {
            in = EndRoughStructures1_12.class.getResourceAsStream(path);
        }
        if (in == null) {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            if (cl != null) {
                in = cl.getResourceAsStream(path.substring(1));
            }
        }
        if (in == null) {
            return null;
        }
        NBTTagCompound root;
        try {
            root = CompressedStreamTools.readCompressed(in);
        } catch (IOException e) {
            return null;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }

        NBTTagList sizeTag = root.getTagList("size", 3);
        if (sizeTag.tagCount() < 3) {
            return null;
        }
        int sx = sizeTag.getIntAt(0);
        int sy = sizeTag.getIntAt(1);
        int sz = sizeTag.getIntAt(2);
        if (sx <= 0 || sy <= 0 || sz <= 0) {
            return null;
        }

        //Map template palette entries to compact local voxel codes (both unrotated and 90-degree rotated)
        NBTTagList palTag = root.getTagList("palette", 10);
        int palCount = palTag.tagCount();
        int[] nbtIndexToCode = new int[palCount];
        Map<Integer, Integer> stateToCode = new HashMap<>(32);
        int[] localPalette = new int[32];
        int[] localPaletteRot90 = new int[32];
        int localCount = 2; //0 = UNCHANGED, 1 = AIR

        for (int i = 0; i < palCount; i++) {
            IBlockState rawState = NBTUtil.readBlockState(palTag.getCompoundTagAt(i));
            Block block = rawState.getBlock();
            if (block == Blocks.STRUCTURE_BLOCK) {
                nbtIndexToCode[i] = VOXEL_UNCHANGED;
                continue;
            }
            IBlockState norm = normalizeEndCityState(rawState);
            if (norm == null) {
                nbtIndexToCode[i] = VOXEL_AIR;
                continue;
            }
            int fp2StateId = registry.state2id(norm);
            if (fp2StateId <= 0) {
                nbtIndexToCode[i] = VOXEL_AIR;
                continue;
            }
            Integer existing = stateToCode.get(fp2StateId);
            if (existing != null) {
                nbtIndexToCode[i] = existing;
            } else {
                int code = localCount++;
                if (code >= localPalette.length) {
                    localPalette = Arrays.copyOf(localPalette, localPalette.length << 1);
                    localPaletteRot90 = Arrays.copyOf(localPaletteRot90, localPaletteRot90.length << 1);
                }
                int rotStateId = registry.state2id(norm.withRotation(Rotation.CLOCKWISE_90));
                localPalette[code] = fp2StateId;
                localPaletteRot90[code] = rotStateId > 0 ? rotStateId : fp2StateId;
                stateToCode.put(fp2StateId, code);
                nbtIndexToCode[i] = code;
            }
        }

        byte[] level0 = new byte[sx * sy * sz];
        NBTTagList blocksTag = root.getTagList("blocks", 10);
        for (int i = 0, n = blocksTag.tagCount(); i < n; i++) {
            NBTTagCompound bt = blocksTag.getCompoundTagAt(i);
            int stateIdx = bt.getInteger("state");
            if (stateIdx < 0 || stateIdx >= palCount) {
                continue;
            }
            NBTTagList posTag = bt.getTagList("pos", 3);
            int lx = posTag.getIntAt(0);
            int ly = posTag.getIntAt(1);
            int lz = posTag.getIntAt(2);
            if (lx >= 0 && lx < sx && ly >= 0 && ly < sy && lz >= 0 && lz < sz) {
                level0[(lx * sy + ly) * sz + lz] = (byte) nbtIndexToCode[stateIdx];
            }
        }

        return new PieceGrid(
                sx, sy, sz,
                Arrays.copyOf(localPalette, localCount),
                Arrays.copyOf(localPaletteRot90, localCount),
                level0);
    }

    private static IBlockState normalizeEndCityState(IBlockState state) {
        Block block = state.getBlock();
        if (block == Blocks.AIR) {
            return null;
        }
        //Map purpur stairs and slabs to full opaque purpur block for clean rough DC geometry & shading
        if (block instanceof BlockStairs || block instanceof BlockSlab) {
            return Blocks.PURPUR_BLOCK.getDefaultState();
        }
        if (state.isOpaqueCube() || block instanceof BlockStainedGlass) {
            return state;
        }
        //Small decorations (end_rod, chest, ender_chest, brewing_stand, ladder, skull, wall_banner) -> air
        return null;
    }

    public boolean overlapsY(int minBlockY, int maxBlockY) {
        return !this.renderActive.isEmpty() && maxBlockY >= this.activeMinY && minBlockY <= this.activeMaxY;
    }

    private static int coarseCellHalf(int level) {
        if (level >= 3) {
            return 1 << (level - 1);
        }
        return level == 2 ? 1 : 0;
    }

    /**
     * Collects all End Cities overlapping {@code [tileMinX, tileMaxX] x [tileMinZ, tileMaxZ]} at the given LOD level.
     */
    public void prepareForTile(int tileMinX, int tileMaxX, int tileMinZ, int tileMaxZ, int level, @NonNull EndRoughContext1_12 ctx) {
        this.renderActive.clear();
        this.activeMinY = Integer.MAX_VALUE;
        this.activeMaxY = Integer.MIN_VALUE;

        if (!this.enabled || level > MAX_VISIBLE_LEVEL) {
            return;
        }

        int step = 1 << level;
        int totalPad = step + coarseCellHalf(level);
        int searchRadius = MAX_CITY_RADIUS + totalPad + 1;
        int spacingBlocks = CITY_SPACING << 4; //320 blocks
        int minRX = Math.floorDiv(tileMinX - searchRadius, spacingBlocks);
        int maxRX = Math.floorDiv(tileMaxX + searchRadius, spacingBlocks);
        int minRZ = Math.floorDiv(tileMinZ - searchRadius, spacingBlocks);
        int maxRZ = Math.floorDiv(tileMaxZ + searchRadius, spacingBlocks);

        for (int rx = minRX; rx <= maxRX; rx++) {
            for (int rz = minRZ; rz <= maxRZ; rz++) {
                this.setRegionSeed(rx, rz);
                int cx = rx * CITY_SPACING + (this.regionRand.nextInt(CITY_RANGE) + this.regionRand.nextInt(CITY_RANGE)) / 2;
                int cz = rz * CITY_SPACING + (this.regionRand.nextInt(CITY_RANGE) + this.regionRand.nextInt(CITY_RANGE)) / 2;

                int anchorX = (cx << 4) + 8;
                int anchorZ = (cz << 4) + 8;
                if (anchorX + searchRadius < tileMinX || anchorX - searchRadius > tileMaxX
                        || anchorZ + searchRadius < tileMinZ || anchorZ - searchRadius > tileMaxZ) {
                    continue;
                }

                EndCityInstance inst = this.getOrResolve(rx, rz, cx, cz, ctx);
                if (inst == EndCityInstance.NONE) {
                    continue;
                }
                //Lattice point (X, Y, Z) represents block (X - 1, Y - 1, Z - 1), matching exact generation & stitchExactBoundaries
                int latMinX = inst.minX + 1;
                int latMaxX = inst.maxX + 1;
                int latMinY = inst.minY + 1;
                int latMaxY = inst.maxY + 1;
                int latMinZ = inst.minZ + 1;
                int latMaxZ = inst.maxZ + 1;
                if (latMaxX + totalPad < tileMinX || latMinX - totalPad > tileMaxX
                        || latMaxZ + totalPad < tileMinZ || latMinZ - totalPad > tileMaxZ) {
                    continue;
                }

                this.renderActive.add(inst);
                if (latMinY - totalPad < this.activeMinY) {
                    this.activeMinY = latMinY - totalPad;
                }
                if (latMaxY + totalPad > this.activeMaxY) {
                    this.activeMaxY = latMaxY + totalPad;
                }
            }
        }
    }

    /**
     * Rasterizes all active End Cities into the 3D rough density grid and state override buffer.
     * <p>
     * Maps lattice point {@code (X, Y, Z)} to world block {@code (X - 1, Y - 1, Z - 1)} so level-0 rough
     * End Cities align bit-for-bit with {@code AbstractExactVoxelGenerator}, {@code stitchExactBoundaries},
     * and the {@code -0.5}-shifted End Stone island terrain.
     */
    public void applyStructures(
            double[] densityMap, int[] stateOverride,
            int baseX, int baseY, int baseZ,
            int level, int size) {
        if (this.renderActive.isEmpty()) {
            return;
        }
        int step = 1 << level;
        int cellHalf = coarseCellHalf(level);
        int totalPad = step + cellHalf;
        int tileMaxX = baseX + ((size - 1) << level);
        int tileMaxY = baseY + ((size - 1) << level);
        int tileMaxZ = baseZ + ((size - 1) << level);
        double solidD = (level >= 4) ? (step * 0.5d) : 1.0d;
        double negClamp = -solidD;
        boolean allowCarve = level <= 2;

        for (int c = 0, nc = this.renderActive.size(); c < nc; c++) {
            EndCityInstance city = this.renderActive.get(c);
            if (city.maxY + 1 + totalPad < baseY || city.minY + 1 - totalPad > tileMaxY) {
                continue;
            }
            PiecePlacement[] pieces = city.pieces;
            for (int pIdx = 0; pIdx < pieces.length; pIdx++) {
                PiecePlacement tp = pieces[pIdx];
                int effMinX = tp.minX + 1 - cellHalf;
                int effMaxX = tp.maxX + 1 + cellHalf;
                int effMinY = tp.minY + 1 - cellHalf;
                int effMaxY = tp.maxY + 1 + cellHalf;
                int effMinZ = tp.minZ + 1 - cellHalf;
                int effMaxZ = tp.maxZ + 1 + cellHalf;

                if (effMaxX + step < baseX || effMinX - step > tileMaxX
                        || effMaxY + step < baseY || effMinY - step > tileMaxY
                        || effMaxZ + step < baseZ || effMinZ - step > tileMaxZ) {
                    continue;
                }

                //Clamp extreme End air density (-50..-3000) in an exact 1-step border around [effMin, effMax] to -solidD
                //  so dual-contouring QEF gradients remain well-conditioned and adjacent tiles agree on every shared lattice point.
                int cxMin = max(0, (effMinX - 1 - baseX) >> level);
                int cxMax = min(size - 1, (effMaxX + step - baseX) >> level);
                int cyMin = max(0, (effMinY - 1 - baseY) >> level);
                int cyMax = min(size - 1, (effMaxY + step - baseY) >> level);
                int czMin = max(0, (effMinZ - 1 - baseZ) >> level);
                int czMax = min(size - 1, (effMaxZ + step - baseZ) >> level);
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

                int dxMin = max(0, (effMinX - baseX + step - 1) >> level);
                int dxMax = min(size - 1, (effMaxX - baseX) >> level);
                int dyMin = max(0, (effMinY - baseY + step - 1) >> level);
                int dyMax = min(size - 1, (effMaxY - baseY) >> level);
                int dzMin = max(0, (effMinZ - baseZ + step - 1) >> level);
                int dzMax = min(size - 1, (effMaxZ - baseZ) >> level);
                if (dxMin > dxMax || dyMin > dyMax || dzMin > dzMax) {
                    continue;
                }

                PieceGrid grid = tp.grid;
                int[] pal = (tp.rotation == Rotation.CLOCKWISE_90 || tp.rotation == Rotation.COUNTERCLOCKWISE_90)
                        ? grid.paletteRot90
                        : grid.palette;
                int mip = min(level, grid.maxMip);
                boolean carveAir = allowCarve && tp.overwrite;

                for (int dx = dxMin; dx <= dxMax; dx++) {
                    int rawWx = baseX + (dx << level) - 1;
                    boolean inX = rawWx >= tp.minX && rawWx <= tp.maxX;
                    int wx = inX ? rawWx : (rawWx < tp.minX ? tp.minX : tp.maxX);
                    for (int dz = dzMin; dz <= dzMax; dz++) {
                        int rawWz = baseZ + (dz << level) - 1;
                        boolean inZ = rawWz >= tp.minZ && rawWz <= tp.maxZ;
                        int wz = inZ ? rawWz : (rawWz < tp.minZ ? tp.minZ : tp.maxZ);
                        int lx = tp.worldToLocalX(wx, wz);
                        int lz = tp.worldToLocalZ(wx, wz);
                        if (lx < 0 || lx >= grid.sizeX || lz < 0 || lz >= grid.sizeZ) {
                            continue;
                        }
                        boolean inXZ = inX && inZ;
                        for (int dy = dyMin; dy <= dyMax; dy++) {
                            int rawWy = baseY + (dy << level) - 1;
                            boolean inY = rawWy >= tp.minY && rawWy <= tp.maxY;
                            int wy = inY ? rawWy : (rawWy < tp.minY ? tp.minY : tp.maxY);
                            int ly = wy - tp.posY;
                            if (ly < 0 || ly >= grid.sizeY) {
                                continue;
                            }
                            int code = grid.sampleCode(lx, ly, lz, mip);
                            if (code == VOXEL_UNCHANGED) {
                                continue;
                            }
                            int idx = (dx * size + dy) * size + dz;
                            if (code >= 2) {
                                densityMap[idx] = max(densityMap[idx], solidD);
                                stateOverride[idx] = pal[code];
                            } else if (carveAir && inXZ && inY) {
                                densityMap[idx] = min(densityMap[idx], negClamp);
                                stateOverride[idx] = 0;
                            }
                        }
                    }
                }
            }
        }
    }

    private void setRegionSeed(int rx, int rz) {
        long seed = (long) rx * 341873128712L + (long) rz * 132897987541L + this.worldSeed + (long) CITY_SALT;
        this.regionRand.setSeed(seed);
    }

    private static long regionKey(int rx, int rz) {
        return (((long) rx) << 32) | (((long) rz) & 0xFFFFFFFFL);
    }

    private static int cacheSlot(long key) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return (int) h & CACHE_MASK;
    }

    private EndCityInstance getOrResolve(int rx, int rz, int cx, int cz, EndRoughContext1_12 ctx) {
        long key = regionKey(rx, rz);
        int slot = cacheSlot(key);
        if (this.cacheValid[slot] && this.cacheKeys[slot] == key) {
            return this.cacheValues[slot];
        }

        EndCityInstance resolved = this.resolve(cx, cz, ctx);
        this.cacheKeys[slot] = key;
        this.cacheValid[slot] = true;
        this.cacheValues[slot] = resolved;
        return resolved;
    }

    private EndCityInstance resolve(int cx, int cz, EndRoughContext1_12 ctx) {
        if (!ctx.isVanillaIslandChunk(cx, cz)) {
            return EndCityInstance.NONE;
        }

        //Exact vanilla MapGenEndCity rotation seed (32-bit int arithmetic before widening to long)
        this.rotRand.setSeed(cx + cz * CITY_SALT);
        Rotation rotation = ROTATIONS[this.rotRand.nextInt(ROTATIONS.length)];

        int yPos = ctx.getVanillaEndCityYPos(cx, cz, rotation);
        if (yPos < MIN_CITY_Y) {
            return EndCityInstance.NONE;
        }

        //Exact vanilla MapGenBase.setupChunkSeed + MapGenStructure.recursiveGenerate's single rand.nextInt()
        this.cityRand.setSeed((long) cx * this.chunkSeedMulX ^ (long) cz * this.chunkSeedMulZ ^ this.worldSeed);
        this.cityRand.nextInt();

        List<PiecePlacement> pieces = new ArrayList<>(32);
        this.startHouseTower((cx << 4) + 8, yPos, (cz << 4) + 8, rotation, pieces, this.cityRand);
        if (pieces.isEmpty()) {
            return EndCityInstance.NONE;
        }

        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        PiecePlacement[] arr = pieces.toArray(new PiecePlacement[0]);
        for (int i = 0; i < arr.length; i++) {
            PiecePlacement p = arr[i];
            if (p.minX < minX) {
                minX = p.minX;
            }
            if (p.maxX > maxX) {
                maxX = p.maxX;
            }
            if (p.minY < minY) {
                minY = p.minY;
            }
            if (p.maxY > maxY) {
                maxY = p.maxY;
            }
            if (p.minZ < minZ) {
                minZ = p.minZ;
            }
            if (p.maxZ > maxZ) {
                maxZ = p.maxZ;
            }
        }
        return new EndCityInstance(minX, minY, minZ, maxX, maxY, maxZ, arr);
    }

    // ---- Exact thread-safe port of StructureEndCityPieces ----

    private void startHouseTower(int startX, int startY, int startZ, Rotation rot, List<PiecePlacement> out, Random rand) {
        this.shipCreated = false;
        PiecePlacement p = addHelper(out, this.createPiece(ID_BASE_FLOOR, startX, startY, startZ, rot, true));
        p = addHelper(out, this.addConnectedPiece(p, -1, 0, -1, ID_SECOND_FLOOR, rot, false));
        p = addHelper(out, this.addConnectedPiece(p, -1, 4, -1, ID_THIRD_FLOOR, rot, false));
        p = addHelper(out, this.addConnectedPiece(p, -1, 8, -1, ID_THIRD_ROOF, rot, true));
        this.recursiveChildren(GEN_TOWER, 1, p, 0, 0, 0, out, rand);
    }

    private boolean recursiveChildren(int genKind, int depth, PiecePlacement parent, int ox, int oy, int oz, List<PiecePlacement> existing, Random rand) {
        if (depth > 8) {
            return false;
        }
        List<PiecePlacement> childList = new ArrayList<>();
        if (this.runGenerator(genKind, depth, parent, ox, oy, oz, childList, rand)) {
            boolean intersects = false;
            int groupId = rand.nextInt();
            for (int i = 0, n = childList.size(); i < n; i++) {
                PiecePlacement child = childList.get(i);
                child.componentType = groupId;
                PiecePlacement hit = findIntersecting(existing, child);
                if (hit != null && hit.componentType != parent.componentType) {
                    intersects = true;
                    break;
                }
            }
            if (!intersects) {
                existing.addAll(childList);
                return true;
            }
        }
        return false;
    }

    private boolean runGenerator(int genKind, int depth, PiecePlacement parent, int ox, int oy, int oz, List<PiecePlacement> out, Random rand) {
        switch (genKind) {
            case GEN_HOUSE_TOWER:
                return this.generateHouseTower(depth, parent, ox, oy, oz, out, rand);
            case GEN_TOWER:
                return this.generateTower(depth, parent, out, rand);
            case GEN_TOWER_BRIDGE:
                return this.generateTowerBridge(depth, parent, out, rand);
            case GEN_FAT_TOWER:
                return this.generateFatTower(depth, parent, out, rand);
            default:
                return false;
        }
    }

    private boolean generateHouseTower(int depth, PiecePlacement parent, int ox, int oy, int oz, List<PiecePlacement> out, Random rand) {
        if (depth > 8) {
            return false;
        }
        Rotation rot = parent.rotation;
        PiecePlacement p = addHelper(out, this.addConnectedPiece(parent, ox, oy, oz, ID_BASE_FLOOR, rot, true));
        int variant = rand.nextInt(3);
        if (variant == 0) {
            addHelper(out, this.addConnectedPiece(p, -1, 4, -1, ID_BASE_ROOF, rot, true));
        } else if (variant == 1) {
            p = addHelper(out, this.addConnectedPiece(p, -1, 0, -1, ID_SECOND_FLOOR_2, rot, false));
            p = addHelper(out, this.addConnectedPiece(p, -1, 8, -1, ID_SECOND_ROOF, rot, false));
            this.recursiveChildren(GEN_TOWER, depth + 1, p, 0, 0, 0, out, rand);
        } else if (variant == 2) {
            p = addHelper(out, this.addConnectedPiece(p, -1, 0, -1, ID_SECOND_FLOOR_2, rot, false));
            p = addHelper(out, this.addConnectedPiece(p, -1, 4, -1, ID_THIRD_FLOOR_C, rot, false));
            p = addHelper(out, this.addConnectedPiece(p, -1, 8, -1, ID_THIRD_ROOF, rot, true));
            this.recursiveChildren(GEN_TOWER, depth + 1, p, 0, 0, 0, out, rand);
        }
        return true;
    }

    private boolean generateTower(int depth, PiecePlacement parent, List<PiecePlacement> out, Random rand) {
        Rotation rot = parent.rotation;
        PiecePlacement p = addHelper(out, this.addConnectedPiece(parent, 3 + rand.nextInt(2), -3, 3 + rand.nextInt(2), ID_TOWER_BASE, rot, true));
        p = addHelper(out, this.addConnectedPiece(p, 0, 7, 0, ID_TOWER_PIECE, rot, true));
        PiecePlacement branchBase = rand.nextInt(3) == 0 ? p : null;
        int extraPieces = 1 + rand.nextInt(3);
        for (int i = 0; i < extraPieces; i++) {
            p = addHelper(out, this.addConnectedPiece(p, 0, 4, 0, ID_TOWER_PIECE, rot, true));
            if (i < extraPieces - 1 && rand.nextBoolean()) {
                branchBase = p;
            }
        }
        if (branchBase != null) {
            for (int b = 0; b < 4; b++) {
                if (!rand.nextBoolean()) {
                    continue;
                }
                PiecePlacement bridgeEnd = addHelper(out, this.addConnectedPiece(
                        branchBase, TOWER_BRIDGE_X[b], TOWER_BRIDGE_Y[b], TOWER_BRIDGE_Z[b],
                        ID_BRIDGE_END, rot.add(BRIDGE_ROTS[b]), true));
                this.recursiveChildren(GEN_TOWER_BRIDGE, depth + 1, bridgeEnd, 0, 0, 0, out, rand);
            }
            addHelper(out, this.addConnectedPiece(p, -1, 4, -1, ID_TOWER_TOP, rot, true));
        } else if (depth == 7) {
            addHelper(out, this.addConnectedPiece(p, -1, 4, -1, ID_TOWER_TOP, rot, true));
        } else {
            return this.recursiveChildren(GEN_FAT_TOWER, depth + 1, p, 0, 0, 0, out, rand);
        }
        return true;
    }

    private boolean generateTowerBridge(int depth, PiecePlacement parent, List<PiecePlacement> out, Random rand) {
        Rotation rot = parent.rotation;
        int len = rand.nextInt(4) + 1;
        PiecePlacement p = addHelper(out, this.addConnectedPiece(parent, 0, 0, -4, ID_BRIDGE_PIECE, rot, true));
        p.componentType = -1;
        int yOff = 0;
        for (int i = 0; i < len; i++) {
            if (rand.nextBoolean()) {
                p = addHelper(out, this.addConnectedPiece(p, 0, yOff, -4, ID_BRIDGE_PIECE, rot, true));
                yOff = 0;
            } else {
                if (rand.nextBoolean()) {
                    p = addHelper(out, this.addConnectedPiece(p, 0, yOff, -4, ID_BRIDGE_STEEP_STAIRS, rot, true));
                } else {
                    p = addHelper(out, this.addConnectedPiece(p, 0, yOff, -8, ID_BRIDGE_GENTLE_STAIRS, rot, true));
                }
                yOff = 4;
            }
        }
        if (this.shipCreated || rand.nextInt(10 - depth) != 0) {
            if (!this.recursiveChildren(GEN_HOUSE_TOWER, depth + 1, p, -3, yOff + 1, -11, out, rand)) {
                return false;
            }
        } else {
            addHelper(out, this.addConnectedPiece(p, -8 + rand.nextInt(8), yOff, -70 + rand.nextInt(10), ID_SHIP, rot, true));
            this.shipCreated = true;
        }
        p = addHelper(out, this.addConnectedPiece(p, 4, yOff, 0, ID_BRIDGE_END, rot.add(Rotation.CLOCKWISE_180), true));
        p.componentType = -1;
        return true;
    }

    private boolean generateFatTower(int depth, PiecePlacement parent, List<PiecePlacement> out, Random rand) {
        Rotation rot = parent.rotation;
        PiecePlacement p = addHelper(out, this.addConnectedPiece(parent, -3, 4, -3, ID_FAT_TOWER_BASE, rot, true));
        p = addHelper(out, this.addConnectedPiece(p, 0, 4, 0, ID_FAT_TOWER_MIDDLE, rot, true));
        for (int i = 0; i < 2 && rand.nextInt(3) != 0; i++) {
            p = addHelper(out, this.addConnectedPiece(p, 0, 8, 0, ID_FAT_TOWER_MIDDLE, rot, true));
            for (int b = 0; b < 4; b++) {
                if (!rand.nextBoolean()) {
                    continue;
                }
                PiecePlacement bridgeEnd = addHelper(out, this.addConnectedPiece(
                        p, FAT_TOWER_BRIDGE_X[b], FAT_TOWER_BRIDGE_Y[b], FAT_TOWER_BRIDGE_Z[b],
                        ID_BRIDGE_END, rot.add(BRIDGE_ROTS[b]), true));
                this.recursiveChildren(GEN_TOWER_BRIDGE, depth + 1, bridgeEnd, 0, 0, 0, out, rand);
            }
        }
        addHelper(out, this.addConnectedPiece(p, -2, 8, -2, ID_FAT_TOWER_TOP, rot, true));
        return true;
    }

    private PiecePlacement createPiece(int templateId, int posX, int posY, int posZ, Rotation rot, boolean overwrite) {
        return new PiecePlacement(this.templates.grids[templateId], posX, posY, posZ, rot, overwrite);
    }

    private PiecePlacement addConnectedPiece(PiecePlacement parent, int ox, int oy, int oz, int templateId, Rotation childRot, boolean overwrite) {
        //Vanilla: delta = Template.transformedBlockPos(parent.placeSettings, offset) (Mirror.NONE)
        int dx;
        int dz;
        switch (parent.rotation) {
            case CLOCKWISE_90:
                dx = -oz;
                dz = ox;
                break;
            case CLOCKWISE_180:
                dx = -ox;
                dz = -oz;
                break;
            case COUNTERCLOCKWISE_90:
                dx = oz;
                dz = -ox;
                break;
            default:
                dx = ox;
                dz = oz;
                break;
        }
        return this.createPiece(templateId, parent.posX + dx, parent.posY + oy, parent.posZ + dz, childRot, overwrite);
    }

    private static PiecePlacement addHelper(List<PiecePlacement> list, PiecePlacement piece) {
        list.add(piece);
        return piece;
    }

    private static PiecePlacement findIntersecting(List<PiecePlacement> existing, PiecePlacement candidate) {
        for (int i = 0, n = existing.size(); i < n; i++) {
            PiecePlacement other = existing.get(i);
            if (other.bbMaxX >= candidate.bbMinX && other.bbMinX <= candidate.bbMaxX
                    && other.bbMaxZ >= candidate.bbMinZ && other.bbMinZ <= candidate.bbMaxZ
                    && other.bbMaxY >= candidate.bbMinY && other.bbMinY <= candidate.bbMaxY) {
                return other;
            }
        }
        return null;
    }

    // ---- Immutable data structures ----

    /**
     * Immutable container of pre-mipmapped vanilla End City piece templates, safe to share across threads.
     */
    public static final class Templates {
        final PieceGrid[] grids;

        Templates(PieceGrid[] grids) {
            this.grids = grids;
        }
    }

    private static final class PieceGrid {
        final int sizeX;
        final int sizeY;
        final int sizeZ;
        final int[] palette;
        final int[] paletteRot90;
        final int maxMip;
        final int[] mipSX;
        final int[] mipSY;
        final int[] mipSZ;
        final byte[][] mips;

        PieceGrid(int sizeX, int sizeY, int sizeZ, int[] palette, int[] paletteRot90, byte[] level0) {
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.palette = palette;
            this.paletteRot90 = paletteRot90;

            int maxDim = max(sizeX, max(sizeY, sizeZ));
            int mipsCount = 0;
            while (mipsCount < MAX_MIP_LEVEL && (maxDim >> mipsCount) > 2) {
                mipsCount++;
            }
            this.maxMip = mipsCount;
            int levels = mipsCount + 1;
            this.mipSX = new int[levels];
            this.mipSY = new int[levels];
            this.mipSZ = new int[levels];
            this.mips = new byte[levels][];

            this.mipSX[0] = sizeX;
            this.mipSY[0] = sizeY;
            this.mipSZ[0] = sizeZ;
            this.mips[0] = level0;

            byte[] prev = level0;
            int prevSX = sizeX;
            int prevSY = sizeY;
            int prevSZ = sizeZ;

            int[] candCodes = new int[8];
            int[] candWeights = new int[8];

            for (int m = 1; m <= mipsCount; m++) {
                int nx = (prevSX + 1) >>> 1;
                int ny = (prevSY + 1) >>> 1;
                int nz = (prevSZ + 1) >>> 1;
                this.mipSX[m] = nx;
                this.mipSY[m] = ny;
                this.mipSZ[m] = nz;

                byte[] next = new byte[nx * ny * nz];
                int solidThreshold = (m == 1) ? 2 : 1;
                int airThreshold = (m == 1) ? 5 : 6;

                for (int x = 0; x < nx; x++) {
                    int x0 = x << 1;
                    int x1 = min(x0 + 1, prevSX - 1);
                    for (int y = 0; y < ny; y++) {
                        int y0 = y << 1;
                        int y1 = min(y0 + 1, prevSY - 1);
                        for (int z = 0; z < nz; z++) {
                            int z0 = z << 1;
                            int z1 = min(z0 + 1, prevSZ - 1);

                            int solidCount = 0;
                            int airCount = 0;
                            int unique = 0;

                            for (int ox = 0; ox < 2; ox++) {
                                int px = (ox == 0) ? x0 : x1;
                                if (ox == 1 && px == x0) {
                                    continue;
                                }
                                int pxOff = px * prevSY;
                                for (int oy = 0; oy < 2; oy++) {
                                    int py = (oy == 0) ? y0 : y1;
                                    if (oy == 1 && py == y0) {
                                        continue;
                                    }
                                    int pxyOff = (pxOff + py) * prevSZ;
                                    int yWeight = (oy == 1) ? 3 : 2;
                                    for (int oz = 0; oz < 2; oz++) {
                                        int pz = (oz == 0) ? z0 : z1;
                                        if (oz == 1 && pz == z0) {
                                            continue;
                                        }
                                        int code = prev[pxyOff + pz] & 0xFF;
                                        if (code >= 2) {
                                            solidCount++;
                                            int found = -1;
                                            for (int k = 0; k < unique; k++) {
                                                if (candCodes[k] == code) {
                                                    found = k;
                                                    break;
                                                }
                                            }
                                            if (found >= 0) {
                                                candWeights[found] += yWeight;
                                            } else {
                                                candCodes[unique] = code;
                                                candWeights[unique] = yWeight;
                                                unique++;
                                            }
                                        } else if (code == VOXEL_AIR) {
                                            airCount++;
                                        }
                                    }
                                }
                            }

                            byte outCode;
                            if (solidCount >= solidThreshold) {
                                int bestCode = candCodes[0];
                                int bestWeight = candWeights[0];
                                for (int k = 1; k < unique; k++) {
                                    if (candWeights[k] > bestWeight) {
                                        bestWeight = candWeights[k];
                                        bestCode = candCodes[k];
                                    }
                                }
                                outCode = (byte) bestCode;
                            } else if (solidCount == 0 && airCount >= airThreshold) {
                                outCode = VOXEL_AIR;
                            } else {
                                outCode = VOXEL_UNCHANGED;
                            }
                            next[(x * ny + y) * nz + z] = outCode;
                        }
                    }
                }

                this.mips[m] = next;
                prev = next;
                prevSX = nx;
                prevSY = ny;
                prevSZ = nz;
            }
        }

        int sampleCode(int lx, int ly, int lz, int mip) {
            int mx = lx >> mip;
            int my = ly >> mip;
            int mz = lz >> mip;
            int sx = this.mipSX[mip];
            int sy = this.mipSY[mip];
            int sz = this.mipSZ[mip];
            if (mx >= sx) {
                mx = sx - 1;
            }
            if (my >= sy) {
                my = sy - 1;
            }
            if (mz >= sz) {
                mz = sz - 1;
            }
            return this.mips[mip][(mx * sy + my) * sz + mz] & 0xFF;
        }
    }

    private static final class PiecePlacement {
        final PieceGrid grid;
        final int posX;
        final int posY;
        final int posZ;
        final Rotation rotation;
        final boolean overwrite;

        //Tight block world bounds (used for rasterization)
        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;

        //Exact vanilla StructureComponentTemplate bounding box (used for collision checks during layout)
        final int bbMinX;
        final int bbMinY;
        final int bbMinZ;
        final int bbMaxX;
        final int bbMaxY;
        final int bbMaxZ;

        int componentType;

        PiecePlacement(PieceGrid grid, int posX, int posY, int posZ, Rotation rotation, boolean overwrite) {
            this.grid = grid;
            this.posX = posX;
            this.posY = posY;
            this.posZ = posZ;
            this.rotation = rotation;
            this.overwrite = overwrite;

            int sx = grid.sizeX;
            int sy = grid.sizeY;
            int sz = grid.sizeZ;

            this.minY = posY;
            this.maxY = posY + sy - 1;
            this.bbMinY = posY;
            this.bbMaxY = posY + sy - 1;

            switch (rotation) {
                case CLOCKWISE_90:
                    //wx = posX - lz, wz = posZ + lx
                    this.minX = posX - (sz - 1);
                    this.maxX = posX;
                    this.minZ = posZ;
                    this.maxZ = posZ + (sx - 1);
                    //Vanilla StructureComponentTemplate: ts = (sz, sy, sx), bb = [-sz, 0] x [0, sx]
                    this.bbMinX = posX - sz;
                    this.bbMaxX = posX;
                    this.bbMinZ = posZ;
                    this.bbMaxZ = posZ + sx;
                    break;
                case CLOCKWISE_180:
                    //wx = posX - lx, wz = posZ - lz
                    this.minX = posX - (sx - 1);
                    this.maxX = posX;
                    this.minZ = posZ - (sz - 1);
                    this.maxZ = posZ;
                    //Vanilla StructureComponentTemplate: ts = (sx, sy, sz), bb = [-sx, 0] x [-sz, 0]
                    this.bbMinX = posX - sx;
                    this.bbMaxX = posX;
                    this.bbMinZ = posZ - sz;
                    this.bbMaxZ = posZ;
                    break;
                case COUNTERCLOCKWISE_90:
                    //wx = posX + lz, wz = posZ - lx
                    this.minX = posX;
                    this.maxX = posX + (sz - 1);
                    this.minZ = posZ - (sx - 1);
                    this.maxZ = posZ;
                    //Vanilla StructureComponentTemplate: ts = (sz, sy, sx), bb = [0, sz] x [-sx, 0]
                    this.bbMinX = posX;
                    this.bbMaxX = posX + sz;
                    this.bbMinZ = posZ - sx;
                    this.bbMaxZ = posZ;
                    break;
                default:
                    //NONE: wx = posX + lx, wz = posZ + lz
                    this.minX = posX;
                    this.maxX = posX + (sx - 1);
                    this.minZ = posZ;
                    this.maxZ = posZ + (sz - 1);
                    //Vanilla StructureComponentTemplate: ts = (sx, sy, sz), bb = [0, sx] x [0, sz]
                    this.bbMinX = posX;
                    this.bbMaxX = posX + sx;
                    this.bbMinZ = posZ;
                    this.bbMaxZ = posZ + sz;
                    break;
            }
        }

        int worldToLocalX(int wx, int wz) {
            switch (this.rotation) {
                case CLOCKWISE_90:
                    return wz - this.posZ;
                case CLOCKWISE_180:
                    return this.posX - wx;
                case COUNTERCLOCKWISE_90:
                    return this.posZ - wz;
                default:
                    return wx - this.posX;
            }
        }

        int worldToLocalZ(int wx, int wz) {
            switch (this.rotation) {
                case CLOCKWISE_90:
                    return this.posX - wx;
                case CLOCKWISE_180:
                    return this.posZ - wz;
                case COUNTERCLOCKWISE_90:
                    return wx - this.posX;
                default:
                    return wz - this.posZ;
            }
        }
    }

    private static final class EndCityInstance {
        static final EndCityInstance NONE = new EndCityInstance(0, 0, 0, -1, -1, -1, new PiecePlacement[0]);

        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;
        final PiecePlacement[] pieces;

        EndCityInstance(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, PiecePlacement[] pieces) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.pieces = pieces;
        }
    }
}
