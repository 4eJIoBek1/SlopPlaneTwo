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
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaRoughStates1_12;
import net.minecraft.block.Block;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.BlockLog;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.IStringSerializable;

import java.util.HashMap;
import java.util.Map;

/**
 * Pre-resolved FP2 block state IDs for Biomes O' Plenty rough trees, giant features, and structures.
 * <p>
 * Resolved purely through Minecraft's {@link Block#getBlockFromName} and {@link IBlockState} properties so this class
 * has zero hard bytecode references to {@code biomesoplenty.*}.
 */
public final class BOPRoughStates1_12 {
    public final VanillaRoughStates1_12 vanilla;

    //Extra vanilla states useful for BOP terrain & snow checks
    public final int ice;
    public final int packedIce;

    //BOP Logs (biomesoplenty:log_0..log_4, axis=y)
    public final int sacredOakLog;
    public final int cherryLog;
    public final int umbranLog;
    public final int firLog;
    public final int etherealLog;
    public final int magicLog;
    public final int mangroveLog;
    public final int palmLog;
    public final int redwoodLog;
    public final int willowLog;
    public final int pineLog;
    public final int hellbarkLog;
    public final int jacarandaLog;
    public final int mahoganyLog;
    public final int ebonyLog;
    public final int eucalyptusLog;
    public final int giantFlowerStem;
    public final int deadLog;
    //Opaque pale-green bamboo block (biomesoplenty:bamboo is CUTOUT with 47%/86% alpha holes that punch into solid DC meshes)
    public final int bambooStem;

    //BOP Leaves & Giant Flower Petals (biomesoplenty:leaves_0..leaves_6, check_decay=false, decayable=false)
    public final int yellowAutumnLeaves;
    public final int orangeAutumnLeaves;
    public final int bambooLeaves;
    public final int magicLeaves;
    public final int umbranLeaves;
    public final int deadLeaves;
    public final int firLeaves;
    public final int etherealLeaves;
    public final int originLeaves;
    public final int pinkCherryLeaves;
    public final int whiteCherryLeaves;
    public final int mapleLeaves;
    public final int hellbarkLeaves;
    public final int floweringLeaves;
    public final int jacarandaLeaves;
    public final int sacredOakLeaves;
    public final int mangroveLeaves;
    public final int palmLeaves;
    public final int redwoodLeaves;
    public final int willowLeaves;
    public final int pineLeaves;
    public final int mahoganyLeaves;
    public final int ebonyLeaves;
    public final int eucalyptusLeaves;
    public final int redBigFlowerPetal;
    public final int yellowBigFlowerPetal;

