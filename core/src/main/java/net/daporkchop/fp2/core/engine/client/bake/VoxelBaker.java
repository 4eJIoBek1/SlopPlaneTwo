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

package net.daporkchop.fp2.core.engine.client.bake;

import lombok.NonNull;
import lombok.val;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.core.client.render.LevelRenderer;
import net.daporkchop.fp2.core.client.render.TextureUVs;
import net.daporkchop.fp2.core.engine.DirectTilePosAccess;
import net.daporkchop.fp2.core.engine.Tile;
import net.daporkchop.fp2.core.engine.TileData;
import net.daporkchop.fp2.core.engine.TilePos;
import net.daporkchop.fp2.core.engine.api.ctx.IFarClientContext;
import net.daporkchop.fp2.core.engine.client.RenderConstants;
import net.daporkchop.fp2.core.engine.client.struct.VoxelLocalAttributes;
import net.daporkchop.fp2.core.engine.util.TilePosSingleLevelAABBSet;
import net.daporkchop.fp2.core.util.GlobalAllocators;
import net.daporkchop.fp2.gl.attribute.AttributeWriter;
import net.daporkchop.fp2.gl.draw.DrawMode;
import net.daporkchop.fp2.gl.draw.index.IndexWriter;
import net.daporkchop.lib.common.pool.array.ArrayAllocator;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static net.daporkchop.fp2.core.engine.EngineConstants.*;
import static net.daporkchop.fp2.core.util.math.MathUtil.*;

/**
 * Shared code for baking voxel geometry.
 *
 * @author DaPorkchop_
 */
public class VoxelBaker implements IRenderBaker<VoxelLocalAttributes> {
    protected static final int COARSE_SEAM_SEARCH_RADIUS = 4;
    private static final int[] EDGE_FALLBACK_ORDER = { 1, 0, 2 };

    protected static int vertexMapIndex(int dx, int dy, int dz, int i, int edge) {
        int j = CONNECTION_INDICES[i];
        int ddx = dx + ((j >> 2) & 1);
        int ddy = dy + ((j >> 1) & 1);
        int ddz = dz + (j & 1);

        return ((ddx * T_VERTS + ddy) * T_VERTS + ddz) * EDGE_COUNT + edge;
    }

    protected final LevelRenderer levelRenderer;
    protected final TextureUVs textureUVs;
    protected final boolean forceBlockyMesh;
    protected final boolean useTriangles;

    public VoxelBaker(@NonNull IFarClientContext context, @NonNull DrawMode drawMode) {
        this.levelRenderer = context.level().renderer();
        this.textureUVs = this.levelRenderer.textureUVs();
        this.forceBlockyMesh = context.fp2().globalConfig().quality().forceBlockyMesh();

        switch (drawMode) {
            case QUADS:
            case TRIANGLES:
                this.useTriangles = drawMode == DrawMode.TRIANGLES;
                break;
            default:
                throw new IllegalArgumentException("Unsupported draw mode: " + drawMode);
        }
    }

    @Override
    public Set<TilePos> bakeOutputs(@NonNull TilePos srcPos) {
        int x = srcPos.x();
        int y = srcPos.y();
        int z = srcPos.z();
        int level = srcPos.level();

        return TilePosSingleLevelAABBSet.createInclusive(
                new TilePos(level, x - 1, y - 1, z - 1),
                new TilePos(level, x, level == 0 ? y : y + 1, z));
    }

    @Override
    public List<TilePos> bakeInputs(@NonNull TilePos dstPos) {
        int x = dstPos.x();
        int y = dstPos.y();
        int z = dstPos.z();
        int level = dstPos.level();

        val res = DirectTilePosAccess.newPositionArrayList();
        for (int dx = 0; dx <= 1; dx++) {
            for (int dy = 0; dy <= 1; dy++) {
                for (int dz = 0; dz <= 1; dz++) {
                    res.add(new TilePos(level, x + dx, y + dy, z + dz));
                }
            }
        }
        if (level >= 1) {
            //also include the row of horizontal neighbors directly underneath (dy = -1) so coarse seam bridging
            //  near tile Y-boundaries (e.g. Y = 64) can still locate a neighbor surface within +-2 voxels
            res.add(new TilePos(level, x, y - 1, z));
            res.add(new TilePos(level, x, y - 1, z + 1));
            res.add(new TilePos(level, x + 1, y - 1, z));
            res.add(new TilePos(level, x + 1, y - 1, z + 1));
        }
        return res;
    }

