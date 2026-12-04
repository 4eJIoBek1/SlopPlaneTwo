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
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.minecraft.block.BlockColored;
import net.minecraft.block.BlockDirt;
import net.minecraft.block.BlockHugeMushroom;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.BlockNewLeaf;
import net.minecraft.block.BlockNewLog;
import net.minecraft.block.BlockOldLeaf;
import net.minecraft.block.BlockOldLog;
import net.minecraft.block.BlockPlanks;
import net.minecraft.block.BlockPrismarine;
import net.minecraft.block.BlockSand;
import net.minecraft.block.BlockSandStone;
import net.minecraft.init.Blocks;
import net.minecraft.item.EnumDyeColor;

/**
 * Pre-resolved FP2 block state IDs used by rough Overworld trees and structures.
 */
public final class VanillaRoughStates1_12 {
    //Logs
    public final int oakLog;
    public final int spruceLog;
    public final int birchLog;
    public final int jungleLog;
    public final int acaciaLog;
    public final int darkOakLog;

    //Leaves
    public final int oakLeaves;
    public final int spruceLeaves;
    public final int birchLeaves;
    public final int jungleLeaves;
    public final int acaciaLeaves;
    public final int darkOakLeaves;

    //Giant mushrooms
    public final int redMushroomCap;
    public final int brownMushroomCap;
    public final int mushroomStem;

    //Planks
    public final int oakPlanks;
    public final int sprucePlanks;
    public final int birchPlanks;
    public final int acaciaPlanks;
    public final int darkOakPlanks;

    //Surface & biome blocks
    public final int grass;
    public final int dirt;
    public final int coarseDirt;
    public final int podzol;
    public final int stone;
    public final int grassPath;

    //Stone & building materials
    public final int cobblestone;
    public final int mossyCobblestone;
    public final int sandstone;
    public final int smoothSandstone;
    public final int redSand;
    public final int hardenedClay;
    public final int orangeTerracotta;
    public final int yellowTerracotta;
    public final int brownTerracotta;
    public final int redTerracotta;
    public final int whiteTerracotta;
    public final int lightGrayTerracotta;
    public final int gravel;
    public final int hayBlock;
    public final int snowBlock;
    public final int whiteWool;

    //Ocean monument
    public final int prismarine;
    public final int prismarineBricks;
    public final int darkPrismarine;
    public final int seaLantern;

