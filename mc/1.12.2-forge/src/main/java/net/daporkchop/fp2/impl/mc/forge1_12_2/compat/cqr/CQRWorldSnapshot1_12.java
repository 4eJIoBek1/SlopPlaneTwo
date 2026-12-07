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

import lombok.NonNull;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.core.FP2Core;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.world.biome.ATBiome1_12;
import net.minecraft.block.BlockStone;
import net.minecraft.block.BlockStoneSlab;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeHills;
import net.minecraft.world.biome.BiomeSavannaMutated;
import net.minecraft.world.border.WorldBorder;
import net.minecraft.world.storage.WorldInfo;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.lang.ref.SoftReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.Math.*;

/**
 * Immutable per-world snapshot of Chocolate Quest Repoured (CQR) dungeon configs, grids, Wall in the North
 * settings, precomputed biome compatibility tables, and shared template/castle voxel caches.
 * <p>
 * Extracted once at world init via reflection so FP2 worker threads never touch non-thread-safe Minecraft
 * {@code World} state, and FP2 has zero compile-time dependency on CQR.
 */
public final class CQRWorldSnapshot1_12 {
    public static final int KIND_OTHER = 0; //underground or unsupported visually; still kept in grid selection for exact RNG
    public static final int KIND_TEMPLATE_SURFACE = 1;
    public static final int KIND_RANDOMIZED_CASTLE = 2;
    public static final int KIND_VOLCANO = 3;
    public static final int KIND_LINEAR_STRONGHOLD = 4;
    public static final int KIND_GUARDED_CASTLE = 5;

    private static final String CLS_GRID_REGISTRY = "team.cqr.cqrepoured.world.structure.generation.grid.GridRegistry";
    private static final String CLS_DUNGEON_REGISTRY = "team.cqr.cqrepoured.world.structure.generation.DungeonRegistry";
    private static final String CLS_CQR_CONFIG = "team.cqr.cqrepoured.config.CQRConfig";
    private static final String CLS_DUNGEON_BASE = "team.cqr.cqrepoured.world.structure.generation.dungeons.DungeonBase";
    private static final String CLS_TEMPLATE_SURFACE = "team.cqr.cqrepoured.world.structure.generation.dungeons.DungeonTemplateSurface";
    private static final String CLS_RANDOMIZED_CASTLE = "team.cqr.cqrepoured.world.structure.generation.dungeons.DungeonRandomizedCastle";
    private static final String CLS_VOLCANO = "team.cqr.cqrepoured.world.structure.generation.dungeons.DungeonVolcano";
    private static final String CLS_STRONGHOLD_LINEAR = "team.cqr.cqrepoured.world.structure.generation.dungeons.DungeonStrongholdLinear";
    private static final String CLS_GUARDED_CASTLE = "team.cqr.cqrepoured.world.structure.generation.dungeons.DungeonGuardedCastle";
    private static final String CLS_CASTLE_ROOM_SELECTOR = "team.cqr.cqrepoured.world.structure.generation.generators.castleparts.CastleRoomSelector";
    private static final String CLS_BLOCK_STATE_GEN_ARRAY = "team.cqr.cqrepoured.util.BlockStateGenArray";
    private static final String CLS_PREPARABLE_BLOCK_INFO = "team.cqr.cqrepoured.world.structure.generation.generation.preparable.PreparableBlockInfo";

    private static volatile Boolean cqrPresent;

    //Header-only NBT size cache shared across worlds in the same JVM session
    private static final ConcurrentHashMap<File, int[]> NBT_SIZE_CACHE = new ConcurrentHashMap<>();

    public final FGameRegistry registry;
    public final long worldSeed;
    public final int dimensionId;
    public final int seaLevel;
    public final boolean canRespawnHere;
    private final WorldInfo worldInfo;
    private final WorldBorder worldBorder;

    public final boolean dungeonsEnabled;
    public final int dungeonSpawnDistance;
    public final int supportHillWallSize;
    public final boolean moreDungeonsBehindWall;
    public final double densityBehindWallFactor;
    public final boolean respectOtherStructures;

    //Wall in the North settings
    public final boolean wallConfigEnabled; //raw CQRConfig.wall.enabled (affects behind-wall density boost in all dims!)
    public final boolean wallExcludeInDim;  //wallConfigEnabled && dimensionId == 0 (DungeonGenUtils.isInWallRange)
    public final boolean wallActiveInDim;   //wallConfigEnabled && dimensionId == 0 && wallDistance > 0 (WorldWallGenerator)
    public final int wallDistance;          //positive chunk distance; wall is at chunkZ == -wallDistance
    public final int wallTopY;
    public final int wallTowerDistance;
    public final boolean wallObsidianCore;

    //Pre-resolved FP2 block state IDs for Wall in the North & fallbacks
    public final int stoneBrickState;
    public final int polishedAndesiteState;
    public final int doubleStoneSlabState;
    public final int obsidianState;
    public final int stoneState;
    public final int lavaState;
    public final int snowBlockState;

    //Default biome surface blocks (indexed by vanilla biome ID) for support platforms when supportBlock is null
    public final int[] biomeTopState;
    public final int[] biomeFillerState;
    public final int defaultTopState;
    public final int defaultFillerState;

    public final GridSpec[] grids;
    public final LockedPosSpec[] lockedPositions;
    public final boolean hasAnyGrid;
    public final boolean hasAnyLocked;

    //Shared thread-safe caches for parsed templates and generated randomized castles
    private final ConcurrentHashMap<File, SoftReference<CQRTemplateVoxelGrid1_12>> templateCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, SoftReference<CastleBuildResult>> castleCache = new ConcurrentHashMap<>();

    //Cached reflection handles for RandomizedCastle generation (null if unavailable)
    private final CastleReflect castleReflect;

    /**
     * Attempts to snapshot CQR configuration for {@code world}. Returns {@code null} if CQR is not installed
     * or has neither dungeons nor the Wall in the North active in this dimension.
     */
    public static CQRWorldSnapshot1_12 tryCreate(@NonNull FGameRegistry registry, @NonNull WorldServer world) {
        if (!isCQRPresent()) {
            return null;
        }
        try {
            CQRWorldSnapshot1_12 snap = new CQRWorldSnapshot1_12(registry, world);
            if (!snap.wallActiveInDim && !snap.hasAnyGrid && !snap.hasAnyLocked) {
                return null;
            }
            return snap;
        } catch (Throwable t) {
            FP2Core.fp2().log().warn("Failed to initialize Chocolate Quest Repoured rough structure snapshot for dim %d; skipping CQR rough structures", t, world.provider.getDimension());
            return null;
        }
    }

    public static boolean isCQRPresent() {
        Boolean present = cqrPresent;
        if (present != null) {
            return present;
        }
        boolean found;
        try {
            Class.forName(CLS_GRID_REGISTRY, false, CQRWorldSnapshot1_12.class.getClassLoader());
            found = true;
        } catch (Throwable ignored) {
            found = false;
        }
        cqrPresent = found;
        return found;
    }

