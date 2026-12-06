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

import com.google.common.collect.Multimap;
import lombok.NonNull;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.core.FP2Core;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeDecorator;
import net.minecraft.world.biome.BiomeDesert;
import net.minecraft.world.biome.BiomeEnd;
import net.minecraft.world.biome.BiomeHell;
import net.minecraft.world.biome.BiomeHills;
import net.minecraft.world.biome.BiomeSavannaMutated;
import net.minecraft.world.border.WorldBorder;
import net.minecraft.world.storage.WorldInfo;
import org.apache.commons.lang3.tuple.Pair;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;

import static java.lang.Math.*;

/**
 * Immutable per-world snapshot of Recurrent Complex structures, selectors, placers, config values,
 * and biome generation tables.
 * <p>
 * Extracted once at world init via reflection so FP2 worker threads never touch non-thread-safe Minecraft
 * {@code World} or Recurrent Complex selector caches, and FP2 has zero compile-time dependency on Recurrent Complex
 * or IvToolkit.
 */
public final class RCWorldSnapshot1_12 {
    private static final String CLS_STRUCTURE_REGISTRY = "ivorius.reccomplex.world.gen.feature.structure.StructureRegistry";
    private static final String CLS_RC_CONFIG = "ivorius.reccomplex.RCConfig";
    private static final String CLS_NATURAL_GEN = "ivorius.reccomplex.world.gen.feature.structure.generic.generation.NaturalGeneration";
    private static final String CLS_STATIC_GEN = "ivorius.reccomplex.world.gen.feature.structure.generic.generation.StaticGeneration";
    private static final String CLS_VANILLA_DEC_GEN = "ivorius.reccomplex.world.gen.feature.structure.generic.generation.VanillaDecorationGeneration";
    private static final String CLS_DECORATION_TYPE = "ivorius.reccomplex.world.gen.feature.decoration.RCBiomeDecorator$DecorationType";
    private static final String CLS_STRUCTURE_SELECTOR = "ivorius.reccomplex.world.gen.feature.selector.StructureSelector";
    private static final String CLS_SIMPLE_CATEGORY = "ivorius.reccomplex.world.gen.feature.selector.NaturalStructureSelector$SimpleCategory";
    private static final String CLS_SELECTIVE_PLACER = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.SelectivePlacer";
    private static final String CLS_GENERIC_PLACER = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.GenericPlacer";
    private static final String CLS_FACTOR = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.GenericPlacer$Factor";
    private static final String CLS_FACTOR_LIMIT = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.FactorLimit";
    private static final String CLS_FACTOR_MATCH = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.FactorMatch";
    private static final String CLS_RAY = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.FactorLimit$Ray";
    private static final String CLS_RAY_DYNPOS = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.rays.RayDynamicPosition";
    private static final String CLS_RAY_MOVE = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.rays.RayMove";
    private static final String CLS_RAY_DYNMOVE = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.rays.RayDynamicMove";
    private static final String CLS_RAY_AVG = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.rays.RayAverageMatcher";
    private static final String CLS_RAY_MATCHER = "ivorius.reccomplex.world.gen.feature.structure.generic.placement.rays.RayMatcher";
    private static final String CLS_SIMPLE_ITEM = "ivorius.ivtoolkit.random.WeightedSelector$SimpleItem";
    private static final String CLS_BLOCK_SURFACE_POS = "ivorius.ivtoolkit.blocks.BlockSurfacePos";

    //Decoration type indices handled in rough terrain (FOSSIL is underground and skipped)
    public static final int DEC_TREE = 0;
    public static final int DEC_BIG_SHROOM = 1;
    public static final int DEC_CACTUS = 2;
    public static final int DEC_DESERT_WELL = 3;
    public static final int DEC_COUNT = 4;

    private static final int MAX_NATURAL_HALF_CAP = 112;
    private static final int MAX_DEC_HALF_CAP = 32;

    private static volatile Boolean rcPresent;

    public final FGameRegistry registry;
    public final long worldSeed;
    public final long chunkSeedMulX;
    public final long chunkSeedMulZ;
    public final int dimensionId;
    public final int seaLevel;
    public final int worldHeight;
    public final boolean hasWater; //true for Overworld/BOP, false for End
    private final WorldInfo worldInfo;
    private final WorldBorder worldBorder;
    //Fallback static spawn coordinates only if worldInfo is absent (tests)
    private final int fallbackSpawnX;
    private final int fallbackSpawnZ;

    //RCConfig values
    public final boolean naturalEnabledInDim;
    public final float minDistToSpawnSq;
    public final float structureSpawnChanceModifier;
    public final double[] baseDecorationWeights = new double[DEC_COUNT];

    //Pre-resolved block state IDs for TransformerNatural (biome top/filler/stone/obsidian)
    public final int stoneState;
    public final int obsidianState;
    public final int defaultTopState;
    public final int defaultFillerState;
    public final int[] biomeTopState;
    public final int[] biomeFillerState;

    //Per-vanilla-biome-ID tables
    public final int biomeLen;
    public final boolean[] biomeNaturalEnabled;
    public final BiomeNaturalSelector[] naturalSelectors;
    public final BiomeDecorationInfo[] decorationInfos;
    public final int idRoofedForest;
    public final int idMutatedRoofedForest;
    public final int idMesaRock;
    public final int idMutatedMesaRock;

    //Static structures active in this dimension
    public final StaticSpec[] staticSpecs;

    //Aggregate flags & search radii
    public final boolean hasAnyNatural;
    public final boolean hasAnyStatic;
    public final boolean hasAnyDecoration;
    public final int maxNaturalHalfExtent;
    public final int maxDecHalfExtent;

    //Lazy thread-safe voxel grid build lock & shared conflict-free 2D spatial L2 chunk caches across worker threads:
    //  128x128 = 16384 natural chunks (2048x2048 blocks), 128x64 = 8192 decoration chunks (2048x1024 blocks)
    private static final int SHARED_NAT_SIDE = 128;
    private static final int SHARED_NAT_MASK = SHARED_NAT_SIDE - 1;
    private static final int SHARED_NAT_CACHE_SLOTS = SHARED_NAT_SIDE * SHARED_NAT_SIDE;
    private static final int SHARED_DEC_X = 128;
    private static final int SHARED_DEC_Z = 64;
    private static final int SHARED_DEC_X_MASK = SHARED_DEC_X - 1;
    private static final int SHARED_DEC_Z_MASK = SHARED_DEC_Z - 1;
    private static final int SHARED_DEC_CACHE_SLOTS = SHARED_DEC_X * SHARED_DEC_Z;

    private final Object gridBuildLock = new Object();
    private final RCStructureVoxelGrid1_12.ReflectionHandles gridReflect;
    private final AtomicReferenceArray<NatCacheEntry> sharedNatCache = new AtomicReferenceArray<>(SHARED_NAT_CACHE_SLOTS);
    private final AtomicReferenceArray<DecCacheEntry> sharedDecCache = new AtomicReferenceArray<>(SHARED_DEC_CACHE_SLOTS);

    /**
     * Attempts to snapshot Recurrent Complex configuration for {@code world}. Returns {@code null} if Recurrent
     * Complex is not installed or has no natural, static, or decoration structures active in this dimension.
     */
    public static RCWorldSnapshot1_12 tryCreate(@NonNull FGameRegistry registry, @NonNull WorldServer world) {
        if (!isRCPresent()) {
            return null;
        }
        try {
            RCWorldSnapshot1_12 snap = new RCWorldSnapshot1_12(registry, world);
            if (!snap.hasAnyNatural && !snap.hasAnyStatic && !snap.hasAnyDecoration) {
                return null;
            }
            return snap;
        } catch (Throwable t) {
            FP2Core.fp2().log().warn("Failed to initialize Recurrent Complex rough structure snapshot for dim %d; skipping RC rough structures", t, world.provider.getDimension());
            return null;
        }
    }

