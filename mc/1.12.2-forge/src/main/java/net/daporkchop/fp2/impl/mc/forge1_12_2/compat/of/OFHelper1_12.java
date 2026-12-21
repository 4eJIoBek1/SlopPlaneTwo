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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.of;

import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.experimental.UtilityClass;
import net.daporkchop.lib.common.util.PorkUtil;
import net.daporkchop.lib.unsafe.PUnsafe;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.util.BlockRenderLayer;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;

import static net.daporkchop.fp2.core.FP2Core.*;
import static net.daporkchop.lib.common.util.PorkUtil.*;

/**
 * Optifine compatibility code.
 *
 * @author DaPorkchop_
 */
@UtilityClass
@SideOnly(Side.CLIENT)
public class OFHelper1_12 {
    //TODO: make intellij stop rearranging this class somehow

    public static final boolean OF;
    public static final String OF_VERSION;

    static { //copy/pasted from io.github.opencubicchunks.cubicchunks.core.asm.CubicChunksMixinLoader
        String ofVersion = null;
        try {
            Class<?> optifineInstallerClass = Class.forName("optifine.Installer");
            Method getVersionHandler = optifineInstallerClass.getMethod("getOptiFineVersion");
            ofVersion = ((String) getVersionHandler.invoke(null));
            ofVersion = ofVersion.replace("_pre", "");
            ofVersion = ofVersion.substring(ofVersion.length() - 2);

            fp2().log().info("Detected Optifine version: %s", ofVersion);
        } catch (ClassNotFoundException e) {
            fp2().log().info("No Optifine detected");
        } catch (Exception e) {
            ofVersion = "E1";
            fp2().log().error("Optifine detected, but could not detect version. It may not work. Assuming Optifine E1...", e);
        } finally {
            OF_VERSION = ofVersion;
            OF = ofVersion != null;
        }
    }