    private CQRWorldSnapshot1_12(@NonNull FGameRegistry registry, @NonNull WorldServer world) throws Exception {
        this.registry = registry;
        this.worldSeed = world.getSeed();
        this.dimensionId = world.provider.getDimension();
        this.seaLevel = world.getSeaLevel();
        this.canRespawnHere = world.provider.canRespawnHere();
        this.worldInfo = world.getWorldInfo();
        this.worldBorder = world.getWorldBorder();

        //Read CQRConfig fields
        Class<?> cfgClass = Class.forName(CLS_CQR_CONFIG);
        Object cfgGeneral = cfgClass.getField("general").get(null);
        Object cfgWall = cfgClass.getField("wall").get(null);
        Object cfgAdv = cfgClass.getField("advanced").get(null);

        boolean dungeonsInFlat = cfgGeneral.getClass().getField("dungeonsInFlat").getBoolean(cfgGeneral);
        this.dungeonSpawnDistance = cfgGeneral.getClass().getField("dungeonSpawnDistance").getInt(cfgGeneral);
        this.supportHillWallSize = max(0, cfgGeneral.getClass().getField("supportHillWallSize").getInt(cfgGeneral));
        this.moreDungeonsBehindWall = cfgGeneral.getClass().getField("moreDungeonsBehindWall").getBoolean(cfgGeneral);
        double behindFactor = cfgGeneral.getClass().getField("densityBehindWallFactor").getDouble(cfgGeneral);
        this.densityBehindWallFactor = behindFactor > 0.01d ? behindFactor : 1.0d;
        this.respectOtherStructures = cfgAdv.getClass().getField("generationRespectOtherStructures").getBoolean(cfgAdv);

        this.wallConfigEnabled = cfgWall.getClass().getField("enabled").getBoolean(cfgWall);
        this.wallDistance = Math.abs(cfgWall.getClass().getField("distance").getInt(cfgWall));
        this.wallExcludeInDim = this.wallConfigEnabled && this.dimensionId == 0;
        this.wallActiveInDim = this.wallExcludeInDim && this.wallDistance > 0;
        this.wallTopY = cfgWall.getClass().getField("topY").getInt(cfgWall);
        this.wallTowerDistance = max(1, cfgWall.getClass().getField("towerDistance").getInt(cfgWall));
        this.wallObsidianCore = cfgWall.getClass().getField("obsidianCore").getBoolean(cfgWall);

        boolean mapFeatures = this.worldInfo.isMapFeaturesEnabled();
        boolean flatOk = this.worldInfo.getTerrainType() != WorldType.FLAT || dungeonsInFlat;
        this.dungeonsEnabled = mapFeatures && flatOk;

        //Resolve Wall & fallback block states
        this.stoneBrickState = resolveState(registry, Blocks.STONEBRICK.getDefaultState(), 0);
        this.polishedAndesiteState = resolveState(registry, Blocks.STONE.getDefaultState().withProperty(BlockStone.VARIANT, BlockStone.EnumType.ANDESITE_SMOOTH), this.stoneBrickState);
        this.doubleStoneSlabState = resolveState(registry, Blocks.DOUBLE_STONE_SLAB.getDefaultState()
                .withProperty(BlockStoneSlab.VARIANT, BlockStoneSlab.EnumType.STONE)
                .withProperty(BlockStoneSlab.SEAMLESS, Boolean.TRUE), this.stoneBrickState);
        this.obsidianState = resolveState(registry, Blocks.OBSIDIAN.getDefaultState(), this.stoneBrickState);
        this.stoneState = resolveState(registry, Blocks.STONE.getDefaultState(), 0);
        this.lavaState = resolveState(registry, Blocks.LAVA.getDefaultState(), this.stoneState);
        this.snowBlockState = resolveState(registry, Blocks.SNOW.getDefaultState(), this.stoneState);
        this.defaultTopState = resolveState(registry, Blocks.GRASS.getDefaultState(), this.stoneState);
        this.defaultFillerState = resolveState(registry, Blocks.DIRT.getDefaultState(), this.stoneState);

        //Snapshot biome surface blocks & determine max vanilla biome ID
        int maxVanillaBiomeId = max(Biome.getIdForBiome(Biomes.PLAINS), 0);
        List<Biome> allBiomes = new ArrayList<>(128);
        for (Biome b : Biome.REGISTRY) {
            if (b != null) {
                allBiomes.add(b);
                maxVanillaBiomeId = max(maxVanillaBiomeId, Biome.getIdForBiome(b));
            }
        }
        int biomeLen = maxVanillaBiomeId + 1;
        this.biomeTopState = new int[biomeLen];
        this.biomeFillerState = new int[biomeLen];
        for (int i = 0; i < biomeLen; i++) {
            this.biomeTopState[i] = this.defaultTopState;
            this.biomeFillerState[i] = this.defaultFillerState;
        }
        for (Biome b : allBiomes) {
            int id = Biome.getIdForBiome(b);
            if (id < 0 || id >= biomeLen) {
                continue;
            }
            if (b instanceof BiomeHills || b instanceof BiomeSavannaMutated) {
                this.biomeTopState[id] = this.defaultTopState;
                this.biomeFillerState[id] = this.defaultFillerState;
            } else {
                IBlockState top = readOptionalField(b, "usualTopBlock", IBlockState.class);
                if (top == null) {
                    top = ((ATBiome1_12) b).getTopBlock();
                }
                IBlockState filler = readOptionalField(b, "usualFillerBlock", IBlockState.class);
                if (filler == null) {
                    filler = ((ATBiome1_12) b).getFillerBlock();
                }
                this.biomeTopState[id] = resolveSurfaceState(registry, top, this.defaultTopState);
                this.biomeFillerState[id] = resolveSurfaceState(registry, filler, this.defaultFillerState);
            }
        }

        if (!this.dungeonsEnabled) {
            this.grids = new GridSpec[0];
            this.lockedPositions = new LockedPosSpec[0];
            this.hasAnyGrid = false;
            this.hasAnyLocked = false;
            this.castleReflect = null;
            return;
        }

        //Cache DungeonBase reflection accessors
        Class<?> dungeonBaseClass = Class.forName(CLS_DUNGEON_BASE);
        DungeonReflect dRef = new DungeonReflect(dungeonBaseClass);
        this.castleReflect = CastleReflect.tryCreate();

        //Snapshot all dungeons from DungeonRegistry into DungeonSpec map
        Class<?> dungeonRegClass = Class.forName(CLS_DUNGEON_REGISTRY);
        Object dungeonReg = dungeonRegClass.getMethod("getInstance").invoke(null);
        @SuppressWarnings("unchecked")
        Collection<Object> rawDungeons = (Collection<Object>) dungeonRegClass.getMethod("getDungeons").invoke(dungeonReg);

        Map<Object, DungeonSpec> dungeonSpecMap = new HashMap<>(rawDungeons.size() * 2);
        List<LockedPosSpec> lockedList = new ArrayList<>();

        for (Object rawDungeon : rawDungeons) {
            if (rawDungeon == null) {
                continue;
            }
            boolean enabled = (Boolean) dRef.isEnabled.invoke(rawDungeon);
            boolean missingMod = (Boolean) dRef.isModDependencyMissing.invoke(rawDungeon);
            boolean validDim = (Boolean) dRef.isValidDim.invoke(rawDungeon, this.dimensionId);
            if (!enabled || missingMod || !validDim) {
                continue;
            }
            DungeonSpec spec = buildDungeonSpec(rawDungeon, dRef, allBiomes, biomeLen, registry, this.supportHillWallSize, this.stoneState, this.lavaState);
            dungeonSpecMap.put(rawDungeon, spec);

            Object[] rawLocked = (Object[]) dRef.getLockedPositions.invoke(rawDungeon);
            if (rawLocked != null && rawLocked.length > 0) {
                for (Object lp : rawLocked) {
                    if (lp == null) {
                        continue;
                    }
                    int lx = (Integer) lp.getClass().getMethod("getX").invoke(lp);
                    int lz = (Integer) lp.getClass().getMethod("getZ").invoke(lp);
                    boolean rel = (Boolean) lp.getClass().getMethod("isSpawnPointRelative").invoke(lp);
                    lockedList.add(new LockedPosSpec(spec, lx, lz, rel));
                }
            }
        }

        //Snapshot grids from GridRegistry (already sorted by priority ascending)
        Class<?> gridRegClass = Class.forName(CLS_GRID_REGISTRY);
        Object gridReg = gridRegClass.getMethod("getInstance").invoke(null);
        @SuppressWarnings("unchecked")
        Collection<Object> rawGrids = (Collection<Object>) gridRegClass.getMethod("getGrids").invoke(gridReg);

        List<GridSpec> gridList = new ArrayList<>(rawGrids.size());
        for (Object rawGrid : rawGrids) {
            if (rawGrid == null) {
                continue;
            }
            Class<?> gc = rawGrid.getClass();
            String name = (String) gc.getMethod("getName").invoke(rawGrid);
            int distance = (Integer) gc.getMethod("getDistance").invoke(rawGrid);
            int spread = (Integer) gc.getMethod("getSpread").invoke(rawGrid);
            double rarityFactor = (Double) gc.getMethod("getRarityFactor").invoke(rawGrid);
            int checkRadius = (Integer) gc.getMethod("getCheckRadiusInChunks").invoke(rawGrid);
            int chance = (Integer) gc.getMethod("getChance").invoke(rawGrid);
            int priority = (Integer) gc.getMethod("getPriority").invoke(rawGrid);
            int offset = (Integer) gc.getMethod("getOffset").invoke(rawGrid);
            int id = (Integer) gc.getMethod("getId").invoke(rawGrid);
            int seed = (Integer) gc.getMethod("getSeed").invoke(rawGrid);
            @SuppressWarnings("unchecked")
            List<Object> gridRawDungeons = (List<Object>) gc.getMethod("getDungeons").invoke(rawGrid);

            if (distance <= 0 || chance <= 0 || gridRawDungeons == null || gridRawDungeons.isEmpty()) {
                continue;
            }

            List<DungeonSpec> specs = new ArrayList<>(gridRawDungeons.size());
            boolean anyRenderable = false;
            int maxRadius = 24;
            for (Object rd : gridRawDungeons) {
                DungeonSpec ds = dungeonSpecMap.get(rd);
                if (ds != null && ds.weight > 0 && ds.chance > 0) {
                    specs.add(ds);
                    if (ds.kind != KIND_OTHER) {
                        anyRenderable = true;
                        maxRadius = max(maxRadius, ds.maxRadius);
                    }
                }
            }
            if (!specs.isEmpty()) {
                gridList.add(new GridSpec(
                        name, distance, spread, rarityFactor, checkRadius, chance, priority, offset, id, seed,
                        specs.toArray(new DungeonSpec[0]), maxRadius, anyRenderable));
            }
        }

        this.grids = gridList.toArray(new GridSpec[0]);
        this.lockedPositions = lockedList.toArray(new LockedPosSpec[0]);
        boolean anyGridRenderable = false;
        for (GridSpec g : this.grids) {
            if (g.hasRenderableDungeons) {
                anyGridRenderable = true;
                break;
            }
        }
        this.hasAnyGrid = anyGridRenderable;
        this.hasAnyLocked = this.lockedPositions.length > 0;
    }