    public static boolean isRCPresent() {
        Boolean present = rcPresent;
        if (present != null) {
            return present;
        }
        boolean found;
        try {
            Class.forName(CLS_STRUCTURE_REGISTRY, false, RCWorldSnapshot1_12.class.getClassLoader());
            found = true;
        } catch (Throwable ignored) {
            found = false;
        }
        rcPresent = found;
        return found;
    }

    @SuppressWarnings("unchecked")
    private RCWorldSnapshot1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world) throws Exception {
        ClassLoader cl = RCWorldSnapshot1_12.class.getClassLoader();
        this.registry = registry;
        this.worldSeed = world.getSeed();

        //Exact ChunkGeneratorOverworld / ChunkGeneratorOverworldBOP chunk population seed multipliers
        Random seedRand = new Random(this.worldSeed);
        this.chunkSeedMulX = seedRand.nextLong() / 2L * 2L + 1L;
        this.chunkSeedMulZ = seedRand.nextLong() / 2L * 2L + 1L;

        this.dimensionId = world.provider.getDimension();
        this.seaLevel = world.getSeaLevel();
        this.worldHeight = max(128, world.getHeight());
        this.hasWater = this.dimensionId != 1 && this.dimensionId != -1;
        this.worldInfo = world.getWorldInfo();
        this.worldBorder = world.getWorldBorder();
        this.fallbackSpawnX = this.worldInfo != null ? this.worldInfo.getSpawnX() : 0;
        this.fallbackSpawnZ = this.worldInfo != null ? this.worldInfo.getSpawnZ() : 0;

        this.gridReflect = new RCStructureVoxelGrid1_12.ReflectionHandles(cl);

        //Read RCConfig
        Class<?> cfgCls = Class.forName(CLS_RC_CONFIG, false, cl);
        boolean honorStructures = cfgCls.getField("honorStructureGenerationOption").getBoolean(null);
        boolean worldWantsStructures = world.getWorldInfo().isMapFeaturesEnabled();
        boolean structuresAllowed = !honorStructures || worldWantsStructures;

        float minDist = cfgCls.getField("minDistToSpawnForGeneration").getFloat(null);
        this.minDistToSpawnSq = minDist > 0.0f ? (minDist * minDist) : 0.0f;
        this.structureSpawnChanceModifier = cfgCls.getField("structureSpawnChanceModifier").getFloat(null);

        Method isGenEnabledProv = cfgCls.getMethod("isGenerationEnabled", WorldProvider.class);
        Method isGenEnabledBiome = cfgCls.getMethod("isGenerationEnabled", Biome.class);
        boolean dimEnabled = (Boolean) isGenEnabledProv.invoke(null, world.provider);
        this.naturalEnabledInDim = structuresAllowed && dimEnabled;

        //Read RCConfig.baseDecorationWeights
        Class<?> decTypeCls = Class.forName(CLS_DECORATION_TYPE, false, cl);
        Object[] decEnums = new Object[DEC_COUNT];
        decEnums[DEC_TREE] = enumConstant(decTypeCls, "TREE");
        decEnums[DEC_BIG_SHROOM] = enumConstant(decTypeCls, "BIG_SHROOM");
        decEnums[DEC_CACTUS] = enumConstant(decTypeCls, "CACTUS");
        decEnums[DEC_DESERT_WELL] = enumConstant(decTypeCls, "DESERT_WELL");

        Object baseDecMap = cfgCls.getField("baseDecorationWeights").get(null);
        Method troveGetDouble = baseDecMap.getClass().getMethod("get", Object.class);
        for (int t = 0; t < DEC_COUNT; t++) {
            double bw = (dimEnabled && decEnums[t] != null)
                    ? ((Number) troveGetDouble.invoke(baseDecMap, decEnums[t])).doubleValue()
                    : 0.0d;
            this.baseDecorationWeights[t] = max(0.0d, bw);
        }

        //Resolve block states for TransformerNatural
        this.stoneState = resolveState(registry, Blocks.STONE.getDefaultState(), 0);
        this.obsidianState = resolveState(registry, Blocks.OBSIDIAN.getDefaultState(), this.stoneState);
        this.defaultTopState = resolveState(registry, Blocks.GRASS.getDefaultState(), this.stoneState);
        this.defaultFillerState = resolveState(registry, Blocks.DIRT.getDefaultState(), this.stoneState);

        //Collect all registered biomes & determine array length
        int maxBiomeId = max(Biome.getIdForBiome(Biomes.PLAINS), 0);
        List<Biome> allBiomes = new ArrayList<>(128);
        for (Biome b : Biome.REGISTRY) {
            if (b != null) {
                allBiomes.add(b);
                maxBiomeId = max(maxBiomeId, Biome.getIdForBiome(b));
            }
        }
        this.biomeLen = maxBiomeId + 1;
        this.biomeTopState = new int[this.biomeLen];
        this.biomeFillerState = new int[this.biomeLen];
        this.biomeNaturalEnabled = new boolean[this.biomeLen];
        for (int i = 0; i < this.biomeLen; i++) {
            this.biomeTopState[i] = this.defaultTopState;
            this.biomeFillerState[i] = this.defaultFillerState;
        }
        for (Biome b : allBiomes) {
            int id = Biome.getIdForBiome(b);
            if (id < 0 || id >= this.biomeLen) {
                continue;
            }
            this.biomeNaturalEnabled[id] = (Boolean) isGenEnabledBiome.invoke(null, b);
            if (b instanceof BiomeHills || b instanceof BiomeSavannaMutated) {
                this.biomeTopState[id] = this.defaultTopState;
                this.biomeFillerState[id] = this.defaultFillerState;
            } else {
                this.biomeTopState[id] = resolveSurfaceState(registry, b.topBlock, this.defaultTopState);
                this.biomeFillerState[id] = resolveSurfaceState(registry, b.fillerBlock, this.defaultFillerState);
            }
        }

        this.idRoofedForest = Biomes.ROOFED_FOREST != null ? Biome.getIdForBiome(Biomes.ROOFED_FOREST) : -1;
        this.idMutatedRoofedForest = Biomes.MUTATED_ROOFED_FOREST != null ? Biome.getIdForBiome(Biomes.MUTATED_ROOFED_FOREST) : -1;
        this.idMesaRock = Biomes.MESA_ROCK != null ? Biome.getIdForBiome(Biomes.MESA_ROCK) : -1;
        this.idMutatedMesaRock = Biomes.MUTATED_MESA_ROCK != null ? Biome.getIdForBiome(Biomes.MUTATED_MESA_ROCK) : -1;

        //Reflect StructureRegistry and helper classes
        Class<?> regCls = Class.forName(CLS_STRUCTURE_REGISTRY, false, cl);
        Object regInstance = regCls.getField("INSTANCE").get(null);
        Method regIdMethod = regCls.getMethod("id", Object.class);
        Method regGetGenTypes = regCls.getMethod("getGenerationTypes", Class.class);

        Class<?> structCls = Class.forName("ivorius.reccomplex.world.gen.feature.structure.Structure", false, cl);
        Method structSizeMethod = structCls.getMethod("size");
        Method structRotatableMethod = structCls.getMethod("isRotatable");
        Method structMirrorableMethod = structCls.getMethod("isMirrorable");
        Method structBlockingMethod = structCls.getMethod("isBlocking");

        PlacerReflect pr = new PlacerReflect(cl, this.gridReflect.presettedGetContents, this.gridReflect.exprGetExpression);

        //Deduplicated cache of Structure -> StructureSpec and SelectivePlacer -> PlacerSpec
        Map<Object, StructureSpec> structSpecMap = new IdentityHashMap<>(128);
        Map<Object, PlacerSpec> placerSpecMap = new IdentityHashMap<>(128);

        //1. Snapshot StaticGeneration entries active in this dimension
        List<StaticSpec> staticList = new ArrayList<>();
        if (structuresAllowed) {
            Class<?> staticGenCls = Class.forName(CLS_STATIC_GEN, false, cl);
            Field sgDimExpr = staticGenCls.getField("dimensionExpression");
            Field sgPlacer = staticGenCls.getField("placer");
            Field sgPattern = staticGenCls.getField("pattern");
            Field sgRelToSpawn = staticGenCls.getField("relativeToSpawn");
            Field sgPosition = staticGenCls.getField("position");

            Class<?> surfPosCls = Class.forName(CLS_BLOCK_SURFACE_POS, false, cl);
            Field spX = surfPosCls.getField("x");
            Field spZ = surfPosCls.getField("z");

            Collection<?> staticPairs = (Collection<?>) regGetGenTypes.invoke(regInstance, staticGenCls);
            if (staticPairs != null) {
                for (Object pairObj : staticPairs) {
                    Pair<?, ?> pair = (Pair<?, ?>) pairObj;
                    Object rcStruct = pair.getLeft();
                    Object sg = pair.getRight();
                    if (rcStruct == null || sg == null) {
                        continue;
                    }
                    Object dimExpr = sgDimExpr.get(sg);
                    if (dimExpr instanceof Predicate && !((Predicate<WorldProvider>) dimExpr).test(world.provider)) {
                        continue;
                    }
                    StructureSpec sSpec = getOrCreateStructSpec(rcStruct, structSpecMap, regInstance, regIdMethod, structSizeMethod, structRotatableMethod, structMirrorableMethod, structBlockingMethod);
                    if (sSpec == null) {
                        continue;
                    }
                    PlacerSpec pSpec = getOrCreatePlacerSpec(sgPlacer.get(sg), placerSpecMap, pr);
                    boolean relToSpawn = sgRelToSpawn.getBoolean(sg);
                    Object posObj = sgPosition.get(sg);
                    int rxPos = posObj != null ? spX.getInt(posObj) : 0;
                    int rzPos = posObj != null ? spZ.getInt(posObj) : 0;
                    Object pat = sgPattern.get(sg);
                    boolean hasPat = pat != null;
                    int rx = 0;
                    int rz = 0;
                    if (hasPat) {
                        rx = pat.getClass().getField("repeatX").getInt(pat);
                        rz = pat.getClass().getField("repeatZ").getInt(pat);
                    }
                    staticList.add(new StaticSpec(sSpec, pSpec, relToSpawn, rxPos, rzPos, hasPat, rx, rz));
                }
            }
        }
        this.staticSpecs = staticList.toArray(new StaticSpec[0]);
        this.hasAnyStatic = this.staticSpecs.length > 0;

        //2. Snapshot NaturalGeneration per biome (preserving exact selector keySet & list order for bit-exact RNG)
        this.naturalSelectors = new BiomeNaturalSelector[this.biomeLen];
        int maxNatHalf = 0;
        boolean anyNatural = false;

        if (this.naturalEnabledInDim && this.structureSpawnChanceModifier > 0.0f) {
            Class<?> natGenCls = Class.forName(CLS_NATURAL_GEN, false, cl);
            Method natSelectorsMethod = natGenCls.getMethod("selectors", regCls);
            Method natWeightMethod = natGenCls.getMethod("getGenerationWeight", WorldProvider.class, Biome.class);
            Field natPlacerField = natGenCls.getField("placer");

            Class<?> selCls = Class.forName(CLS_STRUCTURE_SELECTOR, false, cl);
            Field selWeightedField = selCls.getDeclaredField("weightedStructureInfos");
            selWeightedField.setAccessible(true);
            Field selTotalsField = selCls.getDeclaredField("totalWeights");
            selTotalsField.setAccessible(true);

            Class<?> simpleItemCls = Class.forName(CLS_SIMPLE_ITEM, false, cl);
            Method itemGetWeight = simpleItemCls.getMethod("getWeight");
            Method itemGetItem = simpleItemCls.getMethod("getItem");

            Class<?> simpleCatCls = Class.forName(CLS_SIMPLE_CATEGORY, false, cl);
            Method catSpawnChance = simpleCatCls.getMethod("spawnChance", Biome.class, WorldProvider.class);
            Method catAmountMult = simpleCatCls.getMethod("amountMultiplier", double.class);
            Field catDistMult = simpleCatCls.getField("spawnDistanceMultiplier");
            Field catDistCap = simpleCatCls.getField("spawnDistanceMultiplierCap");

            Object cachedNatSelectors = natSelectorsMethod.invoke(null, regInstance);
            Method cachedSelGet = cachedNatSelectors.getClass().getMethod("get", Biome.class, WorldProvider.class);

            //Deduplicate per-NaturalGeneration biome weight tables & per-SimpleCategory spawnChance tables
            Map<Object, double[]> genBiomeWeightsMap = new IdentityHashMap<>(128);
            Map<Object, double[][]> catBiomeChancesMap = new IdentityHashMap<>(16);

            for (Biome b : allBiomes) {
                int biomeId = Biome.getIdForBiome(b);
                if (biomeId < 0 || biomeId >= this.biomeLen || !this.biomeNaturalEnabled[biomeId]) {
                    continue;
                }
                Object selector = cachedSelGet.invoke(cachedNatSelectors, b, world.provider);
                if (selector == null) {
                    continue;
                }
                Multimap<Object, Object> multimap = (Multimap<Object, Object>) selWeightedField.get(selector);
                if (multimap == null || multimap.isEmpty()) {
                    continue;
                }
                Object totalsObj = selTotalsField.get(selector);
                Method totalsGet = totalsObj.getClass().getMethod("get", Object.class);

                List<NaturalCategoryBucket> buckets = new ArrayList<>(multimap.keySet().size());
                for (Object cat : multimap.keySet()) {
                    double totalWeight = ((Number) totalsGet.invoke(totalsObj, cat)).doubleValue();
                    Collection<Object> rawItems = multimap.get(cat);
                    if (rawItems == null || rawItems.isEmpty()) {
                        continue;
                    }

                    double amountMult = 1.0d;
                    float distMult = 0.0f;
                    float distCap = 1.0f;
                    double[][] chancesByBiome = null;
                    if (cat != null && simpleCatCls.isInstance(cat)) {
                        amountMult = ((Number) catAmountMult.invoke(cat, totalWeight)).doubleValue();
                        distMult = catDistMult.getFloat(cat);
                        distCap = catDistCap.getFloat(cat);
                        chancesByBiome = catBiomeChancesMap.get(cat);
                        if (chancesByBiome == null) {
                            chancesByBiome = new double[this.biomeLen][];
                            for (Biome bb : allBiomes) {
                                int bbId = Biome.getIdForBiome(bb);
                                if (bbId >= 0 && bbId < this.biomeLen) {
                                    chancesByBiome[bbId] = (double[]) catSpawnChance.invoke(cat, bb, world.provider);
                                }
                            }
                            catBiomeChancesMap.put(cat, chancesByBiome);
                        }
                    }

                    List<NaturalEntry> entries = new ArrayList<>(rawItems.size());
                    double sumW = 0.0d;
                    for (Object simpleItem : rawItems) {
                        double w = ((Number) itemGetWeight.invoke(simpleItem)).doubleValue();
                        Pair<?, ?> pair = (Pair<?, ?>) itemGetItem.invoke(simpleItem);
                        Object rcStruct = pair.getLeft();
                        Object natGen = pair.getRight();
                        StructureSpec sSpec = getOrCreateStructSpec(rcStruct, structSpecMap, regInstance, regIdMethod, structSizeMethod, structRotatableMethod, structMirrorableMethod, structBlockingMethod);
                        if (sSpec == null) {
                            continue;
                        }
                        PlacerSpec pSpec = getOrCreatePlacerSpec(natPlacerField.get(natGen), placerSpecMap, pr);
                        double[] biomeWeights = genBiomeWeightsMap.get(natGen);
                        if (biomeWeights == null) {
                            biomeWeights = new double[this.biomeLen];
                            for (Biome bb : allBiomes) {
                                int bbId = Biome.getIdForBiome(bb);
                                if (bbId >= 0 && bbId < this.biomeLen) {
                                    biomeWeights[bbId] = ((Number) natWeightMethod.invoke(natGen, world.provider, bb)).doubleValue();
                                }
                            }
                            genBiomeWeightsMap.put(natGen, biomeWeights);
                        }
                        entries.add(new NaturalEntry(w, sSpec, pSpec, biomeWeights));
                        sumW += w;

                        if (!pSpec.definitelyUnderground) {
                            int half = (max(sSpec.sizeX, sSpec.sizeZ) >>> 1) + 1;
                            if (half > maxNatHalf) {
                                maxNatHalf = half;
                            }
                            anyNatural = true;
                        }
                    }
                    if (!entries.isEmpty()) {
                        //Match WeightedSelector.totalWeight(items) exact sum
                        buckets.add(new NaturalCategoryBucket(
                                chancesByBiome, amountMult, distMult, distCap,
                                sumW, entries.toArray(new NaturalEntry[0])));
                    }
                }
                if (!buckets.isEmpty()) {
                    this.naturalSelectors[biomeId] = new BiomeNaturalSelector(buckets.toArray(new NaturalCategoryBucket[0]));
                }
            }
        }
        this.hasAnyNatural = anyNatural;
        this.maxNaturalHalfExtent = min(maxNatHalf, MAX_NATURAL_HALF_CAP);

        //3. Snapshot VanillaDecorationGeneration (RCBiomeDecorator) per biome
        this.decorationInfos = new BiomeDecorationInfo[this.biomeLen];
        int maxDecHalf = 0;
        boolean anyDec = false;

        boolean anyBaseDecWeight = false;
        for (int t = 0; t < DEC_COUNT; t++) {
            if (this.baseDecorationWeights[t] > 0.0d) {
                anyBaseDecWeight = true;
                break;
            }
        }

        if (this.hasWater && dimEnabled && anyBaseDecWeight) {
            Class<?> decGenCls = Class.forName(CLS_VANILLA_DEC_GEN, false, cl);
            Method decSelectorsMethod = decGenCls.getMethod("selectors", regCls);
            Field decPlacerField = decGenCls.getField("placer");

            Class<?> selCls = Class.forName(CLS_STRUCTURE_SELECTOR, false, cl);
            Field selWeightedField = selCls.getDeclaredField("weightedStructureInfos");
            selWeightedField.setAccessible(true);
            Field selTotalsField = selCls.getDeclaredField("totalWeights");
            selTotalsField.setAccessible(true);

            Class<?> simpleItemCls = Class.forName(CLS_SIMPLE_ITEM, false, cl);
            Method itemGetWeight = simpleItemCls.getMethod("getWeight");
            Method itemGetItem = simpleItemCls.getMethod("getItem");

            Object cachedDecSelectors = decSelectorsMethod.invoke(null, regInstance);
            Method cachedSelGet = cachedDecSelectors.getClass().getMethod("get", Biome.class, WorldProvider.class);

            for (Biome b : allBiomes) {
                int biomeId = Biome.getIdForBiome(b);
                if (biomeId < 0 || biomeId >= this.biomeLen) {
                    continue;
                }
                if (b instanceof BiomeEnd || b instanceof BiomeHell) {
                    continue;
                }
                //RCBiomeDecorator.doDecorate explicitly skips Roofed Forest
                if (biomeId == this.idRoofedForest || biomeId == this.idMutatedRoofedForest) {
                    continue;
                }
                BiomeDecorator dec = b.decorator;
                if (dec == null) {
                    continue;
                }
                int treesPerChunk = dec.treesPerChunk;
                float extraTreeChance = dec.extraTreeChance;
                int bigMushrooms = dec.bigMushroomsPerChunk;
                int cacti = dec.cactiPerChunk;
                boolean isDesert = b instanceof BiomeDesert;
                int minTreeY = (biomeId == this.idMesaRock || biomeId == this.idMutatedMesaRock) ? 84 : 0;

                //BOP biomes set treesPerChunk = -999; check if any decoration type is even possible here
                boolean canTree = treesPerChunk >= 0 && this.baseDecorationWeights[DEC_TREE] > 0.0d;
                boolean canShroom = bigMushrooms > 0 && this.baseDecorationWeights[DEC_BIG_SHROOM] > 0.0d;
                boolean canCactus = cacti > 0 && this.baseDecorationWeights[DEC_CACTUS] > 0.0d;
                boolean canWell = isDesert && this.baseDecorationWeights[DEC_DESERT_WELL] > 0.0d;
                if (!canTree && !canShroom && !canCactus && !canWell) {
                    continue;
                }

                Object selector = cachedSelGet.invoke(cachedDecSelectors, b, world.provider);
                if (selector == null) {
                    continue;
                }
                Multimap<Object, Object> multimap = (Multimap<Object, Object>) selWeightedField.get(selector);
                if (multimap == null || multimap.isEmpty()) {
                    continue;
                }
                Object totalsObj = selTotalsField.get(selector);
                Method totalsGet = totalsObj.getClass().getMethod("get", Object.class);

                DecorationPool[] pools = new DecorationPool[DEC_COUNT];
                boolean biomeHasAny = false;

                for (int t = 0; t < DEC_COUNT; t++) {
                    if (decEnums[t] == null || this.baseDecorationWeights[t] <= 0.0d) {
                        continue;
                    }
                    if ((t == DEC_TREE && !canTree) || (t == DEC_BIG_SHROOM && !canShroom)
                            || (t == DEC_CACTUS && !canCactus) || (t == DEC_DESERT_WELL && !canWell)) {
                        continue;
                    }
                    double totalW = ((Number) totalsGet.invoke(totalsObj, decEnums[t])).doubleValue();
                    if (totalW <= 0.0d) {
                        continue;
                    }
                    Collection<Object> rawItems = multimap.get(decEnums[t]);
                    if (rawItems == null || rawItems.isEmpty()) {
                        continue;
                    }
                    List<DecorationEntry> entries = new ArrayList<>(rawItems.size());
                    double sumW = 0.0d;
                    for (Object simpleItem : rawItems) {
                        double w = ((Number) itemGetWeight.invoke(simpleItem)).doubleValue();
                        Pair<?, ?> pair = (Pair<?, ?>) itemGetItem.invoke(simpleItem);
                        Object rcStruct = pair.getLeft();
                        Object decGen = pair.getRight();
                        StructureSpec sSpec = getOrCreateStructSpec(rcStruct, structSpecMap, regInstance, regIdMethod, structSizeMethod, structRotatableMethod, structMirrorableMethod, structBlockingMethod);
                        if (sSpec == null) {
                            continue;
                        }
                        PlacerSpec pSpec = getOrCreatePlacerSpec(decPlacerField.get(decGen), placerSpecMap, pr);
                        if (pSpec.definitelyUnderground) {
                            continue;
                        }
                        entries.add(new DecorationEntry(w, sSpec, pSpec));
                        sumW += w;
                        int half = (max(sSpec.sizeX, sSpec.sizeZ) >>> 1) + 1;
                        if (half > maxDecHalf) {
                            maxDecHalf = half;
                        }
                    }
                    if (!entries.isEmpty() && sumW > 0.0d) {
                        pools[t] = new DecorationPool(totalW, sumW, entries.toArray(new DecorationEntry[0]));
                        biomeHasAny = true;
                        anyDec = true;
                    }
                }

                if (biomeHasAny) {
                    this.decorationInfos[biomeId] = new BiomeDecorationInfo(
                            treesPerChunk, extraTreeChance, bigMushrooms, cacti, isDesert, minTreeY, pools);
                }
            }
        }
        this.hasAnyDecoration = anyDec;
        this.maxDecHalfExtent = min(maxDecHalf, MAX_DEC_HALF_CAP);
    }

    /**
     * Reads the current live world spawn X (matching {@code World.getSpawnPoint()}), safe across new-world
     * initialization where {@code WorldServer.initialize()} sets the spawn after {@code WorldEvent.Load}.
     */
    public int getSpawnX() {
        if (this.worldInfo == null) {
            return this.fallbackSpawnX;
        }
        int x = this.worldInfo.getSpawnX();
        if (this.worldBorder != null) {
            if ((double) x < this.worldBorder.minX() || (double) x >= this.worldBorder.maxX()) {
                return MathHelper.floor(this.worldBorder.getCenterX());
            }
        }
        return x;
    }

    /**
     * Reads the current live world spawn Z (matching {@code World.getSpawnPoint()}).
     */
    public int getSpawnZ() {
        if (this.worldInfo == null) {
            return this.fallbackSpawnZ;
        }
        int z = this.worldInfo.getSpawnZ();
        if (this.worldBorder != null) {
            if ((double) z < this.worldBorder.minZ() || (double) z >= this.worldBorder.maxZ()) {
                return MathHelper.floor(this.worldBorder.getCenterZ());
            }
        }
        return z;
    }

    /**
     * Returns the fraction ({@code 0..1]) of vanilla trees or giant mushrooms that remain vanilla (unreplaced by
     * {@code RCBiomeDecorator}) in {@code vanillaBiomeId}, so vanilla/BOP rough trees thin proportionally instead
     * of doubling forest density when RC big trees are active.
     */
    public float decorationVanillaKeepFactor(int vanillaBiomeId, int decType) {
        if (!this.hasAnyDecoration || decType < 0 || decType >= DEC_COUNT
                || vanillaBiomeId < 0 || vanillaBiomeId >= this.decorationInfos.length) {
            return 1.0f;
        }
        BiomeDecorationInfo info = this.decorationInfos[vanillaBiomeId];
        if (info == null) {
            return 1.0f;
        }
        if (decType == DEC_TREE && (info.treesPerChunk < 0 || (info.treesPerChunk == 0 && info.extraTreeChance <= 0.0f))) {
            return 1.0f;
        }
        if (decType == DEC_BIG_SHROOM && info.bigMushroomsPerChunk <= 0) {
            return 1.0f;
        }
        DecorationPool pool = info.pools[decType];
        double baseW = this.baseDecorationWeights[decType];
        if (pool == null || baseW <= 0.0d || pool.selectorTotalWeight <= 0.0d) {
            return 1.0f;
        }
        double effWeight = pool.selectorTotalWeight * baseW;
        return (float) (1.0d / (effWeight + 1.0d));
    }

    /**
     * Returns the lazily-built, immutable, 3D-mipmapped voxel grid for {@code spec} in natural/static mode.
     */
    public RCStructureVoxelGrid1_12 getOrBuildGrid(@NonNull StructureSpec spec) {
        return this.getOrBuildGrid(spec, false);
    }

    /**
     * Returns the lazily-built, immutable, 3D-mipmapped voxel grid for {@code spec} in either natural/static
     * ({@code isDecoration == false}) or decoration ({@code isDecoration == true}) mode, or {@code null} if invalid.
     * Thread-safe and lock-free on the common cached path.
     */
    public RCStructureVoxelGrid1_12 getOrBuildGrid(@NonNull StructureSpec spec, boolean isDecoration) {
        RCStructureVoxelGrid1_12 grid = isDecoration ? spec.cachedGridDecoration : spec.cachedGridNatural;
        if (grid != null) {
            return grid;
        }
        if (isDecoration ? spec.failedGridDecoration : spec.failedGridNatural) {
            return null;
        }
        synchronized (this.gridBuildLock) {
            grid = isDecoration ? spec.cachedGridDecoration : spec.cachedGridNatural;
            if (grid != null) {
                return grid;
            }
            if (isDecoration ? spec.failedGridDecoration : spec.failedGridNatural) {
                return null;
            }
            try {
                grid = RCStructureVoxelGrid1_12.buildFromStructure(spec.rcStructure, this.registry, this.gridReflect, isDecoration);
                if (grid != null && grid.hasAnyEffect) {
                    if (isDecoration) {
                        spec.cachedGridDecoration = grid;
                    } else {
                        spec.cachedGridNatural = grid;
                    }
                    return grid;
                }
                if (isDecoration) {
                    spec.failedGridDecoration = true;
                } else {
                    spec.failedGridNatural = true;
                }
                return null;
            } catch (Throwable t) {
                FP2Core.fp2().log().warn("Failed to build Recurrent Complex rough voxel grid for '%s'", t, spec.id);
                if (isDecoration) {
                    spec.failedGridDecoration = true;
                } else {
                    spec.failedGridNatural = true;
                }
                return null;
            }
        }
    }

    RCRoughStructures1_12.ResolvedStructure[] getSharedNatural(int cx, int cz, long chunkKey, int spawnX, int spawnZ) {
        NatCacheEntry e = this.sharedNatCache.get((cx & SHARED_NAT_MASK) | ((cz & SHARED_NAT_MASK) << 7));
        if (e != null && e.chunkKey == chunkKey && e.spawnX == spawnX && e.spawnZ == spawnZ) {
            return e.structures;
        }
        return null;
    }

    void putSharedNatural(int cx, int cz, long chunkKey, int spawnX, int spawnZ, RCRoughStructures1_12.ResolvedStructure[] structures) {
        this.sharedNatCache.lazySet((cx & SHARED_NAT_MASK) | ((cz & SHARED_NAT_MASK) << 7), new NatCacheEntry(chunkKey, spawnX, spawnZ, structures));
    }

    RCRoughStructures1_12.ResolvedStructure[] getSharedDecoration(int cx, int cz, long chunkKey) {
        DecCacheEntry e = this.sharedDecCache.get((cx & SHARED_DEC_X_MASK) | ((cz & SHARED_DEC_Z_MASK) << 7));
        if (e != null && e.chunkKey == chunkKey) {
            return e.structures;
        }
        return null;
    }

    void putSharedDecoration(int cx, int cz, long chunkKey, RCRoughStructures1_12.ResolvedStructure[] structures) {
        this.sharedDecCache.lazySet((cx & SHARED_DEC_X_MASK) | ((cz & SHARED_DEC_Z_MASK) << 7), new DecCacheEntry(chunkKey, structures));
    }

    private static final class NatCacheEntry {
        final long chunkKey;
        final int spawnX;
        final int spawnZ;
        final RCRoughStructures1_12.ResolvedStructure[] structures;

        NatCacheEntry(long chunkKey, int spawnX, int spawnZ, RCRoughStructures1_12.ResolvedStructure[] structures) {
            this.chunkKey = chunkKey;
            this.spawnX = spawnX;
            this.spawnZ = spawnZ;
            this.structures = structures;
        }
    }

    private static final class DecCacheEntry {
        final long chunkKey;
        final RCRoughStructures1_12.ResolvedStructure[] structures;

        DecCacheEntry(long chunkKey, RCRoughStructures1_12.ResolvedStructure[] structures) {
            this.chunkKey = chunkKey;
            this.structures = structures;
        }
    }

    public int biomeTopState(int vanillaBiomeId) {
        return (vanillaBiomeId >= 0 && vanillaBiomeId < this.biomeTopState.length)
                ? this.biomeTopState[vanillaBiomeId] : this.defaultTopState;
    }

    public int biomeFillerState(int vanillaBiomeId) {
        return (vanillaBiomeId >= 0 && vanillaBiomeId < this.biomeFillerState.length)
                ? this.biomeFillerState[vanillaBiomeId] : this.defaultFillerState;
    }

    private static StructureSpec getOrCreateStructSpec(
            Object rcStruct,
            Map<Object, StructureSpec> cache,
            Object regInstance,
            Method regIdMethod,
            Method sizeMethod,
            Method rotMethod,
            Method mirrorMethod,
            Method blockMethod) throws Exception {
        if (rcStruct == null) {
            return null;
        }
        StructureSpec existing = cache.get(rcStruct);
        if (existing != null) {
            return existing;
        }
        int[] sz = (int[]) sizeMethod.invoke(rcStruct);
        if (sz == null || sz.length < 3 || sz[0] <= 0 || sz[1] <= 0 || sz[2] <= 0) {
            return null;
        }
        String id = (String) regIdMethod.invoke(regInstance, rcStruct);
        if (id == null) {
            id = "rc_struct_" + System.identityHashCode(rcStruct);
        }
        boolean rot = (Boolean) rotMethod.invoke(rcStruct);
        boolean mir = (Boolean) mirrorMethod.invoke(rcStruct);
        boolean blk = (Boolean) blockMethod.invoke(rcStruct);
        StructureSpec spec = new StructureSpec(id, rcStruct, sz[0], sz[1], sz[2], rot, mir, blk);
        cache.put(rcStruct, spec);
        return spec;
    }

    private static PlacerSpec getOrCreatePlacerSpec(
            Object selectivePlacer,
            Map<Object, PlacerSpec> cache,
            PlacerReflect pr) throws Exception {
        if (selectivePlacer == null) {
            return PlacerSpec.DEFAULT_SURFACE;
        }
        PlacerSpec existing = cache.get(selectivePlacer);
        if (existing != null) {
            return existing;
        }
        PlacerSpec spec = parseSelectivePlacer(selectivePlacer, pr);
        cache.put(selectivePlacer, spec);
        return spec;
    }

    @SuppressWarnings("unchecked")
    private static PlacerSpec parseSelectivePlacer(Object selectivePlacer, PlacerReflect pr) throws Exception {
        if (!pr.selectivePlacerClass.isInstance(selectivePlacer)) {
            return PlacerSpec.DEFAULT_SURFACE;
        }
        int baseline = pr.spBaseline.getInt(selectivePlacer);
        Object presettedPlacer = pr.spPlacer.get(selectivePlacer);
        Object genericPlacer = presettedPlacer != null ? pr.presettedGetContents.invoke(presettedPlacer) : null;
        if (genericPlacer == null || !pr.genericPlacerClass.isInstance(genericPlacer)) {
            return PlacerSpec.DEFAULT_SURFACE;
        }
        List<Object> factors = (List<Object>) pr.gpFactors.get(genericPlacer);
        if (factors == null || factors.isEmpty()) {
            return PlacerSpec.EMPTY_FAIL;
        }

        List<LimitFactorSpec> limitFactors = new ArrayList<>(factors.size());
        boolean rejectLiquid = false;
        boolean requireLiquid = false;
        boolean hasBedrockStart = false;
        boolean hasSurfaceOrSkyAnchor = false;
        boolean hasFloatingRange = false;

        for (int i = 0, n = factors.size(); i < n; i++) {
            Object factor = factors.get(i);
            if (factor == null) {
                continue;
            }
            float priority = pr.factorPriority.getFloat(factor);
            if (pr.factorLimitClass.isInstance(factor)) {
                List<Object> rawRays = (List<Object>) pr.flRays.get(factor);
                if (rawRays == null || rawRays.isEmpty()) {
                    continue;
                }
                List<RaySpec> raySpecs = new ArrayList<>(rawRays.size());
                boolean factorStartsBedrock = false;
                boolean factorUsesTerrain = false;
                boolean factorStartsWorldHeight = false;

                for (int r = 0, rn = rawRays.size(); r < rn; r++) {
                    Object ray = rawRays.get(r);
                    if (ray == null) {
                        continue;
                    }
                    Float weightObj = (Float) pr.rayWeight.get(ray);
                    float w = weightObj != null ? weightObj : Float.NaN;

                    if (pr.rayDynPosClass.isInstance(ray)) {
                        Enum<?> type = (Enum<?>) pr.rdpType.get(ray);
                        String name = type != null ? type.name() : "BEDROCK";
                        int dynKind;
                        if ("WORLD_HEIGHT".equals(name)) {
                            dynKind = RaySpec.DYN_WORLD_HEIGHT;
                            if (r == 0) {
                                factorStartsWorldHeight = true;
                            }
                        } else if ("SEALEVEL".equals(name)) {
                            dynKind = RaySpec.DYN_SEALEVEL;
                        } else {
                            dynKind = RaySpec.DYN_BEDROCK;
                            if (r == 0) {
                                factorStartsBedrock = true;
                            }
                        }
                        raySpecs.add(new RaySpec(RaySpec.KIND_DYNPOS, w, dynKind, false, 0.0f, 0));
                    } else if (pr.rayMoveClass.isInstance(ray)) {
                        int dist = pr.rmDistance.getInt(ray);
                        raySpecs.add(new RaySpec(RaySpec.KIND_MOVE, w, dist, false, 0.0f, 0));
                    } else if (pr.rayDynMoveClass.isInstance(ray)) {
                        boolean up = pr.rdmUp.getBoolean(ray);
                        raySpecs.add(new RaySpec(RaySpec.KIND_DYNMOVE_HEIGHT, w, 0, up, 0.0f, 0));
                    } else if (pr.rayAvgClass.isInstance(ray)) {
                        boolean up = pr.rAvgUp.getBoolean(ray);
                        Object destExprObj = pr.rAvgDest.get(ray);
                        String expr = destExprObj != null ? (String) pr.exprGetExpression.invoke(destExprObj) : "";
                        int matchMode = classifyDestMatchMode(expr);
                        factorUsesTerrain = true;
                        raySpecs.add(new RaySpec(RaySpec.KIND_AVERAGE, w, 0, up, 0.0f, matchMode));
                    } else if (pr.rayMatcherClass.isInstance(ray)) {
                        boolean up = pr.rMatUp.getBoolean(ray);
                        float ratio = pr.rMatRatio.getFloat(ray);
                        Object destExprObj = pr.rMatDest.get(ray);
                        String expr = destExprObj != null ? (String) pr.exprGetExpression.invoke(destExprObj) : "";
                        int matchMode = classifyDestMatchMode(expr);
                        factorUsesTerrain = true;
                        raySpecs.add(new RaySpec(RaySpec.KIND_MATCHER, w, 0, up, ratio, matchMode));
                    }
                }

                if (!raySpecs.isEmpty()) {
                    limitFactors.add(new LimitFactorSpec(priority, raySpecs.toArray(new RaySpec[0])));
                    if (factorUsesTerrain) {
                        hasSurfaceOrSkyAnchor = true;
                    } else if (factorStartsWorldHeight) {
                        hasSurfaceOrSkyAnchor = true;
                        hasFloatingRange = true;
                    } else if (factorStartsBedrock) {
                        hasBedrockStart = true;
                    }
                }
            } else if (pr.factorMatchClass.isInstance(factor)) {
                Object destExprObj = pr.fmDest.get(factor);
                String destExpr = destExprObj != null ? ((String) pr.exprGetExpression.invoke(destExprObj)).replace(" ", "") : "";
                float reqConf = pr.fmReqConf.getFloat(factor);
                if (reqConf > 0.05f) {
                    if (destExpr.contains("!is:liquid") || destExpr.contains("!is:water")) {
                        rejectLiquid = true;
                    } else if (destExpr.contains("is:liquid") || destExpr.contains("is:water")) {
                        requireLiquid = true;
                    }
                }
            }
        }

        //Any placer whose LimitFactors are anchored exclusively to BEDROCK (e.g. StoneMaze, UndergroundCrypt,
        //  BlazeSpawnerCrystal, ShrineSmallFire, nether_surface) is purely underground and skipped in rough LODs.
        boolean definitelyUnderground = hasBedrockStart && !hasSurfaceOrSkyAnchor;
        return new PlacerSpec(
                baseline,
                limitFactors.toArray(new LimitFactorSpec[0]),
                rejectLiquid,
                requireLiquid,
                definitelyUnderground,
                hasFloatingRange,
                false);
    }

    private static int classifyDestMatchMode(String rawExpr) {
        if (rawExpr == null) {
            return RaySpec.MATCH_SOLID_ONLY;
        }
        String s = rawExpr.replace(" ", "").toLowerCase(Locale.ROOT);
        boolean mentionsNegAir = s.contains("!is:air") || s.contains("!(is:air");
        boolean mentionsAir = s.contains("is:air") && !mentionsNegAir;
        boolean mentionsNegLiquid = s.contains("!is:liquid") || s.contains("!is:water");
        boolean mentionsLiquid = s.contains("is:liquid") || s.contains("is:water");
        boolean mentionsSolid = s.contains("blocks:movement") || mentionsNegAir;
        if (mentionsAir && !mentionsSolid && !mentionsLiquid) {
            return RaySpec.MATCH_AIR_ONLY;
        }
        if (mentionsLiquid && !mentionsNegLiquid) {
            return mentionsSolid ? RaySpec.MATCH_SOLID_OR_LIQUID : RaySpec.MATCH_LIQUID_ONLY;
        }
        if (mentionsNegLiquid) {
            return RaySpec.MATCH_DRY_SOLID;
        }
        return RaySpec.MATCH_SOLID_ONLY;
    }

    private static Object enumConstant(Class<?> enumCls, String name) {
        Object[] constants = enumCls.getEnumConstants();
        if (constants == null) {
            return null;
        }
        for (Object c : constants) {
            if (((Enum<?>) c).name().equals(name)) {
                return c;
            }
        }
        return null;
    }

    private static int resolveSurfaceState(FGameRegistry registry, IBlockState state, int fallback) {
        if (state == null) {
            return fallback;
        }
        if (state.getBlock() == Blocks.ICE) {
            state = Blocks.PACKED_ICE.getDefaultState();
        }
        int id = registry.state2id(state);
        return id > 0 ? id : fallback;
    }

    private static int resolveState(FGameRegistry registry, IBlockState state, int fallback) {
        if (state == null) {
            return fallback;
        }
        int id = registry.state2id(state);
        return id > 0 ? id : fallback;
    }

    // ==================== IMMUTABLE SNAPSHOT DATA CLASSES ====================

    public static final class StructureSpec {
        public final String id;
        final Object rcStructure;
        public final int sizeX;
        public final int sizeY;
        public final int sizeZ;
        public final int maxDim;
        public final boolean rotatable;
        public final boolean mirrorable;
        public final boolean blocking;
        volatile RCStructureVoxelGrid1_12 cachedGridNatural;
        volatile RCStructureVoxelGrid1_12 cachedGridDecoration;
        volatile boolean failedGridNatural;
        volatile boolean failedGridDecoration;

        StructureSpec(String id, Object rcStructure, int sizeX, int sizeY, int sizeZ, boolean rotatable, boolean mirrorable, boolean blocking) {
            this.id = id;
            this.rcStructure = rcStructure;
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.maxDim = max(sizeX, max(sizeY, sizeZ));
            this.rotatable = rotatable;
            this.mirrorable = mirrorable;
            this.blocking = blocking;
        }
    }

    public static final class StaticSpec {
        public final StructureSpec structure;
        public final PlacerSpec placer;
        public final boolean relativeToSpawn;
        public final int rawPosX;
        public final int rawPosZ;
        public final boolean hasPattern;
        public final int repeatX;
        public final int repeatZ;

        StaticSpec(StructureSpec structure, PlacerSpec placer, boolean relativeToSpawn, int rawPosX, int rawPosZ, boolean hasPattern, int repeatX, int repeatZ) {
            this.structure = structure;
            this.placer = placer;
            this.relativeToSpawn = relativeToSpawn;
            this.rawPosX = rawPosX;
            this.rawPosZ = rawPosZ;
            this.hasPattern = hasPattern;
            this.repeatX = repeatX;
            this.repeatZ = repeatZ;
        }

        public int anchorX(int spawnX) {
            return this.relativeToSpawn ? (spawnX + this.rawPosX) : this.rawPosX;
        }

        public int anchorZ(int spawnZ) {
            return this.relativeToSpawn ? (spawnZ + this.rawPosZ) : this.rawPosZ;
        }
    }

    public static final class BiomeNaturalSelector {
        public final NaturalCategoryBucket[] categories;
        public final boolean usesDistanceMultiplier;

        BiomeNaturalSelector(NaturalCategoryBucket[] categories) {
            this.categories = categories;
            boolean usesDist = false;
            for (int i = 0; i < categories.length; i++) {
                if (categories[i].spawnDistanceMultiplier != 0.0f) {
                    usesDist = true;
                    break;
                }
            }
            this.usesDistanceMultiplier = usesDist;
        }
    }

    public static final class NaturalCategoryBucket {
        public final double[][] spawnChancesByBiome;
        public final double amountMultiplier;
        public final float spawnDistanceMultiplier;
        public final float spawnDistanceMultiplierCap;
        public final double totalWeight;
        public final NaturalEntry[] items;

        NaturalCategoryBucket(
                double[][] spawnChancesByBiome,
                double amountMultiplier,
                float spawnDistanceMultiplier,
                float spawnDistanceMultiplierCap,
                double totalWeight,
                NaturalEntry[] items) {
            this.spawnChancesByBiome = spawnChancesByBiome;
            this.amountMultiplier = amountMultiplier;
            this.spawnDistanceMultiplier = spawnDistanceMultiplier;
            this.spawnDistanceMultiplierCap = spawnDistanceMultiplierCap;
            this.totalWeight = totalWeight;
            this.items = items;
        }

        public double distanceMultiplier(float distance) {
            return this.spawnDistanceMultiplier > 1.0f
                    ? (double) min(1.0f + distance * this.spawnDistanceMultiplier, max(this.spawnDistanceMultiplierCap, 1.0f))
                    : (double) max(1.0f + distance * this.spawnDistanceMultiplier, min(this.spawnDistanceMultiplierCap, 1.0f));
        }
    }

    public static final class NaturalEntry {
        public final double weight;
        public final StructureSpec structure;
        public final PlacerSpec placer;
        public final double[] biomeWeights;

        NaturalEntry(double weight, StructureSpec structure, PlacerSpec placer, double[] biomeWeights) {
            this.weight = weight;
            this.structure = structure;
            this.placer = placer;
            this.biomeWeights = biomeWeights;
        }

        public double weightForBiome(int vanillaBiomeId) {
            return (vanillaBiomeId >= 0 && vanillaBiomeId < this.biomeWeights.length)
                    ? this.biomeWeights[vanillaBiomeId] : 0.0d;
        }
    }

    public static final class BiomeDecorationInfo {
        public final int treesPerChunk;
        public final float extraTreeChance;
        public final int bigMushroomsPerChunk;
        public final int cactiPerChunk;
        public final boolean isDesert;
        public final int minTreeY;
        public final DecorationPool[] pools; //indexed by DEC_*

        BiomeDecorationInfo(int treesPerChunk, float extraTreeChance, int bigMushroomsPerChunk, int cactiPerChunk, boolean isDesert, int minTreeY, DecorationPool[] pools) {
            this.treesPerChunk = treesPerChunk;
            this.extraTreeChance = extraTreeChance;
            this.bigMushroomsPerChunk = bigMushroomsPerChunk;
            this.cactiPerChunk = cactiPerChunk;
            this.isDesert = isDesert;
            this.minTreeY = minTreeY;
            this.pools = pools;
        }
    }

    public static final class DecorationPool {
        public final double selectorTotalWeight;
        public final double itemsTotalWeight;
        public final DecorationEntry[] items;

        DecorationPool(double selectorTotalWeight, double itemsTotalWeight, DecorationEntry[] items) {
            this.selectorTotalWeight = selectorTotalWeight;
            this.itemsTotalWeight = itemsTotalWeight;
            this.items = items;
        }
    }

    public static final class DecorationEntry {
        public final double weight;
        public final StructureSpec structure;
        public final PlacerSpec placer;

        DecorationEntry(double weight, StructureSpec structure, PlacerSpec placer) {
            this.weight = weight;
            this.structure = structure;
            this.placer = placer;
        }
    }

    public static final class PlacerSpec {
        public static final PlacerSpec EMPTY_FAIL = new PlacerSpec(0, new LimitFactorSpec[0], false, false, false, false, true);
        public static final PlacerSpec DEFAULT_SURFACE = new PlacerSpec(
                0,
                new LimitFactorSpec[]{
                        new LimitFactorSpec(1.0f, new RaySpec[]{
                                new RaySpec(RaySpec.KIND_DYNPOS, Float.NaN, RaySpec.DYN_WORLD_HEIGHT, false, 0.0f, 0),
                                new RaySpec(RaySpec.KIND_AVERAGE, Float.NaN, 0, false, 0.0f, RaySpec.MATCH_SOLID_OR_LIQUID),
                                new RaySpec(RaySpec.KIND_MOVE, 1.0f, 0, false, 0.0f, 0)
                        })
                },
                true, false, false, false, false);

        public final int baseline;
        public final LimitFactorSpec[] limitFactors;
        public final boolean rejectLiquid;
        public final boolean requireLiquid;
        public final boolean definitelyUnderground;
        public final boolean isFloating;
        public final boolean alwaysFail;

        PlacerSpec(int baseline, LimitFactorSpec[] limitFactors, boolean rejectLiquid, boolean requireLiquid, boolean definitelyUnderground, boolean isFloating, boolean alwaysFail) {
            this.baseline = baseline;
            this.limitFactors = limitFactors;
            this.rejectLiquid = rejectLiquid;
            this.requireLiquid = requireLiquid;
            this.definitelyUnderground = definitelyUnderground;
            this.isFloating = isFloating;
            this.alwaysFail = alwaysFail;
        }
    }

    public static final class LimitFactorSpec {
        public final float priority;
        public final RaySpec[] rays;

        LimitFactorSpec(float priority, RaySpec[] rays) {
            this.priority = priority;
            this.rays = rays;
        }
    }

    public static final class RaySpec {
        public static final int KIND_DYNPOS = 0;
        public static final int KIND_MOVE = 1;
        public static final int KIND_DYNMOVE_HEIGHT = 2;
        public static final int KIND_AVERAGE = 3;
        public static final int KIND_MATCHER = 4;

        public static final int DYN_BEDROCK = 0;
        public static final int DYN_SEALEVEL = 1;
        public static final int DYN_WORLD_HEIGHT = 2;

        public static final int MATCH_SOLID_ONLY = 0;
        public static final int MATCH_SOLID_OR_LIQUID = 1;
        public static final int MATCH_DRY_SOLID = 2;
        public static final int MATCH_LIQUID_ONLY = 3;
        public static final int MATCH_AIR_ONLY = 4;

        public final int kind;
        public final float weight; //NaN if null
        public final int intArg;   //DYN_* or distance
        public final boolean up;
        public final float requiredRatio;
        public final int matchMode;

        RaySpec(int kind, float weight, int intArg, boolean up, float requiredRatio, int matchMode) {
            this.kind = kind;
            this.weight = weight;
            this.intArg = intArg;
            this.up = up;
            this.requiredRatio = requiredRatio;
            this.matchMode = matchMode;
        }
    }

    private static final class PlacerReflect {
        final Class<?> selectivePlacerClass;
        final Field spPlacer;
        final Field spBaseline;
        final Class<?> genericPlacerClass;
        final Field gpFactors;
        final Field factorPriority;
        final Class<?> factorLimitClass;
        final Field flRays;
        final Class<?> factorMatchClass;
        final Field fmDest;
        final Field fmReqConf;
        final Field rayWeight;
        final Class<?> rayDynPosClass;
        final Field rdpType;
        final Class<?> rayMoveClass;
        final Field rmDistance;
        final Class<?> rayDynMoveClass;
        final Field rdmUp;
        final Class<?> rayAvgClass;
        final Field rAvgDest;
        final Field rAvgUp;
        final Class<?> rayMatcherClass;
        final Field rMatDest;
        final Field rMatUp;
        final Field rMatRatio;
        final Method presettedGetContents;
        final Method exprGetExpression;

        PlacerReflect(ClassLoader cl, Method presettedGetContents, Method exprGetExpression) throws Exception {
            this.presettedGetContents = presettedGetContents;
            this.exprGetExpression = exprGetExpression;

            this.selectivePlacerClass = Class.forName(CLS_SELECTIVE_PLACER, false, cl);
            this.spPlacer = this.selectivePlacerClass.getField("placer");
            this.spBaseline = this.selectivePlacerClass.getField("baseline");

            this.genericPlacerClass = Class.forName(CLS_GENERIC_PLACER, false, cl);
            this.gpFactors = this.genericPlacerClass.getField("factors");

            Class<?> factorCls = Class.forName(CLS_FACTOR, false, cl);
            this.factorPriority = factorCls.getField("priority");

            this.factorLimitClass = Class.forName(CLS_FACTOR_LIMIT, false, cl);
            this.flRays = this.factorLimitClass.getField("rays");

            this.factorMatchClass = Class.forName(CLS_FACTOR_MATCH, false, cl);
            this.fmDest = this.factorMatchClass.getField("destMatcher");
            this.fmReqConf = this.factorMatchClass.getField("requiredConformity");

            Class<?> rayCls = Class.forName(CLS_RAY, false, cl);
            this.rayWeight = rayCls.getField("weight");

            this.rayDynPosClass = Class.forName(CLS_RAY_DYNPOS, false, cl);
            this.rdpType = this.rayDynPosClass.getField("type");

            this.rayMoveClass = Class.forName(CLS_RAY_MOVE, false, cl);
            this.rmDistance = this.rayMoveClass.getField("distance");

            this.rayDynMoveClass = Class.forName(CLS_RAY_DYNMOVE, false, cl);
            this.rdmUp = this.rayDynMoveClass.getField("up");

            this.rayAvgClass = Class.forName(CLS_RAY_AVG, false, cl);
            this.rAvgDest = this.rayAvgClass.getField("destMatcher");
            this.rAvgUp = this.rayAvgClass.getField("up");

            this.rayMatcherClass = Class.forName(CLS_RAY_MATCHER, false, cl);
            this.rMatDest = this.rayMatcherClass.getField("destMatcher");
            this.rMatUp = this.rayMatcherClass.getField("up");
            this.rMatRatio = this.rayMatcherClass.getField("requiredRatio");
        }
    }
}
