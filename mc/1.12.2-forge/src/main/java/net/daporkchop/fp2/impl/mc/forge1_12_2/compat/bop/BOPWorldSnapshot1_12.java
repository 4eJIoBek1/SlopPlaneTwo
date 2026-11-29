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
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.biome.ATBiome1_12;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.gen.layer.GenLayer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Immutable snapshot of Biomes O' Plenty world settings, per-biome terrain parameters, and surface block IDs,
 * extracted once via reflection from {@code ChunkGeneratorOverworldBOP} so worker threads never touch BOP objects
 * or perform reflection on hot paths.
 */
public final class BOPWorldSnapshot1_12 {
    public static final String CHUNK_GENERATOR_CLASS = "biomesoplenty.common.world.ChunkGeneratorOverworldBOP";
    public static final String BIOME_PROVIDER_CLASS = "biomesoplenty.common.world.BiomeProviderBOP";

    public static boolean isBOPOverworldGenerator(Object implGenerator) {
        return implGenerator != null && CHUNK_GENERATOR_CLASS.equals(implGenerator.getClass().getName());
    }

    public final long seed;
    public final WorldType worldType;
    public final BiomeProvider biomeProvider;
    private final Object bopSettingsObj;
    private final Method setupBOPGenLayersMethod;

    //BOPWorldSettings fields
    public final int seaLevel;
    public final float amplitude;
    public final float coordinateScale;
    public final float heightScale;
    public final float upperLimitScale;
    public final float lowerLimitScale;
    public final float mainNoiseScaleX;
    public final float mainNoiseScaleY;
    public final float mainNoiseScaleZ;

    //dense arrays indexed by vanilla Biome ID (0..maxVanillaBiomeId)
    public final int defaultVanillaBiomeId;
    public final boolean[] hasSettings;
    public final boolean[] noNeighborInfluence;
    public final double[] avgHeight;
    public final double[] variationAbove;
    public final double[] variationBelow;
    public final double[] sidewaysNoiseAmount;
    public final double[] minHeight;
    public final double[] maxHeight;
    public final double[] octaveWeights; //strided by BOPByteNoise1_12.NUM_OCTAVES (6)

    //dense arrays indexed by FP2 biome ID (0..registry.biomesCount() - 1)
    public final int stoneStateId;
    public final int waterStateId;
    public final int[] topStateId;
    public final int[] fillerStateId;
    public final int[] seaFloorStateId;