    /**
     * Reads current spawn X matching {@code DungeonGenUtils.getSpawnX(world)} (safe across new-world spawn init).
     */
    public int getSpawnX() {
        int x = this.worldInfo.getSpawnX();
        return (double) x >= this.worldBorder.minX() && (double) x < this.worldBorder.maxX()
                ? x : MathHelper.floor(this.worldBorder.getCenterX());
    }

    /**
     * Reads current spawn Z matching {@code DungeonGenUtils.getSpawnZ(world)}.
     */
    public int getSpawnZ() {
        int z = this.worldInfo.getSpawnZ();
        return (double) z >= this.worldBorder.minZ() && (double) z < this.worldBorder.maxZ()
                ? z : MathHelper.floor(this.worldBorder.getCenterZ());
    }

    public int biomeTopState(int vanillaBiomeId) {
        if (vanillaBiomeId >= 0 && vanillaBiomeId < this.biomeTopState.length) {
            return this.biomeTopState[vanillaBiomeId];
        }
        return this.defaultTopState;
    }

    public int biomeFillerState(int vanillaBiomeId) {
        if (vanillaBiomeId >= 0 && vanillaBiomeId < this.biomeFillerState.length) {
            return this.biomeFillerState[vanillaBiomeId];
        }
        return this.defaultFillerState;
    }

    /**
     * Returns the cached mipmapped voxel grid for a CQR {@code .nbt} file, loading it on demand.
     */
    public CQRTemplateVoxelGrid1_12 getOrLoadTemplate(@NonNull File file) {
        SoftReference<CQRTemplateVoxelGrid1_12> ref = this.templateCache.get(file);
        CQRTemplateVoxelGrid1_12 grid = ref != null ? ref.get() : null;
        if (grid != null) {
            return grid;
        }
        grid = CQRTemplateVoxelGrid1_12.loadFromNbtFile(file, this.registry);
        if (grid != null) {
            this.templateCache.put(file, new SoftReference<>(grid));
        }
        return grid;
    }

