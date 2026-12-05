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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import lombok.NonNull;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.api.world.registry.FExtendedStateRegistryData;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vs.ValkyrienSkiesCompat1_12;
import net.minecraft.block.Block;
import net.minecraft.block.BlockGlass;
import net.minecraft.block.BlockIce;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.BlockSlab;
import net.minecraft.block.BlockSnow;
import net.minecraft.block.BlockStainedGlass;
import net.minecraft.block.BlockStairs;
import net.minecraft.block.BlockWall;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.ByteBufUtils;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static java.lang.Math.*;

/**
 * Compact, immutable, thread-safe, 3D-mipmapped voxel representation of a Chocolate Quest Repoured
 * {@code .nbt} structure template (or generated {@code RandomizedCastle} block map).
 * <p>
 * Palette index convention:
 * <ul>
 *     <li>{@code 0} = {@link #VOXEL_UNCHANGED} ({@code PreparableEmptyInfo} / untouched terrain)</li>
 *     <li>{@code 1} = {@link #VOXEL_AIR} (carved air or non-structural interior/decoration block)</li>
 *     <li>{@code >= 2} = structural block whose FP2 state ID is {@code palette[index]}</li>
 * </ul>
 * Mipmaps ({@code mip 0..maxMip}, step {@code 2^mip}) preserve thin walls, spires, roofs, and airship hulls
 * at coarse LODs (L1..L5) with O(1) lookup per lattice sample and only ~14% extra memory over L0.
 */
public final class CQRTemplateVoxelGrid1_12 {
    public static final int VOXEL_UNCHANGED = 0;
    public static final int VOXEL_AIR = 1;
    public static final int MAX_MIP_LEVEL = 5;

    //PreparablePosInfo.Registry IDs (exact match to CQR 1.2.0 format)
    private static final int PREP_EMPTY = 0;
    private static final int PREP_BLOCK = 1;
    private static final int PREP_BANNER = 2;
    private static final int PREP_BOSS = 3;
    private static final int PREP_NEXUS = 4;
    private static final int PREP_LOOT_CHEST = 5;
    private static final int PREP_SPAWNER = 6;
    private static final int PREP_MAP = 7;
    private static final int PREP_TNT = 8;

    public final int sizeX;
    public final int sizeY;
    public final int sizeZ;
    public final int minSolidX;
    public final int minSolidY;
    public final int minSolidZ;
    public final int maxSolidX;
    public final int maxSolidY;
    public final int maxSolidZ;
    public final boolean hasSolid;
    public final boolean hasEmissive;

    /**
     * Local palette mapping voxel code {@code >= 2} to FP2 block state ID.
     * {@code palette[0] == 0} (unchanged), {@code palette[1] == 0} (air).
     */
    public final int[] palette;

    /**
     * Lowest local Y containing any non-empty (non-{@code PreparableEmptyInfo}) entry for each column
     * {@code lx * sizeZ + lz}, or {@link Short#MAX_VALUE} if the entire column is empty.
     * Used to reproduce {@code PlateauDungeonPart.markGround} footprints cleanly.
     */
    public final short[] minNonEmptyY;

    public final int maxMip;
    private final int[] mipSX;
    private final int[] mipSY;
    private final int[] mipSZ;
    private final byte[][] byteMips;   //non-null when palette.length <= 255
    private final short[][] shortMips; //non-null when palette.length > 255

