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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla;

import net.daporkchop.fp2.api.event.Constrain;
import net.daporkchop.fp2.api.event.FEventHandler;
import net.daporkchop.fp2.api.util.math.IntAxisAlignedBB;
import net.daporkchop.fp2.core.FP2Core;
import net.daporkchop.fp2.core.client.player.IFarPlayerClient;
import net.daporkchop.fp2.core.client.render.TextureUVs;
import net.daporkchop.fp2.core.engine.api.server.IFarTileProvider;
import net.daporkchop.fp2.core.engine.api.server.gen.IFarGeneratorExact;
import net.daporkchop.fp2.core.engine.api.server.gen.IFarGeneratorRough;
import net.daporkchop.fp2.core.engine.server.TileProvider;
import net.daporkchop.fp2.core.engine.server.gen.exact.VanillaVoxelGenerator;
import net.daporkchop.fp2.core.server.event.GetCoordinateLimitsEvent;
import net.daporkchop.fp2.core.server.event.GetExactFBlockLevelEvent;
import net.daporkchop.fp2.core.server.event.GetTerrainGeneratorEvent;
import net.daporkchop.fp2.core.server.world.ExactFBlockLevelHolder;
import net.daporkchop.fp2.core.server.world.level.IFarLevelServer;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.render.BeaconBeamRenderer1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.bop.BOPRoughGenerator1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.bop.BOPWorldSnapshot1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.ic2.IC2BlockCompat1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.exactfblocklevel.VanillaExactFBlockLevelHolder1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.FlatRoughGenerator1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.EndRoughGenerator1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.NetherRoughGenerator1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.generator.rough.VanillaRoughGenerator1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.server.world.level.FLevelServer1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.util.Util1_12;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.init.Blocks;
import net.minecraft.init.MobEffects;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.ChunkGeneratorEnd;
import net.minecraft.world.gen.ChunkGeneratorFlat;
import net.minecraft.world.gen.ChunkGeneratorHell;
import net.minecraft.world.gen.ChunkGeneratorOverworld;
import net.minecraftforge.client.event.EntityViewRenderEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.IFluidBlock;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static net.daporkchop.fp2.api.FP2.*;

/**
 * @author DaPorkchop_
 */
