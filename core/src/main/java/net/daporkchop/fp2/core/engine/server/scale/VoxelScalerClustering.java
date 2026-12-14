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

package net.daporkchop.fp2.core.engine.server.scale;

import lombok.NonNull;
import net.daporkchop.fp2.api.world.registry.FExtendedStateRegistryData;
import net.daporkchop.fp2.core.engine.Tile;
import net.daporkchop.fp2.core.engine.TileData;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.api.server.IFarTileProvider;
import net.daporkchop.fp2.core.engine.api.server.gen.IFarScaler;
import net.daporkchop.fp2.core.engine.server.gen.AbstractVoxelGenerator;
import net.daporkchop.fp2.core.engine.util.TilePosArrayList;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

import static net.daporkchop.fp2.api.world.level.BlockLevelConstants.*;
import static net.daporkchop.fp2.core.engine.EngineConstants.*;
import static net.daporkchop.lib.common.math.PMath.clamp;
import static net.daporkchop.lib.common.util.PValidation.checkArg;

/**
 * Fast zero-allocation LOD voxel scaler based on Dual-Contouring corner-potential reconstruction with
 * orphaned thin-feature rescue, diagonal-shell pinch bridging, and Surface-Nets crossing placement.
 * <p>
 * Reconstructs the 3D fine corner occupancy field from source Dual-Contouring edge transitions, evaluates exact
 * coarse lattice corners so bulk terrain/oceans have zero positional drift, rescues sub-voxel thin features
 * (1-block vertical/diagonal/curved walls, domes, roofs, bridges, towers) that miss even coarse lattice points,
 * bridges diagonal saddle pinches on curved shells/domes, and emits a closed 2-manifold mesh free of non-manifold
 * terrace fins and double-sided cross-planes.
 *
 * @author DaPorkchop_
 */
public class VoxelScalerClustering extends AbstractVoxelGenerator implements IFarScaler {
    public static final int SRC_MIN = -2;
    public static final int SRC_MAX = T_VOXELS << 1; // 32
    public static final int SRC_SIZE = SRC_MAX - SRC_MIN; // 34

    public static final int DST_MIN = -1;
    public static final int DST_MAX = T_VOXELS + 1; // 17
    public static final int DST_SIZE = DST_MAX - DST_MIN; // 18
    public static final int TOTAL_DST_CELLS = DST_SIZE * DST_SIZE * DST_SIZE; // 5832

    protected static final int RAW_MIN = -3;
    protected static final int RAW_MAX = T_VOXELS + 1; // 17 (inclusive range: -3..16)
    protected static final int RAW_SIZE = RAW_MAX - RAW_MIN; // 20
    protected static final int TOTAL_RAW_CELLS = RAW_SIZE * RAW_SIZE * RAW_SIZE; // 8000

    protected static final int BASE_MIN = -2;
    protected static final int BASE_MAX = T_VOXELS + 1; // 17 (inclusive range: -2..16)
    protected static final int BASE_SIZE = BASE_MAX - BASE_MIN; // 19
    protected static final int TOTAL_BASE_CELLS = BASE_SIZE * BASE_SIZE * BASE_SIZE; // 6859

    protected static final int EDGE_GRID_MAX = T_VOXELS; // 16 (active coarse cells: -1..15)

    // Fine voxel window [-9 .. 31] (all inside the 3x3x3 srcTiles [-16 .. 31]) covering all edges of fine corners [-8 .. 32]
    protected static final int FV_MIN = -9;
    protected static final int FV_MAX = T_VOXELS << 1; // 32 (exclusive: -9..31)
    protected static final int FV_SIZE = FV_MAX - FV_MIN; // 41
    protected static final int TOTAL_FV = FV_SIZE * FV_SIZE * FV_SIZE; // 68921

    // Fine lattice corners [-8 .. 32] (covers 2*(cx - bx) for cx in [-3..16], bx in {0, 1})
    protected static final int FINE_MIN = -8;
    protected static final int FINE_MAX = (T_VOXELS << 1) + 1; // 33 (exclusive: -8..32)
    protected static final int FINE_SIZE = FINE_MAX - FINE_MIN; // 41
    protected static final int FINE_STRIDE_X = FINE_SIZE * FINE_SIZE; // 1681
    protected static final int FINE_STRIDE_Y = FINE_SIZE; // 41
    protected static final int TOTAL_FINE_CORNERS = FINE_SIZE * FINE_SIZE * FINE_SIZE; // 68921

    // Fine corner occupancy states
    private static final byte FINE_UNKNOWN = 0;
    private static final byte FINE_NOT_OPAQUE = 1;
    private static final byte FINE_AIR = 2;
    private static final byte FINE_WATER = 3;
    private static final byte FINE_TRANS_SOLID = 4;
    private static final byte FINE_OPAQUE = 5;

    // Coarse corner occupancy states (strict potential order 0 < 1 < 2 guarantees closed manifold dual contouring)
    private static final byte COARSE_AIR = 0;
    private static final byte COARSE_WATER = 1;
    private static final byte COARSE_SOLID = 2;

    // Blocking bits in fineBlocked per fine corner
    private static final int BLOCK_POS_X = 1;
    private static final int BLOCK_NEG_X = 2;
    private static final int BLOCK_POS_Y = 4;
    private static final int BLOCK_NEG_Y = 8;
    private static final int BLOCK_POS_Z = 16;
    private static final int BLOCK_NEG_Z = 32;

    private static final byte[] FINE_BOUNDARY_MASK = new byte[TOTAL_FINE_CORNERS];

    static {
        for (int x = 0; x < FINE_SIZE; x++) {
            int xb = (x == 0 ? BLOCK_NEG_X : 0) | (x == FINE_SIZE - 1 ? BLOCK_POS_X : 0);
            for (int y = 0; y < FINE_SIZE; y++) {
                int xyb = xb | (y == 0 ? BLOCK_NEG_Y : 0) | (y == FINE_SIZE - 1 ? BLOCK_POS_Y : 0);
                int base = (x * FINE_SIZE + y) * FINE_SIZE;
                for (int z = 0; z < FINE_SIZE; z++) {
                    int b = xyb | (z == 0 ? BLOCK_NEG_Z : 0) | (z == FINE_SIZE - 1 ? BLOCK_POS_Z : 0);
                    FINE_BOUNDARY_MASK[base + z] = (byte) b;
                }
            }
        }
    }

    protected static int srcTileIndex(int x, int y, int z) {
        final int fac = (((SRC_MAX - 1) >> T_SHIFT) + 1) - (SRC_MIN >> T_SHIFT);
        final int add = -(SRC_MIN >> T_SHIFT) << T_SHIFT;
        return (((x + add) >> T_SHIFT) * fac + ((y + add) >> T_SHIFT)) * fac + ((z + add) >> T_SHIFT);
    }

    protected static int dstIndex(int x, int y, int z) {
        return ((x - DST_MIN) * DST_SIZE + (y - DST_MIN)) * DST_SIZE + (z - DST_MIN);
    }

    protected static int rawIndex(int x, int y, int z) {
        return ((x - RAW_MIN) * RAW_SIZE + (y - RAW_MIN)) * RAW_SIZE + (z - RAW_MIN);
    }

    protected static int baseIndex(int x, int y, int z) {
        return ((x - BASE_MIN) * BASE_SIZE + (y - BASE_MIN)) * BASE_SIZE + (z - BASE_MIN);
    }

    protected static int fvIndex(int vx, int vy, int vz) {
        return ((vx - FV_MIN) * FV_SIZE + (vy - FV_MIN)) * FV_SIZE + (vz - FV_MIN);
    }

    protected static int fineIndex(int fx, int fy, int fz) {
        return ((fx - FINE_MIN) * FINE_SIZE + (fy - FINE_MIN)) * FINE_SIZE + (fz - FINE_MIN);
    }

    private static boolean isFineSolid(byte ft) {
        return ft >= FINE_TRANS_SOLID;
    }

    private static boolean hasAdjacentCubeEdge(int mask) {
        return (((mask & (mask >> 4)) & 0x0F)
                | ((mask & (mask >> 2)) & 0x33)
                | ((mask & (mask >> 1)) & 0x55)) != 0;
    }

    protected static class WorkerContext {
        // Sparse-indexed fine voxel attributes (fvPos/fvStates/fvBiomeLight only read where fvEdges[idx] != 0)
        final byte[] fvEdges = new byte[TOTAL_FV];
        final short[] fvPos = new short[TOTAL_FV];
        final int[] fvStates = new int[TOTAL_FV * EDGE_COUNT];
        final int[] fvBiomeLight = new int[TOTAL_FV];

        // Fine lattice corner potential reconstruction & flood-fill buffers
        final byte[] fineBlocked = new byte[TOTAL_FINE_CORNERS];
        final byte[] fineType = new byte[TOTAL_FINE_CORNERS];
        final int[] bfsQueue = new int[TOTAL_FINE_CORNERS];
        final int[] waterSeeds = new int[TOTAL_FINE_CORNERS];
        final int[] notOpaqueSeeds = new int[TOTAL_FINE_CORNERS];
        int wave1Tail;
        int waterSeedCount;
        int notOpaqueCount;

        int defaultWaterState;
        int defaultWaterBL;
        int defaultTransSolidState;
        int defaultTransSolidBL;
        int defaultSolidState;
        int defaultSolidBL;

        // Coarse corner types (rawBaseCoarseType on [-3..16]^3, baseCoarseType on [-2..16]^3, final coarseType on [-1..16]^3)
        final byte[] rawBaseCoarseType = new byte[TOTAL_RAW_CELLS];
        final byte[] baseCoarseType = new byte[TOTAL_BASE_CELLS];
        final byte[] coarseType = new byte[TOTAL_DST_CELLS];
        final int[] dstEdges = new int[TOTAL_DST_CELLS];
        final int[] dstStates = new int[TOTAL_DST_CELLS * EDGE_COUNT];
        final int[] dstBiome = new int[TOTAL_DST_CELLS];
        final byte[] dstSkyLight = new byte[TOTAL_DST_CELLS];
        final byte[] dstBlockLight = new byte[TOTAL_DST_CELLS];

        // Vertex placement accumulators from active coarse edge crossings (Surface Nets mass point)
        final int[] vertSumX = new int[TOTAL_DST_CELLS];
        final int[] vertSumY = new int[TOTAL_DST_CELLS];
        final int[] vertSumZ = new int[TOTAL_DST_CELLS];
        final int[] vertCount = new int[TOTAL_DST_CELLS];
        final int[] waterVertYSum = new int[TOTAL_DST_CELLS];
        final int[] waterVertYCount = new int[TOTAL_DST_CELLS];
        final short[] vertRank = new short[TOTAL_DST_CELLS];
        final BitSet dstVoxels = new BitSet(TOTAL_DST_CELLS);
        final TileData data = new TileData();