    private CQRTemplateVoxelGrid1_12(
            int sizeX, int sizeY, int sizeZ,
            int[] palette,
            boolean hasEmissive,
            short[] minNonEmptyY,
            short[] level0Voxels) {
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.palette = palette;
        this.hasEmissive = hasEmissive;
        this.minNonEmptyY = minNonEmptyY;

        //Compute tight solid bounding box
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (int x = 0; x < sizeX; x++) {
            int xOff = x * sizeY;
            for (int y = 0; y < sizeY; y++) {
                int xyOff = (xOff + y) * sizeZ;
                for (int z = 0; z < sizeZ; z++) {
                    int code = level0Voxels[xyOff + z] & 0xFFFF;
                    if (code >= 2) {
                        if (x < minX) {
                            minX = x;
                        }
                        if (x > maxX) {
                            maxX = x;
                        }
                        if (y < minY) {
                            minY = y;
                        }
                        if (y > maxY) {
                            maxY = y;
                        }
                        if (z < minZ) {
                            minZ = z;
                        }
                        if (z > maxZ) {
                            maxZ = z;
                        }
                    }
                }
            }
        }
        if (minX <= maxX) {
            this.hasSolid = true;
            this.minSolidX = minX;
            this.minSolidY = minY;
            this.minSolidZ = minZ;
            this.maxSolidX = maxX;
            this.maxSolidY = maxY;
            this.maxSolidZ = maxZ;
        } else {
            this.hasSolid = false;
            this.minSolidX = 0;
            this.minSolidY = 0;
            this.minSolidZ = 0;
            this.maxSolidX = -1;
            this.maxSolidY = -1;
            this.maxSolidZ = -1;
        }

        //Determine mip pyramid depth
        int maxDim = max(sizeX, max(sizeY, sizeZ));
        int mips = 0;
        while (mips < MAX_MIP_LEVEL && (maxDim >> mips) > 2) {
            mips++;
        }
        this.maxMip = mips;
        int levels = mips + 1;
        this.mipSX = new int[levels];
        this.mipSY = new int[levels];
        this.mipSZ = new int[levels];

        boolean useBytes = palette.length <= 255;
        this.byteMips = useBytes ? new byte[levels][] : null;
        this.shortMips = useBytes ? null : new short[levels][];

        this.mipSX[0] = sizeX;
        this.mipSY[0] = sizeY;
        this.mipSZ[0] = sizeZ;
        if (useBytes) {
            byte[] b0 = new byte[level0Voxels.length];
            for (int i = 0; i < level0Voxels.length; i++) {
                b0[i] = (byte) level0Voxels[i];
            }
            this.byteMips[0] = b0;
        } else {
            this.shortMips[0] = level0Voxels;
        }

        short[] prev = level0Voxels;
        int prevSX = sizeX;
        int prevSY = sizeY;
        int prevSZ = sizeZ;

        //Reusable 8-element scratch buffers for 2x2x2 majority voting
        int[] candCodes = new int[8];
        int[] candWeights = new int[8];

        for (int m = 1; m <= mips; m++) {
            int nx = (prevSX + 1) >>> 1;
            int ny = (prevSY + 1) >>> 1;
            int nz = (prevSZ + 1) >>> 1;
            this.mipSX[m] = nx;
            this.mipSY[m] = ny;
            this.mipSZ[m] = nz;

            short[] next = new short[nx * ny * nz];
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
                                //Prefer upper-Y blocks slightly so roofs/tops dominate coarse silhouettes
                                int yWeight = (oy == 1) ? 3 : 2;
                                for (int oz = 0; oz < 2; oz++) {
                                    int pz = (oz == 0) ? z0 : z1;
                                    if (oz == 1 && pz == z0) {
                                        continue;
                                    }
                                    int code = prev[pxyOff + pz] & 0xFFFF;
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

                        short outCode;
                        if (solidCount >= 2) {
                            int bestCode = candCodes[0];
                            int bestWeight = candWeights[0];
                            for (int k = 1; k < unique; k++) {
                                if (candWeights[k] > bestWeight) {
                                    bestWeight = candWeights[k];
                                    bestCode = candCodes[k];
                                }
                            }
                            outCode = (short) bestCode;
                        } else if (solidCount == 0 && airCount >= airThreshold) {
                            outCode = VOXEL_AIR;
                        } else {
                            outCode = VOXEL_UNCHANGED;
                        }
                        next[(x * ny + y) * nz + z] = outCode;
                    }
                }
            }