    @Override
    public void bake(@NonNull TilePos pos, @NonNull Tile[] srcs, @NonNull BakeOutput<VoxelLocalAttributes> output) {
        if (srcs[0] == null) {
            return;
        }

        ArrayAllocator<int[]> alloc = GlobalAllocators.ALLOC_INT.get();
        int[] map = alloc.atLeast(cb(T_VERTS) * EDGE_COUNT);
        Arrays.fill(map, 0, cb(T_VERTS) * EDGE_COUNT, -1);

        try {
            //step 1: write vertices for all source tiles, and assign indices
            this.writeVertices(srcs, pos.minBlockX(), pos.minBlockY(), pos.minBlockZ(), pos.level(), map, output.verts);

            //step 2: write indices to actually connect the vertices and build the mesh
            this.writeIndices(srcs, srcs[0], pos.minBlockX(), pos.minBlockY(), pos.minBlockZ(), pos.level(), map, output.verts, output.indicesPerPass);
        } finally {
            alloc.release(map);
        }
    }

    protected void writeVertices(Tile[] srcs, int blockX, int blockY, int blockZ, int level, int[] map, AttributeWriter<VoxelLocalAttributes> verts) {
        final TileData data = new TileData();

        for (int i = 0; i < 8; i++) {
            Tile src = srcs[i];
            if (src == null) {
                continue;
            }

            int maxDx = CONNECTION_INTERSECTION_VOLUMES[i * 3 + 0];
            int maxDy = CONNECTION_INTERSECTION_VOLUMES[i * 3 + 1];
            int maxDz = CONNECTION_INTERSECTION_VOLUMES[i * 3 + 2];
            for (int dx = 0; dx < maxDx; dx++) {
                for (int dy = 0; dy < maxDy; dy++) {
                    for (int dz = 0; dz < maxDz; dz++) {
                        if (!src.get(dx, dy, dz, data)) {
                            continue;
                        }

                        this.writeVertex(blockX, blockY, blockZ, level, dx + (((i >> 2) & 1) << T_SHIFT), dy + (((i >> 1) & 1) << T_SHIFT), dz + ((i & 1) << T_SHIFT), data, verts, map);
                    }
                }
            }
        }
    }

    protected void writeVertex(int baseX, int baseY, int baseZ, int level, int x, int y, int z, TileData data, AttributeWriter<VoxelLocalAttributes> vertices, int[] map) {
        baseX += (x & T_VOXELS) << level;
        baseY += (y & T_VOXELS) << level;
        baseZ += (z & T_VOXELS) << level;

        int baseMapIndex = ((x * T_VERTS + y) * T_VERTS + z) * 3;

        final int blockX = baseX + ((x & ~(x & T_VOXELS)) << level);
        final int blockY = baseY + ((y & ~(y & T_VOXELS)) << level);
        final int blockZ = baseZ + ((z & ~(z & T_VOXELS)) << level);

        final int fractMask = this.forceBlockyMesh ? 0 : -1;

        int blockLight = BlockLevelConstants.unpackBlockLight(data.light);
        int skyLight = BlockLevelConstants.unpackSkyLight(data.light);
        //sky and block light are one unsigned byte each, and are interpreted as normalized floats. since the lightmap texture is 16x16, using
        //  the upper 4 bits for the regular light level (which is in range [0,15]) results in a float range of [0,15/16]. additionally, we set
        //  the bottom 4 bits to 0b1000. this is equivalent to an offset of 0.5 texels, which prevents blending artifacts when sampling right along
        //  the edge of a texture.
        vertices.append()
                .light((blockLight << 4) | 8, (skyLight << 4) | 8)
                .pos((x << POS_FRACT_SHIFT) + (data.x & fractMask), (y << POS_FRACT_SHIFT) + (data.y & fractMask), (z << POS_FRACT_SHIFT) + (data.z & fractMask))
                .close();

        boolean first = true;
        EDGES:
        for (int edge = 0; edge < EDGE_COUNT; edge++) {
            for (int j = 0; j < edge; j++) {
                if (data.states[j] == data.states[edge]) { //states match, don't duplicate vertex data for this edge
                    map[baseMapIndex + edge] = map[baseMapIndex + j];
                    continue EDGES;
                }
            }

            if (!first) {
                vertices.appendCopy(vertices.size() - 1).close();
            }

            vertices.back()
                    .state(this.textureUVs.state2index(data.states[edge]))
                    .color(this.levelRenderer.tintFactorForStateInBiomeAtPos(data.states[edge], data.biome, blockX, blockY, blockZ))
                    .close();

            map[baseMapIndex + edge] = vertices.size() - 1;
            first = false;
        }
    }