        // Scratch buffers for 4-subline majority selection in Pass 3 (zero allocation)
        final int[] candState = new int[4];
        final int[] candT = new int[4];
        final int[] candBL = new int[4];
        final int[] candOutRank = new int[4];
        final int[] candFineY = new int[4];

        void resetFine() {
            Arrays.fill(this.fvEdges, (byte) 0);
            System.arraycopy(FINE_BOUNDARY_MASK, 0, this.fineBlocked, 0, TOTAL_FINE_CORNERS);
            Arrays.fill(this.fineType, FINE_UNKNOWN);
            this.wave1Tail = 0;
            this.waterSeedCount = 0;
            this.notOpaqueCount = 0;
            this.defaultWaterState = 0;
            this.defaultWaterBL = 0;
            this.defaultTransSolidState = 0;
            this.defaultTransSolidBL = 0;
            this.defaultSolidState = 1;
            this.defaultSolidBL = 0;
        }

        void resetCoarse() {
            Arrays.fill(this.rawBaseCoarseType, COARSE_AIR);
            Arrays.fill(this.baseCoarseType, COARSE_AIR);
            Arrays.fill(this.coarseType, COARSE_AIR);
            Arrays.fill(this.dstEdges, 0);
            Arrays.fill(this.dstStates, 0);
            Arrays.fill(this.dstBiome, 0);
            Arrays.fill(this.dstSkyLight, (byte) 0);
            Arrays.fill(this.dstBlockLight, (byte) 0);
            Arrays.fill(this.vertSumX, 0);
            Arrays.fill(this.vertSumY, 0);
            Arrays.fill(this.vertSumZ, 0);
            Arrays.fill(this.vertCount, 0);
            Arrays.fill(this.waterVertYSum, 0);
            Arrays.fill(this.waterVertYCount, 0);
            Arrays.fill(this.vertRank, Short.MIN_VALUE);
            this.dstVoxels.clear();
            this.data.reset();
        }
    }

    protected final ThreadLocal<WorkerContext> contextRef = ThreadLocal.withInitial(WorkerContext::new);

    public VoxelScalerClustering(@NonNull IFarLevelServer world, @NonNull IFarTileProvider provider) {
        super(world, provider);
    }

    @Override
    public List<TilePos> outputs(@NonNull TilePos srcPos) {
        int x = srcPos.x();
        int y = srcPos.y();
        int z = srcPos.z();
        int targetLevel = srcPos.level() + 1;

        int x0 = x >> 1;
        int x1 = (x & 1) != 0 ? x0 + 1 : x0;
        int y0 = y >> 1;
        int y1 = (y & 1) != 0 ? y0 + 1 : y0;
        int z0 = z >> 1;
        int z1 = (z & 1) != 0 ? z0 + 1 : z0;

        List<TilePos> out = new TilePosArrayList((x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1));
        for (int dx = x0; dx <= x1; dx++) {
            for (int dy = y0; dy <= y1; dy++) {
                for (int dz = z0; dz <= z1; dz++) {
                    out.add(new TilePos(targetLevel, dx, dy, dz));
                }
            }
        }
        return out;
    }

    @Override
    public List<TilePos> inputs(@NonNull TilePos dstPos) {
        checkArg(dstPos.level() > 0, "cannot generate inputs for level 0!");

        int x = dstPos.x() << 1;
        int y = dstPos.y() << 1;
        int z = dstPos.z() << 1;
        int level = dstPos.level() - 1;

        final int min = SRC_MIN >> T_SHIFT;
        final int max = ((SRC_MAX - 1) >> T_SHIFT) + 1;
        List<TilePos> out = new TilePosArrayList((max - min) * (max - min) * (max - min));
        for (int dx = min; dx < max; dx++) {
            for (int dy = min; dy < max; dy++) {
                for (int dz = min; dz < max; dz++) {
                    out.add(new TilePos(level, x + dx, y + dy, z + dz));
                }
            }
        }
        return out;
    }

    @Override
    public long scale(@NonNull Tile[] srcTiles, @NonNull Tile dst) {
        WorkerContext ctx = this.contextRef.get();
        ctx.resetFine();

        FExtendedStateRegistryData stateData = this.extendedStateRegistryData();
        TileData data = ctx.data;

        boolean stripArtificialWorldFloorCap = isArtificialWorldFloorCap(srcTiles, data);

        // Pass 1: Index active fine voxels in [-7..31]^3 and seed fine corner types on [-6..32]^3
        for (int tx = -1; tx <= 1; tx++) {
            for (int ty = -1; ty <= 1; ty++) {
                for (int tz = -1; tz <= 1; tz++) {
                    Tile srcTile = srcTiles[(tx + 1) * 9 + (ty + 1) * 3 + (tz + 1)];
                    if (srcTile == null) {
                        continue;
                    }
                    int count = srcTile.count();
                    for (int j = 0; j < count; j++) {
                        int voxelPos = srcTile.get(j, data);
                        int edges = data.edges;
                        if (edges == 0) {
                            continue;
                        }
                        int vx = (tx << T_SHIFT) + ((voxelPos >> (T_SHIFT << 1)) & T_MASK);
                        int vy = (ty << T_SHIFT) + ((voxelPos >> T_SHIFT) & T_MASK);
                        int vz = (tz << T_SHIFT) + (voxelPos & T_MASK);
                        if (vx < FV_MIN || vy < FV_MIN || vz < FV_MIN) {
                            continue;
                        }

                        if (stripArtificialWorldFloorCap && vy == 0
                                && ((edges >> 2) & EDGE_DIR_MASK) == EDGE_DIR_NEGATIVE
                                && data.light == 0) {
                            edges &= ~(EDGE_DIR_MASK << 2);
                            if (edges == 0) {
                                continue;
                            }
                        }

                        int fvi = fvIndex(vx, vy, vz);
                        ctx.fvEdges[fvi] = (byte) edges;
                        ctx.fvPos[fvi] = (short) (clamp(data.x, 0, POS_ONE)
                                | (clamp(data.y, 0, POS_ONE) << 4)
                                | (clamp(data.z, 0, POS_ONE) << 8));
                        int sBase = fvi * EDGE_COUNT;
                        ctx.fvStates[sBase] = data.states[0];
                        ctx.fvStates[sBase + 1] = data.states[1];
                        ctx.fvStates[sBase + 2] = data.states[2];
                        int bl = (data.biome << 8) | (data.light & 0xFF);
                        ctx.fvBiomeLight[fvi] = bl;

                        if (vx >= FINE_MIN) {
                            int dir = edges & EDGE_DIR_MASK;
                            if (dir != EDGE_DIR_NONE) {
                                int idx0 = fineIndex(vx, vy + 1, vz + 1);
                                recordFineEdge(ctx, stateData, idx0, idx0 + FINE_STRIDE_X, 0, dir, data.states[0], bl);
                            }
                        }
                        if (vy >= FINE_MIN) {
                            int dir = (edges >> 2) & EDGE_DIR_MASK;
                            if (dir != EDGE_DIR_NONE) {
                                int idx0 = fineIndex(vx + 1, vy, vz + 1);
                                recordFineEdge(ctx, stateData, idx0, idx0 + FINE_STRIDE_Y, 1, dir, data.states[1], bl);
                            }
                        }
                        if (vz >= FINE_MIN) {
                            int dir = (edges >> 4) & EDGE_DIR_MASK;
                            if (dir != EDGE_DIR_NONE) {
                                int idx0 = fineIndex(vx + 1, vy + 1, vz);
                                recordFineEdge(ctx, stateData, idx0, idx0 + 1, 2, dir, data.states[2], bl);
                            }
                        }
                    }
                }
            }
        }

        if (ctx.wave1Tail == 0 && ctx.waterSeedCount == 0 && ctx.notOpaqueCount == 0) {
            return 0L;
        }

        // Seal missing/unloaded neighbor tile boundaries on all 3 axes so surfaces terminating at a null neighbor tile
        // cannot wrap around through the unpopulated null region and leak solid/water occupancy onto the opposite side.
        sealNullNeighborBoundaries(ctx, srcTiles);

        // Flood-fill fine corner occupancy across unblocked (EDGE_DIR_NONE) grid edges
        propagateFineCorners(ctx);

        ctx.resetCoarse();

        // Pass 2: Evaluate coarse corner types at exact lattice points (2*cx, 2*cy, 2*cz), rescue orphaned
        // sub-voxel thin features, and bridge diagonal saddle pinches on curved shells/domes
        buildCoarseCornerTypes(ctx);

        // Pass 3: Emit manifold Dual-Contouring coarse edges from coarseType transitions, walking top-down per
        // (x, z) column to propagate skylight freed by collapsed sub-voxel details onto the surface directly below.
        for (int x = DST_MIN; x < EDGE_GRID_MAX; x++) {
            for (int z = DST_MIN; z < EDGE_GRID_MAX; z++) {
                int cancelledSky = 0;
                for (int y = EDGE_GRID_MAX - 1; y >= DST_MIN; y--) {
                    int di = dstIndex(x, y, z);
                    int outEdges = 0;

                    for (int edge = 0; edge < EDGE_COUNT; edge++) {
                        int c0Idx;
                        int c1Idx;
                        if (edge == 0) {
                            c0Idx = dstIndex(x, y + 1, z + 1);
                            c1Idx = dstIndex(x + 1, y + 1, z + 1);
                        } else if (edge == 1) {
                            c0Idx = dstIndex(x + 1, y, z + 1);
                            c1Idx = dstIndex(x + 1, y + 1, z + 1);
                        } else {
                            c0Idx = dstIndex(x + 1, y + 1, z);
                            c1Idx = dstIndex(x + 1, y + 1, z + 1);
                        }

                        byte t0 = ctx.coarseType[c0Idx];
                        byte t1 = ctx.coarseType[c1Idx];
                        if (t0 == t1) {
                            if (edge == 1) {
                                int collapsedSky = maxPositiveFineYSky(ctx, x, y, z);
                                if (collapsedSky > cancelledSky) {
                                    cancelledSky = collapsedSky;
                                }
                            }
                            continue;
                        }

                        int finalDir = t0 > t1 ? EDGE_DIR_POSITIVE : EDGE_DIR_NEGATIVE;
                        int highType = t0 > t1 ? t0 : t1;
                        boolean isEdgeWater = highType == COARSE_WATER;

                        long resolved = resolveTubeSurface(ctx, stateData, x, y, z, edge, finalDir, isEdgeWater);
                        int finalState = (int) resolved;
                        int finalT = (int) ((resolved >>> 32) & 0xFFL);
                        int finalBL = (int) (resolved >>> 40);
                        int sky = unpackSkyLight((byte) finalBL);
                        int blk = unpackBlockLight((byte) finalBL);
                        int biome = (finalBL >>> 8) & 0xFFFF;

                        if (edge == 1) {
                            if (finalDir == EDGE_DIR_POSITIVE && cancelledSky > sky) {
                                sky = cancelledSky;
                            }
                            cancelledSky = 0;
                        }

                        int si = di * EDGE_COUNT + edge;
                        outEdges |= (finalDir << (edge << 1));
                        ctx.dstStates[si] = finalState;

                        short rank = (short) ((edge == 1 ? 1024 : 0) + (sky << 6) + (!isEdgeWater ? 32 : 0) + (y + 2));

                        for (int i = 0; i < CONNECTION_INDEX_COUNT; i++) {
                            int c = CONNECTION_INDICES[edge * CONNECTION_INDEX_COUNT + i];
                            int dx = (c >> 2) & 1;
                            int dy = (c >> 1) & 1;
                            int dz = c & 1;
                            int vx = x + dx;
                            int vy = y + dy;
                            int vz = z + dz;
                            if (vx < 0 || vx >= T_VOXELS || vy < 0 || vy >= T_VOXELS || vz < 0 || vz >= T_VOXELS) {
                                continue;
                            }
                            int vIdx = dstIndex(vx, vy, vz);
                            ctx.dstVoxels.set(vIdx);

                            int lx;
                            int ly;
                            int lz;
                            if (edge == 0) {
                                lx = finalT;
                                ly = (1 - dy) << POS_FRACT_SHIFT;
                                lz = (1 - dz) << POS_FRACT_SHIFT;
                            } else if (edge == 1) {
                                lx = (1 - dx) << POS_FRACT_SHIFT;
                                ly = finalT;
                                lz = (1 - dz) << POS_FRACT_SHIFT;
                            } else {
                                lx = (1 - dx) << POS_FRACT_SHIFT;
                                ly = (1 - dy) << POS_FRACT_SHIFT;
                                lz = finalT;
                            }

                            ctx.vertSumX[vIdx] += lx;
                            ctx.vertSumY[vIdx] += ly;
                            ctx.vertSumZ[vIdx] += lz;
                            ctx.vertCount[vIdx]++;
                            if (isEdgeWater) {
                                // Pin any vertex touching a water quad to water level so underwater seabeds never pull water into spikes
                                ctx.waterVertYSum[vIdx] += ly;
                                ctx.waterVertYCount[vIdx]++;
                            }
                            if (sky > ctx.dstSkyLight[vIdx]) {
                                ctx.dstSkyLight[vIdx] = (byte) sky;
                            }
                            if (blk > ctx.dstBlockLight[vIdx]) {
                                ctx.dstBlockLight[vIdx] = (byte) blk;
                            }
                            if (rank > ctx.vertRank[vIdx]) {
                                ctx.vertRank[vIdx] = rank;
                                ctx.dstBiome[vIdx] = biome;
                            }
                        }
                    }

                    ctx.dstEdges[di] = outEdges;
                }
            }
        }

        // Pass 4: Populate destination tile
        for (int x = 0; x < T_VOXELS; x++) {
            for (int y = 0; y < T_VOXELS; y++) {
                for (int z = 0; z < T_VOXELS; z++) {
                    int di = dstIndex(x, y, z);
                    if (!ctx.dstVoxels.get(di)) {
                        continue;
                    }

                    int cnt = ctx.vertCount[di];
                    if (cnt > 0) {
                        data.x = clamp((ctx.vertSumX[di] + (cnt >> 1)) / cnt, 0, POS_ONE);
                        int wCnt = ctx.waterVertYCount[di];
                        data.y = wCnt > 0
                                ? clamp((ctx.waterVertYSum[di] + (wCnt >> 1)) / wCnt, 0, POS_ONE)
                                : clamp((ctx.vertSumY[di] + (cnt >> 1)) / cnt, 0, POS_ONE);
                        data.z = clamp((ctx.vertSumZ[di] + (cnt >> 1)) / cnt, 0, POS_ONE);
                    } else {
                        data.x = POS_ONE >> 1;
                        data.y = POS_ONE >> 1;
                        data.z = POS_ONE >> 1;
                    }

                    data.edges = ctx.dstEdges[di];
                    data.states[0] = ctx.dstStates[di * EDGE_COUNT + 0];
                    data.states[1] = ctx.dstStates[di * EDGE_COUNT + 1];
                    data.states[2] = ctx.dstStates[di * EDGE_COUNT + 2];

                    data.biome = ctx.dstBiome[di];
                    data.light = packLight(ctx.dstSkyLight[di], ctx.dstBlockLight[di]);

                    dst.set(x, y, z, data);
                }
            }
        }

        return 0L;
    }

