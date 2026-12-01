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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.ic2;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import lombok.NonNull;
import net.daporkchop.fp2.core.client.render.TextureUVs;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.EnumFacing;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.property.IUnlistedProperty;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static net.daporkchop.fp2.core.FP2Core.*;
import static net.daporkchop.lib.common.util.PorkUtil.*;

/**
 * Reflection-based compatibility bridge for IndustrialCraft 2 {@code ic2:te} blocks.
 *
 * <p>IC2 stores machine/cable/pipe variants in {@code TileEntityBlock} rather than chunk metadata,
 * so async off-thread chunk reads (which skip TileEntity instantiation) otherwise see every {@code ic2:te}
 * block as {@code type=invalid}. Additionally, dynamic IC2 models ({@code CableModel}, {@code PipeModel},
 * {@code RenderBlockWall}) return the missing model when queried without unlisted render properties.</p>
 */
public final class IC2BlockCompat1_12 {
    private static final int DEFAULT_WALL_COLOR_INDEX = 7; // Ic2Color.light_gray

    private static final IUnlistedProperty<String> FP2_CABLE_SPRITE_PROPERTY = unlistedStringProperty("fp2_cable_sprite");
    private static final IUnlistedProperty<String> FP2_PIPE_VARIANT_PROPERTY = unlistedStringProperty("fp2_pipe_variant");

    private static final class PipeVisual {
        final int tintRgb;
        final String endSprite;
        final String sideSprite;

        PipeVisual(int tintRgb, String endSprite, String sideSprite) {
            this.tintRgb = tintRgb;
            this.endSprite = endSprite;
            this.sideSprite = sideSprite;
        }
    }

    private static volatile boolean initialized;
    private static volatile boolean available;
    private static volatile boolean variantTablesBuilt;
    private static volatile boolean loggedExtractionError;
    private static volatile boolean loggedTableError;

    private static Class<?> blockTileEntityClass;
    private static Field fTypeProperty;
    private static Field fMaterialProperty;
    private static IProperty<EnumFacing> facingProperty;
    private static IProperty<Boolean> transparentProperty;

    private static Method mTeBlockGetMaterial;
    private static Method mTeBlockGetSupportedFacings;
    private static Method mTeBlockIsTransparent;
    private static Method mTeBlockGetName;

    private static Method mTeBlockRegistryGet;
    private static Object teBlockInvalid;
    private static Method mMetaTeBlockPropertyGetState;
    private static Field fMetaTeBlockTeBlock;
    private static Field fMetaTeBlockActive;
    private static Method mWrappedMaterialGet;

    private static Class<?> ic2BlockStateInstanceClass;
    private static Method mIc2StateWithUnlisted;
    private static Method mIc2StateHasValue;
    private static Method mIc2StateGetValue;

    private static Object[] cableTypeValues;
    private static Field fCableMaxInsulation;
    private static Field fCableMinColoredInsulation;
    private static Method mCableGetName;
    private static Method mCableGetVariantName;
    private static Object[] ic2ColorValues;

    private static Object[] pipeTypeValues;
    private static Field fPipeRed;
    private static Field fPipeGreen;
    private static Field fPipeBlue;
    private static Method mPipeTypeGetName;
    private static Object[] pipeSizeValues;
    private static Method mPipeSizeGetName;

    private static Object blockNameTe;
    private static Object blockNameFoam;
    private static Object blockNameWall;
    private static Method mBlockNameHasInstance;
    private static Method mBlockNameGetInstance;
    private static Method mBlockNameGetBlockState;
    private static Object foamTypeNormal;

    private static volatile List<IBlockState> extraVariantStates = Collections.emptyList();
    private static volatile Map<String, IBlockState> spriteToCableState = Collections.emptyMap();
    private static volatile IBlockState[][] pipeVariantStates;
    private static volatile Reference2ObjectMap<IBlockState, PipeVisual> pipeStateToVisual = Reference2ObjectMaps.emptyMap();
    private static volatile IBlockState foamNormalState;
    private static volatile IBlockState[] wallColorStates;