    protected void writeIndices(Tile[] srcs, Tile src, int baseX, int baseY, int baseZ, int level, int[] map, AttributeWriter<VoxelLocalAttributes> verts, IndexWriter[] indices) {
        final TileData data = new TileData();
        final TileData probe = new TileData();
        final int[] matchedNyOut = new int[1];

        for (int j = 0; j < src.count(); j++) {
            int voxelPos = src.get(j, data);
            int dx = (voxelPos >> (T_SHIFT << 1)) & T_MASK;
            int dy = (voxelPos >> T_SHIFT) & T_MASK;
            int dz = voxelPos & T_MASK;

            int edges = data.edges;
            if ((((edges >> 2) ^ (edges >> 3)) & 1) != 0) { //for some reason y is backwards... let's invert it
                edges ^= EDGE_DIR_MASK << 2;
            }
            for (int edge = 0; edge < EDGE_COUNT; edge++) {
                if ((edges & (EDGE_DIR_MASK << (edge << 1))) == EDGE_DIR_NONE) {
                    continue;
                }

                int base = edge * CONNECTION_INDEX_COUNT;
                int provoking = map[vertexMapIndex(dx, dy, dz, base, edge)];
                if (provoking < 0) {
                    continue;
                }
                int c0 = map[vertexMapIndex(dx, dy, dz, base + 1, edge)];
                int c1 = map[vertexMapIndex(dx, dy, dz, base + 2, edge)];
                int oppositeCorner = map[vertexMapIndex(dx, dy, dz, base + 3, edge)];

                int nyC0 = dy;
                int nyC1 = dy;
                int nyOpp = dy;
                if (c0 < 0 || c1 < 0 || oppositeCorner < 0) {
                    if (level == 0) {
                        continue; //skip if any of the vertices are missing
                    }
                    int faceState = data.states[edge];
                    if (level == 1 && this.levelRenderer.isFoliage(faceState)
                            && this.hasLowerHorizontalSurface(srcs, probe, dx, dy, dz)) {
                        continue;
                    }
                    int faceRenderType = this.levelRenderer.renderTypeForState(faceState);
                    if (c0 < 0) {
                        c0 = this.findOrAppendCoarseSeamVertex(srcs, probe, data, dx, dy, dz, base + 1, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, false, matchedNyOut);
                        if (c0 < 0) {
                            continue;
                        }
                        nyC0 = matchedNyOut[0];
                    }
                    if (c1 < 0) {
                        c1 = this.findOrAppendCoarseSeamVertex(srcs, probe, data, dx, dy, dz, base + 2, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, false, matchedNyOut);
                        if (c1 < 0) {
                            continue;
                        }
                        nyC1 = matchedNyOut[0];
                    }
                    if (oppositeCorner < 0) {
                        oppositeCorner = this.findOrAppendCoarseSeamVertex(srcs, probe, data, dx, dy, dz, base + 3, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, false, matchedNyOut);
                        if (oppositeCorner < 0) {
                            continue;
                        }
                        nyOpp = matchedNyOut[0];
                    }
                }

                int faceState = data.states[edge];
                int faceRenderType = this.levelRenderer.renderTypeForState(faceState);
                IndexWriter buf = indices[faceRenderType];

                boolean water = false; //TODO: isWater(data.states[edge]);
                if (water) {
                    edges |= EDGE_DIR_BOTH << (edge << 1);
                }

                // If a coarse horizontal surface quad connects across a tile border to neighbor vertices that have
                // no active horizontal surface (e.g. passive cliff corner vertices with edges==0 at x=0/z=0 while
                // the neighbor's actual horizontal surface sits 1..4 voxels higher/lower at x=4/z=4), emit a
                // watertight stitch quad from those border vertices to the neighbor's horizontal surface without
                // disturbing the primary quad — skipping the stitch when the neighbor already emits that exact
                // vertical wall face (to avoid duplicate quads / z-fighting on normal hills and cliffs).
                int stitchC0 = c0;
                int stitchC1 = c1;
                int stitchOpp = oppositeCorner;
                if (level >= 1 && edge == 1 && (dx == T_VOXELS - 1 || dz == T_VOXELS - 1)
                        && !(level == 1 && this.levelRenderer.isFoliage(faceState) && this.hasLowerHorizontalSurface(srcs, probe, dx, dy, dz))) {
                    if (dz == T_VOXELS - 1) {
                        int r = this.maybeFindSurfaceSeamTarget(srcs, probe, data, dx, dy, dz, base + 1, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, matchedNyOut);
                        if (r >= 0) {
                            stitchC0 = r;
                            nyC0 = matchedNyOut[0];
                        }
                    }
                    if (dx == T_VOXELS - 1) {
                        int r = this.maybeFindSurfaceSeamTarget(srcs, probe, data, dx, dy, dz, base + 2, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, matchedNyOut);
                        if (r >= 0) {
                            stitchC1 = r;
                            nyC1 = matchedNyOut[0];
                        }
                    }
                    {
                        int r = this.maybeFindSurfaceSeamTarget(srcs, probe, data, dx, dy, dz, base + 3, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, matchedNyOut);
                        if (r >= 0) {
                            stitchOpp = r;
                            nyOpp = matchedNyOut[0];
                        }
                    }
                }

                this.emitOrientedQuad(buf, edges, edge, oppositeCorner, c0, c1, provoking);

                boolean upwardHoriz = (data.edges & (EDGE_DIR_POSITIVE << 2)) != 0;
                if (dx == T_VOXELS - 1 && (stitchC1 != c1 || stitchOpp != oppositeCorner)) {
                    int oppSpanNy = stitchOpp != oppositeCorner ? nyOpp : dy;
                    if (stitchC1 != c1 && stitchOpp != oppositeCorner && (nyC1 - dy) * (nyOpp - dy) < 0) {
                        // Opposite vertical directions: split into two non-overlapping triangles instead of a bowtie.
                        this.emitOrientedQuad(buf, edges, edge, oppositeCorner, c1, oppositeCorner, stitchC1);
                        if (!this.neighborHasVerticalWall(srcs, probe, 1, 0, 0, dz, dy, oppSpanNy, 0, upwardHoriz)) {
                            this.emitOrientedQuad(buf, edges, edge, c1, c1, oppositeCorner, stitchOpp);
                        }
                    } else if (!this.neighborHasVerticalWall(srcs, probe, 1, 0, 0, dz, dy, oppSpanNy, 0, upwardHoriz)) {
                        // Rotate quad indices (preserving exact winding/normal) so a freshly appended stitch vertex
                        // (guaranteed to carry valid faceState, light, and biome tint) is always the provoking vertex.
                        if (stitchC1 != c1) {
                            this.emitOrientedQuad(buf, edges, edge, oppositeCorner, c1, stitchOpp, stitchC1);
                        } else {
                            this.emitOrientedQuad(buf, edges, edge, c1, stitchC1, oppositeCorner, stitchOpp);
                        }
                    }
                }
                if (dz == T_VOXELS - 1 && (stitchC0 != c0 || stitchOpp != oppositeCorner)) {
                    int oppSpanNy = stitchOpp != oppositeCorner ? nyOpp : dy;
                    if (stitchC0 != c0 && stitchOpp != oppositeCorner && (nyC0 - dy) * (nyOpp - dy) < 0) {
                        this.emitOrientedQuad(buf, edges, edge, oppositeCorner, oppositeCorner, c0, stitchC0);
                        if (!this.neighborHasVerticalWall(srcs, probe, 0, 1, dx, 0, dy, oppSpanNy, 2, upwardHoriz)) {
                            this.emitOrientedQuad(buf, edges, edge, c0, oppositeCorner, c0, stitchOpp);
                        }
                    } else if (!this.neighborHasVerticalWall(srcs, probe, 0, 1, dx, 0, dy, oppSpanNy, 2, upwardHoriz)) {
                        if (stitchC0 != c0) {
                            this.emitOrientedQuad(buf, edges, edge, oppositeCorner, stitchOpp, c0, stitchC0);
                        } else {
                            this.emitOrientedQuad(buf, edges, edge, c0, oppositeCorner, stitchC0, stitchOpp);
                        }
                    }
                }
            }
        }
    }