    /**
     * Detects the artificial downward bedrock cap produced by {@code AbstractExactVoxelGenerator} at {@code Y = 0}
     * (where {@code Y = -1} is out-of-world padding with zero skylight and all 9 {@code ty == -1} neighbor tiles are
     * {@code null}), distinguishing it from genuine undersides of floating islands or sky structures.
     */
    private static boolean isArtificialWorldFloorCap(Tile[] srcTiles, TileData scratch) {
        for (int tx = -1; tx <= 1; tx++) {
            for (int tz = -1; tz <= 1; tz++) {
                if (srcTiles[(tx + 1) * 9 + (tz + 1)] != null) {
                    return false;
                }
            }
        }

        int totalFloorVoxels = 0;
        int darkCapVoxels = 0;
        for (int tx = -1; tx <= 1; tx++) {
            for (int tz = -1; tz <= 1; tz++) {
                Tile mid = srcTiles[(tx + 1) * 9 + 3 + (tz + 1)];
                if (mid == null) {
                    continue;
                }
                int count = mid.count();
                for (int j = 0; j < count; j++) {
                    int voxelPos = mid.get(j, scratch);
                    int dy = (voxelPos >> T_SHIFT) & T_MASK;
                    if (dy != 0) {
                        continue;
                    }
                    int dirY = (scratch.edges >> 2) & EDGE_DIR_MASK;
                    if (dirY == EDGE_DIR_NONE) {
                        continue;
                    }
                    totalFloorVoxels++;
                        if (dirY == EDGE_DIR_NEGATIVE && scratch.light == 0) {
                            darkCapVoxels++;
                        }
                }
            }
        }
        return darkCapVoxels >= 192 && (darkCapVoxels << 2) >= totalFloorVoxels * 3;
    }

    private static void recordFineEdge(
            WorkerContext ctx, FExtendedStateRegistryData stateData,
            int idx0, int idx1, int axis, int dir, int state, int bl) {
        int posBit = 1 << (axis << 1);
        int negBit = 2 << (axis << 1);
        ctx.fineBlocked[idx0] |= (byte) posBit;
        ctx.fineBlocked[idx1] |= (byte) negBit;

        int signed = (dir & 1) - ((dir >> 1) & 1);
        if (signed == 0) {
            return;
        }
        if (state == 0) {
            state = 1;
        }

        int highIdx = signed > 0 ? idx0 : idx1;
        int lowIdx = signed > 0 ? idx1 : idx0;

        if (stateData.isWater(state)) {
            if (ctx.defaultWaterState == 0) {
                ctx.defaultWaterState = state;
                ctx.defaultWaterBL = bl;
            }
            ctx.waterSeeds[ctx.waterSeedCount++] = highIdx;
            seedFineCorner(ctx, lowIdx, FINE_AIR);
        } else {
            if (ctx.defaultSolidBL == 0) {
                ctx.defaultSolidState = state;
                ctx.defaultSolidBL = bl;
            }
            // At L1+, COARSE_SOLID (both opaque and transparent solids such as ice/stairs/slabs) can border either
            // COARSE_WATER or COARSE_AIR, so lowIdx must be seeded FINE_NOT_OPAQUE rather than FINE_AIR to avoid
            // flooding air into water adjacent to icebergs or submerged stairs.
            if (stateData.type(state) == BLOCK_TYPE_TRANSPARENT) {
                if (ctx.defaultTransSolidState == 0) {
                    ctx.defaultTransSolidState = state;
                    ctx.defaultTransSolidBL = bl;
                }
                seedFineCorner(ctx, highIdx, FINE_TRANS_SOLID);
                seedFineCorner(ctx, lowIdx, FINE_NOT_OPAQUE);
            } else {
                seedFineCorner(ctx, highIdx, FINE_OPAQUE);
                seedFineCorner(ctx, lowIdx, FINE_NOT_OPAQUE);
            }
        }
    }

    private static void seedFineCorner(WorkerContext ctx, int idx, byte type) {
        byte prev = ctx.fineType[idx];
        if (type <= prev) {
            return;
        }
        ctx.fineType[idx] = type;
        if (type >= FINE_AIR) {
            if (prev < FINE_AIR) {
                ctx.bfsQueue[ctx.wave1Tail++] = idx;
            }
        } else if (prev == FINE_UNKNOWN) {
            // type == FINE_NOT_OPAQUE
            ctx.notOpaqueSeeds[ctx.notOpaqueCount++] = idx;
        }
    }

    private static void extrudeXSlice(byte[] blocked, int srcFx, int dstFxMin, int dstFxMax, int fyMin, int fyMax, int fzMin, int fzMax, int mask) {
        for (int fy = fyMin; fy <= fyMax; fy++) {
            for (int fz = fzMin; fz <= fzMax; fz++) {
                int b = blocked[fineIndex(srcFx, fy, fz)] & mask;
                if (b != 0) {
                    for (int fx = dstFxMin; fx <= dstFxMax; fx++) {
                        blocked[fineIndex(fx, fy, fz)] |= (byte) b;
                    }
                }
            }
        }
    }

    private static void extrudeZSlice(byte[] blocked, int srcFz, int dstFzMin, int dstFzMax, int fxMin, int fxMax, int fyMin, int fyMax, int mask) {
        for (int fx = fxMin; fx <= fxMax; fx++) {
            for (int fy = fyMin; fy <= fyMax; fy++) {
                int b = blocked[fineIndex(fx, fy, srcFz)] & mask;
                if (b != 0) {
                    for (int fz = dstFzMin; fz <= dstFzMax; fz++) {
                        blocked[fineIndex(fx, fy, fz)] |= (byte) b;
                    }
                }
            }
        }
    }

