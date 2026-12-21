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

package net.daporkchop.fp2.impl.mc.forge1_12_2.client.render;

import lombok.NonNull;
import net.daporkchop.fp2.core.config.FP2Config;
import net.daporkchop.fp2.core.engine.api.ctx.IFarClientContext;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.BeaconBeamCache1_12;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.tileentity.TileEntityBeaconRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBeacon;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;

import java.util.List;

import static net.daporkchop.fp2.core.FP2Core.*;
import static net.daporkchop.fp2.impl.mc.forge1_12_2.compat.of.OFHelper1_12.*;

/**
 * Lightweight client-side render pass for distant beacon beams from the vanilla render boundary up to LoD level 3
 * (inclusive), without baking beams into voxel tiles.
 */
@SideOnly(Side.CLIENT)
public final class BeaconBeamRenderer1_12 {
    /**
     * Maximum LoD level (inclusive) at which distant beacon beams are rendered (L3 = blue in debug coloring).
     */
    private static final int MAX_BEACON_LOD_LEVEL = 3;

    /**
     * Vanilla {@link TileEntityBeacon#getMaxRenderDistanceSquared()} (256 blocks squared).
     */
    private static final double VANILLA_BEACON_MAX_DIST_SQ = 65536.0d;

    private BeaconBeamRenderer1_12() {
    }

    /**
     * Periodically syncs loaded client beacons so newly placed/broken beacons or stained glass blocks update promptly.
     */
    @SideOnly(Side.CLIENT)
    public static final class ClientSync {
        private int tickCounter;

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            if (++this.tickCounter < 20) {
                return;
            }
            this.tickCounter = 0;