    public BOPWorldSnapshot1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, @NonNull Object chunkGenerator) throws Exception {
        this.seed = world.getSeed();
        this.worldType = world.getWorldInfo().getTerrainType();
        this.biomeProvider = world.getBiomeProvider();

        Class<?> chunkGenClass = chunkGenerator.getClass();
        Field settingsField = chunkGenClass.getDeclaredField("settings");
        settingsField.setAccessible(true);
        this.bopSettingsObj = settingsField.get(chunkGenerator);

        Class<?> settingsClass = this.bopSettingsObj.getClass();
        this.seaLevel = settingsClass.getField("seaLevel").getInt(this.bopSettingsObj);
        this.amplitude = settingsClass.getField("amplitude").getFloat(this.bopSettingsObj);
        this.coordinateScale = settingsClass.getField("coordinateScale").getFloat(this.bopSettingsObj);
        this.heightScale = settingsClass.getField("heightScale").getFloat(this.bopSettingsObj);
        this.upperLimitScale = settingsClass.getField("upperLimitScale").getFloat(this.bopSettingsObj);
        this.lowerLimitScale = settingsClass.getField("lowerLimitScale").getFloat(this.bopSettingsObj);
        this.mainNoiseScaleX = settingsClass.getField("mainNoiseScaleX").getFloat(this.bopSettingsObj);
        this.mainNoiseScaleY = settingsClass.getField("mainNoiseScaleY").getFloat(this.bopSettingsObj);
        this.mainNoiseScaleZ = settingsClass.getField("mainNoiseScaleZ").getFloat(this.bopSettingsObj);

        Class<?> biomeProviderClass = Class.forName(BIOME_PROVIDER_CLASS);
        this.setupBOPGenLayersMethod = biomeProviderClass.getMethod("setupBOPGenLayers", long.class, settingsClass);

        Field terrainMapField = chunkGenClass.getDeclaredField("biomeTerrainSettings");
        terrainMapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Biome, Object> terrainMap = (Map<Biome, Object>) terrainMapField.get(chunkGenerator);

        int maxVanillaId = Math.max(Biome.getIdForBiome(Biomes.PLAINS), 0);
        for (Biome biome : Biome.REGISTRY) {
            maxVanillaId = Math.max(maxVanillaId, Biome.getIdForBiome(biome));
        }
        for (Biome biome : terrainMap.keySet()) {
            if (biome != null) {
                maxVanillaId = Math.max(maxVanillaId, Biome.getIdForBiome(biome));
            }
        }

        int len = maxVanillaId + 1;
        this.defaultVanillaBiomeId = Biome.getIdForBiome(Biomes.PLAINS);
        this.hasSettings = new boolean[len];
        this.noNeighborInfluence = new boolean[len];
        this.avgHeight = new double[len];
        this.variationAbove = new double[len];
        this.variationBelow = new double[len];
        this.sidewaysNoiseAmount = new double[len];
        this.minHeight = new double[len];
        this.maxHeight = new double[len];
        this.octaveWeights = new double[len * BOPByteNoise1_12.NUM_OCTAVES];

        Field avgHeightField = null;
        Field varAboveField = null;
        Field varBelowField = null;
        Field sidewaysField = null;
        Field minHeightField = null;
        Field maxHeightField = null;
        Field octaveWeightsField = null;

        for (Map.Entry<Biome, Object> entry : terrainMap.entrySet()) {
            Biome biome = entry.getKey();
            Object ts = entry.getValue();
            if (biome == null || ts == null) {
                continue;
            }
            if (avgHeightField == null) {
                Class<?> tsClass = ts.getClass();
                avgHeightField = tsClass.getField("avgHeight");
                varAboveField = tsClass.getField("variationAbove");
                varBelowField = tsClass.getField("variationBelow");
                sidewaysField = tsClass.getField("sidewaysNoiseAmount");
                minHeightField = tsClass.getField("minHeight");
                maxHeightField = tsClass.getField("maxHeight");
                octaveWeightsField = tsClass.getField("octaveWeights");
            }

            int id = Biome.getIdForBiome(biome);
            if (id < 0 || id >= len) {
                continue;
            }
            this.hasSettings[id] = true;
            this.noNeighborInfluence[id] = biome == Biomes.RIVER
                    || biome == Biomes.FROZEN_RIVER
                    || readBooleanFieldIfPresent(biome, "noNeighborTerrainInfuence");
            this.avgHeight[id] = avgHeightField.getDouble(ts);
            this.variationAbove[id] = varAboveField.getDouble(ts);
            this.variationBelow[id] = varBelowField.getDouble(ts);
            this.sidewaysNoiseAmount[id] = sidewaysField.getDouble(ts);
            this.minHeight[id] = minHeightField.getDouble(ts);
            this.maxHeight[id] = maxHeightField.getDouble(ts);

            double[] weights = (double[]) octaveWeightsField.get(ts);
            System.arraycopy(weights, 0, this.octaveWeights, id * BOPByteNoise1_12.NUM_OCTAVES, BOPByteNoise1_12.NUM_OCTAVES);
        }

        //snapshot surface block states indexed by FP2 biome ID
        this.stoneStateId = registry.state2id(Blocks.STONE.getDefaultState());
        this.waterStateId = registry.state2id(Blocks.WATER.getDefaultState());

        int fp2BiomesCount = registry.biomesCount();
        this.topStateId = new int[fp2BiomesCount];
        this.fillerStateId = new int[fp2BiomesCount];
        this.seaFloorStateId = new int[fp2BiomesCount];

        for (int fp2Id = 0; fp2Id < fp2BiomesCount; fp2Id++) {
            Biome biome = (Biome) registry.id2biome(fp2Id);
            if (biome == null) {
                this.topStateId[fp2Id] = this.stoneStateId;
                this.fillerStateId[fp2Id] = this.stoneStateId;
                this.seaFloorStateId[fp2Id] = this.stoneStateId;
                continue;
            }

            //BOP biomes with patchy surfaces mutate topBlock/fillerBlock during chunk gen, so prefer usualTopBlock/usualFillerBlock if declared
            IBlockState top = readFieldIfPresent(biome, "usualTopBlock", IBlockState.class);
            if (top == null) {
                top = ((ATBiome1_12) biome).getTopBlock();
            }
            IBlockState filler = readFieldIfPresent(biome, "usualFillerBlock", IBlockState.class);
            if (filler == null) {
                filler = ((ATBiome1_12) biome).getFillerBlock();
            }
            IBlockState seaFloor = readFieldIfPresent(biome, "seaFloorBlock", IBlockState.class);

            int topId = resolveStateId(registry, top, this.stoneStateId);
            int fillerId = resolveStateId(registry, filler, top != null ? topId : this.stoneStateId);
            if (top == null && filler != null) {
                topId = fillerId;
            }
            int seaFloorId = resolveStateId(registry, seaFloor, fillerId);

            this.topStateId[fp2Id] = topId;
            this.fillerStateId[fp2Id] = fillerId;
            this.seaFloorStateId[fp2Id] = seaFloorId;
        }
    }

    public GenLayer[] createThreadLocalGenLayers() {
        try {
            GenLayer[] layers = (GenLayer[]) this.setupBOPGenLayersMethod.invoke(null, this.seed, this.bopSettingsObj);
            return this.biomeProvider.getModdedBiomeGenerators(this.worldType, this.seed, layers);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed to initialize thread-local BOP GenLayers", e);
        }
    }

    public int sanitizeVanillaBiomeId(int rawId) {
        if (rawId >= 0 && rawId < this.hasSettings.length && this.hasSettings[rawId]) {
            return rawId;
        }
        return this.defaultVanillaBiomeId;
    }

    private static int resolveStateId(FGameRegistry registry, IBlockState state, int fallback) {
        if (state == null) {
            return fallback;
        }
        int id = registry.state2id(state);
        return id >= 0 ? id : fallback;
    }

    private static boolean readBooleanFieldIfPresent(Object target, String fieldName) {
        try {
            Field f = target.getClass().getField(fieldName);
            return f.getBoolean(target);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return false;
        }
    }

    private static <T> T readFieldIfPresent(Object target, String fieldName, Class<T> type) {
        try {
            Field f = target.getClass().getField(fieldName);
            Object val = f.get(target);
            return type.isInstance(val) ? type.cast(val) : null;
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return null;
        }
    }
}
