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
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.cqr.CQRWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.reccomplex.RCWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaRoughStates1_12;
import net.minecraft.block.BlockLog;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeHills;
import net.minecraft.world.biome.BiomeMesa;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.biome.BiomeSavannaMutated;
import net.minecraft.world.gen.layer.GenLayer;
import net.minecraft.world.gen.structure.MapGenVillage;
import net.minecraft.world.gen.structure.StructureOceanMonument;
import net.minecraft.world.gen.structure.WoodlandMansion;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.terraingen.BiomeEvent;
import net.minecraftforge.fml.common.eventhandler.Event;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Immutable snapshot of Biomes O' Plenty world settings, per-biome terrain parameters, surface block IDs,
 * rough tree profiles, and structure/village metadata, extracted once at world init so worker threads
 * never touch BOP objects or perform reflection on hot paths.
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

    //Structure generation flags
    public final boolean mapFeaturesEnabled;
    public final boolean useVillages;
    public final boolean useTemples;
    public final boolean useMonuments;
    public final boolean useMansions;
    public final boolean useMineshafts;

    //Optional Chocolate Quest Repoured and Recurrent Complex snapshots (null if not installed or inactive in this dim)
    public final CQRWorldSnapshot1_12 cqrSnapshot;
    public final RCWorldSnapshot1_12 rcSnapshot;

    //Pre-resolved vanilla + BOP block state IDs
    public final BOPRoughStates1_12 states;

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

    //Tree & structure lookup tables indexed by vanilla Biome ID (0..maxVanillaBiomeId)
    public final BOPRoughTrees1_12.BiomeTreeProfile[] treeProfiles;
    public final boolean[] villageBiome;
    public final boolean[] mansionBiome;
    public final boolean[] monumentSpawnBiome;
    public final boolean[] monumentWaterBiome;
    public final boolean[] villagePaletteReady;
    public final int[] villageWallState;
    public final int[] villageRoofState;
    public final int[] villageTrimState;
    public final int[] villageFoundationState;
    public final int[] villageRoadState;
    public final boolean[] villageFlatRoof;
    public final byte[] scatteredKind;

    //dense arrays indexed by FP2 biome ID (0..registry.biomesCount() - 1)
    public final int stoneStateId;
    public final int waterStateId;
    public final int[] topStateId;
    public final int[] fillerStateId;
    public final int[] seaFloorStateId;
    public final boolean[] canSnow;
    public final boolean[] snowEnabled;
    public final float[] defaultTemp;
    public final byte[] mesaKind; //0 = non-mesa, 1 = mesa, 2 = wooded mesa (MESA_ROCK)

    //Shared lock-free 16x16 L2 cache of 16x16 1:4-lattice density blocks across worker threads (1024x1024 world blocks)
    final AtomicReferenceArray<BOPRoughContext1_12.DensityBlock> sharedDensL2 = new AtomicReferenceArray<>(BOPRoughContext1_12.DENS_L2_SLOTS);

    public BOPWorldSnapshot1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world, @NonNull Object chunkGenerator) throws Exception {
        this.seed = world.getSeed();
        this.worldType = world.getWorldInfo().getTerrainType();
        this.biomeProvider = world.getBiomeProvider();
        this.mapFeaturesEnabled = world.getWorldInfo().isMapFeaturesEnabled();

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

        this.useVillages = readBooleanFieldOrDefault(this.bopSettingsObj, "useVillages", true);
        this.useTemples = readBooleanFieldOrDefault(this.bopSettingsObj, "useTemples", true);
        this.useMonuments = readBooleanFieldOrDefault(this.bopSettingsObj, "useMonuments", true);
        this.useMansions = readBooleanFieldOrDefault(this.bopSettingsObj, "useMansions", true);
        this.useMineshafts = readBooleanFieldOrDefault(this.bopSettingsObj, "useMineShafts", true);
        this.cqrSnapshot = CQRWorldSnapshot1_12.tryCreate(registry, world);
        this.rcSnapshot = RCWorldSnapshot1_12.tryCreate(registry, world);

        this.states = new BOPRoughStates1_12(registry);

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

        //Build shared immutable rough tree/feature profile table
        this.treeProfiles = BOPRoughTrees1_12.buildProfileTable(len, this.states);

        //Build village, mansion, and monument biome tables from vanilla/Forge static lists
        //  (BOP registers its village biomes via BiomeManager.addVillageBiome and replaces WoodlandMansion.ALLOWED_BIOMES in ModVanillaCompat)
        this.villageBiome = snapshotBiomeList(MapGenVillage.VILLAGE_SPAWN_BIOMES, len);
        this.mansionBiome = snapshotBiomeList(WoodlandMansion.ALLOWED_BIOMES, len);
        this.monumentSpawnBiome = snapshotBiomeList(StructureOceanMonument.SPAWN_BIOMES, len);
        this.monumentWaterBiome = snapshotBiomeList(StructureOceanMonument.WATER_BIOMES, len);

        this.villagePaletteReady = new boolean[len];
        this.villageWallState = new int[len];
        this.villageRoofState = new int[len];
        this.villageTrimState = new int[len];
        this.villageFoundationState = new int[len];
        this.villageRoadState = new int[len];
        this.villageFlatRoof = new boolean[len];

        //Pre-compute village palettes for EVERY registered biome (since StructureVillagePieces.Start queries exact biome at (cx*16+2, cz*16+2))
        for (Biome biome : Biome.REGISTRY) {
            if (biome == null) {
                continue;
            }
            int id = Biome.getIdForBiome(biome);
            if (id < 0 || id >= len) {
                continue;
            }
            this.resolveVillagePalette(registry, biome, id);
        }

        //Build BOPMapGenScatteredFeature biome table (matching BOP's exact lists)
        this.scatteredKind = buildScatteredTable(len);

        //snapshot surface block states & snow metadata indexed by FP2 biome ID
        this.stoneStateId = registry.state2id(Blocks.STONE.getDefaultState());
        this.waterStateId = registry.state2id(Blocks.WATER.getDefaultState());

        int fp2BiomesCount = registry.biomesCount();
        this.topStateId = new int[fp2BiomesCount];
        this.fillerStateId = new int[fp2BiomesCount];
        this.seaFloorStateId = new int[fp2BiomesCount];
        this.canSnow = new boolean[fp2BiomesCount];
        this.snowEnabled = new boolean[fp2BiomesCount];
        this.defaultTemp = new float[fp2BiomesCount];
        this.mesaKind = new byte[fp2BiomesCount];

        VanillaRoughStates1_12 v = this.states.vanilla;
        for (int fp2Id = 0; fp2Id < fp2BiomesCount; fp2Id++) {
            Biome biome = (Biome) registry.id2biome(fp2Id);
            if (biome == null) {
                this.topStateId[fp2Id] = this.stoneStateId;
                this.fillerStateId[fp2Id] = this.stoneStateId;
                this.seaFloorStateId[fp2Id] = this.stoneStateId;
                this.defaultTemp[fp2Id] = 0.5f;
                continue;
            }

            int topId;
            int fillerId;
            int seaFloorId;
            boolean isSurfaceIce = false;

            //Guard against vanilla biomes that mutate their singleton topBlock/fillerBlock during chunk generation
            if (biome instanceof BiomeHills || biome instanceof BiomeSavannaMutated) {
                topId = v.grass;
                fillerId = v.dirt;
                seaFloorId = v.dirt;
            } else if (biome == Biomes.REDWOOD_TAIGA || biome == Biomes.REDWOOD_TAIGA_HILLS
                    || biome == Biomes.MUTATED_REDWOOD_TAIGA || biome == Biomes.MUTATED_REDWOOD_TAIGA_HILLS) {
                topId = v.podzol;
                fillerId = v.dirt;
                seaFloorId = v.dirt;
            } else {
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

                isSurfaceIce = top != null && (top.getBlock() == Blocks.ICE || top.getBlock() == Blocks.PACKED_ICE);
                topId = resolveSurfaceStateId(registry, top, this.stoneStateId);
                fillerId = resolveSurfaceStateId(registry, filler, top != null ? topId : this.stoneStateId);
                if (top == null && filler != null) {
                    topId = fillerId;
                }
                seaFloorId = resolveSurfaceStateId(registry, seaFloor, fillerId);
            }

            this.topStateId[fp2Id] = topId;
            this.fillerStateId[fp2Id] = fillerId;
            this.seaFloorStateId[fp2Id] = seaFloorId;
            //ChunkGeneratorOverworldBOP requires rainfall > 0.01f to place snow, and snow cannot sit on glacier ice
            this.canSnow[fp2Id] = biome.getRainfall() > 0.01f && !isSurfaceIce;
            this.snowEnabled[fp2Id] = biome.getEnableSnow();
            this.defaultTemp[fp2Id] = biome.getDefaultTemperature();
            if (biome instanceof BiomeMesa) {
                this.mesaKind[fp2Id] = (biome == Biomes.MESA_ROCK || biome == Biomes.MUTATED_MESA_ROCK
                        || (biome.decorator != null && biome.decorator.treesPerChunk > 0)) ? (byte) 2 : (byte) 1;
            }
        }
    }

    private void resolveVillagePalette(FGameRegistry registry, Biome biome, int id) {
        VanillaRoughStates1_12 v = this.states.vanilla;

        //Base vanilla palette (matches StructureVillagePieces.Village.getBiomeSpecificBlockState)
        int wall;
        int roof;
        int trim;
        int foundation;
        int road;
        boolean flatRoof;

        if (biome == Biomes.DESERT) {
            wall = v.sandstone;
            roof = v.smoothSandstone;
            trim = v.smoothSandstone;
            foundation = v.sandstone;
            road = v.sandstone;
            flatRoof = true;
        } else if (biome == Biomes.SAVANNA) {
            wall = v.acaciaPlanks;
            roof = v.acaciaLog;
            trim = v.acaciaLog;
            foundation = v.acaciaLog;
            road = v.grassPath;
            flatRoof = false;
        } else if (biome == Biomes.TAIGA) {
            wall = v.sprucePlanks;
            roof = v.spruceLog;
            trim = v.spruceLog;
            foundation = v.cobblestone;
            road = v.grassPath;
            flatRoof = false;
        } else {
            wall = v.oakPlanks;
            roof = v.oakLog;
            trim = v.oakLog;
            foundation = v.cobblestone;
            road = v.grassPath;
            flatRoof = false;
        }

        //Query BiomeEvent.GetVillageBlockID on TERRAIN_GEN_BUS to pick up BOP VillageMaterialEventHandler
        //  (ebony in brushland, fir in coniferous_forest, dark oak in grove, acacia in lush_desert/outback, spruce in meadow)
        //  and any other mod's custom village block replacements with zero hard mod references!
        IBlockState origPlanks = Blocks.PLANKS.getDefaultState();
        IBlockState origLog = Blocks.LOG.getDefaultState().withProperty(BlockLog.LOG_AXIS, BlockLog.EnumAxis.Y);
        IBlockState origCobble = Blocks.COBBLESTONE.getDefaultState();
        IBlockState origPath = Blocks.GRASS_PATH.getDefaultState();

        int evWall = postVillageBlockEvent(registry, biome, origPlanks);
        if (evWall > 0) {
            wall = evWall;
        }
        int evLog = postVillageBlockEvent(registry, biome, origLog);
        if (evLog > 0) {
            trim = evLog;
            if (!flatRoof) {
                roof = evLog;
            }
        }
        int evCobble = postVillageBlockEvent(registry, biome, origCobble);
        if (evCobble > 0) {
            foundation = evCobble;
        }
        int evRoad = postVillageBlockEvent(registry, biome, origPath);
        if (evRoad > 0) {
            road = evRoad;
        } else if (biome != Biomes.DESERT) {
            //In sandy non-desert village biomes (outback, xeric_shrubland), vanilla StructureVillagePieces.Path
            //  replaces SAND with getBiomeSpecificBlockState(Blocks.GRAVEL) (gravel unless replaced via GetVillageBlockID)
            IBlockState top = readFieldIfPresent(biome, "usualTopBlock", IBlockState.class);
            if (top == null) {
                top = ((ATBiome1_12) biome).getTopBlock();
            }
            if (top != null && top.getBlock() == Blocks.SAND) {
                int evGravel = postVillageBlockEvent(registry, biome, Blocks.GRAVEL.getDefaultState());
                road = evGravel > 0 ? evGravel : v.gravel;
            }
        }

        this.villageWallState[id] = wall;
        this.villageRoofState[id] = roof;
        this.villageTrimState[id] = trim;
        this.villageFoundationState[id] = foundation;
        this.villageRoadState[id] = road;
        this.villageFlatRoof[id] = flatRoof;
        this.villagePaletteReady[id] = true;
    }

    private static int postVillageBlockEvent(FGameRegistry registry, Biome biome, IBlockState original) {
        try {
            BiomeEvent.GetVillageBlockID event = new BiomeEvent.GetVillageBlockID(biome, original);
            MinecraftForge.TERRAIN_GEN_BUS.post(event);
            if (event.getResult() == Event.Result.DENY && event.getReplacement() != null) {
                int id = registry.state2id(event.getReplacement());
                return id > 0 ? id : 0;
            }
        } catch (Throwable ignored) {
            //ignore misbehaving third-party handlers and fall back to default palette
        }
        return 0;
    }

    private static byte[] buildScatteredTable(int len) {
        byte[] table = new byte[len];

        //Vanilla scattered biomes
        setScattered(table, Biomes.DESERT, BOPRoughStructures1_12.SCATTERED_DESERT);
        setScattered(table, Biomes.DESERT_HILLS, BOPRoughStructures1_12.SCATTERED_DESERT);
        setScattered(table, Biomes.JUNGLE, BOPRoughStructures1_12.SCATTERED_JUNGLE);
        setScattered(table, Biomes.JUNGLE_HILLS, BOPRoughStructures1_12.SCATTERED_JUNGLE);
        setScattered(table, Biomes.SWAMPLAND, BOPRoughStructures1_12.SCATTERED_SWAMP);
        setScattered(table, Biomes.ICE_PLAINS, BOPRoughStructures1_12.SCATTERED_ICE);
        setScattered(table, Biomes.COLD_TAIGA, BOPRoughStructures1_12.SCATTERED_ICE);

        //BOPMapGenScatteredFeature biomes (exact match to BOP 1.12.2)
        Map<String, Byte> bopScattered = new HashMap<>();
        for (String s : new String[]{"bamboo_forest", "eucalyptus_forest", "overgrown_cliffs", "rainforest", "sacred_springs", "tropical_rainforest"}) {
            bopScattered.put(s, BOPRoughStructures1_12.SCATTERED_JUNGLE);
        }
        for (String s : new String[]{"bayou", "bog", "dead_swamp", "fen", "lush_swamp", "moor", "ominous_woods", "quagmire", "wetland"}) {
            bopScattered.put(s, BOPRoughStructures1_12.SCATTERED_SWAMP);
        }
        for (String s : new String[]{"lush_desert", "outback", "oasis", "xeric_shrubland"}) {
            bopScattered.put(s, BOPRoughStructures1_12.SCATTERED_DESERT);
        }
        for (String s : new String[]{"alps", "cold_desert", "snowy_coniferous_forest", "snowy_forest"}) {
            bopScattered.put(s, BOPRoughStructures1_12.SCATTERED_ICE);
        }

        for (Biome biome : Biome.REGISTRY) {
            if (biome == null) {
                continue;
            }
            int id = Biome.getIdForBiome(biome);
            if (id < 0 || id >= len || table[id] != BOPRoughStructures1_12.SCATTERED_NONE) {
                continue;
            }
            ResourceLocation rl = biome.getRegistryName();
            if (rl != null && "biomesoplenty".equals(rl.getNamespace())) {
                Byte kind = bopScattered.get(rl.getPath());
                if (kind != null) {
                    table[id] = kind;
                }
            }
        }
        return table;
    }

    private static void setScattered(byte[] table, Biome biome, byte kind) {
        if (biome == null) {
            return;
        }
        int id = Biome.getIdForBiome(biome);
        if (id >= 0 && id < table.length) {
            table[id] = kind;
        }
    }

    private static boolean[] snapshotBiomeList(List<Biome> list, int len) {
        boolean[] arr = new boolean[len];
        if (list != null) {
            for (Biome b : list) {
                if (b != null) {
                    int id = Biome.getIdForBiome(b);
                    if (id >= 0 && id < len) {
                        arr[id] = true;
                    }
                }
            }
        }
        return arr;
    }

    public boolean isVillageBiome(int vanillaBiomeId) {
        return vanillaBiomeId >= 0 && vanillaBiomeId < this.villageBiome.length && this.villageBiome[vanillaBiomeId];
    }

    public boolean isMansionBiome(int vanillaBiomeId) {
        return vanillaBiomeId >= 0 && vanillaBiomeId < this.mansionBiome.length && this.mansionBiome[vanillaBiomeId];
    }

    public boolean isMonumentSpawnBiome(int vanillaBiomeId) {
        return vanillaBiomeId >= 0 && vanillaBiomeId < this.monumentSpawnBiome.length && this.monumentSpawnBiome[vanillaBiomeId];
    }

    public boolean isMonumentWaterBiome(int vanillaBiomeId) {
        return vanillaBiomeId >= 0 && vanillaBiomeId < this.monumentWaterBiome.length && this.monumentWaterBiome[vanillaBiomeId];
    }

    public boolean hasVillagePalette(int vanillaBiomeId) {
        return vanillaBiomeId >= 0 && vanillaBiomeId < this.villagePaletteReady.length && this.villagePaletteReady[vanillaBiomeId];
    }

    public byte scatteredKind(int vanillaBiomeId) {
        return (vanillaBiomeId >= 0 && vanillaBiomeId < this.scatteredKind.length)
                ? this.scatteredKind[vanillaBiomeId]
                : BOPRoughStructures1_12.SCATTERED_NONE;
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

    private static int resolveSurfaceStateId(FGameRegistry registry, IBlockState state, int fallback) {
        if (state == null) {
            return fallback;
        }
        //Translucent ice on LOD terrain surfaces lets the sky bleed through and flickers in the transparent pass
        //  (e.g. BOP Glacier biome); substitute opaque packed ice.
        if (state.getBlock() == Blocks.ICE) {
            state = Blocks.PACKED_ICE.getDefaultState();
        }
        int id = registry.state2id(state);
        return id > 0 ? id : fallback;
    }

    private static int resolveStateId(FGameRegistry registry, IBlockState state, int fallback) {
        if (state == null) {
            return fallback;
        }
        int id = registry.state2id(state);
        return id >= 0 ? id : fallback;
    }

    private static boolean readBooleanFieldIfPresent(Object target, String fieldName) {
        return readBooleanFieldOrDefault(target, fieldName, false);
    }

    private static boolean readBooleanFieldOrDefault(Object target, String fieldName, boolean defaultValue) {
        try {
            Field f = target.getClass().getField(fieldName);
            return f.getBoolean(target);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return defaultValue;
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