            Minecraft mc = Minecraft.getMinecraft();
            if (mc.world != null) {
                BeaconBeamCache1_12.syncLoadedWorldBeacons(mc.world);
            }
        }
    }

    public static void renderLodBeacons(@NonNull Minecraft mc, double partialTicks) {
        World world = mc.world;
        Entity viewEntity = mc.getRenderViewEntity();
        if (world == null || viewEntity == null) {
            return;
        }

        BeaconBeamCache1_12.DimensionBeacons dim = BeaconBeamCache1_12.getDimension(world.provider.getDimension());
        if (dim == null || dim.isEmpty()) {
            return;
        }

        IFarClientContext context = fp2().client().currentPlayer()
                .map(p -> p.activeContext())
                .orElse(null);
        if (context == null) {
            return;
        }

        FP2Config config = context.config();
        int maxLevel = Math.min(MAX_BEACON_LOD_LEVEL, Math.max(0, config.maxLevels() - 1));
        double maxDist = (double) (config.cutoffDistance() << maxLevel);

        double camX = viewEntity.lastTickPosX + (viewEntity.posX - viewEntity.lastTickPosX) * partialTicks;
        double camY = viewEntity.lastTickPosY + (viewEntity.posY - viewEntity.lastTickPosY) * partialTicks;
        double camZ = viewEntity.lastTickPosZ + (viewEntity.posZ - viewEntity.lastTickPosZ) * partialTicks;

        Vec3d lookVec = viewEntity.getLook((float) partialTicks);
        double lookX = mc.gameSettings.thirdPersonView == 2 ? -lookVec.x : lookVec.x;
        double lookY = mc.gameSettings.thirdPersonView == 2 ? -lookVec.y : lookVec.y;
        double lookZ = mc.gameSettings.thirdPersonView == 2 ? -lookVec.z : lookVec.z;

        double totalWorldTime = (double) world.getTotalWorldTime() + partialTicks;
        double angle = totalWorldTime * 0.025d * -1.5d;
        double vScroll = MathHelper.frac(-totalWorldTime * 0.2d - (double) MathHelper.floor(-totalWorldTime * 0.1d));

        //Use of_Config_isShaders() rather than ShaderPackCompat.isActive(): for "(internal)" ProgramBeaconBeam has id 0 so Shaders.useProgram()
        //  returns early without side effects, while any pack that defines gbuffers_beaconbeam (even without gbuffers_terrain) is handled properly.
        boolean shadersActive = of_Config_isShaders();
        Object prevShaderProgram = null;
        boolean started = false;
        BlockPos.MutableBlockPos checkPos = new BlockPos.MutableBlockPos();

        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buf = tessellator.getBuffer();

        float prevLightmapX = OpenGlHelper.lastBrightnessX;
        float prevLightmapY = OpenGlHelper.lastBrightnessY;
        boolean prevLighting = false;
        boolean prevCull = false;
        boolean prevFog = false;
        boolean prevDepth = false;
        boolean prevDepthMask = true;
        boolean prevBlend = false;
        int prevBlendSrcRgb = GL11.GL_SRC_ALPHA;
        int prevBlendDstRgb = GL11.GL_ONE_MINUS_SRC_ALPHA;
        int prevBlendSrcAlpha = GL11.GL_ONE;
        int prevBlendDstAlpha = GL11.GL_ZERO;
        boolean prevAlpha = false;
        int prevTexture = 0;

        try {
            for (List<BeaconBeamCache1_12.BeaconEntry> chunkEntries : dim.allChunkEntries()) {
                for (int i = 0; i < chunkEntries.size(); i++) {
                    BeaconBeamCache1_12.BeaconEntry entry = chunkEntries.get(i);
                    double dx = (entry.x + 0.5d) - camX;
                    double dz = (entry.z + 0.5d) - camZ;
                    double horizMax = Math.max(Math.abs(dx), Math.abs(dz));
                    if (horizMax > maxDist) {
                        continue;
                    }

                    //Cull beams whose entire vertical extent lies strictly behind the camera plane.
                    int totalHeight = 0;
                    for (BeaconBeamCache1_12.BeamSegment seg : entry.segments) {
                        totalHeight += seg.height;
                    }
                    double dyBottom = entry.y - camY;
                    double dyTop = (entry.y + totalHeight) - camY;
                    double maxDot = dx * lookX + dz * lookZ + Math.max(dyBottom * lookY, dyTop * lookY);
                    if (maxDot < -(8.0d + horizMax * 0.002d)) {
                        continue;
                    }

                    double dy = (entry.y + 0.5d) - camY;
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq < VANILLA_BEACON_MAX_DIST_SQ) {
                        Chunk chunk = world.getChunkProvider().getLoadedChunk(entry.x >> 4, entry.z >> 4);
                        if (chunk != null && !chunk.isEmpty()) {
                            checkPos.setPos(entry.x, entry.y, entry.z);
                            TileEntity te = chunk.getTileEntity(checkPos, Chunk.EnumCreateEntityType.CHECK);
                            if (te instanceof TileEntityBeacon && ((TileEntityBeacon) te).shouldBeamRender() > 0.0f) {
                                continue; // vanilla TileEntityBeaconRenderer already draws this beam
                            }
                        }
                    }

                    if (!started) {
                        started = true;
                        prevLighting = GL11.glIsEnabled(GL11.GL_LIGHTING);
                        prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
                        prevFog = GL11.glIsEnabled(GL11.GL_FOG);
                        prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
                        prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
                        prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
                        prevBlendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
                        prevBlendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
                        prevBlendSrcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
                        prevBlendDstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
                        prevAlpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
                        prevTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

                        if (shadersActive) {
                            prevShaderProgram = of_Shaders_activeProgram();
                            of_Shaders_beginBeacon();
                        }
                        mc.getTextureManager().bindTexture(TileEntityBeaconRenderer.TEXTURE_BEACON_BEAM);
                        GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
                        GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
                        GlStateManager.disableLighting();
                        GlStateManager.disableCull();
                        GlStateManager.disableFog();
                        GlStateManager.disableAlpha();
                        GlStateManager.enableDepth();
                        GlStateManager.depthMask(false);
                        GlStateManager.enableBlend();
                        GlStateManager.tryBlendFuncSeparate(
                                GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO);
                        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240.0f, 240.0f);
                        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR);
                    }

                    // Keep a subtle minimum angular width at L2-L3 so distant beams stay crisp instead of flickering out
                    double horizDist = Math.sqrt(dx * dx + dz * dz);
                    double minHalfW = horizDist * 0.0012d;
                    double innerR = Math.max(0.2d, minHalfW);
                    double outerR = Math.max(0.25d, minHalfW * 1.35d);

                    double rx = entry.x - camX;
                    double ryBase = entry.y - camY;
                    double rz = entry.z - camZ;

                    int yOffset = 0;
                    for (BeaconBeamCache1_12.BeamSegment seg : entry.segments) {
                        emitBeamSegment(buf, rx, ryBase + yOffset, rz, seg.height, seg.r, seg.g, seg.b, angle, vScroll, innerR, outerR);
                        yOffset += seg.height;
                    }
                }
            }

            if (started) {
                tessellator.draw();
            }
        } finally {
            if (started) {
                //Restore OptiFine's previous shader program (typically ProgramWater) BEFORE restoring GlStateManager state,
                //  so any alpha/blend lock from ProgramBeaconBeam is released first and ProgramWater's own lock (if any) is re-applied.
                if (shadersActive) {
                    if (prevShaderProgram != null) {
                        of_Shaders_useProgram(prevShaderProgram);
                    } else {
                        of_Shaders_endBeacon();
                    }
                }
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, prevLightmapX, prevLightmapY);
                GlStateManager.bindTexture(prevTexture);
                GlStateManager.depthMask(prevDepthMask);
                GlStateManager.tryBlendFuncSeparate(prevBlendSrcRgb, prevBlendDstRgb, prevBlendSrcAlpha, prevBlendDstAlpha);
                if (prevAlpha) {
                    GlStateManager.enableAlpha();
                } else {
                    GlStateManager.disableAlpha();
                }
                if (prevFog) {
                    GlStateManager.enableFog();
                } else {
                    GlStateManager.disableFog();
                }
                if (prevCull) {
                    GlStateManager.enableCull();
                } else {
                    GlStateManager.disableCull();
                }
                if (prevLighting) {
                    GlStateManager.enableLighting();
                } else {
                    GlStateManager.disableLighting();
                }
                if (prevBlend) {
                    GlStateManager.enableBlend();
                } else {
                    GlStateManager.disableBlend();
                }
                if (prevDepth) {
                    GlStateManager.enableDepth();
                } else {
                    GlStateManager.disableDepth();
                }
            }
        }
    }

    private static void emitBeamSegment(
            BufferBuilder buf,
            double x, double y, double z,
            int height,
            float r, float g, float b,
            double angle, double vScroll,
            double innerR, double outerR) {
        double yTop = y + height;

        // Rotating inner core (matches vanilla TileEntityBeaconRenderer)
        double c1x = 0.5d + Math.cos(angle + 2.356194490192345d) * innerR;
        double c1z = 0.5d + Math.sin(angle + 2.356194490192345d) * innerR;
        double c2x = 0.5d + Math.cos(angle + (Math.PI / 4.0d)) * innerR;
        double c2z = 0.5d + Math.sin(angle + (Math.PI / 4.0d)) * innerR;
        double c3x = 0.5d + Math.cos(angle + 3.9269908169872414d) * innerR;
        double c3z = 0.5d + Math.sin(angle + 3.9269908169872414d) * innerR;
        double c4x = 0.5d + Math.cos(angle + 5.497787143782138d) * innerR;
        double c4z = 0.5d + Math.sin(angle + 5.497787143782138d) * innerR;

        double vBottom = -1.0d + vScroll;
        double vTopInner = (double) height * (0.5d / innerR) + vBottom;

        emitQuad(buf, x + c1x, y, z + c1z, x + c2x, yTop, z + c2z, vBottom, vTopInner, r, g, b, 1.0f);
        emitQuad(buf, x + c4x, y, z + c4z, x + c3x, yTop, z + c3z, vBottom, vTopInner, r, g, b, 1.0f);
        emitQuad(buf, x + c2x, y, z + c2z, x + c4x, yTop, z + c4z, vBottom, vTopInner, r, g, b, 1.0f);
        emitQuad(buf, x + c3x, y, z + c3z, x + c1x, yTop, z + c1z, vBottom, vTopInner, r, g, b, 1.0f);

        // Axis-aligned outer translucent glow
        double oMin = 0.5d - outerR;
        double oMax = 0.5d + outerR;
        double vTopOuter = (double) height + vBottom;

        emitQuad(buf, x + oMin, y, z + oMin, x + oMax, yTop, z + oMin, vBottom, vTopOuter, r, g, b, 0.125f);
        emitQuad(buf, x + oMax, y, z + oMax, x + oMin, yTop, z + oMax, vBottom, vTopOuter, r, g, b, 0.125f);
        emitQuad(buf, x + oMax, y, z + oMin, x + oMax, yTop, z + oMax, vBottom, vTopOuter, r, g, b, 0.125f);
        emitQuad(buf, x + oMin, y, z + oMax, x + oMin, yTop, z + oMin, vBottom, vTopOuter, r, g, b, 0.125f);
    }

    private static void emitQuad(
            BufferBuilder buf,
            double x0, double y0, double z0,
            double x1, double y1, double z1,
            double v0, double v1,
            float r, float g, float b, float a) {
        buf.pos(x0, y1, z0).tex(1.0d, v1).color(r, g, b, a).endVertex();
        buf.pos(x0, y0, z0).tex(1.0d, v0).color(r, g, b, a).endVertex();
        buf.pos(x1, y0, z1).tex(0.0d, v0).color(r, g, b, a).endVertex();
        buf.pos(x1, y1, z1).tex(0.0d, v1).color(r, g, b, a).endVertex();
    }
}