    private void emitOrientedQuad(IndexWriter buf, int edges, int edge, int oppositeCorner, int c0, int c1, int provoking) {
        if ((edges & (EDGE_DIR_NEGATIVE << (edge << 1))) != 0) { //the face has the negative bit set
            if ((edges & (EDGE_DIR_POSITIVE << (edge << 1))) != 0) { //the positive bit is set as well, output the face once before flipping
                this.appendQuad(buf, oppositeCorner, c0, c1, provoking);
            }

            //flip the face around
            this.appendQuad(buf, oppositeCorner, c1, c0, provoking);
        } else {
            this.appendQuad(buf, oppositeCorner, c0, c1, provoking);
        }
    }

    private static int primaryActiveState(TileData probe, int preferredEdge) {
        if (((probe.edges >> (preferredEdge << 1)) & EDGE_DIR_MASK) != EDGE_DIR_NONE && probe.states[preferredEdge] != 0) {
            return probe.states[preferredEdge];
        }
        for (int candidateEdge : EDGE_FALLBACK_ORDER) {
            if (((probe.edges >> (candidateEdge << 1)) & EDGE_DIR_MASK) != EDGE_DIR_NONE && probe.states[candidateEdge] != 0) {
                return probe.states[candidateEdge];
            }
        }
        return 0;
    }

