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
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.api.world.registry.FExtendedStateRegistryData;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vs.ValkyrienSkiesCompat1_12;
import net.minecraft.block.Block;
import net.minecraft.block.BlockBush;
import net.minecraft.block.BlockDoublePlant;
import net.minecraft.block.BlockGlass;
import net.minecraft.block.BlockIce;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.BlockSlab;
import net.minecraft.block.BlockSnow;
import net.minecraft.block.BlockStainedGlass;
import net.minecraft.block.BlockStairs;
import net.minecraft.block.BlockTallGrass;
import net.minecraft.block.BlockVine;
import net.minecraft.block.BlockWall;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static java.lang.Math.*;

/**
 * Compact, immutable, thread-safe, 3D-mipmapped voxel representation of a Recurrent Complex structure.
 * <p>
 * Voxel code convention:
 * <ul>
 *     <li>{@code 0} = {@link #VOXEL_UNCHANGED} (negative space / untouched terrain)</li>
 *     <li>{@code 1} = {@link #VOXEL_AIR} (explicit carved air)</li>
 *     <li>{@code 2} = {@link #VOXEL_NATURAL_SOLID} (biome top/filler/stone when natural transformer is active)</li>
 *     <li>{@code 3} = {@link #VOXEL_NATURAL_AIR} (carved air when natural-air transformer is active)</li>
 *     <li>{@code >= 4} = structural block whose FP2 state ID is {@code palette[code]}</li>
 * </ul>
 * Zero compile-time references to {@code ivorius.reccomplex} or {@code ivorius.ivtoolkit}.
 */
public final class RCStructureVoxelGrid1_12 {
    public static final int VOXEL_UNCHANGED = 0;
    public static final int VOXEL_AIR = 1;
    public static final int VOXEL_NATURAL_SOLID = 2;
    public static final int VOXEL_NATURAL_AIR = 3;
    public static final int PALETTE_OFFSET = 4;
    public static final int MAX_MIP_LEVEL = 5;

    private static final long MAX_VOXELS = 8_000_000L;

    public final int sizeX;
    public final int sizeY;
    public final int sizeZ;

    //Tight bounds over all non-UNCHANGED voxels (solid, natural solid, or carved air)
    public final int minEffX;
    public final int minEffY;
    public final int minEffZ;
    public final int maxEffX;
    public final int maxEffY;
    public final int maxEffZ;
    public final boolean hasAnyEffect;
    public final boolean hasSolid;
    public final boolean hasNaturalSolid;
    public final boolean hasEmissive;

    //Whether TransformerNatural / TransformerNaturalAir are enabled for natural/static vs decoration spawns
    public final boolean naturalSolidForNatural;
    public final boolean naturalSolidForDecoration;
    public final boolean naturalAirForNatural;

    /**
     * Local palette mapping voxel code {@code >= 4} to FP2 block state ID.
     * {@code palette[0..3] == 0}.
     */
    public final int[] palette;

    /**
     * Per-palette-code {@code TransformerRuins.stability} exponent (aligned with {@link #palette}),
     * or {@code null} if this structure has no active ruin decay rules.
     */
    public final float[] paletteDecayExp;

    /**
     * Active {@code TransformerRuins} rules with non-zero decay (empty array if none).
     */
    public final RuinRule[] ruins;

    /**
     * Lowest local Y containing {@link #VOXEL_NATURAL_SOLID} for each column {@code lx * sizeZ + lz},
     * or {@link Short#MAX_VALUE} if none. Used to extend natural earthen foundations cleanly onto slopes.
     */
    public final short[] naturalBaseY;

    /**
     * Optional pillar columns produced by {@code TransformerPillar} (empty array if none).
     */
    public final PillarCol[] pillars;
    public final boolean hasDownwardsPillar;
    public final boolean hasUpwardsPillar;

    public final int maxMip;
    private final int[] mipSX;
    private final int[] mipSY;
    private final int[] mipSZ;
    private final byte[][] byteMips;   //non-null when palette.length <= 255
    private final short[][] shortMips; //non-null when palette.length > 255