    /**
     * Generates (or fetches from shared soft cache) the exact structural voxel grid & support areas
     * of a CQR {@code RandomizedCastle} without touching {@code World} or spawning entities.
     */
    public CastleBuildResult getOrBuildRandomizedCastle(
            int chunkX, int chunkZ,
            @NonNull DungeonSpec spec,
            int anchorX, int anchorY, int anchorZ,
            @NonNull Random genRand) {
        if (this.castleReflect == null || spec.rawDungeonObj == null) {
            return null;
        }
        long key = (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
        SoftReference<CastleBuildResult> ref = this.castleCache.get(key);
        CastleBuildResult cached = ref != null ? ref.get() : null;
        if (cached != null && cached.anchorY == anchorY && cached.dungeonName.equals(spec.name)) {
            return cached;
        }

        CastleBuildResult built = this.castleReflect.build(spec, anchorX, anchorY, anchorZ, genRand, this.registry);
        if (built != null) {
            this.castleCache.put(key, new SoftReference<>(built));
        }
        return built;
    }

    private static DungeonSpec buildDungeonSpec(
            Object raw,
            DungeonReflect dRef,
            List<Biome> allBiomes,
            int biomeLen,
            FGameRegistry registry,
            int supportWallSize,
            int stoneState,
            int lavaState) throws Exception {
        String name = (String) dRef.getDungeonName.invoke(raw);
        int weight = (Integer) dRef.getWeight.invoke(raw);
        int chance = (Integer) dRef.getChance.invoke(raw);
        boolean behindWall = (Boolean) dRef.doesSpawnOnlyBehindWall.invoke(raw);
        boolean treatWaterAsAir = (Boolean) dRef.treatWaterAsAir.invoke(raw);
        int underGroundOffset = (Integer) dRef.getUnderGroundOffset.invoke(raw);
        boolean fixedY = dRef.fixedYField.getBoolean(raw);
        int yOffsetMin = (Integer) dRef.getYOffsetMin.invoke(raw);
        int yOffsetMax = (Integer) dRef.getYOffsetMax.invoke(raw);
        boolean buildPlatform = (Boolean) dRef.doBuildSupportPlatform.invoke(raw);
        IBlockState rawSup = (IBlockState) dRef.getSupportBlock.invoke(raw);
        IBlockState rawSupTop = (IBlockState) dRef.getSupportTopBlock.invoke(raw);
        int supportBlockId = rawSup != null ? resolveState(registry, rawSup, 0) : 0;
        int supportTopBlockId = rawSupTop != null ? resolveState(registry, rawSupTop, 0) : 0;
        boolean useCover = (Boolean) dRef.isCoverBlockEnabled.invoke(raw);
        IBlockState rawCover = useCover ? (IBlockState) dRef.getCoverBlock.invoke(raw) : null;
        int coverBlockId = 0;
        if (useCover && rawCover != null) {
            if (rawCover.getBlock() == Blocks.SNOW_LAYER) {
                coverBlockId = resolveState(registry, Blocks.SNOW.getDefaultState(), 0);
            } else {
                IBlockState norm = CQRTemplateVoxelGrid1_12.normalizeStructuralState(rawCover);
                coverBlockId = norm != null ? resolveState(registry, norm, 0) : 0;
            }
        }

        //Precompute biome validity table
        boolean[] validBiomes = new boolean[biomeLen];
        for (Biome b : allBiomes) {
            int id = Biome.getIdForBiome(b);
            if (id >= 0 && id < biomeLen && (Boolean) dRef.isValidBiome.invoke(raw, b)) {
                validBiomes[id] = true;
            }
        }

        //Parse preventing vanilla structures bitmask
        String[] prevStructs = (String[]) dRef.structuresPreventingField.get(raw);
        int structCheckRadius = dRef.structureCheckRadiusField.getInt(raw);
        int structMask = 0;
        if (prevStructs != null) {
            for (String s : prevStructs) {
                if ("Village".equals(s)) {
                    structMask |= CQRTerrainAccess1_12.STRUCT_VILLAGE;
                } else if ("Temple".equals(s)) {
                    structMask |= CQRTerrainAccess1_12.STRUCT_TEMPLE;
                } else if ("Monument".equals(s)) {
                    structMask |= CQRTerrainAccess1_12.STRUCT_MONUMENT;
                } else if ("Mansion".equals(s)) {
                    structMask |= CQRTerrainAccess1_12.STRUCT_MANSION;
                } else if ("Mineshaft".equals(s)) {
                    structMask |= CQRTerrainAccess1_12.STRUCT_MINESHAFT;
                }
            }
        }

        //Structures with spawnLimit >= 0 (e.g. TheFinalPlace with spawnLimit=1) depend on live chunk generation order;
        //keep them in grid selection as KIND_OTHER for exact RNG weights, but do not render them in stateless rough tiles.
        int spawnLimit = (Integer) dRef.getSpawnLimit.invoke(raw);
        if (spawnLimit >= 0) {
            return new DungeonSpec(
                    name, KIND_OTHER, raw, weight, chance, validBiomes, behindWall,
                    structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                    false, supportBlockId, supportTopBlockId, false, 0,
                    16, null, false, null, null, null);
        }

        String clsName = raw.getClass().getName();
        if (CLS_TEMPLATE_SURFACE.equals(clsName)) {
            File folder = (File) raw.getClass().getMethod("getStructureFolderPath").invoke(raw);
            boolean rotate = (Boolean) raw.getClass().getMethod("rotateDungeon").invoke(raw);
            File[] files = listNbtFiles(folder);
            int maxR = scanMaxRadius(files, 32) + (buildPlatform ? supportWallSize : 0);
            return new DungeonSpec(
                    name, KIND_TEMPLATE_SURFACE, raw, weight, chance, validBiomes, behindWall,
                    structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                    buildPlatform, supportBlockId, supportTopBlockId, useCover && coverBlockId > 0, coverBlockId,
                    maxR, files, rotate, null, null, null);
        }

        if (CLS_RANDOMIZED_CASTLE.equals(clsName)) {
            int maxSize = (Integer) raw.getClass().getMethod("getMaxSize").invoke(raw);
            //RoomGrid spans up to maxSize + gridSize cells and can be offset from anchor when only part of the grid is filled
            int maxR = maxSize + 16 + (buildPlatform ? supportWallSize : 0);
            return new DungeonSpec(
                    name, KIND_RANDOMIZED_CASTLE, raw, weight, chance, validBiomes, behindWall,
                    structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                    buildPlatform, supportBlockId, supportTopBlockId, useCover && coverBlockId > 0, coverBlockId,
                    maxR, null, false, null, null, null);
        }

        if (CLS_VOLCANO.equals(clsName)) {
            VolcanoParams vp = extractVolcanoParams(raw, registry, stoneState, lavaState);
            int maxR = vp.maxOuterRadius + (buildPlatform ? supportWallSize : 0) + 4;
            return new DungeonSpec(
                    name, KIND_VOLCANO, raw, weight, chance, validBiomes, behindWall,
                    structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                    buildPlatform, supportBlockId, supportTopBlockId, useCover && coverBlockId > 0, coverBlockId,
                    maxR, null, false, vp, null, null);
        }

        if (CLS_STRONGHOLD_LINEAR.equals(clsName)) {
            StrongholdParams sp = extractStrongholdParams(raw);
            int maxR = scanMaxRadius(sp.entranceFiles, 20) + 4 + (buildPlatform ? supportWallSize : 0);
            return new DungeonSpec(
                    name, KIND_LINEAR_STRONGHOLD, raw, weight, chance, validBiomes, behindWall,
                    structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                    buildPlatform, supportBlockId, supportTopBlockId, useCover && coverBlockId > 0, coverBlockId,
                    maxR, null, false, null, sp, null);
        }

        if (CLS_GUARDED_CASTLE.equals(clsName)) {
            GuardedParams gp = extractGuardedParams(raw);
            int maxR = gp.maxDistance + scanMaxRadius(gp.structureFiles, 20) + (buildPlatform ? supportWallSize : 0);
            return new DungeonSpec(
                    name, KIND_GUARDED_CASTLE, raw, weight, chance, validBiomes, behindWall,
                    structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                    buildPlatform, supportBlockId, supportTopBlockId, useCover && coverBlockId > 0, coverBlockId,
                    maxR, null, gp.rotate, null, null, gp);
        }

        //Underground or unsupported types (e.g. VegetatedCave at Y=35) — kept in grid tables for exact selection RNG
        return new DungeonSpec(
                name, KIND_OTHER, raw, weight, chance, validBiomes, behindWall,
                structMask, structCheckRadius, treatWaterAsAir, underGroundOffset, fixedY, yOffsetMin, yOffsetMax,
                buildPlatform, supportBlockId, supportTopBlockId, false, 0,
                16, null, false, null, null, null);
    }

    private static VolcanoParams extractVolcanoParams(Object raw, FGameRegistry registry, int stoneState, int lavaState) throws Exception {
        Class<?> c = raw.getClass();
        int minH = (Integer) c.getMethod("getMinHeight").invoke(raw);
        int maxH = (Integer) c.getMethod("getMaxHeight").invoke(raw);
        int innerR = (Integer) c.getMethod("getInnerRadius").invoke(raw);
        double steep = (Double) c.getMethod("getSteepness").invoke(raw);
        if (steep <= 1e-9d) {
            steep = 1.25e-5d;
        }
        IBlockState lavaBs = (IBlockState) c.getMethod("getLavaBlock").invoke(raw);
        int lavaId = resolveState(registry, lavaBs != null && lavaBs.getMaterial().isLiquid() ? Blocks.LAVA.getDefaultState() : lavaBs, lavaState);
        int lavaWeight = max(0, (Integer) c.getMethod("getLavaWeight").invoke(raw));

        //Read CQRWeightedRandom<IBlockState> volcanoBlocks
        Object wr = c.getMethod("getVolcanoBlocks").invoke(raw);
        List<Integer> blockIds = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        int totalWeight = 0;
        if (wr != null) {
            Field itemsField = wr.getClass().getDeclaredField("items");
            itemsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> items = (List<Object>) itemsField.get(wr);
            Field objField = null;
            Field wField = null;
            for (Object item : items) {
                if (objField == null) {
                    objField = item.getClass().getDeclaredField("object");
                    objField.setAccessible(true);
                    wField = item.getClass().getDeclaredField("weight");
                    wField.setAccessible(true);
                }
                IBlockState bs = (IBlockState) objField.get(item);
                int w = wField.getInt(item);
                if (w > 0 && bs != null) {
                    int id = resolveState(registry, bs, stoneState);
                    blockIds.add(id);
                    weights.add(w);
                    totalWeight += w;
                }
            }
        }
        if (blockIds.isEmpty()) {
            blockIds.add(stoneState);
            weights.add(1);
            totalWeight = 1;
        }

        int[] idsArr = new int[blockIds.size()];
        int[] wArr = new int[weights.size()];
        for (int i = 0; i < idsArr.length; i++) {
            idsArr[i] = blockIds.get(i);
            wArr[i] = weights.get(i);
        }

        double d = Math.cbrt((maxH + 80.0d) / steep);
        int baseR = innerR * 2 + (int) (d - Math.cbrt(60.0d / steep));
        int maxOuterR = baseR + 2; //at iY = -30 -> baseR + (-20 - (-30))/5 = baseR + 2
        return new VolcanoParams(minH, maxH, innerR, steep, idsArr, wArr, totalWeight, lavaId, lavaWeight, maxOuterR);
    }

    private static StrongholdParams extractStrongholdParams(Object raw) throws Exception {
        Class<?> c = raw.getClass();
        int minFloors = (Integer) c.getMethod("getMinFloors").invoke(raw);
        int maxFloors = (Integer) c.getMethod("getMaxFloors").invoke(raw);
        int roomSizeY = (Integer) c.getMethod("getRoomSizeY").invoke(raw);
        boolean useStairSegments = (Boolean) c.getMethod("useStairSegments").invoke(raw);
        int minFloorSize = readDeclaredInt(c, raw, "minFloorSize", 3);
        int maxFloorSize = readDeclaredInt(c, raw, "maxFloorSize", 5);
        File entDir = readDeclaredField(c, raw, "entranceBuildingFolder", File.class);
        File stairDir = readDeclaredField(c, raw, "entranceStairFolder", File.class);
        File segDir = readDeclaredField(c, raw, "entranceStairSegmentFolder", File.class);

        File[] entFiles = listNbtFiles(entDir);
        File[] stairFiles = listNbtFiles(stairDir);
        File[] segFiles = listNbtFiles(segDir);

        int[] stairHeights = new int[stairFiles.length];
        for (int i = 0; i < stairFiles.length; i++) {
            int[] sz = getCachedNbtSize(stairFiles[i]);
            stairHeights[i] = sz != null ? sz[1] : 14;
        }
        int[] segHeights = new int[segFiles.length];
        for (int i = 0; i < segFiles.length; i++) {
            int[] sz = getCachedNbtSize(segFiles[i]);
            segHeights[i] = sz != null ? max(1, sz[1]) : 4;
        }
        return new StrongholdParams(minFloors, maxFloors, minFloorSize, maxFloorSize, roomSizeY, useStairSegments, entFiles, stairFiles, stairHeights, segFiles, segHeights);
    }

    private static GuardedParams extractGuardedParams(Object raw) throws Exception {
        Class<?> c = raw.getClass();
        File centerDir = (File) c.getMethod("getCenterStructureFolder").invoke(raw);
        File structDir = (File) c.getMethod("getStructureFolder").invoke(raw);
        int minB = (Integer) c.getMethod("getMinBuildings").invoke(raw);
        int maxB = (Integer) c.getMethod("getMaxBuilding").invoke(raw);
        int minD = (Integer) c.getMethod("getMinDistance").invoke(raw);
        int maxD = (Integer) c.getMethod("getMaxDistance").invoke(raw);
        boolean rotate = (Boolean) c.getMethod("rotateDungeon").invoke(raw);
        return new GuardedParams(listNbtFiles(centerDir), listNbtFiles(structDir), minB, maxB, minD, maxD, rotate);
    }

    private static File[] listNbtFiles(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return new File[0];
        }
        Collection<File> files = FileUtils.listFiles(dir, new String[]{"nbt"}, true);
        return files.toArray(new File[0]);
    }