    private boolean hasLowerHorizontalSurface(Tile[] srcs, TileData probe, int dx, int dy, int dz) {
        Tile tileSame = srcs[0];
        Tile tileDown = srcs.length >= 12 ? srcs[8] : null;
        for (int dist = 1; dist <= COARSE_SEAM_SEARCH_RADIUS; dist++) {
            int ny = dy - dist;
            Tile tile = ny < 0 ? tileDown : tileSame;
            int ly = ny < 0 ? ny + T_VOXELS : ny;
            if (tile != null && tile.get(dx, ly, dz, probe)
                    && (probe.edges & (EDGE_DIR_POSITIVE << 2)) != 0
                    && BlockLevelConstants.unpackSkyLight(probe.light) > 0
                    && !this.levelRenderer.isFoliage(probe.states[1])) {
                // Ensure the lower ground surface actually has its in-tile border partner so it can emit a quad
                if (dx == T_VOXELS - 1 && dz < T_VOXELS - 1 && !tile.get(dx, ly, dz + 1, probe)) {
                    continue;
                }
                if (dz == T_VOXELS - 1 && dx < T_VOXELS - 1 && !tile.get(dx + 1, ly, dz, probe)) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    private boolean neighborHasVerticalWall(Tile[] srcs, TileData probe, int bx, int bz, int lx, int lz, int dy, int nyOpp, int wallEdge, boolean upwardHoriz) {
        // Both wallEdge==0 at (0, wallY, dz) and wallEdge==2 at (dx, wallY, 0) test the dual-contouring edge
        // at the oppositeCorner side (z = dz+1 / x = dx+1), so the neighbor owns vertical wall quads across
        // [min(dy, nyOpp), max(dy, nyOpp)). Checking up to max(nyA, nyB) would falsely return false on sloped
        // cliffs where |nyA - dy| > |nyOpp - dy| and emit a coplanar overlapping stitch quad (z-fighting).
        int yMin = Math.min(dy, nyOpp);
        int yMax = Math.max(dy, nyOpp);
        if (yMin >= yMax) {
            return false;
        }
        // For an upward-facing horizontal surface:
        //   - when the neighbor's surface is higher than dy, the visible wall faces -X/-Z (EDGE_DIR_NEGATIVE);
        //   - when the neighbor's surface is lower than dy, the visible wall faces +X/+Z (EDGE_DIR_POSITIVE).
        // For a downward-facing ceiling surface, the visible wall direction is reversed.
        // A neighbor wall facing the opposite way would be back-face culled from the open side and leave a hole.
        int requiredDir = ((yMax > dy) == upwardHoriz) ? EDGE_DIR_NEGATIVE : EDGE_DIR_POSITIVE;
        int requiredMask = requiredDir << (wallEdge << 1);

        Tile tileSame = srcs[(bx << 2) | bz];
        Tile tileUp = srcs[(bx << 2) | 2 | bz];
        Tile tileDown = srcs.length >= 12 ? srcs[8 | (bx << 1) | bz] : null;
        for (int wallY = yMin; wallY < yMax; wallY++) {
            Tile tile = wallY < 0 ? tileDown : (wallY < T_VOXELS ? tileSame : tileUp);
            int ly = wallY < 0 ? wallY + T_VOXELS : (wallY < T_VOXELS ? wallY : wallY - T_VOXELS);
            if (tile == null || ly < 0 || ly >= T_VOXELS || !tile.get(lx, ly, lz, probe)) {
                return false;
            }
            if ((probe.edges & requiredMask) == 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * When a coarse horizontal surface quad ({@code edge == 1}) reaches across a tile border into a neighbor
     * voxel at the same {@code gy} that has no active horizontal surface ({@code e1 == 0}, e.g. a passive cliff
     * corner with {@code edges == 0} placed near {@code x=0/z=0} by the neighbor while its actual horizontal
     * surface sits 1..4 voxels higher or lower at {@code x=4/z=4}), find the neighbor's matching-sky horizontal
     * surface so a watertight stitch quad can seal the gap.
     */
    protected int maybeFindSurfaceSeamTarget(
            Tile[] srcs, TileData probe, TileData data,
            int dx, int dy, int dz, int i, int edge,
            int faceState, int faceRenderType,
            int baseX, int baseY, int baseZ, int level,
            AttributeWriter<VoxelLocalAttributes> verts, int[] matchedNyOut) {
        int j = CONNECTION_INDICES[i];
        int gx = dx + ((j >> 2) & 1);
        int gy = dy + ((j >> 1) & 1);
        int gz = dz + (j & 1);

        if ((gx != T_VOXELS && gz != T_VOXELS) || gy >= T_VOXELS) {
            return -1;
        }

        int bx = gx >> T_SHIFT;
        int bz = gz >> T_SHIFT;
        Tile tileSame = srcs[(bx << 2) | bz];
        if (tileSame == null || !tileSame.get(gx & T_MASK, gy, gz & T_MASK, probe)) {
            return -1;
        }
        int wantHorizDir = (data.edges >> 2) & EDGE_DIR_MASK;
        if ((((probe.edges >> 2) & EDGE_DIR_MASK) & wantHorizDir) != 0) {
            return -1; //neighbor already has a matching-direction horizontal surface right at gy
        }

        return this.findOrAppendCoarseSeamVertex(srcs, probe, data, dx, dy, dz, i, edge, faceState, faceRenderType, baseX, baseY, baseZ, level, verts, true, matchedNyOut);
    }

    /**
     * Bridges a missing or non-surface border corner vertex on coarse LODs ({@code level >= 1}) when an adjacent
     * tile (e.g. clustering scaler vs rough generator) placed the surface within {@link #COARSE_SEAM_SEARCH_RADIUS}
     * voxels above or below.
     */
    protected int findOrAppendCoarseSeamVertex(
            Tile[] srcs, TileData probe, TileData data,
            int dx, int dy, int dz, int i, int edge,
            int faceState, int faceRenderType,
            int baseX, int baseY, int baseZ, int level,
            AttributeWriter<VoxelLocalAttributes> verts,
            boolean requireSurfaceMatch,
            int[] matchedNyOut) {
        int j = CONNECTION_INDICES[i];
        int gx = dx + ((j >> 2) & 1);
        int gy = dy + ((j >> 1) & 1);
        int gz = dz + (j & 1);

        if (gx != T_VOXELS && gz != T_VOXELS) {
            return -1;
        }

        int bx = gx >> T_SHIFT;
        int bz = gz >> T_SHIFT;
        int lx = gx & T_MASK;
        int lz = gz & T_MASK;

        Tile tileSame = srcs[(bx << 2) | bz];
        Tile tileUp = srcs[(bx << 2) | 2 | bz];
        Tile tileDown = srcs.length >= 12 ? srcs[8 | (bx << 1) | bz] : null;
        if (tileSame == null && tileUp == null && tileDown == null) {
            return -1;
        }

        boolean wantTranslucent = faceRenderType == RenderConstants.LAYER_TRANSPARENT;
        boolean wantSky = BlockLevelConstants.unpackSkyLight(data.light) > 0;
        int wantHorizDir = edge == 1 ? ((data.edges >> 2) & EDGE_DIR_MASK) : EDGE_DIR_MASK;
        int bestScore = Integer.MAX_VALUE;
        int matchedNy = 0;
        int matchedX = 0;
        int matchedY = 0;
        int matchedZ = 0;

        SEARCH:
        for (int dist = 1; dist <= COARSE_SEAM_SEARCH_RADIUS; dist++) {
            for (int s = 0; s < 2; s++) {
                int sign = wantSky ? (s == 0 ? 1 : -1) : (s == 0 ? -1 : 1);
                int ny = gy + dist * sign;
                Tile tile = ny < 0 ? tileDown : (ny < T_VOXELS ? tileSame : tileUp);
                int ly = ny < 0 ? ny + T_VOXELS : (ny < T_VOXELS ? ny : ny - T_VOXELS);
                if (tile == null || ly < 0 || ly >= T_VOXELS || !tile.get(lx, ly, lz, probe)) {
                    continue;
                }

                boolean probeSky = BlockLevelConstants.unpackSkyLight(probe.light) > 0;
                boolean skyMatches = probeSky == wantSky;
                boolean hasHorizSurface = ((((probe.edges >> 2) & EDGE_DIR_MASK) & wantHorizDir) != 0);
                if (requireSurfaceMatch && ((wantSky && !probeSky) || !hasHorizSurface)) {
                    continue;
                }

                boolean hasPreferredSurface = edge == 1 ? hasHorizSurface : (probe.edges != 0);
                int tier;
                if (hasPreferredSurface) {
                    int probeState = primaryActiveState(probe, edge);
                    if (probeState != 0) {
                        boolean sameLayer = (this.levelRenderer.renderTypeForState(probeState) == RenderConstants.LAYER_TRANSPARENT) == wantTranslucent;
                        boolean foliage = this.levelRenderer.isFoliage(probeState);
                        if (skyMatches) {
                            tier = sameLayer ? (foliage ? 1 : 0) : 2;
                        } else {
                            tier = sameLayer ? (foliage ? 5 : 4) : 6;
                        }
                    } else {
                        tier = skyMatches ? 3 : 7;
                    }
                } else {
                    tier = skyMatches ? 3 : 7;
                }

                int score = (tier << 4) | dist;
                if (score < bestScore) {
                    bestScore = score;
                    matchedNy = ny;
                    matchedX = probe.x;
                    matchedY = probe.y;
                    matchedZ = probe.z;
                    if (score == 1) { //tier 0, dist 1: optimal match
                        break SEARCH;
                    }
                }
            }
        }

        if (bestScore == Integer.MAX_VALUE) {
            return -1;
        }
        if (matchedNyOut != null) {
            matchedNyOut[0] = matchedNy;
        }

        final int fractMask = this.forceBlockyMesh ? 0 : -1;
        int px = (gx << POS_FRACT_SHIFT) + (matchedX & fractMask);
        int py = Math.min(255, Math.max(0, (matchedNy << POS_FRACT_SHIFT) + (matchedY & fractMask)));
        int pz = (gz << POS_FRACT_SHIFT) + (matchedZ & fractMask);

        int blockLight = BlockLevelConstants.unpackBlockLight(data.light);
        int skyLight = BlockLevelConstants.unpackSkyLight(data.light);

        verts.append()
                .light((blockLight << 4) | 8, (skyLight << 4) | 8)
                .pos(px, py, pz)
                .state(this.textureUVs.state2index(faceState))
                .color(this.levelRenderer.tintFactorForStateInBiomeAtPos(faceState, data.biome, baseX + (gx << level), baseY + (matchedNy << level), baseZ + (gz << level)))
                .close();
        return verts.size() - 1;
    }

    private void appendQuad(IndexWriter indices, int oppositeCorner, int c0, int c1, int provoking) {
        if (this.useTriangles) {
            indices.appendQuadAsTriangles(oppositeCorner, c0, c1, provoking);
        } else {
            indices.appendQuad(oppositeCorner, c0, c1, provoking);
        }
    }
}