    private RCStructureVoxelGrid1_12(
            int sizeX, int sizeY, int sizeZ,
            int[] palette,
            float[] paletteDecayExp,
            RuinRule[] ruins,
            boolean hasEmissive,
            boolean naturalSolidForNatural,
            boolean naturalSolidForDecoration,
            boolean naturalAirForNatural,
            short[] naturalBaseY,
            PillarCol[] pillars,
            short[] level0Voxels) {
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.palette = palette;
        this.paletteDecayExp = paletteDecayExp;
        this.ruins = ruins;
        this.hasEmissive = hasEmissive;
        this.naturalSolidForNatural = naturalSolidForNatural;
        this.naturalSolidForDecoration = naturalSolidForDecoration;
        this.naturalAirForNatural = naturalAirForNatural;
        this.naturalBaseY = naturalBaseY;
        this.pillars = pillars;
        boolean anyDown = false;
        boolean anyUp = false;
        for (int i = 0; i < pillars.length; i++) {
            if (pillars[i].upwards) {
                anyUp = true;
            } else {
                anyDown = true;
            }
        }
        this.hasDownwardsPillar = anyDown;
        this.hasUpwardsPillar = anyUp;

        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        boolean foundSolid = false;
        boolean foundNatural = false;

        for (int x = 0; x < sizeX; x++) {
            int xOff = x * sizeY;
            for (int y = 0; y < sizeY; y++) {
                int xyOff = (xOff + y) * sizeZ;
                for (int z = 0; z < sizeZ; z++) {
                    int code = level0Voxels[xyOff + z] & 0xFFFF;
                    if (code != VOXEL_UNCHANGED) {
                        if (code >= PALETTE_OFFSET) {
                            foundSolid = true;
                        } else if (code == VOXEL_NATURAL_SOLID) {
                            foundNatural = true;
                        }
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

        this.hasSolid = foundSolid;
        this.hasNaturalSolid = foundNatural;
        if (minX <= maxX) {
            this.hasAnyEffect = true;
            this.minEffX = minX;
            this.minEffY = minY;
            this.minEffZ = minZ;
            this.maxEffX = maxX;
            this.maxEffY = maxY;
            this.maxEffZ = maxZ;
        } else {
            this.hasAnyEffect = false;
            this.minEffX = 0;
            this.minEffY = 0;
            this.minEffZ = 0;
            this.maxEffX = -1;
            this.maxEffY = -1;
            this.maxEffZ = -1;
        }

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
                        int natSolidCount = 0;
                        int airCount = 0;
                        int natAirCount = 0;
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
                                //Prefer upper-Y blocks slightly so roofs/canopies dominate coarse silhouettes
                                int yWeight = (oy == 1) ? 3 : 2;
                                for (int oz = 0; oz < 2; oz++) {
                                    int pz = (oz == 0) ? z0 : z1;
                                    if (oz == 1 && pz == z0) {
                                        continue;
                                    }
                                    int code = prev[pxyOff + pz] & 0xFFFF;
                                    if (code >= PALETTE_OFFSET) {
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
                                    } else if (code == VOXEL_NATURAL_SOLID) {
                                        natSolidCount++;
                                    } else if (code == VOXEL_AIR) {
                                        airCount++;
                                    } else if (code == VOXEL_NATURAL_AIR) {
                                        natAirCount++;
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
                        } else if (solidCount == 0 && natSolidCount >= 2) {
                            outCode = VOXEL_NATURAL_SOLID;
                        } else if (solidCount == 0 && natSolidCount == 0 && (airCount + natAirCount) >= airThreshold) {
                            outCode = (airCount >= natAirCount) ? VOXEL_AIR : VOXEL_NATURAL_AIR;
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
     * Samples the voxel code at local coordinates {@code (lx, ly, lz)} using the given mip level ({@code 0..maxMip}).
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
        if (this.byteMips != null) {
            return this.byteMips[m][idx] & 0xFF;
        }
        return this.shortMips[m][idx] & 0xFFFF;
    }

    int mipSX(int mip) {
        return this.mipSX[mip];
    }

    int mipSY(int mip) {
        return this.mipSY[mip];
    }

    int mipSZ(int mip) {
        return this.mipSZ[mip];
    }

    byte[] mipBytes(int mip) {
        return this.byteMips != null ? this.byteMips[mip] : null;
    }

    short[] mipShorts(int mip) {
        return this.shortMips != null ? this.shortMips[mip] : null;
    }

    /**
     * Builds an immutable {@link RCStructureVoxelGrid1_12} from a live Recurrent Complex {@code Structure} object
     * using reflection for natural/static generation mode.
     */
    public static RCStructureVoxelGrid1_12 buildFromStructure(
            @NonNull Object rcStructure,
            @NonNull FGameRegistry registry,
            @NonNull ReflectionHandles rh) throws Exception {
        return buildFromStructure(rcStructure, registry, rh, false);
    }

    /**
     * Builds an immutable {@link RCStructureVoxelGrid1_12} from a live Recurrent Complex {@code Structure} object
     * using reflection for either natural/static ({@code forDecoration == false}) or decoration
     * ({@code forDecoration == true}) generation mode. Callers should synchronize invocations on a shared build lock
     * because RC's {@code BlockExpression} and {@code IvBlockCollection} construction are not guaranteed thread-safe.
     */
    public static RCStructureVoxelGrid1_12 buildFromStructure(
            @NonNull Object rcStructure,
            @NonNull FGameRegistry registry,
            @NonNull ReflectionHandles rh,
            boolean forDecoration) throws Exception {
        Object blockCollection = null;
        if (rh.genericStructureClass.isInstance(rcStructure) && rh.ibcNbtCtor != null && rh.rcSpecialRegistryField != null) {
            NBTTagCompound worldData = (NBTTagCompound) rh.genericStructureWorldData.get(rcStructure);
            Object specialReg = rh.rcSpecialRegistryField.get(null);
            if (worldData != null && specialReg != null && worldData.hasKey("blockCollection", 10)) {
                blockCollection = rh.ibcNbtCtor.newInstance(worldData.getCompoundTag("blockCollection"), specialReg);
            }
        }
        if (blockCollection == null) {
            blockCollection = rh.structureBlockCollection.invoke(rcStructure);
        }
        if (blockCollection == null) {
            return null;
        }

        int sx = rh.ibcWidth.getInt(blockCollection);
        int sy = rh.ibcHeight.getInt(blockCollection);
        int sz = rh.ibcLength.getInt(blockCollection);
        long totalLong = (long) sx * (long) sy * (long) sz;
        if (sx <= 0 || sy <= 0 || sz <= 0 || totalLong > MAX_VOXELS) {
            return null;
        }

        IBlockState[] rawStates = (IBlockState[]) rh.ibcBlockStates.get(blockCollection);
        if (rawStates == null || rawStates.length != (int) totalLong) {
            return null;
        }

        //Collect active transformer rules for the requested generation mode (natural/static vs decoration)
        TransformerRules rules = new TransformerRules();
        if (rh.genericStructureClass.isInstance(rcStructure)) {
            Object rootTransformer = rh.genericStructureTransformer.get(rcStructure);
            if (rootTransformer != null) {
                collectTransformers(rootTransformer, !forDecoration, forDecoration, true, true, rules, rh);
            }
        }
        if (rh.universalTransformer != null) {
            collectTransformers(rh.universalTransformer, !forDecoration, forDecoration, true, true, rules, rh);
        }

        PaletteBuilder palBuilder = new PaletteBuilder(registry);
        Map<IBlockState, Integer> stateToCode = new HashMap<>(64);
        Map<IBlockState, PillarRule> stateToPillar = rules.pillars.isEmpty() ? null : new HashMap<>(8);

        //Pre-classify unique block states and translate (z*sy + y)*sx + x -> (x*sy + y)*sz + z
        short[] voxels = new short[(int) totalLong];
        short[] naturalBaseY = new short[sx * sz];
        Arrays.fill(naturalBaseY, Short.MAX_VALUE);
        List<PillarCol> pillarCols = rules.pillars.isEmpty() ? null : new ArrayList<>();

        for (int z = 0; z < sz; z++) {
            int zOff = z * sy;
            for (int y = 0; y < sy; y++) {
                int zyOff = (zOff + y) * sx;
                for (int x = 0; x < sx; x++) {
                    IBlockState raw = rawStates[zyOff + x];
                    if (raw == null) {
                        raw = Blocks.AIR.getDefaultState();
                    }

                    Integer cached = stateToCode.get(raw);
                    int code;
                    if (cached != null) {
                        code = cached;
                    } else {
                        code = classifyState(raw, rules, palBuilder, stateToPillar, rh);
                        stateToCode.put(raw, code);
                    }

                    voxels[(x * sy + y) * sz + z] = (short) code;

                    if (code == VOXEL_NATURAL_SOLID) {
                        int col = x * sz + z;
                        if (y < naturalBaseY[col]) {
                            naturalBaseY[col] = (short) y;
                        }
                    }

                    if (stateToPillar != null) {
                        PillarRule pr = stateToPillar.get(raw);
                        if (pr != null && pr.destFp2StateId > 0) {
                            pillarCols.add(new PillarCol((short) x, (short) y, (short) z, pr.destFp2StateId, pr.upwards));
                        }
                    }
                }
            }
        }

        PillarCol[] pillarArr = (pillarCols != null && !pillarCols.isEmpty())
                ? dedupePillars(pillarCols, sx, sz)
                : PillarCol.EMPTY;
        RuinRule[] ruinArr = rules.ruins.isEmpty()
                ? RuinRule.EMPTY
                : rules.ruins.toArray(new RuinRule[0]);

        return new RCStructureVoxelGrid1_12(
                sx, sy, sz,
                palBuilder.toPaletteArray(),
                ruinArr.length > 0 ? palBuilder.toDecayExpArray() : null,
                ruinArr,
                palBuilder.hasEmissive,
                rules.hasNaturalForNatural,
                rules.hasNaturalForDecoration,
                rules.hasNaturalAirForNatural,
                naturalBaseY,
                pillarArr,
                voxels);
    }

    private static PillarCol[] dedupePillars(List<PillarCol> raw, int sx, int sz) {
        //Keep only the extreme endpoint (lowest Y for downwards, highest Y for upwards) per column
        Map<Long, PillarCol> best = new HashMap<>(raw.size());
        for (int i = 0, n = raw.size(); i < n; i++) {
            PillarCol p = raw.get(i);
            long key = (((long) p.lx) << 17) | (((long) p.lz) << 1) | (p.upwards ? 1L : 0L);
            PillarCol prev = best.get(key);
            if (prev == null || (p.upwards ? (p.ly > prev.ly) : (p.ly < prev.ly))) {
                best.put(key, p);
            }
        }
        return best.values().toArray(new PillarCol[0]);
    }

    private static void collectTransformers(
            Object transformer,
            boolean targetNatural,
            boolean targetDecoration,
            boolean activeForNatural,
            boolean activeForDecoration,
            TransformerRules out,
            ReflectionHandles rh) throws Exception {
        if (transformer == null || (!activeForNatural && !activeForDecoration)) {
            return;
        }
        if (rh.transformerMultiClass.isInstance(transformer)) {
            Object envMatcher;
            @SuppressWarnings("unchecked")
            List<Object> children;
            try {
                envMatcher = rh.tmGetEnvMatcher.invoke(transformer);
                children = (List<Object>) rh.tmGetTransformers.invoke(transformer);
            } catch (Throwable ignored) {
                //Broken/missing TransformerMulti preset (data.getContents() == null)
                return;
            }
            String expr = envMatcher != null ? (String) rh.exprGetExpression.invoke(envMatcher) : "";
            boolean natOk = activeForNatural && evalEnvForMode(expr, false, rh);
            boolean decOk = activeForDecoration && evalEnvForMode(expr, true, rh);
            if (!natOk && !decOk) {
                return;
            }
            if (children != null) {
                for (int i = 0, n = children.size(); i < n; i++) {
                    collectTransformers(children.get(i), targetNatural, targetDecoration, natOk, decOk, out, rh);
                }
            }
            return;
        }

        boolean activeForTarget = (targetNatural && activeForNatural) || (targetDecoration && activeForDecoration);

        if (rh.transformerNaturalClass.isInstance(transformer)) {
            if (activeForNatural) {
                out.hasNaturalForNatural = true;
            }
            if (activeForDecoration) {
                out.hasNaturalForDecoration = true;
            }
            if (activeForTarget) {
                out.naturals.add(rh.trNaturalSourceMatcher.get(transformer));
            }
            return;
        }

        if (rh.transformerNaturalAirClass.isInstance(transformer)) {
            if (activeForNatural) {
                out.hasNaturalAirForNatural = true;
            }
            if (activeForTarget) {
                out.naturalAirs.add(rh.trNaturalAirSourceMatcher.get(transformer));
            }
            return;
        }

        if (!activeForTarget) {
            return;
        }

        if (rh.transformerReplaceClass.isInstance(transformer)) {
            Object matcher = rh.trReplaceSourceMatcher.get(transformer);
            Object destListObj = rh.trReplaceDestination.get(transformer);
            if (hasNonEmptyPresettedContents(destListObj, rh)) {
                out.replaceRngCalls++;
            }
            IBlockState bestDest = pickHeaviestWeightedBlockState(destListObj, rh);
            out.replaces.add(new ReplaceRule(matcher, bestDest));
            return;
        }

        if (rh.transformerRuinsClass != null && rh.transformerRuinsClass.isInstance(transformer)) {
            float minDecay = rh.trRuinsMinDecay.getFloat(transformer);
            float maxDecay = rh.trRuinsMaxDecay.getFloat(transformer);
            if (minDecay > 0.0f || maxDecay > 0.0f) {
                EnumFacing dir = (EnumFacing) rh.trRuinsDecayDirection.get(transformer);
                if (dir == null) {
                    dir = EnumFacing.DOWN;
                }
                float chaos = rh.trRuinsDecayChaos.getFloat(transformer);
                float density = rh.trRuinsDecayValueDensity.getFloat(transformer);
                boolean gravity = rh.trRuinsGravity.getBoolean(transformer);
                out.ruins.add(new RuinRule(
                        dir.getXOffset(), dir.getYOffset(), dir.getZOffset(),
                        minDecay, maxDecay, chaos, density, gravity, out.replaceRngCalls));
            }
            return;
        }

        if (rh.transformerPropertyClass.isInstance(transformer)) {
            Object matcher = rh.trPropSourceMatcher.get(transformer);
            String propName = (String) rh.trPropName.get(transformer);
            String propValue = (String) rh.trPropValue.get(transformer);
            if (propName != null && !propName.isEmpty() && propValue != null) {
                out.properties.add(new PropertyRule(matcher, propName, propValue));
            }
            return;
        }

        if (rh.transformerPillarClass.isInstance(transformer)) {
            Object matcher = rh.trPillarSourceMatcher.get(transformer);
            IBlockState destState = (IBlockState) rh.trPillarDestState.get(transformer);
            boolean upwards = rh.trPillarUpwards.getBoolean(transformer);
            if (destState != null) {
                out.pillars.add(new PillarRule(matcher, destState, upwards));
            }
            return;
        }

        if (rh.transformerNegativeSpaceClass.isInstance(transformer)) {
            Object srcMatcher = rh.trNegSourceMatcher.get(transformer);
            Object destMatcher = rh.trNegDestMatcher.get(transformer);
            String destExpr = destMatcher != null ? (String) rh.exprGetExpression.invoke(destMatcher) : "";
            //Only apply unconditional negative-space skips (empty destExpression matches everything in RC)
            if (destExpr == null || destExpr.trim().isEmpty()) {
                out.negativeSpaces.add(srcMatcher);
            }
        }
    }

    private static boolean evalEnvForMode(String expr, boolean isDecoration, ReflectionHandles rh) {
        if (expr == null) {
            return true;
        }
        String s = expr.replace(" ", "");
        if (s.isEmpty()) {
            return true;
        }
        return new EnvExprParser(s, isDecoration, rh).parseOr();
    }

    private static final class EnvExprParser {
        private final String s;
        private final boolean isDecoration;
        private final ReflectionHandles rh;
        private int pos;

        EnvExprParser(String s, boolean isDecoration, ReflectionHandles rh) {
            this.s = s;
            this.isDecoration = isDecoration;
            this.rh = rh;
        }

        boolean parseOr() {
            boolean val = this.parseAnd();
            while (this.pos < this.s.length() && this.s.charAt(this.pos) == '|') {
                this.pos++;
                boolean rhs = this.parseAnd();
                val = val || rhs;
            }
            return val;
        }

        private boolean parseAnd() {
            boolean val = this.parseUnary();
            while (this.pos < this.s.length() && this.s.charAt(this.pos) == '&') {
                this.pos++;
                boolean rhs = this.parseUnary();
                val = val && rhs;
            }
            return val;
        }

        private boolean parseUnary() {
            if (this.pos < this.s.length() && this.s.charAt(this.pos) == '!') {
                this.pos++;
                return !this.parseUnary();
            }
            return this.parsePrimary();
        }

        private boolean parsePrimary() {
            if (this.pos >= this.s.length()) {
                return true;
            }
            if (this.s.charAt(this.pos) == '(') {
                this.pos++;
                boolean val = this.parseOr();
                if (this.pos < this.s.length() && this.s.charAt(this.pos) == ')') {
                    this.pos++;
                }
                return val;
            }
            int start = this.pos;
            while (this.pos < this.s.length()) {
                char c = this.s.charAt(this.pos);
                if (c == '|' || c == '&' || c == ')' || c == '(') {
                    break;
                }
                this.pos++;
            }
            String atom = this.s.substring(start, this.pos);
            if (atom.isEmpty()) {
                return true;
            }
            if ("gen.type=sapling".equals(atom) || "gen.type=village".equals(atom)) {
                return false;
            }
            if ("gen.type=decoration".equals(atom)) {
                return this.isDecoration;
            }
            if ("gen.type=natural".equals(atom)) {
                return !this.isDecoration;
            }
            if (atom.startsWith("global:")) {
                String key = atom.substring("global:".length());
                Boolean gv = this.rh.globalToggles != null ? this.rh.globalToggles.get(key) : null;
                return gv != null && gv;
            }
            if ("true".equals(atom)) {
                return true;
            }
            if ("false".equals(atom)) {
                return false;
            }
            //Unknown environment token: assume permissive (do not accidentally drop structures)
            return true;
        }
    }

    private static boolean hasNonEmptyPresettedContents(Object presettedList, ReflectionHandles rh) throws Exception {
        if (presettedList == null) {
            return false;
        }
        Object contentsObj = rh.presettedGetContents.invoke(presettedList);
        return (contentsObj instanceof Collection) && !((Collection<?>) contentsObj).isEmpty();
    }

    private static IBlockState pickHeaviestWeightedBlockState(Object presettedList, ReflectionHandles rh) throws Exception {
        if (presettedList == null) {
            return Blocks.AIR.getDefaultState();
        }
        Object contentsObj = rh.presettedGetContents.invoke(presettedList);
        if (!(contentsObj instanceof Collection)) {
            return Blocks.AIR.getDefaultState();
        }
        Collection<?> list = (Collection<?>) contentsObj;
        if (list.isEmpty()) {
            return Blocks.AIR.getDefaultState();
        }
        IBlockState best = null;
        double bestWeight = -1.0d;
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            IBlockState st = (IBlockState) rh.wbsState.get(item);
            Double wObj = (Double) rh.wbsWeight.get(item);
            double w = wObj != null ? wObj : 1.0d;
            if (st != null && w > bestWeight) {
                bestWeight = w;
                best = st;
            }
        }
        return best != null ? best : Blocks.AIR.getDefaultState();
    }

    private static int classifyState(
            IBlockState raw,
            TransformerRules rules,
            PaletteBuilder palBuilder,
            Map<IBlockState, PillarRule> stateToPillar,
            ReflectionHandles rh) {
        IBlockState state = raw;

        //1. TransformerReplace (Phase.BEFORE: all matching rules test raw state in order; last write wins)
        IBlockState replaced = null;
        boolean wasReplaced = false;
        for (int i = 0, n = rules.replaces.size(); i < n; i++) {
            ReplaceRule r = rules.replaces.get(i);
            if (testBlockExpr(r.sourceMatcher, raw, rh)) {
                replaced = r.destState;
                wasReplaced = true;
            }
        }
        if (wasReplaced) {
            if (replaced == null || replaced.getBlock() == Blocks.AIR) {
                return VOXEL_AIR;
            }
            state = replaced;
        }

        //2. TransformerPillar
        for (int i = 0, n = rules.pillars.size(); i < n; i++) {
            PillarRule pr = rules.pillars.get(i);
            if (testBlockExpr(pr.sourceMatcher, state, rh)) {
                int code = palBuilder.codeFor(pr.destState);
                if (code >= PALETTE_OFFSET) {
                    pr.destFp2StateId = palBuilder.stateIdFor(code);
                    if (stateToPillar != null) {
                        stateToPillar.put(raw, pr);
                    }
                }
                return code;
            }
        }

        //3. TransformerProperty
        for (int i = 0, n = rules.properties.size(); i < n; i++) {
            PropertyRule pr = rules.properties.get(i);
            if (testBlockExpr(pr.sourceMatcher, state, rh)) {
                state = applyProperty(state, pr.propName, pr.propValue);
            }
        }

        //4. TransformerNatural
        for (int i = 0, n = rules.naturals.size(); i < n; i++) {
            if (testBlockExpr(rules.naturals.get(i), state, rh)) {
                return VOXEL_NATURAL_SOLID;
            }
        }

        //5. TransformerNaturalAir
        for (int i = 0, n = rules.naturalAirs.size(); i < n; i++) {
            if (testBlockExpr(rules.naturalAirs.get(i), state, rh)) {
                return VOXEL_NATURAL_AIR;
            }
        }

        //6. TransformerNegativeSpace (unconditional)
        for (int i = 0, n = rules.negativeSpaces.size(); i < n; i++) {
            if (testBlockExpr(rules.negativeSpaces.get(i), state, rh)) {
                return VOXEL_UNCHANGED;
            }
        }

        //7. Fallback for any remaining Recurrent Complex technical / placeholder blocks
        Block block = state.getBlock();
        ResourceLocation rl = block.getRegistryName();
        if (rl != null && "reccomplex".equals(rl.getNamespace())) {
            String path = rl.getPath();
            @SuppressWarnings("deprecation")
            int meta = block.getMetaFromState(state);
            if ("generic_space".equals(path)) {
                return meta == 1 ? VOXEL_NATURAL_AIR : VOXEL_UNCHANGED;
            }
            if ("generic_solid".equals(path)) {
                return meta == 1 ? VOXEL_AIR : VOXEL_NATURAL_SOLID;
            }
            return VOXEL_UNCHANGED;
        }

        //8. Standard Minecraft / mod block classification
        if (block == Blocks.AIR) {
            return VOXEL_AIR;
        }
        Material mat = state.getMaterial();
        if (mat == Material.AIR || mat == Material.WATER) {
            return VOXEL_AIR;
        }
        if (block instanceof BlockVine || block instanceof BlockBush
                || block instanceof BlockTallGrass || block instanceof BlockDoublePlant) {
            return VOXEL_UNCHANGED;
        }
        return palBuilder.codeFor(state);
    }

    @SuppressWarnings("unchecked")
    private static boolean testBlockExpr(Object expr, IBlockState state, ReflectionHandles rh) {
        if (expr == null) {
            return false;
        }
        try {
            if (expr instanceof Predicate) {
                return ((Predicate<IBlockState>) expr).test(state);
            }
            return (Boolean) rh.blockExprTest.invoke(expr, state);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static IBlockState applyProperty(IBlockState state, String propName, String propValue) {
        for (IProperty prop : state.getPropertyKeys()) {
            if (prop.getName().equals(propName)) {
                for (Object val : prop.getAllowedValues()) {
                    if (prop.getName((Comparable) val).equals(propValue)) {
                        return state.withProperty(prop, (Comparable) val);
                    }
                }
                break;
            }
        }
        return state;
    }

    /**
     * Normalizes a Minecraft {@link IBlockState} into a structural LOD block state, or returns {@code null}
     * if the block should be treated as air/non-structural in rough terrain.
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

    public static final class RuinRule {
        public static final RuinRule[] EMPTY = new RuinRule[0];
        public final int dirX;
        public final int dirY;
        public final int dirZ;
        public final float minDecay;
        public final float maxDecay;
        public final float decayChaos;
        public final float decayValueDensity;
        public final boolean gravity;
        public final int priorReplaceRngCalls;

        RuinRule(int dirX, int dirY, int dirZ, float minDecay, float maxDecay, float decayChaos, float decayValueDensity, boolean gravity, int priorReplaceRngCalls) {
            this.dirX = dirX;
            this.dirY = dirY;
            this.dirZ = dirZ;
            this.minDecay = minDecay;
            this.maxDecay = maxDecay;
            this.decayChaos = decayChaos;
            this.decayValueDensity = decayValueDensity;
            this.gravity = gravity;
            this.priorReplaceRngCalls = priorReplaceRngCalls;
        }
    }

    public static final class PillarCol {
        public static final PillarCol[] EMPTY = new PillarCol[0];
        public final short lx;
        public final short ly;
        public final short lz;
        public final int fp2StateId;
        public final boolean upwards;

        PillarCol(short lx, short ly, short lz, int fp2StateId, boolean upwards) {
            this.lx = lx;
            this.ly = ly;
            this.lz = lz;
            this.fp2StateId = fp2StateId;
            this.upwards = upwards;
        }
    }

    private static final class ReplaceRule {
        final Object sourceMatcher;
        final IBlockState destState;

        ReplaceRule(Object sourceMatcher, IBlockState destState) {
            this.sourceMatcher = sourceMatcher;
            this.destState = destState;
        }
    }

    private static final class PropertyRule {
        final Object sourceMatcher;
        final String propName;
        final String propValue;

        PropertyRule(Object sourceMatcher, String propName, String propValue) {
            this.sourceMatcher = sourceMatcher;
            this.propName = propName;
            this.propValue = propValue;
        }
    }

    private static final class PillarRule {
        final Object sourceMatcher;
        final IBlockState destState;
        final boolean upwards;
        int destFp2StateId;

        PillarRule(Object sourceMatcher, IBlockState destState, boolean upwards) {
            this.sourceMatcher = sourceMatcher;
            this.destState = destState;
            this.upwards = upwards;
        }
    }

    private static final class TransformerRules {
        final List<ReplaceRule> replaces = new ArrayList<>(4);
        final List<PropertyRule> properties = new ArrayList<>(2);
        final List<PillarRule> pillars = new ArrayList<>(2);
        final List<RuinRule> ruins = new ArrayList<>(1);
        final List<Object> naturals = new ArrayList<>(2);
        final List<Object> naturalAirs = new ArrayList<>(2);
        final List<Object> negativeSpaces = new ArrayList<>(2);
        int replaceRngCalls;
        boolean hasNaturalForNatural;
        boolean hasNaturalForDecoration;
        boolean hasNaturalAirForNatural;
    }

    private static float materialDecayExponent(Material mat) {
        if (mat == Material.GLASS) {
            return 0.1f;
        }
        if (mat == Material.CIRCUITS) {
            return 0.2f;
        }
        if (mat == Material.WOOD || mat == Material.CLOTH) {
            return 0.3f;
        }
        if (mat == Material.IRON || mat == Material.LAVA) {
            return 2.0f;
        }
        return 1.0f;
    }

    private static final class PaletteBuilder {
        private final FGameRegistry registry;
        private final FExtendedStateRegistryData extData;
        private final Map<Integer, Integer> stateToCode = new HashMap<>(64);
        private int[] palette = new int[32];
        private float[] decayExp = new float[32];
        private int count = PALETTE_OFFSET; //0=UNCHANGED, 1=AIR, 2=NATURAL_SOLID, 3=NATURAL_AIR
        boolean hasEmissive;

        PaletteBuilder(FGameRegistry registry) {
            this.registry = registry;
            this.extData = registry.extendedStateRegistryData();
            Arrays.fill(this.decayExp, 1.0f);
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
                int newLen = this.palette.length << 1;
                this.palette = Arrays.copyOf(this.palette, newLen);
                this.decayExp = Arrays.copyOf(this.decayExp, newLen);
            }
            this.palette[code] = fp2StateId;
            this.decayExp[code] = materialDecayExponent(norm.getMaterial());
            this.stateToCode.put(fp2StateId, code);
            if (BlockLevelConstants.unpackLightEmission(this.extData.packedLightAttrs(fp2StateId)) > 0) {
                this.hasEmissive = true;
            }
            return code;
        }

        int stateIdFor(int code) {
            return (code >= PALETTE_OFFSET && code < this.count) ? this.palette[code] : 0;
        }

        int[] toPaletteArray() {
            return Arrays.copyOf(this.palette, this.count);
        }

        float[] toDecayExpArray() {
            return Arrays.copyOf(this.decayExp, this.count);
        }
    }

    /**
     * Cached reflection handles for building voxel grids from Recurrent Complex structures.
     */
    public static final class ReflectionHandles {
        final Method structureBlockCollection;
        final Constructor<?> ibcNbtCtor;
        final Field rcSpecialRegistryField;
        final Field ibcWidth;
        final Field ibcHeight;
        final Field ibcLength;
        final Field ibcBlockStates;

        final Class<?> genericStructureClass;
        final Field genericStructureTransformer;
        final Field genericStructureWorldData;

        final Class<?> transformerMultiClass;
        final Method tmGetEnvMatcher;
        final Method tmGetTransformers;

        final Class<?> transformerReplaceClass;
        final Field trReplaceSourceMatcher;
        final Field trReplaceDestination;

        final Class<?> transformerPropertyClass;
        final Field trPropSourceMatcher;
        final Field trPropName;
        final Field trPropValue;

        final Class<?> transformerPillarClass;
        final Field trPillarSourceMatcher;
        final Field trPillarDestState;
        final Field trPillarUpwards;

        final Class<?> transformerNaturalClass;
        final Field trNaturalSourceMatcher;

        final Class<?> transformerNaturalAirClass;
        final Field trNaturalAirSourceMatcher;

        final Class<?> transformerNegativeSpaceClass;
        final Field trNegSourceMatcher;
        final Field trNegDestMatcher;

        final Class<?> transformerRuinsClass;
        final Field trRuinsDecayDirection;
        final Field trRuinsMinDecay;
        final Field trRuinsMaxDecay;
        final Field trRuinsDecayChaos;
        final Field trRuinsDecayValueDensity;
        final Field trRuinsGravity;

        final Method presettedGetContents;
        final Field wbsState;
        final Field wbsWeight;
        final Method blockExprTest;
        final Method exprGetExpression;

        final Object universalTransformer;
        final Map<String, Boolean> globalToggles;

        @SuppressWarnings("unchecked")
        public ReflectionHandles(ClassLoader cl) throws Exception {
            Class<?> structureCls = Class.forName("ivorius.reccomplex.world.gen.feature.structure.Structure", false, cl);
            this.structureBlockCollection = structureCls.getMethod("blockCollection");

            Class<?> ibcCls = Class.forName("ivorius.ivtoolkit.blocks.IvBlockCollection", false, cl);
            Class<?> mcRegIfc = Class.forName("ivorius.ivtoolkit.tools.MCRegistry", false, cl);
            Constructor<?> nbtCtor = null;
            Field specRegF = null;
            try {
                nbtCtor = ibcCls.getConstructor(NBTTagCompound.class, mcRegIfc);
                specRegF = Class.forName("ivorius.reccomplex.RecurrentComplex", false, cl).getField("specialRegistry");
            } catch (Throwable ignored) {
            }
            this.ibcNbtCtor = nbtCtor;
            this.rcSpecialRegistryField = specRegF;
            this.ibcWidth = ibcCls.getField("width");
            this.ibcHeight = ibcCls.getField("height");
            this.ibcLength = ibcCls.getField("length");
            this.ibcBlockStates = ibcCls.getDeclaredField("blockStates");
            this.ibcBlockStates.setAccessible(true);

            this.genericStructureClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.GenericStructure", false, cl);
            this.genericStructureTransformer = this.genericStructureClass.getField("transformer");
            this.genericStructureWorldData = this.genericStructureClass.getField("worldDataCompound");

            this.transformerMultiClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerMulti", false, cl);
            this.tmGetEnvMatcher = this.transformerMultiClass.getMethod("getEnvironmentMatcher");
            this.tmGetTransformers = this.transformerMultiClass.getMethod("getTransformers");

            this.transformerReplaceClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerReplace", false, cl);
            this.trReplaceSourceMatcher = this.transformerReplaceClass.getField("sourceMatcher");
            this.trReplaceDestination = this.transformerReplaceClass.getField("destination");

            this.transformerPropertyClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerProperty", false, cl);
            this.trPropSourceMatcher = this.transformerPropertyClass.getField("sourceMatcher");
            this.trPropName = this.transformerPropertyClass.getField("propertyName");
            this.trPropValue = this.transformerPropertyClass.getField("propertyValue");

            this.transformerPillarClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerPillar", false, cl);
            this.trPillarSourceMatcher = this.transformerPillarClass.getField("sourceMatcher");
            this.trPillarDestState = this.transformerPillarClass.getField("destState");
            this.trPillarUpwards = this.transformerPillarClass.getField("generateUpwards");

            this.transformerNaturalClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerNatural", false, cl);
            this.trNaturalSourceMatcher = this.transformerNaturalClass.getField("sourceMatcher");

            this.transformerNaturalAirClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerNaturalAir", false, cl);
            this.trNaturalAirSourceMatcher = this.transformerNaturalAirClass.getField("sourceMatcher");

            this.transformerNegativeSpaceClass = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerNegativeSpace", false, cl);
            this.trNegSourceMatcher = this.transformerNegativeSpaceClass.getField("sourceMatcher");
            this.trNegDestMatcher = this.transformerNegativeSpaceClass.getField("destMatcher");

            Class<?> ruinsCls = null;
            Field ruinsDir = null;
            Field ruinsMin = null;
            Field ruinsMax = null;
            Field ruinsChaos = null;
            Field ruinsDens = null;
            Field ruinsGrav = null;
            try {
                ruinsCls = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.transformers.TransformerRuins", false, cl);
                ruinsDir = ruinsCls.getField("decayDirection");
                ruinsMin = ruinsCls.getField("minDecay");
                ruinsMax = ruinsCls.getField("maxDecay");
                ruinsChaos = ruinsCls.getField("decayChaos");
                ruinsDens = ruinsCls.getField("decayValueDensity");
                ruinsGrav = ruinsCls.getField("gravity");
            } catch (Throwable ignored) {
                ruinsCls = null;
            }
            this.transformerRuinsClass = ruinsCls;
            this.trRuinsDecayDirection = ruinsDir;
            this.trRuinsMinDecay = ruinsMin;
            this.trRuinsMaxDecay = ruinsMax;
            this.trRuinsDecayChaos = ruinsChaos;
            this.trRuinsDecayValueDensity = ruinsDens;
            this.trRuinsGravity = ruinsGrav;

            Class<?> presettedCls = Class.forName("ivorius.reccomplex.utils.presets.PresettedObject", false, cl);
            this.presettedGetContents = presettedCls.getMethod("getContents");

            Class<?> wbsCls = Class.forName("ivorius.reccomplex.world.gen.feature.structure.generic.WeightedBlockState", false, cl);
            this.wbsState = wbsCls.getField("state");
            this.wbsWeight = wbsCls.getField("weight");

            Class<?> exprCacheCls = Class.forName("ivorius.reccomplex.utils.algebra.ExpressionCache", false, cl);
            Class<?> boolExprCls = Class.forName("ivorius.reccomplex.utils.algebra.BoolFunctionExpressionCache", false, cl);
            this.blockExprTest = boolExprCls.getMethod("test", Object.class);
            this.exprGetExpression = exprCacheCls.getMethod("getExpression");

            Class<?> rcCfgCls = Class.forName("ivorius.reccomplex.RCConfig", false, cl);
            Object univ = null;
            try {
                univ = rcCfgCls.getMethod("getUniversalTransformer").invoke(null);
            } catch (Throwable ignored) {
            }
            this.universalTransformer = univ;

            Map<String, Boolean> toggles = null;
            try {
                Object rawToggles = rcCfgCls.getField("globalToggles").get(null);
                if (rawToggles instanceof Map) {
                    toggles = new HashMap<>((Map<String, Boolean>) rawToggles);
                }
            } catch (Throwable ignored) {
            }
            this.globalToggles = toggles;
        }
    }
}