    private static void extrudeYSlice(byte[] blocked, int srcFy, int dstFyMin, int dstFyMax, int fxMin, int fxMax, int fzMin, int fzMax, int mask) {
        for (int fx = fxMin; fx <= fxMax; fx++) {
            for (int fz = fzMin; fz <= fzMax; fz++) {
                int b = blocked[fineIndex(fx, srcFy, fz)] & mask;
                if (b != 0) {
                    for (int fy = dstFyMin; fy <= dstFyMax; fy++) {
                        blocked[fineIndex(fx, fy, fz)] |= (byte) b;
                    }
                }
            }
        }
    }

    private static void sealNullNeighborBoundaries(WorkerContext ctx, Tile[] srcTiles) {
        byte[] blocked = ctx.fineBlocked;
        final int maskYZ = BLOCK_POS_Y | BLOCK_NEG_Y | BLOCK_POS_Z | BLOCK_NEG_Z;
        final int maskXY = BLOCK_POS_X | BLOCK_NEG_X | BLOCK_POS_Y | BLOCK_NEG_Y;
        final int maskXZ = BLOCK_POS_X | BLOCK_NEG_X | BLOCK_POS_Z | BLOCK_NEG_Z;

        // Each tile t in {-1, 0, +1} populates perpendicular blocking bits on its disjoint corner slice:
        // t = -1 -> [FINE_MIN..0], t = 0 -> [1..16], t = +1 -> [17..FINE_MAX-1].
        // 1. Seal null X slices in every (ty, tz) row that has at least one non-null tile (zero heap allocation via bitmask)
        int rowHasXMask = 0;
        for (int ty = -1; ty <= 1; ty++) {
            int fyMin = Math.max(FINE_MIN, ty << T_SHIFT);
            int fyMax = Math.min(FINE_MAX - 1, (ty + 1) << T_SHIFT);
            for (int tz = -1; tz <= 1; tz++) {
                boolean hasNeg = srcTiles[(ty + 1) * 3 + (tz + 1)] != null;
                boolean hasMid = srcTiles[9 + (ty + 1) * 3 + (tz + 1)] != null;
                boolean hasPos = srcTiles[18 + (ty + 1) * 3 + (tz + 1)] != null;
                if (!hasNeg && !hasMid && !hasPos) {
                    continue;
                }
                rowHasXMask |= 1 << ((ty + 1) * 3 + (tz + 1));
                int fzMin = Math.max(FINE_MIN, tz << T_SHIFT);
                int fzMax = Math.min(FINE_MAX - 1, (tz + 1) << T_SHIFT);

                if (hasMid) {
                    if (!hasNeg) {
                        extrudeXSlice(blocked, 1, FINE_MIN, 0, fyMin, fyMax, fzMin, fzMax, maskYZ);
                    }
                    if (!hasPos) {
                        extrudeXSlice(blocked, T_VOXELS, T_VOXELS + 1, FINE_MAX - 1, fyMin, fyMax, fzMin, fzMax, maskYZ);
                    }
                } else if (hasNeg && !hasPos) {
                    extrudeXSlice(blocked, 0, 1, FINE_MAX - 1, fyMin, fyMax, fzMin, fzMax, maskYZ);
                } else if (!hasNeg) { // hasPos only
                    extrudeXSlice(blocked, T_VOXELS + 1, FINE_MIN, T_VOXELS, fyMin, fyMax, fzMin, fzMax, maskYZ);
                } else { // both hasNeg && hasPos, mid is null
                    extrudeXSlice(blocked, 0, 1, T_VOXELS >> 1, fyMin, fyMax, fzMin, fzMax, maskYZ);
                    extrudeXSlice(blocked, T_VOXELS + 1, (T_VOXELS >> 1) + 1, T_VOXELS, fyMin, fyMax, fzMin, fzMax, maskYZ);
                }
            }
        }

        // 2. Seal null Z slices across the full X range [FINE_MIN..FINE_MAX-1] for every ty layer
        int layerHasXZMask = 0;
        for (int ty = -1; ty <= 1; ty++) {
            int rowBase = (ty + 1) * 3;
            boolean hasNeg = (rowHasXMask & (1 << rowBase)) != 0;
            boolean hasMid = (rowHasXMask & (1 << (rowBase + 1))) != 0;
            boolean hasPos = (rowHasXMask & (1 << (rowBase + 2))) != 0;
            if (!hasNeg && !hasMid && !hasPos) {
                continue;
            }
            layerHasXZMask |= 1 << (ty + 1);
            int fyMin = Math.max(FINE_MIN, ty << T_SHIFT);
            int fyMax = Math.min(FINE_MAX - 1, (ty + 1) << T_SHIFT);

            if (hasMid) {
                if (!hasNeg) {
                    extrudeZSlice(blocked, 1, FINE_MIN, 0, FINE_MIN, FINE_MAX - 1, fyMin, fyMax, maskXY);
                }
                if (!hasPos) {
                    extrudeZSlice(blocked, T_VOXELS, T_VOXELS + 1, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, fyMin, fyMax, maskXY);
                }
            } else if (hasNeg && !hasPos) {
                extrudeZSlice(blocked, 0, 1, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, fyMin, fyMax, maskXY);
            } else if (!hasNeg) {
                extrudeZSlice(blocked, T_VOXELS + 1, FINE_MIN, T_VOXELS, FINE_MIN, FINE_MAX - 1, fyMin, fyMax, maskXY);
            } else {
                extrudeZSlice(blocked, 0, 1, T_VOXELS >> 1, FINE_MIN, FINE_MAX - 1, fyMin, fyMax, maskXY);
                extrudeZSlice(blocked, T_VOXELS + 1, (T_VOXELS >> 1) + 1, T_VOXELS, FINE_MIN, FINE_MAX - 1, fyMin, fyMax, maskXY);
            }
        }

        // 3. Seal null Y slices across [FINE_MIN..FINE_MAX-1]^2
        boolean hasNegY = (layerHasXZMask & 1) != 0;
        boolean hasMidY = (layerHasXZMask & 2) != 0;
        boolean hasPosY = (layerHasXZMask & 4) != 0;
        if (hasMidY) {
            if (!hasNegY) {
                extrudeYSlice(blocked, 1, FINE_MIN, 0, FINE_MIN, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, maskXZ);
            }
            if (!hasPosY) {
                extrudeYSlice(blocked, T_VOXELS, T_VOXELS + 1, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, maskXZ);
            }
        } else if (hasNegY && !hasPosY) {
            extrudeYSlice(blocked, 0, 1, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, maskXZ);
        } else if (!hasNegY && hasPosY) {
            extrudeYSlice(blocked, T_VOXELS + 1, FINE_MIN, T_VOXELS, FINE_MIN, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, maskXZ);
        } else if (hasNegY && hasPosY) {
            extrudeYSlice(blocked, 0, 1, T_VOXELS >> 1, FINE_MIN, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, maskXZ);
            extrudeYSlice(blocked, T_VOXELS + 1, (T_VOXELS >> 1) + 1, T_VOXELS, FINE_MIN, FINE_MAX - 1, FINE_MIN, FINE_MAX - 1, maskXZ);
        }
    }