    private IC2BlockCompat1_12() {
    }

    private static IUnlistedProperty<String> unlistedStringProperty(final String name) {
        return new IUnlistedProperty<String>() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public boolean isValid(String value) {
                return value != null;
            }

            @Override
            public Class<String> getType() {
                return String.class;
            }

            @Override
            public String valueToString(String value) {
                return value;
            }
        };
    }

    /**
     * Packs chunk-local block coordinates {@code (x, y, z)} into a single {@code int}.
     */
    public static int packLocalPos(int x, int y, int z) {
        return ((y & 0xFF) << 8) | ((z & 15) << 4) | (x & 15);
    }

    private static boolean isAvailable() {
        if (!initialized) {
            init();
        }
        return available;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static synchronized void init() {
        if (initialized) {
            return;
        }
        try {
            if (!Loader.isModLoaded("ic2")) {
                return;
            }

            blockTileEntityClass = Class.forName("ic2.core.block.BlockTileEntity");
            fTypeProperty = blockTileEntityClass.getField("typeProperty");
            fMaterialProperty = blockTileEntityClass.getField("materialProperty");
            facingProperty = uncheckedCast(blockTileEntityClass.getField("facingProperty").get(null));
            transparentProperty = uncheckedCast(blockTileEntityClass.getField("transparentProperty").get(null));

            Class<?> iTeBlockClass = Class.forName("ic2.core.block.ITeBlock");
            mTeBlockGetMaterial = iTeBlockClass.getMethod("getMaterial");
            mTeBlockGetSupportedFacings = iTeBlockClass.getMethod("getSupportedFacings");
            mTeBlockIsTransparent = iTeBlockClass.getMethod("isTransparent");
            mTeBlockGetName = iTeBlockClass.getMethod("getName");

            Class<?> teBlockRegistryClass = Class.forName("ic2.core.block.TeBlockRegistry");
            mTeBlockRegistryGet = teBlockRegistryClass.getMethod("get", String.class);

            Class<?> teBlockEnumClass = Class.forName("ic2.core.ref.TeBlock");
            teBlockInvalid = teBlockEnumClass.getField("invalid").get(null);

            Class<?> metaTeBlockPropClass = Class.forName("ic2.core.ref.MetaTeBlockProperty");
            mMetaTeBlockPropertyGetState = metaTeBlockPropClass.getMethod("getState", iTeBlockClass, boolean.class);

            Class<?> metaTeBlockClass = Class.forName("ic2.core.ref.MetaTeBlock");
            fMetaTeBlockTeBlock = metaTeBlockClass.getField("teBlock");
            fMetaTeBlockActive = metaTeBlockClass.getField("active");

            Class<?> wrappedMaterialClass = Class.forName("ic2.core.block.state.MaterialProperty$WrappedMaterial");
            mWrappedMaterialGet = wrappedMaterialClass.getMethod("get", Material.class);

            ic2BlockStateInstanceClass = Class.forName("ic2.core.block.state.Ic2BlockState$Ic2BlockStateInstance");
            mIc2StateWithUnlisted = ic2BlockStateInstanceClass.getMethod("withProperty", IUnlistedProperty.class, Object.class);
            mIc2StateHasValue = ic2BlockStateInstanceClass.getMethod("hasValue", IUnlistedProperty.class);
            mIc2StateGetValue = ic2BlockStateInstanceClass.getMethod("getValue", IUnlistedProperty.class);

            Class<?> ic2ColorClass = Class.forName("ic2.core.util.Ic2Color");
            ic2ColorValues = (Object[]) ic2ColorClass.getField("values").get(null);

            Class<?> cableTypeClass = Class.forName("ic2.core.block.wiring.CableType");
            cableTypeValues = (Object[]) cableTypeClass.getField("values").get(null);
            fCableMaxInsulation = cableTypeClass.getField("maxInsulation");
            fCableMinColoredInsulation = cableTypeClass.getField("minColoredInsulation");
            mCableGetName = cableTypeClass.getMethod("getName");
            mCableGetVariantName = cableTypeClass.getMethod("getName", int.class, ic2ColorClass);

            Class<?> pipeTypeClass = Class.forName("ic2.core.block.transport.items.PipeType");
            pipeTypeValues = (Object[]) pipeTypeClass.getField("values").get(null);
            fPipeRed = pipeTypeClass.getField("red");
            fPipeGreen = pipeTypeClass.getField("green");
            fPipeBlue = pipeTypeClass.getField("blue");
            mPipeTypeGetName = pipeTypeClass.getMethod("getName");

            Class<?> pipeSizeClass = Class.forName("ic2.core.block.transport.items.PipeSize");
            pipeSizeValues = (Object[]) pipeSizeClass.getField("values").get(null);
            mPipeSizeGetName = pipeSizeClass.getMethod("getName");

            Class<?> blockNameClass = Class.forName("ic2.core.ref.BlockName");
            Class<?> iIdProviderClass = Class.forName("ic2.core.block.state.IIdProvider");
            blockNameTe = Enum.valueOf((Class) blockNameClass, "te");
            blockNameFoam = Enum.valueOf((Class) blockNameClass, "foam");
            blockNameWall = Enum.valueOf((Class) blockNameClass, "wall");
            mBlockNameHasInstance = blockNameClass.getMethod("hasInstance");
            mBlockNameGetInstance = blockNameClass.getMethod("getInstance");
            mBlockNameGetBlockState = blockNameClass.getMethod("getBlockState", iIdProviderClass);

            Class<?> foamTypeClass = Class.forName("ic2.core.block.BlockFoam$FoamType");
            foamTypeNormal = Enum.valueOf((Class) foamTypeClass, "normal");

            available = true;
        } catch (Throwable t) {
            fp2().log().warn("Failed to initialize IC2 block compat, disabling IC2 LOD state resolution", t);
            available = false;
        } finally {
            initialized = true;
        }
    }

    private static synchronized boolean ensureVariantTables() {
        if (variantTablesBuilt) {
            return true;
        }
        if (!isAvailable()) {
            return false;
        }
        try {
            if (!((Boolean) mBlockNameHasInstance.invoke(blockNameTe))) {
                return false;
            }
            Block blockTe = (Block) mBlockNameGetInstance.invoke(blockNameTe);
            if (blockTe == null) {
                return false;
            }

            List<IBlockState> allExtraStates = new ArrayList<>(140);

            Object cableTeBlock = mTeBlockRegistryGet.invoke(null, "cable");
            if (cableTeBlock != null && cableTeBlock != teBlockInvalid) {
                IBlockState baseCableState = buildTileState(blockTe, cableTeBlock, EnumFacing.DOWN, false);
                if (ic2BlockStateInstanceClass.isInstance(baseCableState)) {
                    Map<String, IBlockState> bySprite = new HashMap<>(132);

                    for (Object cableType : cableTypeValues) {
                        String typeName = (String) mCableGetName.invoke(cableType);
                        if ("detector".equals(typeName) || "splitter".equals(typeName)) {
                            continue;
                        }

                        int maxInsulation = fCableMaxInsulation.getInt(cableType);
                        int minColored = fCableMinColoredInsulation.getInt(cableType);
                        for (int insulation = 0; insulation <= maxInsulation; insulation++) {
                            if (insulation >= minColored) {
                                for (Object color : ic2ColorValues) {
                                    String sprite = "ic2:blocks/wiring/cable/" + mCableGetVariantName.invoke(cableType, insulation, color);
                                    IBlockState variant = (IBlockState) mIc2StateWithUnlisted.invoke(baseCableState, FP2_CABLE_SPRITE_PROPERTY, sprite);
                                    allExtraStates.add(variant);
                                    bySprite.put(sprite, variant);
                                }
                            } else {
                                String sprite = "ic2:blocks/wiring/cable/" + mCableGetVariantName.invoke(cableType, insulation, null);
                                IBlockState variant = (IBlockState) mIc2StateWithUnlisted.invoke(baseCableState, FP2_CABLE_SPRITE_PROPERTY, sprite);
                                allExtraStates.add(variant);
                                bySprite.put(sprite, variant);
                            }
                        }
                    }

                    spriteToCableState = Collections.unmodifiableMap(bySprite);
                }
            }

            Object pipeTeBlock = mTeBlockRegistryGet.invoke(null, "fluid_pipe");
            if (pipeTeBlock != null && pipeTeBlock != teBlockInvalid) {
                IBlockState basePipeState = buildTileState(blockTe, pipeTeBlock, EnumFacing.DOWN, false);
                if (ic2BlockStateInstanceClass.isInstance(basePipeState)) {
                    IBlockState[][] pipeGrid = new IBlockState[pipeTypeValues.length][pipeSizeValues.length];
                    Reference2ObjectMap<IBlockState, PipeVisual> pipeMap = new Reference2ObjectOpenHashMap<>(pipeTypeValues.length * pipeSizeValues.length);

                    for (int t = 0; t < pipeTypeValues.length; t++) {
                        Object pipeType = pipeTypeValues[t];
                        String typeName = (String) mPipeTypeGetName.invoke(pipeType);
                        int tintRgb = ((fPipeRed.getInt(pipeType) & 0xFF) << 16)
                                | ((fPipeGreen.getInt(pipeType) & 0xFF) << 8)
                                | (fPipeBlue.getInt(pipeType) & 0xFF);

                        for (int s = 0; s < pipeSizeValues.length; s++) {
                            Object pipeSize = pipeSizeValues[s];
                            String sizeName = (String) mPipeSizeGetName.invoke(pipeSize);
                            IBlockState variant = (IBlockState) mIc2StateWithUnlisted.invoke(basePipeState, FP2_PIPE_VARIANT_PROPERTY, typeName + ':' + sizeName);
                            PipeVisual visual = new PipeVisual(tintRgb, "ic2:blocks/transport/pipe_" + sizeName, "ic2:blocks/transport/pipe_side");

                            pipeGrid[t][s] = variant;
                            pipeMap.put(variant, visual);
                            allExtraStates.add(variant);
                        }
                    }

                    pipeVariantStates = pipeGrid;
                    pipeStateToVisual = pipeMap;
                }
            }

            extraVariantStates = Collections.unmodifiableList(allExtraStates);

            if ((Boolean) mBlockNameHasInstance.invoke(blockNameFoam)) {
                foamNormalState = (IBlockState) mBlockNameGetBlockState.invoke(blockNameFoam, foamTypeNormal);
            }
            if ((Boolean) mBlockNameHasInstance.invoke(blockNameWall)) {
                IBlockState[] walls = new IBlockState[ic2ColorValues.length];
                for (int i = 0; i < ic2ColorValues.length; i++) {
                    walls[i] = (IBlockState) mBlockNameGetBlockState.invoke(blockNameWall, ic2ColorValues[i]);
                }
                wallColorStates = walls;
            }

            variantTablesBuilt = true;
            return true;
        } catch (Throwable t) {
            if (!loggedTableError) {
                loggedTableError = true;
                fp2().log().warn("Failed to build IC2 cable/pipe/wall variant tables", t);
            }
            return false;
        }
    }

    /**
     * Returns additional canonical {@link IBlockState} instances (per-variant IC2 cables and fluid pipes)
     * to register in {@link net.daporkchop.fp2.impl.mc.forge1_12_2.world.registry.GameRegistry1_12}.
     */
    public static List<IBlockState> extraBlockStates() {
        if (!ensureVariantTables()) {
            return Collections.emptyList();
        }
        return extraVariantStates;
    }

    /**
     * Returns a custom RGB tint color ({@code 0xRRGGBB}) for IC2 fluid pipe states, or {@code -1} if none applies.
     */
    public static int customTintColor(@NonNull IBlockState state) {
        if (!available || pipeStateToVisual.isEmpty()) {
            return -1;
        }
        PipeVisual visual = pipeStateToVisual.get(state);
        return visual != null ? visual.tintRgb : -1;
    }

    private static IBlockState buildTileState(Block block, Object teBlock, EnumFacing facing, boolean active) throws Exception {
        Object metaTeBlock = mMetaTeBlockPropertyGetState.invoke(null, teBlock, active);
        Material material = (Material) mTeBlockGetMaterial.invoke(teBlock);
        Object wrappedMaterial = mWrappedMaterialGet.invoke(null, material);
        boolean transparent = (Boolean) mTeBlockIsTransparent.invoke(teBlock);

        IProperty<?> typeProp = (IProperty<?>) fTypeProperty.get(block);
        IProperty<?> materialProp = (IProperty<?>) fMaterialProperty.get(block);

        IBlockState resolved = block.getDefaultState();
        resolved = withUncheckedProperty(resolved, materialProp, wrappedMaterial);
        resolved = withUncheckedProperty(resolved, typeProp, metaTeBlock);
        return resolved
                .withProperty(facingProperty, facing)
                .withProperty(transparentProperty, Boolean.valueOf(transparent));
    }

    /**
     * Resolves full {@link IBlockState}s for IC2 {@code BlockTileEntity} entries from raw chunk NBT.
     *
     * @return a map keyed by {@link #packLocalPos(int, int, int)}, or {@code null} if no entries matched
     */
    @Nullable
    public static Int2ObjectMap<IBlockState> extractTileEntityStates(@NonNull Chunk chunk, @Nullable NBTTagCompound chunkNbt) {
        if (chunkNbt == null || !isAvailable()) {
            return null;
        }

        NBTTagCompound level = chunkNbt.getCompoundTag("Level");
        if (!level.hasKey("TileEntities", 9)) {
            return null;
        }

        NBTTagList teList = level.getTagList("TileEntities", 10);
        int count = teList.tagCount();
        if (count == 0) {
            return null;
        }

        Int2ObjectMap<IBlockState> result = null;
        for (int i = 0; i < count; i++) {
            NBTTagCompound teTag = teList.getCompoundTagAt(i);
            int x = teTag.getInteger("x");
            int y = teTag.getInteger("y");
            int z = teTag.getInteger("z");
            if ((x >> 4) != chunk.x || (z >> 4) != chunk.z || y < 0 || y >= 256) {
                continue;
            }

            Block block = chunk.getBlockState(x & 15, y, z & 15).getBlock();
            if (!blockTileEntityClass.isInstance(block)) {
                continue;
            }

            String id = teTag.getString("id");
            if (id.isEmpty()) {
                continue;
            }

            try {
                Object teBlock = resolveTeBlock(id);
                if (teBlock == null || teBlock == teBlockInvalid) {
                    continue;
                }

                String teName = (String) mTeBlockGetName.invoke(teBlock);
                IBlockState resolved = resolveSpecialTeState(teName, teTag);
                if (resolved == null) {
                    EnumFacing facing = resolveFacing(teBlock, teTag);
                    boolean active = teTag.getBoolean("active");
                    resolved = buildTileState(block, teBlock, facing, active);
                }

                if (result == null) {
                    result = new Int2ObjectOpenHashMap<>(4);
                }
                result.put(packLocalPos(x, y, z), resolved);
            } catch (Throwable t) {
                if (!loggedExtractionError) {
                    loggedExtractionError = true;
                    fp2().log().warn("Failed to resolve IC2 TileEntity state for id='%s' at (%d, %d, %d)", t, id, x, y, z);
                }
            }
        }
        return result;
    }

    @Nullable
    private static IBlockState resolveSpecialTeState(String teName, NBTTagCompound teTag) throws Exception {
        if ("cable".equals(teName)) {
            ensureVariantTables();
            int foam = teTag.getByte("foam") & 0xFF;
            if (foam == 1) { // CableFoam.Soft
                return foamNormalState;
            }
            if (foam == 2) { // CableFoam.Hardened
                int foamColorIdx = teTag.hasKey("foamColor") ? (teTag.getByte("foamColor") & 0xFF) : DEFAULT_WALL_COLOR_INDEX;
                return wallStateForColorIndex(foamColorIdx);
            }

            int cableTypeIdx = teTag.getByte("cableType") & 0xFF;
            if (cableTypeIdx < 0 || cableTypeIdx >= cableTypeValues.length) {
                cableTypeIdx = 0;
            }
            Object cableType = cableTypeValues[cableTypeIdx];
            int maxInsulation = fCableMaxInsulation.getInt(cableType);
            int minColored = fCableMinColoredInsulation.getInt(cableType);
            int insulation = Math.min(teTag.getByte("insulation") & 0xFF, maxInsulation);

            Object color = null;
            if (insulation >= minColored) {
                int colorIdx = teTag.getByte("color") & 0xFF;
                if (colorIdx < 0 || colorIdx >= ic2ColorValues.length) {
                    colorIdx = 0;
                }
                color = ic2ColorValues[colorIdx];
            }

            String sprite = "ic2:blocks/wiring/cable/" + mCableGetVariantName.invoke(cableType, insulation, color);
            return spriteToCableState.get(sprite);
        }

        if ("fluid_pipe".equals(teName)) {
            ensureVariantTables();
            IBlockState[][] pipes = pipeVariantStates;
            if (pipes == null || pipes.length == 0) {
                return null;
            }
            int typeIdx = teTag.getByte("type") & 0xFF;
            if (typeIdx < 0 || typeIdx >= pipes.length) {
                typeIdx = 0;
            }
            IBlockState[] bySize = pipes[typeIdx];
            int sizeIdx = teTag.hasKey("size") ? (teTag.getByte("size") & 0xFF) : 1; // PipeSize.small
            if (sizeIdx < 0 || sizeIdx >= bySize.length) {
                sizeIdx = bySize.length > 1 ? 1 : 0;
            }
            return bySize[sizeIdx];
        }

        if ("wall".equals(teName)) {
            ensureVariantTables();
            int colorIdx = teTag.hasKey("color") ? (teTag.getByte("color") & 0xFF) : DEFAULT_WALL_COLOR_INDEX;
            return wallStateForColorIndex(colorIdx);
        }

        return null;
    }

    @Nullable
    private static IBlockState wallStateForColorIndex(int colorIdx) {
        IBlockState[] walls = wallColorStates;
        if (walls == null || walls.length == 0) {
            return null;
        }
        if (colorIdx < 0 || colorIdx >= walls.length) {
            colorIdx = DEFAULT_WALL_COLOR_INDEX < walls.length ? DEFAULT_WALL_COLOR_INDEX : 0;
        }
        return walls[colorIdx];
    }

    private static EnumFacing resolveFacing(Object teBlock, NBTTagCompound teTag) throws Exception {
        @SuppressWarnings("unchecked")
        Set<EnumFacing> supported = (Set<EnumFacing>) mTeBlockGetSupportedFacings.invoke(teBlock);
        if (supported == null || supported.isEmpty()) {
            return EnumFacing.DOWN;
        }
        byte f = teTag.getByte("facing");
        if (f >= 0 && f < EnumFacing.VALUES.length && supported.contains(EnumFacing.VALUES[f])) {
            return EnumFacing.VALUES[f];
        }
        return supported.iterator().next();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> IBlockState withUncheckedProperty(IBlockState state, IProperty<T> prop, Object value) {
        return state.withProperty(prop, (T) value);
    }

    @Nullable
    private static Object resolveTeBlock(@NonNull String id) throws Exception {
        int colon = id.indexOf(':');
        String name = colon >= 0 ? id.substring(colon + 1) : id;
        Object teBlock = mTeBlockRegistryGet.invoke(null, name);
        if ((teBlock == null || teBlock == teBlockInvalid) && name.startsWith("Old") && name.length() > 3) {
            teBlock = mTeBlockRegistryGet.invoke(null, name.substring(3));
        }
        return teBlock;
    }

    /**
     * Supplies valid atlas sprites for dynamic IC2 {@code AbstractModel} blocks (per-variant cables,
     * fluid pipes, CF walls) whose baked models otherwise return {@code missingno} when queried without
     * unlisted render properties.
     */
    @SideOnly(Side.CLIENT)
    public static Optional<List<TextureUVs.PackedBakedQuad>> texUVsRenderQuads(@NonNull TextureUVs.StateFaceQuadRenderEvent event) {
        if (!isAvailable()) {
            return Optional.empty();
        }

        IBlockState state = (IBlockState) event.registry().id2state(event.state());
        if (!blockTileEntityClass.isInstance(state.getBlock())) {
            return Optional.empty();
        }

        try {
            PipeVisual pipeVisual = pipeStateToVisual.get(state);
            if (pipeVisual != null) {
                String spriteName = event.direction().y() == 0 ? pipeVisual.endSprite : pipeVisual.sideSprite;
                return singleSpriteQuad(spriteName, 0.0f);
            }

            if (ic2BlockStateInstanceClass != null
                    && ic2BlockStateInstanceClass.isInstance(state)
                    && ((Boolean) mIc2StateHasValue.invoke(state, FP2_CABLE_SPRITE_PROPERTY))) {
                String spriteName = (String) mIc2StateGetValue.invoke(state, FP2_CABLE_SPRITE_PROPERTY);
                if (spriteName != null && spriteName.startsWith("ic2:blocks/wiring/cable/glass_cable_")) {
                    spriteName = "minecraft:blocks/glass";
                }
                return singleSpriteQuad(spriteName, 1.0f);
            }

            IProperty<?> typeProp = (IProperty<?>) fTypeProperty.get(state.getBlock());
            Object metaTeBlock = state.getValue(typeProp);
            Object teBlock = fMetaTeBlockTeBlock.get(metaTeBlock);
            boolean active = fMetaTeBlockActive.getBoolean(metaTeBlock);
            String teName = (String) mTeBlockGetName.invoke(teBlock);

            String spriteName;
            switch (teName) {
                case "cable":
                    spriteName = "ic2:blocks/wiring/cable/copper_cable_1_black";
                    break;
                case "detector_cable":
                    spriteName = active ? "ic2:blocks/wiring/cable/detector_cable_active" : "ic2:blocks/wiring/cable/detector_cable";
                    break;
                case "splitter_cable":
                    spriteName = active ? "ic2:blocks/wiring/cable/splitter_cable_active" : "ic2:blocks/wiring/cable/splitter_cable";
                    break;
                case "fluid_pipe":
                    spriteName = event.direction().y() == 0 ? "ic2:blocks/transport/pipe_medium" : "ic2:blocks/transport/pipe_side";
                    break;
                case "wall":
                    spriteName = "ic2:blocks/cf/wall_light_gray";
                    break;
                default:
                    return Optional.empty();
            }

            return singleSpriteQuad(spriteName, 1.0f);
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    @SideOnly(Side.CLIENT)
    private static Optional<List<TextureUVs.PackedBakedQuad>> singleSpriteQuad(@Nullable String spriteName, float tintFactor) {
        if (spriteName == null || spriteName.isEmpty()) {
            return Optional.empty();
        }
        TextureAtlasSprite sprite = Minecraft.getMinecraft().getTextureMapBlocks().getAtlasSprite(spriteName);
        if (sprite == null || sprite == Minecraft.getMinecraft().getTextureMapBlocks().getMissingSprite()) {
            return Optional.empty();
        }
        return Optional.of(Collections.singletonList(new TextureUVs.PackedBakedQuad(
                sprite.getMinU(), sprite.getMinV(), sprite.getMaxU(), sprite.getMaxV(), tintFactor)));
    }
}