    public VanillaRoughStates1_12(@NonNull FGameRegistry registry) {
        this.oakLog = registry.state2id(Blocks.LOG.getDefaultState()
                .withProperty(BlockOldLog.VARIANT, BlockPlanks.EnumType.OAK));
        this.spruceLog = registry.state2id(Blocks.LOG.getDefaultState()
                .withProperty(BlockOldLog.VARIANT, BlockPlanks.EnumType.SPRUCE));
        this.birchLog = registry.state2id(Blocks.LOG.getDefaultState()
                .withProperty(BlockOldLog.VARIANT, BlockPlanks.EnumType.BIRCH));
        this.jungleLog = registry.state2id(Blocks.LOG.getDefaultState()
                .withProperty(BlockOldLog.VARIANT, BlockPlanks.EnumType.JUNGLE));
        this.acaciaLog = registry.state2id(Blocks.LOG2.getDefaultState()
                .withProperty(BlockNewLog.VARIANT, BlockPlanks.EnumType.ACACIA));
        this.darkOakLog = registry.state2id(Blocks.LOG2.getDefaultState()
                .withProperty(BlockNewLog.VARIANT, BlockPlanks.EnumType.DARK_OAK));

        this.oakLeaves = registry.state2id(Blocks.LEAVES.getDefaultState()
                .withProperty(BlockOldLeaf.VARIANT, BlockPlanks.EnumType.OAK)
                .withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE));
        this.spruceLeaves = registry.state2id(Blocks.LEAVES.getDefaultState()
                .withProperty(BlockOldLeaf.VARIANT, BlockPlanks.EnumType.SPRUCE)
                .withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE));
        this.birchLeaves = registry.state2id(Blocks.LEAVES.getDefaultState()
                .withProperty(BlockOldLeaf.VARIANT, BlockPlanks.EnumType.BIRCH)
                .withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE));
        this.jungleLeaves = registry.state2id(Blocks.LEAVES.getDefaultState()
                .withProperty(BlockOldLeaf.VARIANT, BlockPlanks.EnumType.JUNGLE)
                .withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE));
        this.acaciaLeaves = registry.state2id(Blocks.LEAVES2.getDefaultState()
                .withProperty(BlockNewLeaf.VARIANT, BlockPlanks.EnumType.ACACIA)
                .withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE));
        this.darkOakLeaves = registry.state2id(Blocks.LEAVES2.getDefaultState()
                .withProperty(BlockNewLeaf.VARIANT, BlockPlanks.EnumType.DARK_OAK)
                .withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE));

        this.redMushroomCap = registry.state2id(Blocks.RED_MUSHROOM_BLOCK.getDefaultState()
                .withProperty(BlockHugeMushroom.VARIANT, BlockHugeMushroom.EnumType.ALL_OUTSIDE));
        this.brownMushroomCap = registry.state2id(Blocks.BROWN_MUSHROOM_BLOCK.getDefaultState()
                .withProperty(BlockHugeMushroom.VARIANT, BlockHugeMushroom.EnumType.ALL_OUTSIDE));
        this.mushroomStem = registry.state2id(Blocks.BROWN_MUSHROOM_BLOCK.getDefaultState()
                .withProperty(BlockHugeMushroom.VARIANT, BlockHugeMushroom.EnumType.STEM));

        this.oakPlanks = registry.state2id(Blocks.PLANKS.getDefaultState()
                .withProperty(BlockPlanks.VARIANT, BlockPlanks.EnumType.OAK));
        this.sprucePlanks = registry.state2id(Blocks.PLANKS.getDefaultState()
                .withProperty(BlockPlanks.VARIANT, BlockPlanks.EnumType.SPRUCE));
        this.birchPlanks = registry.state2id(Blocks.PLANKS.getDefaultState()
                .withProperty(BlockPlanks.VARIANT, BlockPlanks.EnumType.BIRCH));
        this.acaciaPlanks = registry.state2id(Blocks.PLANKS.getDefaultState()
                .withProperty(BlockPlanks.VARIANT, BlockPlanks.EnumType.ACACIA));
        this.darkOakPlanks = registry.state2id(Blocks.PLANKS.getDefaultState()
                .withProperty(BlockPlanks.VARIANT, BlockPlanks.EnumType.DARK_OAK));

        this.grass = registry.state2id(Blocks.GRASS.getDefaultState());
        this.dirt = registry.state2id(Blocks.DIRT.getDefaultState());
        this.coarseDirt = registry.state2id(Blocks.DIRT.getDefaultState()
                .withProperty(BlockDirt.VARIANT, BlockDirt.DirtType.COARSE_DIRT));
        this.podzol = registry.state2id(Blocks.DIRT.getDefaultState()
                .withProperty(BlockDirt.VARIANT, BlockDirt.DirtType.PODZOL));
        this.stone = registry.state2id(Blocks.STONE.getDefaultState());
        this.grassPath = registry.state2id(Blocks.GRASS_PATH.getDefaultState());

        this.cobblestone = registry.state2id(Blocks.COBBLESTONE.getDefaultState());
        this.mossyCobblestone = registry.state2id(Blocks.MOSSY_COBBLESTONE.getDefaultState());
        this.sandstone = registry.state2id(Blocks.SANDSTONE.getDefaultState()
                .withProperty(BlockSandStone.TYPE, BlockSandStone.EnumType.DEFAULT));
        this.smoothSandstone = registry.state2id(Blocks.SANDSTONE.getDefaultState()
                .withProperty(BlockSandStone.TYPE, BlockSandStone.EnumType.SMOOTH));
        this.redSand = registry.state2id(Blocks.SAND.getDefaultState()
                .withProperty(BlockSand.VARIANT, BlockSand.EnumType.RED_SAND));
        this.hardenedClay = registry.state2id(Blocks.HARDENED_CLAY.getDefaultState());
        this.orangeTerracotta = registry.state2id(Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.ORANGE));
        this.yellowTerracotta = registry.state2id(Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.YELLOW));
        this.brownTerracotta = registry.state2id(Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.BROWN));
        this.redTerracotta = registry.state2id(Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.RED));
        this.whiteTerracotta = registry.state2id(Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.WHITE));
        this.lightGrayTerracotta = registry.state2id(Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.SILVER));
        this.gravel = registry.state2id(Blocks.GRAVEL.getDefaultState());
        this.hayBlock = registry.state2id(Blocks.HAY_BLOCK.getDefaultState());
        this.snowBlock = registry.state2id(Blocks.SNOW.getDefaultState());
        this.whiteWool = registry.state2id(Blocks.WOOL.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.WHITE));

        this.prismarine = registry.state2id(Blocks.PRISMARINE.getDefaultState()
                .withProperty(BlockPrismarine.VARIANT, BlockPrismarine.EnumType.ROUGH));
        this.prismarineBricks = registry.state2id(Blocks.PRISMARINE.getDefaultState()
                .withProperty(BlockPrismarine.VARIANT, BlockPrismarine.EnumType.BRICKS));
        this.darkPrismarine = registry.state2id(Blocks.PRISMARINE.getDefaultState()
                .withProperty(BlockPrismarine.VARIANT, BlockPrismarine.EnumType.DARK));
        this.seaLantern = registry.state2id(Blocks.SEA_LANTERN.getDefaultState());
    }
}