    public static final int OF_DEFAULT = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "DEFAULT").getInt();
    public static final int OF_FAST = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "FAST").getInt();
    public static final int OF_FANCY = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "FANCY").getInt();
    public static final int OF_OFF = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "OFF").getInt();
    public static final int OF_SMART = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "SMART").getInt();
    public static final int OF_ANIM_ON = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "ANIM_ON").getInt();
    public static final int OF_ANIM_GENERATED = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "ANIM_GENERATED").getInt();
    public static final int OF_ANIM_OFF = !OF ? -1 : PUnsafe.pork_getStaticField(GameSettings.class, "ANIM_OFF").getInt();

    public static final long OF_AALEVEL_OFFSET = !OF ? -1L : PUnsafe.pork_getOffset(GameSettings.class, "ofAaLevel");
    public static final long OF_FASTRENDER_OFFSET = !OF ? -1L : PUnsafe.pork_getOffset(GameSettings.class, "ofFastRender");
    public static final long OF_FOGTYPE_OFFSET = !OF ? -1L : PUnsafe.pork_getOffset(GameSettings.class, "ofFogType");
    public static final long OF_BETTERGRASS_OFFSET = !OF ? -1L : PUnsafe.pork_getOffset(GameSettings.class, "ofBetterGrass");

    public static final long OF_ENTITYRENDERER_FOGSTANDARD_OFFSET = !OF ? -1L : PUnsafe.pork_getOffset(EntityRenderer.class, "fogStandard");

    public static final int OF_SHADERS_ENTITYATTRIB = 10;
    public static final int OF_SHADERS_MIDTEXCOORDATTRIB = 11;
    public static final int OF_SHADERS_TANGENTATTRIB = 12;

    private static final MethodHandle OF_CONFIG_ISSHADERS = !OF ? null : staticHandle("Config", boolean.class, "isShaders");

    private static final MethodHandle OF_SHADERSRENDER_BEGINTERRAINSOLID = !OF ? null : staticHandle("net.optifine.shaders.ShadersRender", void.class, "beginTerrainSolid");
    private static final MethodHandle OF_SHADERSRENDER_BEGINTERRAINCUTOUTMIPPED = !OF ? null : staticHandle("net.optifine.shaders.ShadersRender", void.class, "beginTerrainCutoutMipped");
    private static final MethodHandle OF_SHADERSRENDER_BEGINTERRAINCUTOUT = !OF ? null : staticHandle("net.optifine.shaders.ShadersRender", void.class, "beginTerrainCutout");
    private static final MethodHandle OF_SHADERSRENDER_ENDTERRAIN = !OF ? null : staticHandle("net.optifine.shaders.ShadersRender", void.class, "endTerrain");
    private static final MethodHandle OF_SHADERSRENDER_PRERENDERCHUNKLAYER = !OF ? null : staticHandle("net.optifine.shaders.ShadersRender", void.class, "preRenderChunkLayer", BlockRenderLayer.class);
    private static final MethodHandle OF_SHADERSRENDER_POSTRENDERCHUNKLAYER = !OF ? null : staticHandle("net.optifine.shaders.ShadersRender", void.class, "postRenderChunkLayer", BlockRenderLayer.class);
    private static final MethodHandle OF_SHADERS_BEGINWATER = !OF ? null : staticHandle("net.optifine.shaders.Shaders", void.class, "beginWater");
    private static final MethodHandle OF_SHADERS_ENDWATER = !OF ? null : staticHandle("net.optifine.shaders.Shaders", void.class, "endWater");
    private static final MethodHandle OF_SHADERS_BEGINBEACON = !OF ? null : staticHandle("net.optifine.shaders.Shaders", void.class, "beginBeacon");
    private static final MethodHandle OF_SHADERS_ENDBEACON = !OF ? null : staticHandle("net.optifine.shaders.Shaders", void.class, "endBeacon");

    private static final Field OF_SHADERS_ISSHADOWPASS_FIELD = !OF ? null : field("net.optifine.shaders.Shaders", "isShadowPass");
    private static final Field OF_SHADERS_ACTIVEPROGRAM_FIELD = !OF ? null : field("net.optifine.shaders.Shaders", "activeProgram");
    private static final Field OF_SHADERS_PROGRAMSHADOW_FIELD = !OF ? null : field("net.optifine.shaders.Shaders", "ProgramShadow");
    private static final Field OF_SHADERS_PROGRAMWATER_FIELD = !OF ? null : field("net.optifine.shaders.Shaders", "ProgramWater");
    private static final Field OF_SHADERS_PROGRAMTERRAIN_FIELD = !OF ? null : field("net.optifine.shaders.Shaders", "ProgramTerrain");
    private static final MethodHandle OF_SHADERS_USEPROGRAM = !OF ? null : staticHandle("net.optifine.shaders.Shaders", void.class, "useProgram", "net.optifine.shaders.Program").asType(MethodType.methodType(void.class, Object.class));
    private static final Method OF_PROGRAM_GETID = !OF ? null : method("net.optifine.shaders.Program", "getId");
    private static final MethodHandle OF_BLOCKALIASES_GETBLOCKALIASID = !OF ? null : staticHandle("net.optifine.shaders.BlockAliases", int.class, "getBlockAliasId", int.class, int.class);
    private static final MethodHandle OF_SHADERS_ISOLDLIGHTING = !OF ? null : staticHandle("net.optifine.shaders.Shaders", boolean.class, "isOldLighting");

    public static final String OF_DEFINE_SHADERS = "OPTIFINE_SHADERS";

    @SneakyThrows(Throwable.class)
    public static boolean of_Config_isShaders() {
        return OF && (boolean) OF_CONFIG_ISSHADERS.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_ShadersRender_beginTerrainSolid() {
        OF_SHADERSRENDER_BEGINTERRAINSOLID.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_ShadersRender_beginTerrainCutoutMipped() {
        OF_SHADERSRENDER_BEGINTERRAINCUTOUTMIPPED.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_ShadersRender_beginTerrainCutout() {
        OF_SHADERSRENDER_BEGINTERRAINCUTOUT.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_ShadersRender_endTerrain() {
        OF_SHADERSRENDER_ENDTERRAIN.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_ShadersRender_preRenderChunkLayer(BlockRenderLayer layer) {
        OF_SHADERSRENDER_PRERENDERCHUNKLAYER.invokeExact(layer);
    }

    @SneakyThrows(Throwable.class)
    public static void of_ShadersRender_postRenderChunkLayer(BlockRenderLayer layer) {
        OF_SHADERSRENDER_POSTRENDERCHUNKLAYER.invokeExact(layer);
    }

    @SneakyThrows(Throwable.class)
    public static void of_Shaders_beginWater() {
        OF_SHADERS_BEGINWATER.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_Shaders_endWater() {
        OF_SHADERS_ENDWATER.invokeExact();
    }

    @SneakyThrows(Throwable.class)
    public static void of_Shaders_beginBeacon() {
        if (OF && OF_SHADERS_BEGINBEACON != null) {
            OF_SHADERS_BEGINBEACON.invokeExact();
        }
    }

    @SneakyThrows(Throwable.class)
    public static void of_Shaders_endBeacon() {
        if (OF && OF_SHADERS_ENDBEACON != null) {
            OF_SHADERS_ENDBEACON.invokeExact();
        }
    }

    /**
     * @return OptiFine's currently active {@code Program} object, or {@code null} if OptiFine isn't available
     */
    public static Object of_Shaders_activeProgram() {
        if (!OF || OF_SHADERS_ACTIVEPROGRAM_FIELD == null) {
            return null;
        }
        try {
            return OF_SHADERS_ACTIVEPROGRAM_FIELD.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * @return OptiFine's {@code Shaders.ProgramTerrain} object, or {@code null} if OptiFine isn't available
     */
    public static Object of_Shaders_programTerrain() {
        if (!OF || OF_SHADERS_PROGRAMTERRAIN_FIELD == null) {
            return null;
        }
        try {
            return OF_SHADERS_PROGRAMTERRAIN_FIELD.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Switches OptiFine's active shader program via {@code Shaders.useProgram(Program)}.
     */
    @SneakyThrows(Throwable.class)
    public static void of_Shaders_useProgram(Object program) {
        if (OF && OF_SHADERS_USEPROGRAM != null && program != null) {
            OF_SHADERS_USEPROGRAM.invokeExact(program);
        }
    }

    @SneakyThrows(Throwable.class)
    public static int of_BlockAliases_getBlockAliasId(int blockId, int metadata) {
        if (!OF || OF_BLOCKALIASES_GETBLOCKALIASID == null) {
            return blockId;
        }
        return (int) OF_BLOCKALIASES_GETBLOCKALIASID.invokeExact(blockId, metadata);
    }

    /**
     * @return whether Optifine is currently rendering the shadow map
     */
    @SneakyThrows(Throwable.class)
    public static boolean of_Shaders_isShadowPass() {
        return OF && OF_SHADERS_ISSHADOWPASS_FIELD.getBoolean(null);
    }

    /**
     * @return the OpenGL program ID of the shader pack's shadow shader program, or a non-positive value if no shadow program is available
     */
    public static int of_Shaders_programShadowId() {
        if (!OF) {
            return -1;
        }
        try {
            Object program = OF_SHADERS_PROGRAMSHADOW_FIELD.get(null);
            return program == null ? -1 : (int) OF_PROGRAM_GETID.invoke(program);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * @return whether vanilla per-face diffuse shading ("old lighting") is enabled for the active shader pack
     */
    @SneakyThrows(Throwable.class)
    public static boolean of_Shaders_isOldLighting() {
        return !OF || (boolean) OF_SHADERS_ISOLDLIGHTING.invokeExact();
    }

    /**
     * @return the OpenGL program ID of the shader pack's water shader program, or a non-positive value if no water program is available
     */
    public static int of_Shaders_programWaterId() {
        if (!OF) {
            return -1;
        }
        try {
            Object program = OF_SHADERS_PROGRAMWATER_FIELD.get(null);
            return program == null ? -1 : (int) OF_PROGRAM_GETID.invoke(program);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Gets the id of Optifine's terrain shader program.
     *
     * @return the program's OpenGL id, or {@code 0} if the program isn't available (e.g. Optifine's {@code (internal)} pack, which doesn't contain any
     * shader sources, or a pack whose terrain program failed to compile), or {@code -1} if Optifine isn't available
     */
    public static int of_Shaders_programTerrainId() {
        if (!OF) {
            return -1;
        }
        try {
            Object program = OF_SHADERS_PROGRAMTERRAIN_FIELD.get(null);
            return program == null ? -1 : (int) OF_PROGRAM_GETID.invoke(program);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static Class<?> toClass(@NonNull Object in) {
        if (in instanceof Class) {
            return uncheckedCast(in);
        } else if (in instanceof String) {
            return PorkUtil.classForName((String) in);
        } else {
            throw new IllegalArgumentException(PorkUtil.className(in));
        }
    }

    private static Field field(@NonNull Object clazz, @NonNull String name) {
        try {
            return toClass(clazz).getField(name);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    private static MethodHandle staticHandle(@NonNull Object clazz, @NonNull Object returnType, @NonNull String name, @NonNull Object... params) {
        try {
            MethodType type = MethodType.methodType(toClass(returnType), Arrays.stream(params).map(OFHelper1_12::toClass).toArray(Class[]::new));
            return MethodHandles.lookup().findStatic(toClass(clazz), name, type);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    private static Method method(@NonNull Object clazz, @NonNull String name) {
        try {
            return toClass(clazz).getMethod(name);
        } catch (NoSuchMethodException e) {
            throw new RuntimeException(e);
        }
    }
}