@Mod(modid = "fp2_vanilla", useMetadata = true, dependencies = "required-after:fp2")
public class FP2Vanilla1_12 {
    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        fp2().eventBus().register(this); //register self to receive fp2 events
        MinecraftForge.EVENT_BUS.register(BeaconBeamCache1_12.INSTANCE);
        if (event.getSide().isClient()) {
            registerClientFixes();
        }
    }

    @SideOnly(Side.CLIENT)
    private static void registerClientFixes() {
        MinecraftForge.EVENT_BUS.register(new FogEventFix());
        MinecraftForge.EVENT_BUS.register(new BeaconBeamRenderer1_12.ClientSync());
    }

    /**
     * Restores FP2's extended fog distance after mods such as Biomes O' Plenty clamp non-foggy biomes to 240 blocks
     * (or overflow {@code weightBiomeFog} past 1600 due to float ULP rounding with huge {@code farPlaneDistance})
     * via raw {@link GL11#glFogf} calls.
     */
    @SideOnly(Side.CLIENT)
    public static final class FogEventFix {
        private static final int FOG_KERNEL_RADIUS = 20;
        private static final double FOG_KERNEL_AREA = (FOG_KERNEL_RADIUS * 2.0d) * (FOG_KERNEL_RADIUS * 2.0d);

        private static boolean bopFogLookupDone;
        private static Class<?> bopBiomeClass;
        private static MethodHandle bopGetFogDensityHandle;

        private final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
        private WeakReference<World> lastWorld;
        private int lastPosX = Integer.MIN_VALUE;
        private int lastPosZ = Integer.MIN_VALUE;
        private boolean cachedHasBop;
        private double cachedFoggyWeight;
        private double cachedFoggyInvDistSum;
        private double cachedFoggyScaleSum;

        private static void ensureBopLookup() {
            if (bopFogLookupDone) {
                return;
            }
            try {
                Class<?> cls = Class.forName("biomesoplenty.common.biome.BOPBiome");
                Method m = cls.getMethod("getFogDensity", BlockPos.class);
                bopGetFogDensityHandle = MethodHandles.publicLookup().unreflect(m)
                        .asType(MethodType.methodType(float.class, Biome.class, BlockPos.class));
                bopBiomeClass = cls;
            } catch (Throwable ignored) {
                bopBiomeClass = null;
                bopGetFogDensityHandle = null;
            } finally {
                bopFogLookupDone = true;
            }
        }

        private static float getBopFogDensity(Biome biome, BlockPos pos) {
            try {
                return (float) bopGetFogDensityHandle.invokeExact(biome, pos);
            } catch (Throwable ignored) {
                return 1.0f;
            }
        }

        private void sampleFogNeighborhood(World world, Entity entity, int playerX, int playerZ) {
            boolean hasBop = false;
            double foggyWeight = 0.0d;
            double foggyInvDistSum = 0.0d;
            double foggyScaleSum = 0.0d;

            double fracX = entity.posX - (double) playerX;
            double fracZ = entity.posZ - (double) playerZ;
            int r = FOG_KERNEL_RADIUS;

            for (int x = -r; x <= r; x++) {
                double wx = (x == -r) ? (1.0d - fracX) : (x == r ? fracX : 1.0d);
                for (int z = -r; z <= r; z++) {
                    double wz = (z == -r) ? (1.0d - fracZ) : (z == r ? fracZ : 1.0d);
                    double w = wx * wz;
                    if (w <= 0.0d) {
                        continue;
                    }
                    this.scratchPos.setPos(playerX + x, 0, playerZ + z);
                    Biome biome = world.getBiome(this.scratchPos);
                    if (!bopBiomeClass.isInstance(biome)) {
                        continue;
                    }
                    hasBop = true;
                    float density = getBopFogDensity(biome, this.scratchPos);
                    if (density < 0.995f) {
                        double clamped = Math.max(0.0d, (double) density);
                        double biomeDist = Math.max(16.0d, 240.0d * clamped);
                        double biomeScale = 0.1d * (1.0d - clamped) + 0.75d * clamped;
                        foggyWeight += w;
                        foggyInvDistSum += w / biomeDist;
                        foggyScaleSum += w * biomeScale;
                    }
                }
            }

            this.lastWorld = new WeakReference<>(world);
            this.lastPosX = playerX;
            this.lastPosZ = playerZ;
            this.cachedHasBop = hasBop;
            this.cachedFoggyWeight = foggyWeight;
            this.cachedFoggyInvDistSum = foggyInvDistSum;
            this.cachedFoggyScaleSum = foggyScaleSum;
        }

        private static void applyLinearFog(int fogMode, double end, double scale) {
            GL11.glFogf(GL11.GL_FOG_START, fogMode < 0 ? 0.0f : (float) (end * scale));
            GL11.glFogf(GL11.GL_FOG_END, (float) end);
        }

        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void onRenderFog(EntityViewRenderEvent.RenderFogEvent event) {
            if (event.getState().getMaterial().isLiquid()) {
                return;
            }
            Entity entity = event.getEntity();
            if (entity instanceof EntityLivingBase && ((EntityLivingBase) entity).isPotionActive(MobEffects.BLINDNESS)) {
                return;
            }
            if (!FP2Core.fp2().client().currentPlayer().map(IFarPlayerClient::activeContext).isPresent()) {
                return;
            }
            ensureBopLookup();
            World world = entity.world;
            int playerX = MathHelper.floor(entity.posX);
            int playerZ = MathHelper.floor(entity.posZ);
            double normalFar = Math.max(1.0d, (double) event.getFarPlaneDistance());

            if (bopBiomeClass == null) {
                // Without BOP, vanilla's boss/XZ fog branch sets fogStart = this.farPlaneDistance * 0.05f while clamping
                // fogEnd = min(far, 192) * 0.5f = 96.0f (fogStart > fogEnd with FP2's huge far plane).
                // On boss fog, restore FP2 far fog so Ender Dragon / Wither / CQR bosses don't compress terrain to 96 blocks.
                if (Minecraft.getMinecraft().ingameGUI.getBossOverlay().shouldCreateFog()) {
                    applyLinearFog(event.getFogMode(), normalFar, 0.75d);
                } else if (world.provider.doesXZShowFog(playerX, playerZ)) {
                    double xzEnd = Math.min(normalFar, 192.0d) * 0.5d;
                    if (normalFar * 0.05d >= xzEnd) {
                        GL11.glFogf(GL11.GL_FOG_START, event.getFogMode() < 0 ? 0.0f : (float) (xzEnd * 0.1d));
                    }
                }
                return;
            }

            // Note: do NOT bail out on doesXZShowFog() (Nether) or bossOverlay().shouldCreateFog() (Ender Dragon, Wither,
            // CQR Abyss Walker King): BOP's FogEventHandler runs unconditionally on RenderFogEvent and suffers from float
            // ULP overflow on weightBiomeFog when FP2 sets a huge farPlaneDistance, causing severe fog flickering on movement.
            if (this.lastWorld == null || this.lastWorld.get() != world
                    || playerX != this.lastPosX || playerZ != this.lastPosZ) {
                this.sampleFogNeighborhood(world, entity, playerX, playerZ);
            }

            if (!this.cachedHasBop) {
                // Restore normal FP2 fog distance here as well:
                // 1) avoids 96-block boss fog clamp (and vanilla's inverted fogStart > fogEnd) in non-BOP biomes / The End,
                // 2) prevents BOP's cached sky-pass fogFarPlaneDistance from leaking into world fog at exact integer coords.
                applyLinearFog(event.getFogMode(), normalFar, 0.75d);
                return;
            }

            double finalEnd;
            double finalScale;
            if (this.cachedFoggyWeight <= 1e-6d) {
                finalEnd = normalFar;
                finalScale = 0.75d;
            } else {
                double t = Math.min(1.0d, Math.max(0.0d, this.cachedFoggyWeight / FOG_KERNEL_AREA));
                double avgInvFoggyDist = this.cachedFoggyInvDistSum / this.cachedFoggyWeight;
                double avgFoggyScale = this.cachedFoggyScaleSum / this.cachedFoggyWeight;
                double blendedInvDist = t * avgInvFoggyDist + (1.0d - t) / normalFar;
                finalEnd = Math.min(normalFar, 1.0d / blendedInvDist);
                finalScale = t * avgFoggyScale + (1.0d - t) * 0.75d;
            }

            applyLinearFog(event.getFogMode(), finalEnd, finalScale);
        }
    }

    //world information providers

    @FEventHandler(name = "vanilla_world_coordinate_limits")
    public IntAxisAlignedBB getCoordinateLimits(GetCoordinateLimitsEvent event) {
        int minY = 0;
        int maxY = ((World) event.world().implLevel()).getHeight();

        final int HORIZONTAL_LIMIT = 30_000_000; //TODO: hard-coding this is probably a bad idea, but there don't seem to be any variables or methods i can use to get it
        return new IntAxisAlignedBB(-HORIZONTAL_LIMIT, minY, -HORIZONTAL_LIMIT, HORIZONTAL_LIMIT + 1, maxY, HORIZONTAL_LIMIT + 1);
    }

    @FEventHandler(name = "vanilla_world_exact_fblocklevel")
    public ExactFBlockLevelHolder getExactFBlockLevel(GetExactFBlockLevelEvent event) {
        return new VanillaExactFBlockLevelHolder1_12((FLevelServer1_12) event.level());
    }

    @FEventHandler(name = "vanilla_world_terrain_generator")
    public Object getTerrainGenerator(GetTerrainGeneratorEvent event) {
        return ((WorldServer) event.world().implLevel()).getChunkProvider().chunkGenerator;
    }

    //exact generators

    @FEventHandler(name = "vanilla_generator_exact")
    public IFarGeneratorExact createGeneratorExact(IFarGeneratorExact.CreationEvent event) {
        return new VanillaVoxelGenerator(event.world(), event.provider());
    }

    //Superflat rough generators

    private static boolean isSuperflatWorld(IFarLevelServer world) {
        return world.terrainGeneratorInfo().implGenerator() instanceof ChunkGeneratorFlat;
    }

    @FEventHandler(name = "vanilla_generator_rough_superflat")
    public Optional<IFarGeneratorRough> createGeneratorRoughSuperflat(IFarGeneratorRough.CreationEvent event) {
        return isSuperflatWorld(event.world())
                ? Optional.of(new FlatRoughGenerator1_12(event.world(), event.provider()))
                : Optional.empty();
    }

    @FEventHandler(name = "bop_generator_rough_overworld",
            constrain = @Constrain(before = "vanilla_generator_rough_default"))
    public Optional<IFarGeneratorRough> createGeneratorRoughBOP(IFarGeneratorRough.CreationEvent event) {
        if (!BOPWorldSnapshot1_12.isBOPOverworldGenerator(event.world().terrainGeneratorInfo().implGenerator())) {
            return Optional.empty();
        }
        try {
            return Optional.of(new BOPRoughGenerator1_12(event.world(), event.provider()));
        } catch (Throwable t) {
            FP2Core.fp2().log().warn("Failed to create Biomes O' Plenty rough generator for world '%s', falling back to exact generation", t, event.world().id());
            return Optional.empty();
        }
    }

    //Default overworld rough generators

    private static boolean isDefaultOverworld(IFarLevelServer world) {
        //AMPLIFIED is deliberately excluded for now: its per-biome height tweaks happen inside the blend loop,
        //  which our weight helper can't reproduce. Amplified worlds silently fall back to exact generation.
        return world.terrainGeneratorInfo().implGenerator() instanceof ChunkGeneratorOverworld
                && ((WorldServer) world.implLevel()).getWorldInfo().getTerrainType() != WorldType.AMPLIFIED;
    }

    @FEventHandler(name = "vanilla_generator_rough_default")
    public Optional<IFarGeneratorRough> createGeneratorRoughDefault(IFarGeneratorRough.CreationEvent event) {
        if (!isDefaultOverworld(event.world())) {
            return Optional.empty();
        }
        try {
            return Optional.of(new VanillaRoughGenerator1_12(event.world(), event.provider()));
        } catch (IllegalArgumentException e) { //custom BiomeProvider or similar - fall back to exact generation
            return Optional.empty();
        }
    }

    //End rough generators

    private static boolean isEndWorld(IFarLevelServer world) {
        return world.terrainGeneratorInfo().implGenerator() instanceof ChunkGeneratorEnd;
    }

    @FEventHandler(name = "vanilla_generator_rough_end")
    public Optional<IFarGeneratorRough> createGeneratorRoughEnd(IFarGeneratorRough.CreationEvent event) {
        if (!isEndWorld(event.world())) {
            return Optional.empty();
        }
        try {
            return Optional.of(new EndRoughGenerator1_12(event.world(), event.provider()));
        } catch (IllegalArgumentException e) { //custom BiomeProvider or similar - fall back to exact generation
            return Optional.empty();
        }
    }

    //Nether rough generator (opt-in via quality.netherRoughGenerator)

    private static boolean isNetherWorld(IFarLevelServer world) {
        return world.terrainGeneratorInfo().implGenerator() instanceof ChunkGeneratorHell;
    }

    @FEventHandler(name = "vanilla_generator_rough_nether")
    public Optional<IFarGeneratorRough> createGeneratorRoughNether(IFarGeneratorRough.CreationEvent event) {
        if (!FP2Core.fp2().globalConfig().quality().netherRoughGenerator() || !isNetherWorld(event.world())) {
            return Optional.empty();
        }
        try {
            return Optional.of(new NetherRoughGenerator1_12(event.world(), event.provider()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    //tile providers

    @FEventHandler(name = "vanilla_tileprovider")
    public IFarTileProvider createTileProvider(IFarTileProvider.CreationEvent event) {
        return new TileProvider.Vanilla(event.world());
    }

    //texture UVs

    @SideOnly(Side.CLIENT)
    @FEventHandler(name = "vanilla_texuvs_renderquads_water",
            constrain = @Constrain(before = "vanilla_texuvs_renderquads_default"))
    public Optional<List<TextureUVs.PackedBakedQuad>> texUVsRenderQuadsWater(TextureUVs.StateFaceQuadRenderEvent event) {
        IBlockState state = (IBlockState) event.registry().id2state(event.state());
        if (state.getBlock() == Blocks.WATER || state.getBlock() == Blocks.FLOWING_WATER) {
            String spriteName;
            double spriteFactor;
            if (event.direction().z() == 0) { //(POSITIVE|NEGATIVE)_Z
                spriteName = "minecraft:blocks/water_still";
                spriteFactor = 16.0d;
            } else {
                spriteName = "minecraft:blocks/water_flow";
                spriteFactor = 8.0d;
            }

            TextureAtlasSprite sprite = Minecraft.getMinecraft().getTextureMapBlocks().getAtlasSprite(spriteName);
            return Optional.of(Collections.singletonList(new TextureUVs.PackedBakedQuad(
                    sprite.getInterpolatedU(0.0d), sprite.getInterpolatedV(0.0d), sprite.getInterpolatedU(spriteFactor), sprite.getInterpolatedV(spriteFactor), 0.0f)));
        }

        return Optional.empty();
    }

    @SideOnly(Side.CLIENT)
    @FEventHandler(name = "vanilla_texuvs_renderquads_lava",
            constrain = @Constrain(before = "vanilla_texuvs_renderquads_default"))
    public Optional<List<TextureUVs.PackedBakedQuad>> texUVsRenderQuadsLava(TextureUVs.StateFaceQuadRenderEvent event) {
        IBlockState state = (IBlockState) event.registry().id2state(event.state());
        if (state.getBlock() == Blocks.LAVA || state.getBlock() == Blocks.FLOWING_LAVA) {
            String spriteName;
            double spriteFactor;
            if (event.direction().z() == 0) { //(POSITIVE|NEGATIVE)_Z
                spriteName = "minecraft:blocks/lava_still";
                spriteFactor = 16.0d;
            } else {
                spriteName = "minecraft:blocks/lava_flow";
                spriteFactor = 8.0d;
            }

            TextureAtlasSprite sprite = Minecraft.getMinecraft().getTextureMapBlocks().getAtlasSprite(spriteName);
            return Optional.of(Collections.singletonList(new TextureUVs.PackedBakedQuad(
                    sprite.getInterpolatedU(0.0d), sprite.getInterpolatedV(0.0d), sprite.getInterpolatedU(spriteFactor), sprite.getInterpolatedV(spriteFactor), 0.0f)));
        }

        return Optional.empty();
    }

    @SideOnly(Side.CLIENT)
    @FEventHandler(name = "vanilla_texuvs_renderquads_forge_fluid",
            constrain = @Constrain(after = { "vanilla_texuvs_renderquads_water", "vanilla_texuvs_renderquads_lava" },
                    before = "vanilla_texuvs_renderquads_default"))
    public Optional<List<TextureUVs.PackedBakedQuad>> texUVsRenderQuadsForgeFluid(TextureUVs.StateFaceQuadRenderEvent event) {
        IBlockState state = (IBlockState) event.registry().id2state(event.state());
        if (state.getBlock() instanceof IFluidBlock) {
            Fluid fluid = ((IFluidBlock) state.getBlock()).getFluid();
            if (fluid != null) {
                ResourceLocation spriteLoc = event.direction().y() != 0 ? fluid.getStill() : fluid.getFlowing();
                if (spriteLoc == null) {
                    spriteLoc = fluid.getStill() != null ? fluid.getStill() : fluid.getFlowing();
                }
                if (spriteLoc != null) {
                    TextureAtlasSprite sprite = Minecraft.getMinecraft().getTextureMapBlocks().getAtlasSprite(spriteLoc.toString());
                    return Optional.of(Collections.singletonList(new TextureUVs.PackedBakedQuad(
                            sprite.getMinU(), sprite.getMinV(), sprite.getMaxU(), sprite.getMaxV(), 1.0f)));
                }
            }
        }

        return Optional.empty();
    }

    @SideOnly(Side.CLIENT)
    @FEventHandler(name = "ic2_texuvs_renderquads",
            constrain = @Constrain(before = "vanilla_texuvs_renderquads_default"))
    public Optional<List<TextureUVs.PackedBakedQuad>> texUVsRenderQuadsIC2(TextureUVs.StateFaceQuadRenderEvent event) {
        return IC2BlockCompat1_12.texUVsRenderQuads(event);
    }

    @SideOnly(Side.CLIENT)
    @FEventHandler(name = "vanilla_texuvs_renderquads_default")
    public Optional<List<TextureUVs.PackedBakedQuad>> texUVsRenderQuadsDefault(TextureUVs.StateFaceQuadRenderEvent event) {
        IBlockState state = (IBlockState) event.registry().id2state(event.state());
        EnumFacing facing = Util1_12.directionToFacing(event.direction());

        IBakedModel model = Minecraft.getMinecraft().getBlockRendererDispatcher().getBlockModelShapes().getModelForState(state);
        List<BakedQuad> quads = model.getQuads(state, facing, 0L);
        if (quads.isEmpty()) { //the model has no cullfaces for the given facing direction, try to find a matching non-cullface
            for (BakedQuad quad : model.getQuads(state, null, 0L)) {
                if (quad.getFace() == facing) {
                    quads = Collections.singletonList(quad);
                    break;
                }
            }
        }

        //TODO: we could possibly do something using the code from FaceBakery#getFacingFromVertexData(int[]) to find the quad closest to this face, even if it's not
        // an exact match...

        if (!quads.isEmpty()) {
            List<TextureUVs.PackedBakedQuad> out = new ArrayList<>(quads.size());
            for (BakedQuad quad : quads) {
                TextureAtlasSprite sprite = quad.getSprite();
                float tintFactor = quad.getTintIndex() < 0 ? 1.0f : 0.0f;
                out.add(new TextureUVs.PackedBakedQuad(sprite.getMinU(), sprite.getMinV(), sprite.getMaxU(), sprite.getMaxV(), tintFactor));
            }
            return Optional.of(out);
        }

        //Fallback to particle texture for multipart/custom-connection models (e.g. fences/walls with no connected faces)
        TextureAtlasSprite particle = model.getParticleTexture();
        TextureAtlasSprite missing = Minecraft.getMinecraft().getTextureMapBlocks().getMissingSprite();
        if (particle != null && particle != missing) {
            return Optional.of(Collections.singletonList(
                    new TextureUVs.PackedBakedQuad(particle.getMinU(), particle.getMinV(), particle.getMaxU(), particle.getMaxV(), 1.0f)));
        }

        return Optional.empty();
    }
}