    private static void propagateFineCorners(WorkerContext ctx) {
        byte[] fineType = ctx.fineType;
        byte[] blocked = ctx.fineBlocked;
        int[] queue = ctx.bfsQueue;

        // Wave 1A: propagate definite non-water labels (AIR, TRANS_SOLID, OPAQUE); FINE_BOUNDARY_MASK guards grid borders
        int head = 0;
        int tail = ctx.wave1Tail;
        while (head < tail) {
            int u = queue[head++];
            byte t = fineType[u];
            int b = blocked[u] & 0xFF;

            if ((b & BLOCK_POS_X) == 0) {
                int v = u + FINE_STRIDE_X;
                byte vt = fineType[v];
                if (vt == FINE_UNKNOWN || (vt == FINE_NOT_OPAQUE && t != FINE_OPAQUE)) {
                    fineType[v] = t;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_NEG_X) == 0) {
                int v = u - FINE_STRIDE_X;
                byte vt = fineType[v];
                if (vt == FINE_UNKNOWN || (vt == FINE_NOT_OPAQUE && t != FINE_OPAQUE)) {
                    fineType[v] = t;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_POS_Y) == 0) {
                int v = u + FINE_STRIDE_Y;
                byte vt = fineType[v];
                if (vt == FINE_UNKNOWN || (vt == FINE_NOT_OPAQUE && t != FINE_OPAQUE)) {
                    fineType[v] = t;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_NEG_Y) == 0) {
                int v = u - FINE_STRIDE_Y;
                byte vt = fineType[v];
                if (vt == FINE_UNKNOWN || (vt == FINE_NOT_OPAQUE && t != FINE_OPAQUE)) {
                    fineType[v] = t;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_POS_Z) == 0) {
                int v = u + 1;
                byte vt = fineType[v];
                if (vt == FINE_UNKNOWN || (vt == FINE_NOT_OPAQUE && t != FINE_OPAQUE)) {
                    fineType[v] = t;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_NEG_Z) == 0) {
                int v = u - 1;
                byte vt = fineType[v];
                if (vt == FINE_UNKNOWN || (vt == FINE_NOT_OPAQUE && t != FINE_OPAQUE)) {
                    fineType[v] = t;
                    queue[tail++] = v;
                }
            }
        }

        // Wave 1B: propagate FINE_WATER deterministically without BFS Voronoi races against FINE_TRANS_SOLID.
        // At L0, WATER and transparent solids (e.g. glacier icebergs, submerged glass/stairs) share BLOCK_TYPE_TRANSPARENT
        // with no blocked L0 edge between them; letting FINE_WATER overwrite FINE_TRANS_SOLID laterally (+-X, +-Z) and
        // downward (-Y) while never climbing upward (+Y) into above-water icebergs guarantees cross-tile shift invariance.
        int wCount = ctx.waterSeedCount;
        if (wCount > 0) {
            head = 0;
            tail = 0;
            int[] wSeeds = ctx.waterSeeds;
            for (int i = 0; i < wCount; i++) {
                int idx = wSeeds[i];
                byte prev = fineType[idx];
                if (prev != FINE_WATER && prev != FINE_OPAQUE) {
                    fineType[idx] = FINE_WATER;
                    queue[tail++] = idx;
                }
            }
            while (head < tail) {
                int u = queue[head++];
                int b = blocked[u] & 0xFF;

                if ((b & BLOCK_POS_X) == 0) {
                    int v = u + FINE_STRIDE_X;
                    byte vt = fineType[v];
                    if (vt == FINE_UNKNOWN || vt == FINE_NOT_OPAQUE || vt == FINE_TRANS_SOLID) {
                        fineType[v] = FINE_WATER;
                        queue[tail++] = v;
                    }
                }
                if ((b & BLOCK_NEG_X) == 0) {
                    int v = u - FINE_STRIDE_X;
                    byte vt = fineType[v];
                    if (vt == FINE_UNKNOWN || vt == FINE_NOT_OPAQUE || vt == FINE_TRANS_SOLID) {
                        fineType[v] = FINE_WATER;
                        queue[tail++] = v;
                    }
                }
                if ((b & BLOCK_POS_Y) == 0) {
                    int v = u + FINE_STRIDE_Y;
                    byte vt = fineType[v];
                    if (vt == FINE_UNKNOWN || vt == FINE_NOT_OPAQUE) {
                        fineType[v] = FINE_WATER;
                        queue[tail++] = v;
                    }
                }
                if ((b & BLOCK_NEG_Y) == 0) {
                    int v = u - FINE_STRIDE_Y;
                    byte vt = fineType[v];
                    if (vt == FINE_UNKNOWN || vt == FINE_NOT_OPAQUE || vt == FINE_TRANS_SOLID) {
                        fineType[v] = FINE_WATER;
                        queue[tail++] = v;
                    }
                }
                if ((b & BLOCK_POS_Z) == 0) {
                    int v = u + 1;
                    byte vt = fineType[v];
                    if (vt == FINE_UNKNOWN || vt == FINE_NOT_OPAQUE || vt == FINE_TRANS_SOLID) {
                        fineType[v] = FINE_WATER;
                        queue[tail++] = v;
                    }
                }
                if ((b & BLOCK_NEG_Z) == 0) {
                    int v = u - 1;
                    byte vt = fineType[v];
                    if (vt == FINE_UNKNOWN || vt == FINE_NOT_OPAQUE || vt == FINE_TRANS_SOLID) {
                        fineType[v] = FINE_WATER;
                        queue[tail++] = v;
                    }
                }
            }
        }

        // Wave 2: any remaining NOT_OPAQUE components (which never touched WATER or TRANS_SOLID) resolve to AIR
        head = 0;
        tail = 0;
        int noCount = ctx.notOpaqueCount;
        int[] noSeeds = ctx.notOpaqueSeeds;
        for (int i = 0; i < noCount; i++) {
            int idx = noSeeds[i];
            if (fineType[idx] == FINE_NOT_OPAQUE) {
                fineType[idx] = FINE_AIR;
                queue[tail++] = idx;
            }
        }
        while (head < tail) {
            int u = queue[head++];
            int b = blocked[u] & 0xFF;

            if ((b & BLOCK_POS_X) == 0) {
                int v = u + FINE_STRIDE_X;
                if (fineType[v] < FINE_AIR) {
                    fineType[v] = FINE_AIR;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_NEG_X) == 0) {
                int v = u - FINE_STRIDE_X;
                if (fineType[v] < FINE_AIR) {
                    fineType[v] = FINE_AIR;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_POS_Y) == 0) {
                int v = u + FINE_STRIDE_Y;
                if (fineType[v] < FINE_AIR) {
                    fineType[v] = FINE_AIR;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_NEG_Y) == 0) {
                int v = u - FINE_STRIDE_Y;
                if (fineType[v] < FINE_AIR) {
                    fineType[v] = FINE_AIR;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_POS_Z) == 0) {
                int v = u + 1;
                if (fineType[v] < FINE_AIR) {
                    fineType[v] = FINE_AIR;
                    queue[tail++] = v;
                }
            }
            if ((b & BLOCK_NEG_Z) == 0) {
                int v = u - 1;
                if (fineType[v] < FINE_AIR) {
                    fineType[v] = FINE_AIR;
                    queue[tail++] = v;
                }
            }
        }
    }