    private static int[] getCachedNbtSize(File file) {
        int[] cached = NBT_SIZE_CACHE.get(file);
        if (cached != null) {
            return cached;
        }
        int[] sz = CQRTemplateVoxelGrid1_12.readNbtSize(file);
        if (sz != null) {
            NBT_SIZE_CACHE.put(file, sz);
        }
        return sz;
    }

    private static int scanMaxRadius(File[] files, int fallback) {
        if (files == null || files.length == 0) {
            return fallback;
        }
        int maxR = 8;
        for (File f : files) {
            int[] sz = getCachedNbtSize(f);
            if (sz != null) {
                int r = (max(sz[0], sz[2]) + 1) / 2 + 2;
                if (r > maxR) {
                    maxR = r;
                }
            }
        }
        return maxR;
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

    private static <T> T readOptionalField(Object target, String fieldName, Class<T> type) {
        try {
            Field f = target.getClass().getField(fieldName);
            Object v = f.get(target);
            return type.isInstance(v) ? type.cast(v) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static <T> T readDeclaredField(Class<?> cls, Object target, String fieldName, Class<T> type) {
        try {
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object v = f.get(target);
            return type.isInstance(v) ? type.cast(v) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readDeclaredInt(Class<?> cls, Object target, String fieldName, int fallback) {
        try {
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getInt(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // ==================== DATA CLASSES ====================

    public static final class GridSpec {
        public final String name;
        public final int distance;
        public final int spread;
        public final double rarityFactor;
        public final int checkRadiusInChunks;
        public final int chance;
        public final int priority;
        public final int offset;
        public final int id;
        public final int seed;
        public final DungeonSpec[] dungeons;
        public final int maxRadius;
        public final boolean hasRenderableDungeons;

        GridSpec(
                String name, int distance, int spread, double rarityFactor, int checkRadiusInChunks,
                int chance, int priority, int offset, int id, int seed,
                DungeonSpec[] dungeons, int maxRadius, boolean hasRenderableDungeons) {
            this.name = name;
            this.distance = distance;
            this.spread = spread;
            this.rarityFactor = rarityFactor;
            this.checkRadiusInChunks = checkRadiusInChunks;
            this.chance = chance;
            this.priority = priority;
            this.offset = offset;
            this.id = id;
            this.seed = seed;
            this.dungeons = dungeons;
            this.maxRadius = maxRadius;
            this.hasRenderableDungeons = hasRenderableDungeons;
        }
    }

    public static final class DungeonSpec {
        public final String name;
        public final int kind;
        public final Object rawDungeonObj;
        public final int weight;
        public final int chance;
        public final boolean[] validBiomes;
        public final boolean spawnOnlyBehindWall;
        public final int preventingStructuresMask;
        public final int structureCheckRadius;
        public final boolean treatWaterAsAir;
        public final int underGroundOffset;
        public final boolean fixedY;
        public final int yOffsetMin;
        public final int yOffsetMax;
        public final boolean buildSupportPlatform;
        public final int supportBlockId;
        public final int supportTopBlockId;
        public final boolean useCoverBlock;
        public final int coverBlockId;
        public final int maxRadius;
        public final File[] nbtFiles;
        public final boolean rotateDungeon;
        public final VolcanoParams volcano;
        public final StrongholdParams stronghold;
        public final GuardedParams guarded;

        DungeonSpec(
                String name, int kind, Object rawDungeonObj, int weight, int chance,
                boolean[] validBiomes, boolean spawnOnlyBehindWall,
                int preventingStructuresMask, int structureCheckRadius,
                boolean treatWaterAsAir, int underGroundOffset, boolean fixedY, int yOffsetMin, int yOffsetMax,
                boolean buildSupportPlatform, int supportBlockId, int supportTopBlockId,
                boolean useCoverBlock, int coverBlockId,
                int maxRadius, File[] nbtFiles, boolean rotateDungeon,
                VolcanoParams volcano, StrongholdParams stronghold, GuardedParams guarded) {
            this.name = name;
            this.kind = kind;
            this.rawDungeonObj = rawDungeonObj;
            this.weight = weight;
            this.chance = chance;
            this.validBiomes = validBiomes;
            this.spawnOnlyBehindWall = spawnOnlyBehindWall;
            this.preventingStructuresMask = preventingStructuresMask;
            this.structureCheckRadius = structureCheckRadius;
            this.treatWaterAsAir = treatWaterAsAir;
            this.underGroundOffset = underGroundOffset;
            this.fixedY = fixedY;
            this.yOffsetMin = yOffsetMin;
            this.yOffsetMax = yOffsetMax;
            this.buildSupportPlatform = buildSupportPlatform;
            this.supportBlockId = supportBlockId;
            this.supportTopBlockId = supportTopBlockId;
            this.useCoverBlock = useCoverBlock;
            this.coverBlockId = coverBlockId;
            this.maxRadius = maxRadius;
            this.nbtFiles = nbtFiles;
            this.rotateDungeon = rotateDungeon;
            this.volcano = volcano;
            this.stronghold = stronghold;
            this.guarded = guarded;
        }

        public boolean isValidBiome(int vanillaBiomeId) {
            return vanillaBiomeId >= 0 && vanillaBiomeId < this.validBiomes.length && this.validBiomes[vanillaBiomeId];
        }
    }

    public static final class LockedPosSpec {
        public final DungeonSpec dungeon;
        public final int x;
        public final int z;
        public final boolean spawnPointRelative;

        LockedPosSpec(DungeonSpec dungeon, int x, int z, boolean spawnPointRelative) {
            this.dungeon = dungeon;
            this.x = x;
            this.z = z;
            this.spawnPointRelative = spawnPointRelative;
        }

        public int worldX(int spawnX) {
            return this.spawnPointRelative ? this.x + spawnX : this.x;
        }

        public int worldZ(int spawnZ) {
            return this.spawnPointRelative ? this.z + spawnZ : this.z;
        }
    }

    public static final class VolcanoParams {
        public final int minHeight;
        public final int maxHeight;
        public final int innerRadius;
        public final double steepness;
        public final int[] blockIds;
        public final int[] blockWeights;
        public final int totalBlockWeight;
        public final int lavaBlockId;
        public final int lavaWeight;
        public final int maxOuterRadius;

        VolcanoParams(int minHeight, int maxHeight, int innerRadius, double steepness,
                      int[] blockIds, int[] blockWeights, int totalBlockWeight,
                      int lavaBlockId, int lavaWeight, int maxOuterRadius) {
            this.minHeight = minHeight;
            this.maxHeight = maxHeight;
            this.innerRadius = innerRadius;
            this.steepness = steepness;
            this.blockIds = blockIds;
            this.blockWeights = blockWeights;
            this.totalBlockWeight = totalBlockWeight;
            this.lavaBlockId = lavaBlockId;
            this.lavaWeight = lavaWeight;
            this.maxOuterRadius = maxOuterRadius;
        }
    }

    public static final class StrongholdParams {
        public final int minFloors;
        public final int maxFloors;
        public final int minFloorSize;
        public final int maxFloorSize;
        public final int roomSizeY;
        public final boolean useStairSegments;
        public final File[] entranceFiles;
        public final File[] stairRoomFiles;
        public final int[] stairRoomHeights;
        public final File[] stairSegFiles;
        public final int[] stairSegHeights;

        StrongholdParams(int minFloors, int maxFloors, int minFloorSize, int maxFloorSize,
                         int roomSizeY, boolean useStairSegments,
                         File[] entranceFiles, File[] stairRoomFiles, int[] stairRoomHeights,
                         File[] stairSegFiles, int[] stairSegHeights) {
            this.minFloors = minFloors;
            this.maxFloors = maxFloors;
            this.minFloorSize = minFloorSize;
            this.maxFloorSize = maxFloorSize;
            this.roomSizeY = roomSizeY;
            this.useStairSegments = useStairSegments;
            this.entranceFiles = entranceFiles;
            this.stairRoomFiles = stairRoomFiles;
            this.stairRoomHeights = stairRoomHeights;
            this.stairSegFiles = stairSegFiles;
            this.stairSegHeights = stairSegHeights;
        }
    }

    public static final class GuardedParams {
        public final File[] centerFiles;
        public final File[] structureFiles;
        public final int minBuildings;
        public final int maxBuildings;
        public final int minDistance;
        public final int maxDistance;
        public final boolean rotate;

        GuardedParams(File[] centerFiles, File[] structureFiles, int minBuildings, int maxBuildings, int minDistance, int maxDistance, boolean rotate) {
            this.centerFiles = centerFiles;
            this.structureFiles = structureFiles;
            this.minBuildings = minBuildings;
            this.maxBuildings = maxBuildings;
            this.minDistance = minDistance;
            this.maxDistance = maxDistance;
            this.rotate = rotate;
        }
    }

    public static final class SupportRect {
        public final int minX;
        public final int minZ;
        public final int maxX;
        public final int maxZ;
        public final int topY;

        public SupportRect(int minX, int minZ, int maxX, int maxZ, int topY) {
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxZ = maxZ;
            this.topY = topY;
        }
    }

    public static final class CastleBuildResult {
        public final String dungeonName;
        public final int anchorY;
        public final CQRTemplateVoxelGrid1_12 grid;
        public final int originX;
        public final int originY;
        public final int originZ;
        public final SupportRect[] supportRects;

        CastleBuildResult(String dungeonName, int anchorY, CQRTemplateVoxelGrid1_12 grid,
                          int originX, int originY, int originZ, SupportRect[] supportRects) {
            this.dungeonName = dungeonName;
            this.anchorY = anchorY;
            this.grid = grid;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.supportRects = supportRects;
        }
    }

    // ==================== REFLECTION HELPERS ====================

    private static final class DungeonReflect {
        final Method getDungeonName;
        final Method isEnabled;
        final Method isModDependencyMissing;
        final Method isValidDim;
        final Method getWeight;
        final Method getChance;
        final Method getSpawnLimit;
        final Method isValidBiome;
        final Method doesSpawnOnlyBehindWall;
        final Method getLockedPositions;
        final Method treatWaterAsAir;
        final Method getUnderGroundOffset;
        final Method getYOffsetMin;
        final Method getYOffsetMax;
        final Method doBuildSupportPlatform;
        final Method getSupportBlock;
        final Method getSupportTopBlock;
        final Method isCoverBlockEnabled;
        final Method getCoverBlock;
        final Field fixedYField;
        final Field structuresPreventingField;
        final Field structureCheckRadiusField;

        DungeonReflect(Class<?> cls) throws Exception {
            this.getDungeonName = cls.getMethod("getDungeonName");
            this.isEnabled = cls.getMethod("isEnabled");
            this.isModDependencyMissing = cls.getMethod("isModDependencyMissing");
            this.isValidDim = cls.getMethod("isValidDim", int.class);
            this.getWeight = cls.getMethod("getWeight");
            this.getChance = cls.getMethod("getChance");
            this.getSpawnLimit = cls.getMethod("getSpawnLimit");
            this.isValidBiome = cls.getMethod("isValidBiome", Biome.class);
            this.doesSpawnOnlyBehindWall = cls.getMethod("doesSpawnOnlyBehindWall");
            this.getLockedPositions = cls.getMethod("getLockedPositions");
            this.treatWaterAsAir = cls.getMethod("treatWaterAsAir");
            this.getUnderGroundOffset = cls.getMethod("getUnderGroundOffset");
            this.getYOffsetMin = cls.getMethod("getYOffsetMin");
            this.getYOffsetMax = cls.getMethod("getYOffsetMax");
            this.doBuildSupportPlatform = cls.getMethod("doBuildSupportPlatform");
            this.getSupportBlock = cls.getMethod("getSupportBlock");
            this.getSupportTopBlock = cls.getMethod("getSupportTopBlock");
            this.isCoverBlockEnabled = cls.getMethod("isCoverBlockEnabled");
            this.getCoverBlock = cls.getMethod("getCoverBlock");
            this.fixedYField = cls.getDeclaredField("fixedY");
            this.fixedYField.setAccessible(true);
            this.structuresPreventingField = cls.getDeclaredField("structuresPreventingGeneration");
            this.structuresPreventingField.setAccessible(true);
            this.structureCheckRadiusField = cls.getDeclaredField("structureCheckRadius");
            this.structureCheckRadiusField.setAccessible(true);
        }
    }

    private static final class CastleReflect {
        private static final AtomicBoolean LOGGED_INIT_ERROR = new AtomicBoolean();
        private static final AtomicBoolean LOGGED_BUILD_ERROR = new AtomicBoolean();

        final Constructor<?> selectorCtor;
        final Method randomizeCastle;
        final Method getSupportAreas;
        final Method generateRooms;
        final Method generateWalls;
        final Method generateRoofs;
        final Method supportGetNwCorner;
        final Method supportGetBlocksX;
        final Method supportGetBlocksZ;
        final Constructor<?> genArrayCtor;
        final Method getMainMap;
        final Method getPostMap;
        final Class<?> preparableBlockInfoClass;
        final Method getBlockState;

        private CastleReflect() throws Exception {
            Class<?> castleClass = Class.forName(CLS_RANDOMIZED_CASTLE);
            Class<?> selectorClass = Class.forName(CLS_CASTLE_ROOM_SELECTOR);
            Class<?> genArrayClass = Class.forName(CLS_BLOCK_STATE_GEN_ARRAY);
            Class<?> supportClass = Class.forName(CLS_CASTLE_ROOM_SELECTOR + "$SupportArea");
            this.preparableBlockInfoClass = Class.forName(CLS_PREPARABLE_BLOCK_INFO);

            this.selectorCtor = selectorClass.getConstructor(castleClass, Random.class);
            this.randomizeCastle = selectorClass.getMethod("randomizeCastle");
            this.getSupportAreas = selectorClass.getMethod("getSupportAreas");
            this.generateRooms = selectorClass.getDeclaredMethod("generateRooms", BlockPos.class, castleClass, genArrayClass, List.class);
            this.generateRooms.setAccessible(true);
            this.generateWalls = selectorClass.getDeclaredMethod("generateWalls", genArrayClass, castleClass);
            this.generateWalls.setAccessible(true);
            this.generateRoofs = selectorClass.getDeclaredMethod("generateRoofs", BlockPos.class, genArrayClass, castleClass);
            this.generateRoofs.setAccessible(true);

            this.supportGetNwCorner = supportClass.getMethod("getNwCorner");
            this.supportGetBlocksX = supportClass.getMethod("getBlocksX");
            this.supportGetBlocksZ = supportClass.getMethod("getBlocksZ");

            this.genArrayCtor = genArrayClass.getConstructor(Random.class);
            this.getMainMap = genArrayClass.getMethod("getMainMap");
            this.getPostMap = genArrayClass.getMethod("getPostMap");
            this.getBlockState = this.preparableBlockInfoClass.getMethod("getState");
        }

        static CastleReflect tryCreate() {
            try {
                return new CastleReflect();
            } catch (Throwable t) {
                if (LOGGED_INIT_ERROR.compareAndSet(false, true)) {
                    logWarnSafe("Failed to initialize CQR RandomizedCastle reflection handles; RandomizedCastle rough LODs will be skipped", t);
                }
                return null;
            }
        }

        CastleBuildResult build(DungeonSpec spec, int anchorX, int anchorY, int anchorZ, Random genRand, FGameRegistry registry) {
            try {
                Object selector = this.selectorCtor.newInstance(spec.rawDungeonObj, genRand);
                this.randomizeCastle.invoke(selector);

                @SuppressWarnings("unchecked")
                List<Object> supportAreas = (List<Object>) this.getSupportAreas.invoke(selector);
                int minX = Integer.MAX_VALUE;
                int minZ = Integer.MAX_VALUE;
                int maxX = Integer.MIN_VALUE;
                int maxZ = Integer.MIN_VALUE;
                for (Object area : supportAreas) {
                    BlockPos nw = (BlockPos) this.supportGetNwCorner.invoke(area);
                    int bx = (Integer) this.supportGetBlocksX.invoke(area);
                    int bz = (Integer) this.supportGetBlocksZ.invoke(area);
                    minX = min(nw.getX(), minX);
                    minZ = min(nw.getZ(), minZ);
                    maxX = max(nw.getX() + bx, maxX);
                    maxZ = max(nw.getZ() + bz, maxZ);
                }
                if (minX > maxX) {
                    minX = maxX = minZ = maxZ = 0;
                }
                int structX = anchorX + (minX - maxX) / 2;
                int structY = anchorY;
                int structZ = anchorZ + (minZ - maxZ) / 2;

                SupportRect[] rects;
                if (spec.buildSupportPlatform && !supportAreas.isEmpty()) {
                    rects = new SupportRect[supportAreas.size()];
                    for (int i = 0; i < supportAreas.size(); i++) {
                        Object area = supportAreas.get(i);
                        BlockPos nw = (BlockPos) this.supportGetNwCorner.invoke(area);
                        int bx = (Integer) this.supportGetBlocksX.invoke(area);
                        int bz = (Integer) this.supportGetBlocksZ.invoke(area);
                        int x0 = structX + nw.getX();
                        int z0 = structZ + nw.getZ();
                        int y0 = structY + nw.getY();
                        rects[i] = new SupportRect(x0, z0, x0 + bx, z0 + bz, y0);
                    }
                } else {
                    rects = new SupportRect[0];
                }

                Object genArray = this.genArrayCtor.newInstance(genRand);
                BlockPos pos = new BlockPos(anchorX, anchorY, anchorZ);
                this.generateRooms.invoke(selector, pos, spec.rawDungeonObj, genArray, new ArrayList<String>());
                this.generateWalls.invoke(selector, genArray, spec.rawDungeonObj);
                //Intentionally skip addDecoration (only spawns mobs/spawners/chests/paintings and touches World)
                this.generateRoofs.invoke(selector, pos, genArray, spec.rawDungeonObj);

                @SuppressWarnings("unchecked")
                Map<BlockPos, Object> mainMap = (Map<BlockPos, Object>) this.getMainMap.invoke(genArray);
                @SuppressWarnings("unchecked")
                Map<BlockPos, Object> postMap = (Map<BlockPos, Object>) this.getPostMap.invoke(genArray);

                Map<BlockPos, IBlockState> merged = new HashMap<>(mainMap.size() + postMap.size());
                this.extractStates(mainMap, merged);
                this.extractStates(postMap, merged);

                int[] localOrigin = new int[3];
                CQRTemplateVoxelGrid1_12 grid = CQRTemplateVoxelGrid1_12.fromBlockMap(merged, registry, localOrigin);
                if (grid == null || !grid.hasSolid) {
                    return null;
                }
                return new CastleBuildResult(
                        spec.name, anchorY, grid,
                        structX + localOrigin[0], structY + localOrigin[1], structZ + localOrigin[2],
                        rects);
            } catch (Throwable t) {
                if (LOGGED_BUILD_ERROR.compareAndSet(false, true)) {
                    logWarnSafe("Failed to generate CQR RandomizedCastle '" + spec.name + "' rough LOD", t);
                }
                return null;
            }
        }

        private static void logWarnSafe(String msg, Throwable t) {
            try {
                FP2Core core = FP2Core.fp2();
                if (core != null) {
                    core.log().warn("%s", t, msg);
                }
            } catch (Throwable ignored) {
                //unit test environment without initialized FP2Core
            }
        }

        private void extractStates(Map<BlockPos, Object> src, Map<BlockPos, IBlockState> dst) throws Exception {
            for (Map.Entry<BlockPos, Object> e : src.entrySet()) {
                Object info = e.getValue();
                if (info != null && this.preparableBlockInfoClass.isInstance(info)) {
                    IBlockState st = (IBlockState) this.getBlockState.invoke(info);
                    if (st != null) {
                        dst.put(e.getKey(), st);
                    }
                }
            }
        }
    }
}