            if (useBytes) {
                byte[] bm = new byte[next.length];
                for (int i = 0; i < next.length; i++) {
                    bm[i] = (byte) next[i];
                }
                this.byteMips[m] = bm;
            } else {
                this.shortMips[m] = next;
            }
            prev = next;
            prevSX = nx;
            prevSY = ny;
            prevSZ = nz;
        }
    }

    /**
     * Samples the voxel code ({@link #VOXEL_UNCHANGED}, {@link #VOXEL_AIR}, or palette index {@code >= 2})
     * at local coordinates {@code (lx, ly, lz)} using the given mip level ({@code 0..maxMip}).
     */
    public int sampleCode(int lx, int ly, int lz, int mip) {
        if (lx < 0 || lx >= this.sizeX || ly < 0 || ly >= this.sizeY || lz < 0 || lz >= this.sizeZ) {
            return VOXEL_UNCHANGED;
        }
        int m = min(max(mip, 0), this.maxMip);
        int mx = lx >> m;
        int my = ly >> m;
        int mz = lz >> m;
        int sx = this.mipSX[m];
        int sy = this.mipSY[m];
        int sz = this.mipSZ[m];
        if (mx >= sx) {
            mx = sx - 1;
        }
        if (my >= sy) {
            my = sy - 1;
        }
        if (mz >= sz) {
            mz = sz - 1;
        }
        int idx = (mx * sy + my) * sz + mz;
        return this.byteMips != null ? (this.byteMips[m][idx] & 0xFF) : (this.shortMips[m][idx] & 0xFFFF);
    }

    /**
     * Returns whether local column {@code (lx, lz)} had any non-empty template entry at or below {@code maxLocalY}.
     */
    public boolean hasGroundSupportAt(int lx, int lz, int maxLocalY) {
        if (lx < 0 || lx >= this.sizeX || lz < 0 || lz >= this.sizeZ) {
            return false;
        }
        return this.minNonEmptyY[lx * this.sizeZ + lz] <= maxLocalY;
    }

    /**
     * Returns the highest local Y ({@code 0 <= y <= min(maxLocalY, sizeY - 1)}) containing any non-empty
     * (non-{@code PreparableEmptyInfo}) template entry in column {@code (lx, lz)}, or {@code -1} if none exists.
     * Matches CQR's {@code PlateauDungeonPart.Builder.markGround} scan exactly.
     */
    public int highestNonEmptyY(int lx, int lz, int maxLocalY) {
        if (lx < 0 || lx >= this.sizeX || lz < 0 || lz >= this.sizeZ) {
            return -1;
        }
        int top = min(maxLocalY, this.sizeY - 1);
        if (top < 0 || this.minNonEmptyY[lx * this.sizeZ + lz] > top) {
            return -1;
        }
        int xOff = lx * this.sizeY;
        int sz = this.sizeZ;
        if (this.byteMips != null) {
            byte[] b0 = this.byteMips[0];
            for (int y = top; y >= 0; y--) {
                if (b0[(xOff + y) * sz + lz] != 0) {
                    return y;
                }
            }
        } else {
            short[] s0 = this.shortMips[0];
            for (int y = top; y >= 0; y--) {
                if (s0[(xOff + y) * sz + lz] != 0) {
                    return y;
                }
            }
        }
        return -1;
    }

    /**
     * Reads only the {@code size} ({@code [sx, sy, sz]}) from a CQR {@code .nbt} file, or returns {@code null} on failure.
     */
    public static int[] readNbtSize(@NonNull File file) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            NBTTagCompound root = CompressedStreamTools.readCompressed(in);
            if (!root.hasKey("size", 10)) {
                return null;
            }
            BlockPos sz = NBTUtil.getPosFromTag(root.getCompoundTag("size"));
            if (sz.getX() <= 0 || sz.getY() <= 0 || sz.getZ() <= 0) {
                return null;
            }
            return new int[]{sz.getX(), sz.getY(), sz.getZ()};
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Loads a CQR {@code .nbt} structure file directly into a compact mipmapped {@link CQRTemplateVoxelGrid1_12}
     * without allocating intermediate {@code PreparablePosInfo} objects.
     */
    public static CQRTemplateVoxelGrid1_12 loadFromNbtFile(@NonNull File file, @NonNull FGameRegistry registry) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            NBTTagCompound root = CompressedStreamTools.readCompressed(in);
            return loadFromNbt(root, registry);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CQRTemplateVoxelGrid1_12 loadFromNbt(@NonNull NBTTagCompound root, @NonNull FGameRegistry registry) {
        String version = root.getString("cqr_file_version");
        if (!"1.2.0".equals(version) && !"1.1.0".equals(version)) {
            return null;
        }

        BlockPos sizePos = NBTUtil.getPosFromTag(root.getCompoundTag("size"));
        int sx = sizePos.getX();
        int sy = sizePos.getY();
        int sz = sizePos.getZ();
        if (sx <= 0 || sy <= 0 || sz <= 0) {
            return null;
        }
        long totalLong = (long) sx * (long) sy * (long) sz;
        if (totalLong <= 0L || totalLong > 16_000_000L) {
            return null;
        }
        int total = (int) totalLong;

        //Decode raw NBT block state palette into compact structural voxel codes
        NBTTagList paletteList = root.getTagList("palette", 10);
        int rawPaletteLen = paletteList.tagCount();
        short[] rawToCode = new short[rawPaletteLen];
        PaletteBuilder palBuilder = new PaletteBuilder(registry);

        for (int i = 0; i < rawPaletteLen; i++) {
            IBlockState state = NBTUtil.readBlockState(paletteList.getCompoundTagAt(i));
            rawToCode[i] = (short) palBuilder.codeFor(state);
        }

        short[] voxels = new short[total];
        short[] minNonEmptyY = new short[sx * sz];
        Arrays.fill(minNonEmptyY, Short.MAX_VALUE);

        if ("1.2.0".equals(version)) {
            byte[] rawBytes = root.getByteArray("blockInfoList");
            ByteBuf buf = Unpooled.wrappedBuffer(rawBytes);
            for (int x = 0; x < sx; x++) {
                int xOff = x * sy;
                int xCol = x * sz;
                for (int y = 0; y < sy; y++) {
                    int xyOff = (xOff + y) * sz;
                    for (int z = 0; z < sz; z++) {
                        int code = readEntryV12(buf, rawToCode);
                        voxels[xyOff + z] = (short) code;
                        if (code != VOXEL_UNCHANGED && y < minNonEmptyY[xCol + z]) {
                            minNonEmptyY[xCol + z] = (short) y;
                        }
                    }
                }
            }
            if (root.hasKey("specialBlockInfoList", 7)) {
                byte[] specialBytes = root.getByteArray("specialBlockInfoList");
                ByteBuf sbuf = Unpooled.wrappedBuffer(specialBytes);
                int count = sbuf.readInt();
                for (int i = 0; i < count; i++) {
                    int x = sbuf.readShort();
                    int y = sbuf.readShort();
                    int z = sbuf.readShort();
                    int code = readEntryV12(sbuf, rawToCode);
                    if (x >= 0 && x < sx && y >= 0 && y < sy && z >= 0 && z < sz) {
                        voxels[(x * sy + y) * sz + z] = (short) code;
                        int col = x * sz + z;
                        if (code != VOXEL_UNCHANGED && y < minNonEmptyY[col]) {
                            minNonEmptyY[col] = (short) y;
                        }
                    }
                }
            }
        } else {
            //Deprecated 1.1.0 NBT format
            NBTTagList list = root.getTagList("blockInfoList", 11);
            int x = 0;
            int y = 0;
            int z = 0;
            for (int i = 0, n = list.tagCount(); i < n; i++) {
                int[] arr = list.getIntArrayAt(i);
                int code = readEntryV11(arr, rawToCode);
                if (x < sx && y < sy && z < sz) {
                    voxels[(x * sy + y) * sz + z] = (short) code;
                    int col = x * sz + z;
                    if (code != VOXEL_UNCHANGED && y < minNonEmptyY[col]) {
                        minNonEmptyY[col] = (short) y;
                    }
                }
                if (x < sx - 1) {
                    x++;
                } else if (y < sy - 1) {
                    x = 0;
                    y++;
                } else if (z < sz - 1) {
                    x = 0;
                    y = 0;
                    z++;
                }
            }
            if (root.hasKey("specialBlockInfoList", 9)) {
                NBTTagList specialList = root.getTagList("specialBlockInfoList", 10);
                for (int i = 0, n = specialList.tagCount(); i < n; i++) {
                    NBTTagCompound tag = specialList.getCompoundTagAt(i);
                    if (!tag.hasKey("blockInfo", 11)) {
                        continue;
                    }
                    NBTTagList posList = tag.getTagList("pos", 3);
                    int px = posList.getIntAt(0);
                    int py = posList.getIntAt(1);
                    int pz = posList.getIntAt(2);
                    int code = readEntryV11(tag.getIntArray("blockInfo"), rawToCode);
                    if (px >= 0 && px < sx && py >= 0 && py < sy && pz >= 0 && pz < sz) {
                        voxels[(px * sy + py) * sz + pz] = (short) code;
                        int col = px * sz + pz;
                        if (code != VOXEL_UNCHANGED && py < minNonEmptyY[col]) {
                            minNonEmptyY[col] = (short) py;
                        }
                    }
                }
            }
        }

        return new CQRTemplateVoxelGrid1_12(sx, sy, sz, palBuilder.toPaletteArray(), palBuilder.hasEmissive, minNonEmptyY, voxels);
    }

    private static int readEntryV12(ByteBuf buf, short[] rawToCode) {
        int id = buf.readByte() & 0xFF;
        switch (id) {
            case PREP_EMPTY:
                return VOXEL_UNCHANGED;
            case PREP_BLOCK: {
                int data = ByteBufUtils.readVarInt(buf, 5);
                if ((data & 1) == 1) {
                    ByteBufUtils.readVarInt(buf, 5);
                }
                int palIdx = data >>> 1;
                return (palIdx >= 0 && palIdx < rawToCode.length) ? (rawToCode[palIdx] & 0xFFFF) : VOXEL_AIR;
            }
            case PREP_BANNER: {
                int data = ByteBufUtils.readVarInt(buf, 5);
                if ((data & 1) == 1) {
                    ByteBufUtils.readVarInt(buf, 5);
                }
                return VOXEL_AIR;
            }
            case PREP_BOSS:
            case PREP_SPAWNER:
            case PREP_MAP:
                ByteBufUtils.readVarInt(buf, 5);
                return VOXEL_AIR;
            case PREP_NEXUS:
            case PREP_TNT:
                return VOXEL_AIR;
            case PREP_LOOT_CHEST: {
                int utfLen = ByteBufUtils.readVarInt(buf, 5);
                buf.skipBytes(utfLen + 1);
                return VOXEL_AIR;
            }
            default:
                throw new IllegalArgumentException("Unknown CQR PreparablePosInfo serializer id: " + id);
        }
    }

    private static int readEntryV11(int[] arr, short[] rawToCode) {
        if (arr == null || arr.length == 0) {
            return VOXEL_UNCHANGED;
        }
        int id = arr[0] + 1;
        if (id == PREP_BLOCK && arr.length > 1) {
            int palIdx = arr[1];
            return (palIdx >= 0 && palIdx < rawToCode.length) ? (rawToCode[palIdx] & 0xFFFF) : VOXEL_AIR;
        }
        return VOXEL_AIR;
    }

    /**
     * Builds a compact mipmapped {@link CQRTemplateVoxelGrid1_12} from a sparse local block map
     * (used for CQR's procedural {@code RandomizedCastle} generator).
     *
     * @param blocks    map of local {@link BlockPos} to {@link IBlockState}
     * @param originOut length-3 array receiving the minimum local {@code [minX, minY, minZ]} offset
     */
    public static CQRTemplateVoxelGrid1_12 fromBlockMap(
            @NonNull Map<BlockPos, IBlockState> blocks,
            @NonNull FGameRegistry registry,
            @NonNull int[] originOut) {
        if (blocks.isEmpty()) {
            return null;
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (BlockPos p : blocks.keySet()) {
            int x = p.getX();
            int y = p.getY();
            int z = p.getZ();
            if (x < minX) {
                minX = x;
            }
            if (x > maxX) {
                maxX = x;
            }
            if (y < minY) {
                minY = y;
            }
            if (y > maxY) {
                maxY = y;
            }
            if (z < minZ) {
                minZ = z;
            }
            if (z > maxZ) {
                maxZ = z;
            }
        }
        int sx = maxX - minX + 1;
        int sy = maxY - minY + 1;
        int sz = maxZ - minZ + 1;
        long totalLong = (long) sx * (long) sy * (long) sz;
        if (totalLong <= 0L || totalLong > 4_000_000L) {
            return null;
        }
        originOut[0] = minX;
        originOut[1] = minY;
        originOut[2] = minZ;

        short[] voxels = new short[(int) totalLong];
        short[] minNonEmptyY = new short[sx * sz];
        Arrays.fill(minNonEmptyY, Short.MAX_VALUE);
        PaletteBuilder palBuilder = new PaletteBuilder(registry);

        for (Map.Entry<BlockPos, IBlockState> entry : blocks.entrySet()) {
            BlockPos p = entry.getKey();
            int lx = p.getX() - minX;
            int ly = p.getY() - minY;
            int lz = p.getZ() - minZ;
            int code = palBuilder.codeFor(entry.getValue());
            voxels[(lx * sy + ly) * sz + lz] = (short) code;
            int col = lx * sz + lz;
            if (code != VOXEL_UNCHANGED && ly < minNonEmptyY[col]) {
                minNonEmptyY[col] = (short) ly;
            }
        }

        return new CQRTemplateVoxelGrid1_12(sx, sy, sz, palBuilder.toPaletteArray(), palBuilder.hasEmissive, minNonEmptyY, voxels);
    }

    /**
     * Classifies and normalizes a Minecraft {@link IBlockState} into a structural LOD block state,
     * or returns {@code null} if the block should be treated as air/non-structural in rough terrain.
     */
    @SuppressWarnings("deprecation")
    public static IBlockState normalizeStructuralState(IBlockState state) {
        if (state == null) {
            return null;
        }
        Block block = state.getBlock();
        if (block == Blocks.AIR) {
            return null;
        }
        Material mat = state.getMaterial();
        if (mat == Material.AIR || mat == Material.WATER) {
            return null;
        }
        EnumBlockRenderType renderType = state.getRenderType();
        if (renderType == EnumBlockRenderType.INVISIBLE || renderType == EnumBlockRenderType.ENTITYBLOCK_ANIMATED) {
            return null;
        }
        if (ValkyrienSkiesCompat1_12.isInvisibleLodBlock(state)) {
            return null;
        }

        //Filter out CQR technical / furniture / spawner blocks
        ResourceLocation rl = block.getRegistryName();
        if (rl != null && "cqrepoured".equals(rl.getNamespace())) {
            String path = rl.getPath();
            if (path.startsWith("exporter") || path.startsWith("table_")
                    || "null_block".equals(path) || "spawner".equals(path) || "boss_block".equals(path)
                    || "force_field_nexus".equals(path) || "map_placeholder".equals(path)
                    || "tnt".equals(path) || "unlit_torch".equals(path)
                    || "temporary_web".equals(path) || "phylactery".equals(path)) {
                return null;
            }
        }

        if (mat == Material.LAVA) {
            return Blocks.LAVA.getDefaultState();
        }
        if (block == Blocks.SNOW_LAYER) {
            int layers = state.getPropertyKeys().contains(BlockSnow.LAYERS) ? state.getValue(BlockSnow.LAYERS) : 1;
            return layers >= 5 ? Blocks.SNOW.getDefaultState() : null;
        }
        if (block == Blocks.COBBLESTONE_WALL) {
            boolean mossy = state.getPropertyKeys().contains(BlockWall.VARIANT)
                    && state.getValue(BlockWall.VARIANT) == BlockWall.EnumType.MOSSY;
            return (mossy ? Blocks.MOSSY_COBBLESTONE : Blocks.COBBLESTONE).getDefaultState();
        }
        if (block instanceof BlockWall) {
            return state.getPropertyKeys().contains(BlockWall.UP)
                    ? state.withProperty(BlockWall.UP, Boolean.TRUE)
                    : state;
        }
        if (state.isOpaqueCube()
                || block == Blocks.GRASS_PATH
                || block == Blocks.FARMLAND
                || block instanceof BlockLeaves
                || block instanceof BlockStairs
                || block instanceof BlockSlab
                || block instanceof BlockGlass
                || block instanceof BlockStainedGlass
                || block instanceof BlockIce) {
            return state;
        }
        return null;
    }

    private static final class PaletteBuilder {
        private final FGameRegistry registry;
        private final FExtendedStateRegistryData extData;
        private final Map<Integer, Integer> stateToCode = new HashMap<>(64);
        private int[] palette = new int[32];
        private int count = 2; //0 = UNCHANGED, 1 = AIR
        boolean hasEmissive;

        PaletteBuilder(FGameRegistry registry) {
            this.registry = registry;
            this.extData = registry.extendedStateRegistryData();
        }

        int codeFor(IBlockState rawState) {
            IBlockState norm = normalizeStructuralState(rawState);
            if (norm == null) {
                return VOXEL_AIR;
            }
            int fp2StateId = this.registry.state2id(norm);
            if (fp2StateId <= 0) {
                return VOXEL_AIR;
            }
            Integer existing = this.stateToCode.get(fp2StateId);
            if (existing != null) {
                return existing;
            }
            int code = this.count++;
            if (code >= this.palette.length) {
                this.palette = Arrays.copyOf(this.palette, this.palette.length << 1);
            }
            this.palette[code] = fp2StateId;
            this.stateToCode.put(fp2StateId, code);
            if (BlockLevelConstants.unpackLightEmission(this.extData.packedLightAttrs(fp2StateId)) > 0) {
                this.hasEmissive = true;
            }
            return code;
        }

        int[] toPaletteArray() {
            return Arrays.copyOf(this.palette, this.count);
        }
    }
}