    private static void buildCoarseCornerTypes(WorkerContext ctx) {
        byte[] fineType = ctx.fineType;
        byte[] rawBase = ctx.rawBaseCoarseType;
        byte[] baseCoarse = ctx.baseCoarseType;
        byte[] coarseType = ctx.coarseType;

        // Pass 2A: Evaluate raw base coarse corner occupancy on [-3..16]^3 at exact lattice points (2*cx, 2*cy, 2*cz),
        // rescuing orphaned sub-voxel thin features (>= 2 solid/water sub-corners in {2cx-1, 2cx} x {2cy-1, 2cy} x {2cz-1, 2cz}
        // whose bounding even coarse corners do not already form an edge-connected bulk solid/water body).
        for (int cx = RAW_MIN; cx < RAW_MAX; cx++) {
            int fxBase = ((cx << 1) - FINE_MIN) * FINE_STRIDE_X;
            int riX = (cx - RAW_MIN) * (RAW_SIZE * RAW_SIZE);
            for (int cy = RAW_MIN; cy < RAW_MAX; cy++) {
                int fxyBase = fxBase + ((cy << 1) - FINE_MIN) * FINE_STRIDE_Y + ((RAW_MIN << 1) - FINE_MIN);
                int riXY = riX + (cy - RAW_MIN) * RAW_SIZE;
                for (int cz = RAW_MIN, ri = riXY, baseFi = fxyBase; cz < RAW_MAX; cz++, ri++, baseFi += 2) {
                    byte baseFt = fineType[baseFi];
                    byte ct;
                    if (isFineSolid(baseFt)) {
                        ct = COARSE_SOLID;
                    } else {
                        ct = baseFt == FINE_WATER ? COARSE_WATER : COARSE_AIR;

                        // Fast pre-count of the 7 non-base sub-corners in B(cx, cy, cz): >97% of air/water cells have < 2
                        // solid sub-corners and skip the 8-even-corner mask evaluation completely.
                        byte f001 = fineType[baseFi - 1];
                        byte f010 = fineType[baseFi - FINE_STRIDE_Y];
                        byte f011 = fineType[baseFi - FINE_STRIDE_Y - 1];
                        byte f100 = fineType[baseFi - FINE_STRIDE_X];
                        byte f101 = fineType[baseFi - FINE_STRIDE_X - 1];
                        byte f110 = fineType[baseFi - FINE_STRIDE_X - FINE_STRIDE_Y];
                        byte f111 = fineType[baseFi - FINE_STRIDE_X - FINE_STRIDE_Y - 1];

                        int subSolid = (f001 >= FINE_TRANS_SOLID ? 1 : 0)
                                + (f010 >= FINE_TRANS_SOLID ? 1 : 0)
                                + (f011 >= FINE_TRANS_SOLID ? 1 : 0)
                                + (f100 >= FINE_TRANS_SOLID ? 1 : 0)
                                + (f101 >= FINE_TRANS_SOLID ? 1 : 0)
                                + (f110 >= FINE_TRANS_SOLID ? 1 : 0)
                                + (f111 >= FINE_TRANS_SOLID ? 1 : 0);

                        if (subSolid >= 2) {
                            int evenSolidMask = 0;
                            for (int bx = 0; bx <= 1; bx++) {
                                int efx = baseFi - ((bx << 1) * FINE_STRIDE_X);
                                for (int by = 0; by <= 1; by++) {
                                    int efxy = efx - ((by << 1) * FINE_STRIDE_Y);
                                    for (int bz = 0; bz <= 1; bz++) {
                                        if ((bx | by | bz) != 0 && isFineSolid(fineType[efxy - (bz << 1)])) {
                                            evenSolidMask |= 1 << ((bx << 2) | (by << 1) | bz);
                                        }
                                    }
                                }
                            }

                            int orphanedSolid = 0;
                            SOLID_CHECK:
                            for (int ox = 0; ox <= 1; ox++) {
                                int maskX = evenSolidMask & (ox == 0 ? 0x0F : 0xFF);
                                for (int oy = 0; oy <= 1; oy++) {
                                    int maskXY = maskX & (oy == 0 ? 0x33 : 0xFF);
                                    for (int oz = 0; oz <= 1; oz++) {
                                        int k = ox + oy + oz;
                                        if (k == 0 || !isFineSolid(fineType[baseFi - ox * FINE_STRIDE_X - oy * FINE_STRIDE_Y - oz])) {
                                            continue;
                                        }
                                        int m = maskXY & (oz == 0 ? 0x55 : 0xFF);
                                        if (k == 1 ? m == 0 : !hasAdjacentCubeEdge(m)) {
                                            if (++orphanedSolid >= 2) {
                                                ct = COARSE_SOLID;
                                                break SOLID_CHECK;
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (ct == COARSE_AIR) {
                            int subWater = (f001 == FINE_WATER ? 1 : 0)
                                    + (f010 == FINE_WATER ? 1 : 0)
                                    + (f011 == FINE_WATER ? 1 : 0)
                                    + (f100 == FINE_WATER ? 1 : 0)
                                    + (f101 == FINE_WATER ? 1 : 0)
                                    + (f110 == FINE_WATER ? 1 : 0)
                                    + (f111 == FINE_WATER ? 1 : 0);

                            if (subWater >= 2) {
                                int evenWaterMask = 0;
                                for (int bx = 0; bx <= 1; bx++) {
                                    int efx = baseFi - ((bx << 1) * FINE_STRIDE_X);
                                    for (int by = 0; by <= 1; by++) {
                                        int efxy = efx - ((by << 1) * FINE_STRIDE_Y);
                                        for (int bz = 0; bz <= 1; bz++) {
                                            if ((bx | by | bz) != 0 && fineType[efxy - (bz << 1)] >= FINE_WATER) {
                                                evenWaterMask |= 1 << ((bx << 2) | (by << 1) | bz);
                                            }
                                        }
                                    }
                                }

                                int orphanedWater = 0;
                                WATER_CHECK:
                                for (int ox = 0; ox <= 1; ox++) {
                                    int maskX = evenWaterMask & (ox == 0 ? 0x0F : 0xFF);
                                    for (int oy = 0; oy <= 1; oy++) {
                                        int maskXY = maskX & (oy == 0 ? 0x33 : 0xFF);
                                        for (int oz = 0; oz <= 1; oz++) {
                                            int k = ox + oy + oz;
                                            if (k == 0 || fineType[baseFi - ox * FINE_STRIDE_X - oy * FINE_STRIDE_Y - oz] != FINE_WATER) {
                                                continue;
                                            }
                                            int m = maskXY & (oz == 0 ? 0x55 : 0xFF);
                                            if (k == 1 ? m == 0 : !hasAdjacentCubeEdge(m)) {
                                                if (++orphanedWater >= 2) {
                                                    ct = COARSE_WATER;
                                                    break WATER_CHECK;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    rawBase[ri] = ct;
                }
            }
        }

        // Copy rawBase to baseCoarse on [-2..16]^3, rescue punctured coarse edges (C0 -- [M = FINE_SOLID/WATER] -- C1
        // where both coarse endpoints remained non-solid/air, sealing Swiss-cheese through-holes in 1-block domes/shells
        // and octant-split loss of thin bridges/floors), and separate 1-block shallow water over solid seabeds on [-2..16]^3
        // prior to 2D diagonal pinch bridging.
        for (int cx = BASE_MIN; cx < BASE_MAX; cx++) {
            for (int cy = BASE_MIN; cy < BASE_MAX; cy++) {
                System.arraycopy(rawBase, rawIndex(cx, cy, BASE_MIN), baseCoarse, baseIndex(cx, cy, BASE_MIN), BASE_SIZE);
            }
        }
        rescuePuncturedCoarseEdges(fineType, rawBase, baseCoarse);

        // Separate 1-block shallow water sitting on odd fine Y (2*cy + 1) directly over a solid seabed (2*cy) when solid
        // ground continues at cy - 1 and air sits at cy + 1. Note that no two vertically adjacent cy and cy + 1 can both
        // satisfy self == COARSE_SOLID && above == COARSE_AIR, so in-place update on baseCoarse has zero Y-order dependence;
        // (cy & T_MASK) != 0 and reading rawBase at cy - 1 preserve exact mod-16 shift invariance across vertical tile seams.
        for (int cx = BASE_MIN; cx < BASE_MAX; cx++) {
            int fx0 = cx << 1;
            for (int cz = BASE_MIN; cz < BASE_MAX; cz++) {
                int fz0 = cz << 1;
                for (int cy = BASE_MIN; cy < T_VOXELS; cy++) {
                    if ((cy & T_MASK) == 0) {
                        continue;
                    }
                    int bi = baseIndex(cx, cy, cz);
                    if (baseCoarse[bi] != COARSE_SOLID
                            || baseCoarse[baseIndex(cx, cy + 1, cz)] != COARSE_AIR
                            || rawBase[rawIndex(cx, cy - 1, cz)] != COARSE_SOLID) {
                        continue;
                    }
                    int fyAbove = (cy << 1) + 1;
                    int waterAbove = 0;
                    for (int ox = 0; ox <= 1; ox++) {
                        for (int oz = 0; oz <= 1; oz++) {
                            if (fineType[fineIndex(fx0 - ox, fyAbove, fz0 - oz)] == FINE_WATER) {
                                waterAbove++;
                            }
                        }
                    }
                    if (waterAbove >= 2) {
                        baseCoarse[bi] = COARSE_WATER;
                    }
                }
            }
        }

        // Pass 2B: Copy baseCoarseType to coarseType on [-1..16]^3, then symmetrically bridge 2D coarse-face
        // diagonal saddle pinches (both '\' and '/' orientations on XY, ZY, and XZ faces for both solid shells and
        // diagonal water-air streams) while maintaining exact bit-for-bit cross-tile shift invariance across all 6 tile faces.
        for (int cx = DST_MIN; cx < DST_MAX; cx++) {
            for (int cy = DST_MIN; cy < DST_MAX; cy++) {
                System.arraycopy(baseCoarse, baseIndex(cx, cy, DST_MIN), coarseType, dstIndex(cx, cy, DST_MIN), DST_SIZE);
            }
        }

        // XY faces (u = X, v = Y, w = Z)
        for (int cz = DST_MIN; cz < DST_MAX; cz++) {
            for (int cx = BASE_MIN; cx < EDGE_GRID_MAX; cx++) {
                for (int cy = BASE_MIN; cy < EDGE_GRID_MAX; cy++) {
                    byte b00 = baseCoarse[baseIndex(cx, cy, cz)];
                    byte b10 = baseCoarse[baseIndex(cx + 1, cy, cz)];
                    byte b01 = baseCoarse[baseIndex(cx, cy + 1, cz)];
                    byte b11 = baseCoarse[baseIndex(cx + 1, cy + 1, cz)];
                    boolean s00 = b00 == COARSE_SOLID;
                    boolean s10 = b10 == COARSE_SOLID;
                    boolean s01 = b01 == COARSE_SOLID;
                    boolean s11 = b11 == COARSE_SOLID;
                    if (s10 && s01 && !s00 && !s11) {
                        bridgePinchedFace(fineType, coarseType, 0, cx, cy, cz, false, false);
                    } else if (s00 && s11 && !s10 && !s01) {
                        bridgePinchedFace(fineType, coarseType, 0, cx, cy, cz, true, false);
                    } else if (b10 == COARSE_WATER && b01 == COARSE_WATER && b00 == COARSE_AIR && b11 == COARSE_AIR) {
                        bridgePinchedFace(fineType, coarseType, 0, cx, cy, cz, false, true);
                    } else if (b00 == COARSE_WATER && b11 == COARSE_WATER && b10 == COARSE_AIR && b01 == COARSE_AIR) {
                        bridgePinchedFace(fineType, coarseType, 0, cx, cy, cz, true, true);
                    }
                }
            }
        }

        // ZY faces (u = Z, v = Y, w = X) - v is Y so lower-Y tie-breaking matches XY
        for (int cx = DST_MIN; cx < DST_MAX; cx++) {
            for (int cz = BASE_MIN; cz < EDGE_GRID_MAX; cz++) {
                for (int cy = BASE_MIN; cy < EDGE_GRID_MAX; cy++) {
                    byte b00 = baseCoarse[baseIndex(cx, cy, cz)];
                    byte b10 = baseCoarse[baseIndex(cx, cy, cz + 1)];
                    byte b01 = baseCoarse[baseIndex(cx, cy + 1, cz)];
                    byte b11 = baseCoarse[baseIndex(cx, cy + 1, cz + 1)];
                    boolean s00 = b00 == COARSE_SOLID;
                    boolean s10 = b10 == COARSE_SOLID;
                    boolean s01 = b01 == COARSE_SOLID;
                    boolean s11 = b11 == COARSE_SOLID;
                    if (s10 && s01 && !s00 && !s11) {
                        bridgePinchedFace(fineType, coarseType, 1, cz, cy, cx, false, false);
                    } else if (s00 && s11 && !s10 && !s01) {
                        bridgePinchedFace(fineType, coarseType, 1, cz, cy, cx, true, false);
                    } else if (b10 == COARSE_WATER && b01 == COARSE_WATER && b00 == COARSE_AIR && b11 == COARSE_AIR) {
                        bridgePinchedFace(fineType, coarseType, 1, cz, cy, cx, false, true);
                    } else if (b00 == COARSE_WATER && b11 == COARSE_WATER && b10 == COARSE_AIR && b01 == COARSE_AIR) {
                        bridgePinchedFace(fineType, coarseType, 1, cz, cy, cx, true, true);
                    }
                }
            }
        }

        // XZ faces (u = X, v = Z, w = Y)
        for (int cy = DST_MIN; cy < DST_MAX; cy++) {
            for (int cx = BASE_MIN; cx < EDGE_GRID_MAX; cx++) {
                for (int cz = BASE_MIN; cz < EDGE_GRID_MAX; cz++) {
                    byte b00 = baseCoarse[baseIndex(cx, cy, cz)];
                    byte b10 = baseCoarse[baseIndex(cx + 1, cy, cz)];
                    byte b01 = baseCoarse[baseIndex(cx, cy, cz + 1)];
                    byte b11 = baseCoarse[baseIndex(cx + 1, cy, cz + 1)];
                    boolean s00 = b00 == COARSE_SOLID;
                    boolean s10 = b10 == COARSE_SOLID;
                    boolean s01 = b01 == COARSE_SOLID;
                    boolean s11 = b11 == COARSE_SOLID;
                    if (s10 && s01 && !s00 && !s11) {
                        bridgePinchedFace(fineType, coarseType, 2, cx, cz, cy, false, false);
                    } else if (s00 && s11 && !s10 && !s01) {
                        bridgePinchedFace(fineType, coarseType, 2, cx, cz, cy, true, false);
                    } else if (b10 == COARSE_WATER && b01 == COARSE_WATER && b00 == COARSE_AIR && b11 == COARSE_AIR) {
                        bridgePinchedFace(fineType, coarseType, 2, cx, cz, cy, false, true);
                    } else if (b00 == COARSE_WATER && b11 == COARSE_WATER && b10 == COARSE_AIR && b01 == COARSE_AIR) {
                        bridgePinchedFace(fineType, coarseType, 2, cx, cz, cy, true, true);
                    }
                }
            }
        }
    }

    private static void rescuePuncturedCoarseEdges(byte[] fineType, byte[] rawBase, byte[] baseCoarse) {
        // X-edges: (cx, cy, cz) -- (cx + 1, cy, cz), midpoint M = (2*cx + 1, 2*cy, 2*cz)
        for (int cx = RAW_MIN; cx < EDGE_GRID_MAX; cx++) {
            int mx = (cx << 1) + 1;
            int fxBase = (mx - FINE_MIN) * FINE_STRIDE_X;
            for (int cy = BASE_MIN; cy < BASE_MAX; cy++) {
                int my = cy << 1;
                int fxyBase = fxBase + (my - FINE_MIN) * FINE_STRIDE_Y + ((BASE_MIN << 1) - FINE_MIN);
                for (int cz = BASE_MIN, fi = fxyBase; cz < BASE_MAX; cz++, fi += 2) {
                    byte ft = fineType[fi];
                    if (ft >= FINE_WATER) {
                        rescueSinglePuncturedEdge(fineType, rawBase, baseCoarse, 0, cx, cy, cz, mx, my, cz << 1, ft == FINE_WATER);
                    }
                }
            }
        }
        // Y-edges: (cx, cy, cz) -- (cx, cy + 1, cz), midpoint M = (2*cx, 2*cy + 1, 2*cz)
        for (int cx = BASE_MIN; cx < BASE_MAX; cx++) {
            int mx = cx << 1;
            int fxBase = (mx - FINE_MIN) * FINE_STRIDE_X;
            for (int cy = RAW_MIN; cy < EDGE_GRID_MAX; cy++) {
                int my = (cy << 1) + 1;
                int fxyBase = fxBase + (my - FINE_MIN) * FINE_STRIDE_Y + ((BASE_MIN << 1) - FINE_MIN);
                for (int cz = BASE_MIN, fi = fxyBase; cz < BASE_MAX; cz++, fi += 2) {
                    byte ft = fineType[fi];
                    if (ft >= FINE_WATER) {
                        rescueSinglePuncturedEdge(fineType, rawBase, baseCoarse, 1, cx, cy, cz, mx, my, cz << 1, ft == FINE_WATER);
                    }
                }
            }
        }
        // Z-edges: (cx, cy, cz) -- (cx, cy, cz + 1), midpoint M = (2*cx, 2*cy, 2*cz + 1)
        for (int cx = BASE_MIN; cx < BASE_MAX; cx++) {
            int mx = cx << 1;
            int fxBase = (mx - FINE_MIN) * FINE_STRIDE_X;
            for (int cy = BASE_MIN; cy < BASE_MAX; cy++) {
                int my = cy << 1;
                int fxyBase = fxBase + (my - FINE_MIN) * FINE_STRIDE_Y + ((RAW_MIN << 1) + 1 - FINE_MIN);
                for (int cz = RAW_MIN, fi = fxyBase; cz < EDGE_GRID_MAX; cz++, fi += 2) {
                    byte ft = fineType[fi];
                    if (ft >= FINE_WATER) {
                        rescueSinglePuncturedEdge(fineType, rawBase, baseCoarse, 2, cx, cy, cz, mx, my, (cz << 1) + 1, ft == FINE_WATER);
                    }
                }
            }
        }
    }

    private static void rescueSinglePuncturedEdge(
            byte[] fineType, byte[] rawBase, byte[] baseCoarse,
            int axis, int cx, int cy, int cz, int mx, int my, int mz, boolean waterEdge) {
        int c1x = cx + (axis == 0 ? 1 : 0);
        int c1y = cy + (axis == 1 ? 1 : 0);
        int c1z = cz + (axis == 2 ? 1 : 0);
        byte r0 = rawBase[rawIndex(cx, cy, cz)];
        byte r1 = rawBase[rawIndex(c1x, c1y, c1z)];
        if (waterEdge ? (r0 != COARSE_AIR || r1 != COARSE_AIR) : (r0 == COARSE_SOLID || r1 == COARSE_SOLID)) {
            return;
        }

        // Reject isolated 1x1x1 sub-voxel specks (e.g. single floating leaf tufts) using a periodic seam-invariant 3x3x3 window
        byte minFt = waterEdge ? FINE_WATER : FINE_TRANS_SOLID;
        int fxMin = axis == 0 ? mx - 1 : ((cx & T_MASK) != 0 ? mx - 1 : mx - 2);
        int fyMin = axis == 1 ? my - 1 : ((cy & T_MASK) != 0 ? my - 1 : my - 2);
        int fzMin = axis == 2 ? mz - 1 : ((cz & T_MASK) != 0 ? mz - 1 : mz - 2);
        int matchCount = 0;
        NEIGHBOR_SCAN:
        for (int fx = fxMin; fx <= fxMin + 2; fx++) {
            int ix = (fx - FINE_MIN) * FINE_STRIDE_X;
            for (int fy = fyMin; fy <= fyMin + 2; fy++) {
                int ixy = ix + (fy - FINE_MIN) * FINE_STRIDE_Y - FINE_MIN;
                for (int fz = fzMin; fz <= fzMin + 2; fz++) {
                    if (fineType[ixy + fz] >= minFt && ++matchCount >= 2) {
                        break NEIGHBOR_SCAN;
                    }
                }
            }
        }
        if (matchCount < 2) {
            return;
        }

        int cAxis = axis == 0 ? cx : (axis == 1 ? cy : cz);
        boolean can0 = (cAxis & T_MASK) != 0;
        boolean can1 = ((cAxis + 1) & T_MASK) != 0;

        boolean pick0;
        if (can0 && can1) {
            byte minRaw = waterEdge ? COARSE_WATER : COARSE_SOLID;
            int sup0 = countFineMinInB(fineType, cx, cy, cz, minFt);
            int sup1 = countFineMinInB(fineType, c1x, c1y, c1z, minFt);
            int adj0 = countPerpRawMinNeighbors(rawBase, axis, cx, cy, cz, minRaw);
            int adj1 = countPerpRawMinNeighbors(rawBase, axis, c1x, c1y, c1z, minRaw);
            int score0 = (sup0 << 3) + adj0;
            int score1 = (sup1 << 3) + adj1;
            pick0 = score0 >= score1;
        } else {
            pick0 = can0;
        }

        int wx = pick0 ? cx : c1x;
        int wy = pick0 ? cy : c1y;
        int wz = pick0 ? cz : c1z;
        if (wx >= BASE_MIN && wx < BASE_MAX && wy >= BASE_MIN && wy < BASE_MAX && wz >= BASE_MIN && wz < BASE_MAX) {
            int bi = baseIndex(wx, wy, wz);
            if (!waterEdge) {
                baseCoarse[bi] = COARSE_SOLID;
            } else if (baseCoarse[bi] == COARSE_AIR) {
                baseCoarse[bi] = COARSE_WATER;
            }
        }
    }

    private static int countPerpRawMinNeighbors(byte[] rawBase, int axis, int cx, int cy, int cz, byte minRaw) {
        int count = 0;
        if (axis != 0) {
            if (rawBase[rawIndex(cx - 1, cy, cz)] >= minRaw) {
                count++;
            }
            if ((cx & T_MASK) != 0 && rawBase[rawIndex(cx + 1, cy, cz)] >= minRaw) {
                count++;
            }
        }
        if (axis != 1) {
            if (rawBase[rawIndex(cx, cy - 1, cz)] >= minRaw) {
                count++;
            }
            if ((cy & T_MASK) != 0 && rawBase[rawIndex(cx, cy + 1, cz)] >= minRaw) {
                count++;
            }
        }
        if (axis != 2) {
            if (rawBase[rawIndex(cx, cy, cz - 1)] >= minRaw) {
                count++;
            }
            if ((cz & T_MASK) != 0 && rawBase[rawIndex(cx, cy, cz + 1)] >= minRaw) {
                count++;
            }
        }
        return count;
    }

    private static int fineMinPoint(byte[] fineType, int plane, int fu, int fv, int fw, byte minFt) {
        int fx;
        int fy;
        int fz;
        if (plane == 0) { // XY
            fx = fu;
            fy = fv;
            fz = fw;
        } else if (plane == 1) { // ZY
            fx = fw;
            fy = fv;
            fz = fu;
        } else { // XZ
            fx = fu;
            fy = fw;
            fz = fv;
        }
        return fineType[fineIndex(fx, fy, fz)] >= minFt ? 1 : 0;
    }

    private static int countFineMinInB(byte[] fineType, int cx, int cy, int cz, byte minFt) {
        int baseFi = fineIndex(cx << 1, cy << 1, cz << 1);
        int count = 0;
        for (int ox = 0; ox <= 1; ox++) {
            int ix = baseFi - ox * FINE_STRIDE_X;
            for (int oy = 0; oy <= 1; oy++) {
                int ixy = ix - oy * FINE_STRIDE_Y;
                if (fineType[ixy] >= minFt) {
                    count++;
                }
                if (fineType[ixy - 1] >= minFt) {
                    count++;
                }
            }
        }
        return count;
    }

    private static void bridgePinchedFace(
            byte[] fineType, byte[] coarseType,
            int plane, int u0, int v0, int w, boolean slash, boolean waterPinch) {
        boolean canP;
        boolean canQ;
        if (slash) {
            canP = (v0 & T_MASK) != 0;
            canQ = (u0 & T_MASK) != 0;
            if (!canP && !canQ) {
                return;
            }
        } else {
            canP = (u0 & T_MASK) != 0 && (v0 & T_MASK) != 0;
            canQ = true;
        }

        int pu = slash ? (u0 + 1) : u0;
        int pv = v0;
        int qu = slash ? u0 : (u0 + 1);
        int qv = v0 + 1;

        int px, py, pz, qx, qy, qz;
        if (plane == 0) { // XY
            px = pu; py = pv; pz = w;
            qx = qu; qy = qv; qz = w;
        } else if (plane == 1) { // ZY
            px = w; py = pv; pz = pu;
            qx = w; qy = qv; qz = qu;
        } else { // XZ
            px = pu; py = w; pz = pv;
            qx = qu; qy = w; qz = qv;
        }

        byte minFt = waterPinch ? FINE_WATER : FINE_TRANS_SOLID;
        int supBP = countFineMinInB(fineType, px, py, pz, minFt);
        int supBQ = countFineMinInB(fineType, qx, qy, qz, minFt);

        int fu0 = u0 << 1;
        int fv0 = v0 << 1;
        int fw0 = w << 1;
        int c11 = 0;
        int e10 = 0;
        int e12 = 0;
        int e01 = 0;
        int e21 = 0;
        for (int ow = 0; ow <= 1; ow++) {
            int fw = fw0 - ow;
            c11 += fineMinPoint(fineType, plane, fu0 + 1, fv0 + 1, fw, minFt);
            e10 += fineMinPoint(fineType, plane, fu0 + 1, fv0, fw, minFt);
            e12 += fineMinPoint(fineType, plane, fu0 + 1, fv0 + 2, fw, minFt);
            e01 += fineMinPoint(fineType, plane, fu0, fv0 + 1, fw, minFt);
            e21 += fineMinPoint(fineType, plane, fu0 + 2, fv0 + 1, fw, minFt);
        }

        if (!waterPinch && supBP + supBQ + c11 + e10 + e12 + e01 + e21 == 0) {
            return;
        }

        int nearP = slash ? (e10 + e21) : (e10 + e01);
        int nearQ = slash ? (e01 + e12) : (e12 + e21);
        int scoreP = (supBP << 4) + nearP;
        int scoreQ = (supBQ << 4) + nearQ;

        boolean pickP = canP && (!canQ || scoreP >= scoreQ);
        int wx = pickP ? px : qx;
        int wy = pickP ? py : qy;
        int wz = pickP ? pz : qz;
        if (wx >= DST_MIN && wx < DST_MAX && wy >= DST_MIN && wy < DST_MAX && wz >= DST_MIN && wz < DST_MAX) {
            int di = dstIndex(wx, wy, wz);
            if (!waterPinch) {
                coarseType[di] = COARSE_SOLID;
            } else if (coarseType[di] == COARSE_AIR) {
                coarseType[di] = COARSE_WATER;
            }
        }
    }

    private static int maxPositiveFineYSky(WorkerContext ctx, int cx, int cy, int cz) {
        int maxSky = 0;
        for (int u = 0; u <= 1; u++) {
            int vx = (cx << 1) + u;
            for (int v = 0; v <= 1; v++) {
                int vz = (cz << 1) + v;
                for (int s = 1; s <= 2; s++) {
                    int vy = (cy << 1) - 1 + s;
                    int fvi = fvIndex(vx, vy, vz);
                    int dir = (ctx.fvEdges[fvi] >> 2) & EDGE_DIR_MASK;
                    if (dir == EDGE_DIR_POSITIVE) {
                        int sky = unpackSkyLight((byte) ctx.fvBiomeLight[fvi]);
                        if (sky > maxSky) {
                            maxSky = sky;
                        }
                    }
                }
            }
        }
        return maxSky;
    }

    /**
     * Resolves material state, coarse crossing position {@code [0..POS_ONE]}, and merged biome+maxLight for an
     * active coarse edge from the 4 parallel fine edge sub-lines in its 2x2 tube.
     *
     * @return packed {@code (bl << 40) | (finalT << 32) | (finalState & 0xFFFFFFFFL)}
     */
    private static long resolveTubeSurface(
            WorkerContext ctx, FExtendedStateRegistryData stateData,
            int cx, int cy, int cz, int edge, int finalDir, boolean wantWater) {
        final int sMax = 2;
        int edgeShift = edge << 1;
        int posShift = edge << 2;
        boolean checkDisplacedSeabed = edge == 1 && finalDir == EDGE_DIR_POSITIVE && !wantWater && cy + 1 < T_VOXELS;

        int candCount = 0;
        int sumT = 0;
        int maxSky = 0;
        int maxBlk = 0;

        for (int u = 0; u <= 1; u++) {
            for (int v = 0; v <= 1; v++) {
                boolean matchedLine = false;
                for (int step = 0; step <= sMax; step++) {
                    // Walk from the outer (air/lower-type) side inward so external roofs/cladding beat internal backing
                    int s = finalDir == EDGE_DIR_POSITIVE ? (sMax - step) : step;
                    int vx;
                    int vy;
                    int vz;
                    if (edge == 0) {
                        vx = (cx << 1) - 1 + s;
                        vy = (cy << 1) + u;
                        vz = (cz << 1) + v;
                    } else if (edge == 1) {
                        vx = (cx << 1) + u;
                        vy = (cy << 1) - 1 + s;
                        vz = (cz << 1) + v;
                    } else {
                        vx = (cx << 1) + u;
                        vy = (cy << 1) + v;
                        vz = (cz << 1) - 1 + s;
                    }

                    int fvi = fvIndex(vx, vy, vz);
                    int fEdges = ctx.fvEdges[fvi] & 0xFF;
                    if (fEdges == 0) {
                        continue;
                    }
                    int fDir = (fEdges >> edgeShift) & EDGE_DIR_MASK;
                    if (fDir != finalDir && fDir != EDGE_DIR_BOTH) {
                        continue;
                    }
                    int fState = ctx.fvStates[fvi * EDGE_COUNT + edge];
                    if (fState == 0) {
                        fState = 1;
                    }
                    if (stateData.isWater(fState) != wantWater) {
                        continue;
                    }

                    int bl = ctx.fvBiomeLight[fvi];
                    int sky = unpackSkyLight((byte) bl);
                    int blk = unpackBlockLight((byte) bl);
                    if (sky > maxSky) {
                        maxSky = sky;
                    }
                    if (blk > maxBlk) {
                        maxBlk = blk;
                    }

                    if (!matchedLine) {
                        matchedLine = true;
                        int finePos = (ctx.fvPos[fvi] >>> posShift) & 0xF;
                        int coarseT;
                        if (s == 0) {
                            coarseT = 0;
                        } else if (s == 1) {
                            coarseT = finePos >> 1;
                        } else {
                            coarseT = (POS_ONE + finePos) >> 1;
                        }

                        int idx = candCount++;
                        ctx.candState[idx] = fState;
                        ctx.candT[idx] = coarseT;
                        ctx.candBL[idx] = bl;
                        ctx.candOutRank[idx] = sMax - step;
                        ctx.candFineY[idx] = vy;
                        sumT += coarseT;
                    }
                }

                // If shallow-water separation pushed a seabed down by 1 coarse corner from cy + 1 onto cy -> cy + 1,
                // inspect vy = 2*(cy + 1) (s = 3) so the displaced seabed keeps its true sand/gravel state and Y.
                if (!matchedLine && checkDisplacedSeabed) {
                    int vx = (cx << 1) + u;
                    int vy = (cy << 1) + 2;
                    int vz = (cz << 1) + v;
                    int fvi = fvIndex(vx, vy, vz);
                    int fEdges = ctx.fvEdges[fvi] & 0xFF;
                    if (fEdges != 0) {
                        int fDir = (fEdges >> 2) & EDGE_DIR_MASK;
                        if (fDir == EDGE_DIR_POSITIVE || fDir == EDGE_DIR_BOTH) {
                            int fState = ctx.fvStates[fvi * EDGE_COUNT + 1];
                            if (fState == 0) {
                                fState = 1;
                            }
                            if (!stateData.isWater(fState)) {
                                int bl = ctx.fvBiomeLight[fvi];
                                int sky = unpackSkyLight((byte) bl);
                                int blk = unpackBlockLight((byte) bl);
                                if (sky > maxSky) {
                                    maxSky = sky;
                                }
                                if (blk > maxBlk) {
                                    maxBlk = blk;
                                }
                                int idx = candCount++;
                                ctx.candState[idx] = fState;
                                ctx.candT[idx] = POS_ONE;
                                ctx.candBL[idx] = bl;
                                ctx.candOutRank[idx] = 3;
                                ctx.candFineY[idx] = vy;
                                sumT += POS_ONE;
                            }
                        }
                    }
                }
            }
        }

        if (candCount > 0) {
            int finalT = clamp((sumT + (candCount >> 1)) / candCount, 0, POS_ONE);

            // Pick winning state by majority across the (up to 4) sub-lines so 1-block arrow-slits/trim do not flood
            // whole coarse walls, breaking ties by outer position, higher fine Y, and skylight.
            int bestIdx = 0;
            int bestVotes = 0;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < candCount; i++) {
                int st = ctx.candState[i];
                int votes = 0;
                for (int j = 0; j < candCount; j++) {
                    if (ctx.candState[j] == st) {
                        votes++;
                    }
                }
                int sky = unpackSkyLight((byte) ctx.candBL[i]);
                boolean opaque = !wantWater && stateData.type(st) == BLOCK_TYPE_OPAQUE;
                int score = (ctx.candOutRank[i] << 14)
                        + ((ctx.candFineY[i] + 16) << 6)
                        + (sky << 1)
                        + (opaque ? 1 : 0);
                if (votes > bestVotes || (votes == bestVotes && score > bestScore)) {
                    bestVotes = votes;
                    bestScore = score;
                    bestIdx = i;
                }
            }

            int winState = ctx.candState[bestIdx];
            int winBiome = ctx.candBL[bestIdx] >>> 8;
            int mergedBL = (winBiome << 8) | (packLight(maxSky, maxBlk) & 0xFF);
            return ((long) mergedBL << 40) | ((long) (finalT & 0xFF) << 32) | (winState & 0xFFFFFFFFL);
        }

        // Fallback if transition occurred across perpendicular sub-edges (e.g. diagonal corner cap):
        // scan the immediate fine neighborhood around the higher-type coarse corner on all 3 axes, aggregating max light.
        int hx = edge == 0 ? (finalDir == EDGE_DIR_POSITIVE ? cx : cx + 1) : cx + 1;
        int hy = edge == 1 ? (finalDir == EDGE_DIR_POSITIVE ? cy : cy + 1) : cy + 1;
        int hz = edge == 2 ? (finalDir == EDGE_DIR_POSITIVE ? cz : cz + 1) : cz + 1;
        int bestFallbackState = 0;
        int bestFallbackBiome = 0;
        int bestFallbackScore = Integer.MIN_VALUE;
        for (int dx = -2; dx <= 1; dx++) {
            int vx = (hx << 1) + dx;
            if (vx < FV_MIN || vx >= FV_MAX) {
                continue;
            }
            for (int dy = -2; dy <= 1; dy++) {
                int vy = (hy << 1) + dy;
                if (vy < FV_MIN || vy >= FV_MAX) {
                    continue;
                }
                for (int dz = -2; dz <= 1; dz++) {
                    int vz = (hz << 1) + dz;
                    if (vz < FV_MIN || vz >= FV_MAX) {
                        continue;
                    }
                    int fvi = fvIndex(vx, vy, vz);
                    int fEdges = ctx.fvEdges[fvi] & 0xFF;
                    if (fEdges == 0) {
                        continue;
                    }
                    int bl = ctx.fvBiomeLight[fvi];
                    int sky = unpackSkyLight((byte) bl);
                    int blk = unpackBlockLight((byte) bl);
                    for (int a = 0; a < EDGE_COUNT; a++) {
                        if (((fEdges >> (a << 1)) & EDGE_DIR_MASK) == EDGE_DIR_NONE) {
                            continue;
                        }
                        int st = ctx.fvStates[fvi * EDGE_COUNT + a];
                        if (st != 0 && stateData.isWater(st) == wantWater) {
                            if (sky > maxSky) {
                                maxSky = sky;
                            }
                            if (blk > maxBlk) {
                                maxBlk = blk;
                            }
                            boolean opaque = !wantWater && stateData.type(st) == BLOCK_TYPE_OPAQUE;
                            int distPenalty = Math.abs(dx + 1) + Math.abs(dy + 1) + Math.abs(dz + 1);
                            int score = ((8 - distPenalty) << 12) + ((vy + 16) << 4) + (sky << 1) + (opaque ? 1 : 0);
                            if (score > bestFallbackScore) {
                                bestFallbackScore = score;
                                bestFallbackState = st;
                                bestFallbackBiome = bl >>> 8;
                            }
                        }
                    }
                }
            }
        }
        if (bestFallbackState != 0) {
            int mergedBL = (bestFallbackBiome << 8) | (packLight(maxSky, maxBlk) & 0xFF);
            return ((long) mergedBL << 40) | ((long) (POS_ONE >> 1) << 32) | (bestFallbackState & 0xFFFFFFFFL);
        }

        boolean useTransSolid = !wantWater
                && ctx.defaultTransSolidState != 0
                && ctx.fineType[fineIndex(hx << 1, hy << 1, hz << 1)] == FINE_TRANS_SOLID;
        int fallbackState = wantWater && ctx.defaultWaterState != 0
                ? ctx.defaultWaterState
                : (useTransSolid ? ctx.defaultTransSolidState : ctx.defaultSolidState);
        int fallbackBL = wantWater && ctx.defaultWaterState != 0
                ? ctx.defaultWaterBL
                : (useTransSolid ? ctx.defaultTransSolidBL : ctx.defaultSolidBL);
        return ((long) fallbackBL << 40) | ((long) (POS_ONE >> 1) << 32) | (fallbackState & 0xFFFFFFFFL);
    }
}