    public BOPRoughStates1_12(@NonNull FGameRegistry registry) {
        this.vanilla = new VanillaRoughStates1_12(registry);

        this.ice = registry.state2id(Blocks.ICE.getDefaultState());
        this.packedIce = registry.state2id(Blocks.PACKED_ICE.getDefaultState());

        Map<String, Integer> logs = scanPagedStates(registry, "biomesoplenty:log_", 6, StateKind.LOG);
        Map<String, Integer> leaves = scanPagedStates(registry, "biomesoplenty:leaves_", 8, StateKind.LEAVES);

        VanillaRoughStates1_12 v = this.vanilla;
        this.sacredOakLog = getOrDefault(logs, "sacred_oak", v.oakLog);
        this.cherryLog = getOrDefault(logs, "cherry", v.oakLog);
        this.umbranLog = getOrDefault(logs, "umbran", v.darkOakLog);
        this.firLog = getOrDefault(logs, "fir", v.spruceLog);
        this.etherealLog = getOrDefault(logs, "ethereal", v.birchLog);
        this.magicLog = getOrDefault(logs, "magic", v.birchLog);
        this.mangroveLog = getOrDefault(logs, "mangrove", v.birchLog);
        this.palmLog = getOrDefault(logs, "palm", v.jungleLog);
        this.redwoodLog = getOrDefault(logs, "redwood", v.spruceLog);
        this.willowLog = getOrDefault(logs, "willow", v.oakLog);
        this.pineLog = getOrDefault(logs, "pine", v.spruceLog);
        this.hellbarkLog = getOrDefault(logs, "hellbark", v.darkOakLog);
        this.jacarandaLog = getOrDefault(logs, "jacaranda", v.birchLog);
        this.mahoganyLog = getOrDefault(logs, "mahogany", v.jungleLog);
        this.ebonyLog = getOrDefault(logs, "ebony", v.darkOakLog);
        this.eucalyptusLog = getOrDefault(logs, "eucalyptus", v.birchLog);
        this.giantFlowerStem = getOrDefault(logs, "giant_flower", v.oakLog);
        this.deadLog = getOrDefault(logs, "dead", v.oakLog);
        this.bambooStem = resolveSimpleBlock(registry, "biomesoplenty:bamboo_thatching", this.giantFlowerStem);

        this.yellowAutumnLeaves = getOrDefault(leaves, "yellow_autumn", v.birchLeaves);
        this.orangeAutumnLeaves = getOrDefault(leaves, "orange_autumn", v.oakLeaves);
        this.bambooLeaves = getOrDefault(leaves, "bamboo", v.jungleLeaves);
        this.magicLeaves = getOrDefault(leaves, "magic", v.oakLeaves);
        this.umbranLeaves = getOrDefault(leaves, "umbran", v.darkOakLeaves);
        this.deadLeaves = getOrDefault(leaves, "dead", v.spruceLeaves);
        this.firLeaves = getOrDefault(leaves, "fir", v.spruceLeaves);
        this.etherealLeaves = getOrDefault(leaves, "ethereal", v.birchLeaves);
        this.originLeaves = getOrDefault(leaves, "origin", v.oakLeaves);
        this.pinkCherryLeaves = getOrDefault(leaves, "pink_cherry", v.oakLeaves);
        this.whiteCherryLeaves = getOrDefault(leaves, "white_cherry", v.birchLeaves);
        this.mapleLeaves = getOrDefault(leaves, "maple", v.oakLeaves);
        this.hellbarkLeaves = getOrDefault(leaves, "hellbark", v.darkOakLeaves);
        this.floweringLeaves = getOrDefault(leaves, "flowering", v.oakLeaves);
        this.jacarandaLeaves = getOrDefault(leaves, "jacaranda", v.oakLeaves);
        this.sacredOakLeaves = getOrDefault(leaves, "sacred_oak", v.oakLeaves);
        this.mangroveLeaves = getOrDefault(leaves, "mangrove", v.oakLeaves);
        this.palmLeaves = getOrDefault(leaves, "palm", v.jungleLeaves);
        this.redwoodLeaves = getOrDefault(leaves, "redwood", v.spruceLeaves);
        this.willowLeaves = getOrDefault(leaves, "willow", v.oakLeaves);
        this.pineLeaves = getOrDefault(leaves, "pine", v.spruceLeaves);
        this.mahoganyLeaves = getOrDefault(leaves, "mahogany", v.jungleLeaves);
        this.ebonyLeaves = getOrDefault(leaves, "ebony", v.darkOakLeaves);
        this.eucalyptusLeaves = getOrDefault(leaves, "eucalyptus", v.jungleLeaves);
        this.redBigFlowerPetal = getOrDefault(leaves, "red_big_flower", v.redMushroomCap);
        this.yellowBigFlowerPetal = getOrDefault(leaves, "yellow_big_flower", v.hayBlock);
    }

    private enum StateKind {
        LOG,
        LEAVES
    }

    private static Map<String, Integer> scanPagedStates(FGameRegistry registry, String namePrefix, int maxPages, StateKind kind) {
        Map<String, Integer> out = new HashMap<>();
        for (int page = 0; page < maxPages; page++) {
            Block block = Block.getBlockFromName(namePrefix + page);
            if (block == null) {
                continue;
            }
            for (IBlockState state : block.getBlockState().getValidStates()) {
                if (kind == StateKind.LOG) {
                    if (state.getPropertyKeys().contains(BlockLog.LOG_AXIS)
                            && state.getValue(BlockLog.LOG_AXIS) != BlockLog.EnumAxis.Y) {
                        continue;
                    }
                } else if (kind == StateKind.LEAVES) {
                    if (state.getPropertyKeys().contains(BlockLeaves.CHECK_DECAY)
                            && Boolean.TRUE.equals(state.getValue(BlockLeaves.CHECK_DECAY))) {
                        continue;
                    }
                    if (state.getPropertyKeys().contains(BlockLeaves.DECAYABLE)
                            && Boolean.TRUE.equals(state.getValue(BlockLeaves.DECAYABLE))) {
                        continue;
                    }
                }

                String variantName = extractVariantName(state);
                if (variantName != null && !out.containsKey(variantName)) {
                    int id = registry.state2id(state);
                    if (id > 0) {
                        out.put(variantName, id);
                    }
                }
            }
        }
        return out;
    }

    private static String extractVariantName(IBlockState state) {
        for (IProperty<?> prop : state.getPropertyKeys()) {
            if ("variant".equals(prop.getName())) {
                Object val = state.getValue(prop);
                if (val instanceof IStringSerializable) {
                    return ((IStringSerializable) val).getName();
                }
                return val != null ? val.toString() : null;
            }
        }
        return null;
    }

    private static int resolveSimpleBlock(FGameRegistry registry, String registryName, int fallback) {
        Block block = Block.getBlockFromName(registryName);
        if (block == null) {
            return fallback;
        }
        int id = registry.state2id(block.getDefaultState());
        return id > 0 ? id : fallback;
    }

    private static int getOrDefault(Map<String, Integer> map, String key, int fallback) {
        Integer id = map.get(key);
        return (id != null && id > 0) ? id : fallback;
    }
}
