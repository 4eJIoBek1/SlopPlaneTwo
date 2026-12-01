/*
 * Adapted from The MIT License (MIT)
 *
 * Copyright (c) 2020-2025 DaPorkchop_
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

package net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vs;

import lombok.NonNull;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.Loader;

import java.lang.reflect.Field;

import static net.daporkchop.fp2.core.FP2Core.*;

/**
 * Compatibility helper for Valkyrien Skies 1 (1.12.2).
 *
 * <p>Valkyrien Skies 1 stores assembled ships in dedicated "shipyard" chunks inside the same Minecraft world
 * (at {@code chunkX >= CHUNK_X_START - MAX_CHUNK_RADIUS} and {@code chunkZ >= CHUNK_Z_START - MAX_CHUNK_RADIUS},
 * i.e. {@code chunkX >= 318401 && chunkZ >= -1599} by default). Those chunks are created synthetically without
 * running vanilla chunk generation/population or initializing {@code blockBiomeArray} (leaving entries at {@code -1}),
 * and their blocks are rendered in world space by Valkyrien Skies itself rather than at their shipyard coordinates.</p>
 *
 * <p>Filtering shipyard chunks out of FP2's server chunk tracking, indexing, caching, and syncing prevents
 * shipyard chunks from crashing exact generation or polluting FP2's tile storage and LOD invalidation.</p>
 */
public final class ValkyrienSkiesCompat1_12 {
    private static final String MOD_ID = "valkyrienskies";
    private static final String ALLOCATOR_CLASS = "org.valkyrienskies.mod.common.ships.chunk_claims.ShipChunkAllocator";

    // Default constants from ShipChunkAllocator in Valkyrien Skies 1.1.7:
    // CHUNK_X_START = 320000, CHUNK_Z_START = 0, MAX_CHUNK_RADIUS = 1599
    private static final int DEFAULT_MIN_SHIPYARD_CHUNK_X = 320000 - 1599;
    private static final int DEFAULT_MIN_SHIPYARD_CHUNK_Z = -1599;

    private static volatile boolean initialized;
    private static volatile boolean loaded;
    private static volatile int minShipyardChunkX = DEFAULT_MIN_SHIPYARD_CHUNK_X;
    private static volatile int minShipyardChunkZ = DEFAULT_MIN_SHIPYARD_CHUNK_Z;

    private ValkyrienSkiesCompat1_12() {
    }

    private static synchronized void init() {
        if (initialized) {
            return;
        }
        boolean isLoaded = false;
        try {
            isLoaded = Loader.isModLoaded(MOD_ID);
        } catch (Throwable ignored) {
            // In non-Forge / unit-test environments, Loader may not be initialized
        }

        if (isLoaded) {
            int minX = DEFAULT_MIN_SHIPYARD_CHUNK_X;
            int minZ = DEFAULT_MIN_SHIPYARD_CHUNK_Z;
            try {
                Class<?> allocatorClass = Class.forName(ALLOCATOR_CLASS);
                int chunkXStart = readIntConstant(allocatorClass, "CHUNK_X_START", 320000);
                int chunkZStart = readIntConstant(allocatorClass, "CHUNK_Z_START", 0);
                int maxChunkRadius = readIntConstant(allocatorClass, "MAX_CHUNK_RADIUS", 1599);
                minX = chunkXStart - maxChunkRadius;
                minZ = chunkZStart - maxChunkRadius;
            } catch (Throwable t) {
                fp2().log().warn("Valkyrien Skies detected, failed to read ShipChunkAllocator bounds; using defaults (%d, %d)", t, minX, minZ);
            }
            minShipyardChunkX = minX;
            minShipyardChunkZ = minZ;
            loaded = true;
            fp2().log().info("Valkyrien Skies 1 compatibility enabled (shipyard chunks filtered: chunkX >= %d, chunkZ >= %d)", minX, minZ);
        } else {
            loaded = false;
        }

        initialized = true;
    }

    private static int readIntConstant(Class<?> clazz, String fieldName, int fallback) {
        try {
            Field f = clazz.getField(fieldName);
            return f.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static boolean isLoaded() {
        if (!initialized) {
            init();
        }
        return loaded;
    }

    /**
     * Returns {@code true} if Valkyrien Skies 1 is loaded and the given chunk coordinates fall inside
     * the Valkyrien Skies shipyard region.
     */
    public static boolean isChunkInShipyard(int chunkX, int chunkZ) {
        if (!initialized) {
            init();
        }
        return loaded && chunkX >= minShipyardChunkX && chunkZ >= minShipyardChunkZ;
    }

    /**
     * Returns {@code true} if Valkyrien Skies 1 is loaded and the given block coordinates fall inside
     * the Valkyrien Skies shipyard region.
     */
    public static boolean isBlockInShipyard(int blockX, int blockZ) {
        return isChunkInShipyard(blockX >> 4, blockZ >> 4);
    }

    /**
     * Returns {@code true} for Valkyrien Skies / VS Control / VS World {@code MODEL}-typed blocks that should be
     * hidden on FP2 LODs.
     *
     * <p>The 4 {@code EnumBlockRenderType.INVISIBLE} VS Control blocks ({@code physics_infuser},
     * {@code physics_infuser_dummy}, {@code speed_telegraph}, {@code dummy_telegraph}) are already hidden globally
     * by {@code ExtendedStateRegistryData1_12}; this filter hides the remaining non-cube {@code MODEL} blocks
     * (chairs, engines, helm, gearbox, propeller/rudder/compressor parts, etc.) while keeping the 6 plain cube
     * blocks visible on LODs.</p>
     */
    public static boolean isInvisibleLodBlock(@NonNull IBlockState state) {
        if (!isLoaded()) {
            return false;
        }
        ResourceLocation regName = state.getBlock().getRegistryName();
        if (regName == null) {
            return false;
        }
        String domain = regName.getNamespace();
        String path = regName.getPath();
        switch (domain) {
            case MOD_ID:
                return !"vs_water_pump".equals(path);
            case "vs_world":
                return !"valkyrium_ore".equals(path);
            case "vs_control":
                switch (path) {
                    case "compacted_valkyrium":
                    case "network_display":
                    case "gyroscope_stabilizer":
                    case "gyroscope_dampener":
                        return false;
                    default:
                        return true;
                }
            default:
                return false;
        }
    }
}
