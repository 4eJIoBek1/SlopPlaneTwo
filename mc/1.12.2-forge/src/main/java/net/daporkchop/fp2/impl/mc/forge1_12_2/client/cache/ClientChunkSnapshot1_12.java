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

package net.daporkchop.fp2.impl.mc.forge1_12_2.client.cache;

import lombok.Getter;
import lombok.NonNull;
import net.daporkchop.fp2.api.util.math.IntAxisAlignedBB;
import net.daporkchop.fp2.api.world.level.BlockLevelConstants;
import net.daporkchop.fp2.api.world.level.FBlockLevel;
import net.daporkchop.fp2.api.world.level.GenerationNotAllowedException;
import net.daporkchop.fp2.api.world.registry.FExtendedStateRegistryData;
import net.daporkchop.fp2.api.world.registry.FGameRegistry;
import net.daporkchop.fp2.core.client.cache.ClientWorldFingerprintIndex;
import net.daporkchop.fp2.impl.mc.forge1_12_2.compat.vanilla.FastRegistry;
import net.daporkchop.fp2.impl.mc.forge1_12_2.world.registry.GameRegistry1_12;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.DimensionType;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.util.Arrays;

/**
 * Immutable, thread-safe snapshot of a client-side {@link Chunk}, captured on the client thread and processed off-thread
 * by {@link ClientOnlyTileEngine1_12}.
 */
@SideOnly(Side.CLIENT)
@Getter
public final class ClientChunkSnapshot1_12 {
    private static final int[] SURFACE_SAMPLE_X = { 2, 6, 10, 14, 2, 6, 10, 14 };
    private static final int[] SURFACE_SAMPLE_Z = { 2, 2, 2, 2, 10, 10, 10, 10 };
    private static final int[] BEDROCK_SAMPLE_X = { 1, 5, 9, 13, 1, 5, 9, 13, 3, 7, 11, 15, 3, 7, 11, 15 };
    private static final int[] BEDROCK_SAMPLE_Z = { 1, 1, 1, 1, 5, 5, 5, 5, 9, 9, 9, 9, 13, 13, 13, 13 };

    public static final class SectionSnapshot {
        final int[] stateIds;
        final byte[] blockLight;
        final byte[] skyLight;

        SectionSnapshot(int[] stateIds, byte[] blockLight, byte[] skyLight) {
            this.stateIds = stateIds;
            this.blockLight = blockLight;
            this.skyLight = skyLight;
        }

        int stateId(int lx, int ly, int lz) {
            return this.stateIds != null ? this.stateIds[(ly << 8) | (lz << 4) | lx] : 0;
        }

        int blockLight(int lx, int ly, int lz) {
            return this.blockLight != null ? readNibble(this.blockLight, (ly << 8) | (lz << 4) | lx) : 0;
        }

        int skyLight(int lx, int ly, int lz) {
            return this.skyLight != null ? readNibble(this.skyLight, (ly << 8) | (lz << 4) | lx) : 0;
        }

        private static int readNibble(byte[] data, int idx) {
            int b = data[idx >> 1] & 0xFF;
            return (idx & 1) == 0 ? (b & 0x0F) : (b >>> 4);
        }
    }

    private final int cx;
    private final int cz;
    private final int worldHeight;
    private final boolean hasSkyLight;
    private final boolean allowEmptySectionSky;
    private final int[] biomeIds; // 256 resolved FP2 registry biome IDs indexed by (lz << 4) | lx
    private final int[] heightMap; // 256 entries indexed by (lz << 4) | lx
    private final SectionSnapshot[] sections; // length 16; null for empty sections
    private final int nonEmptySectionMask;
    private final ClientWorldFingerprintIndex.ChunkFingerprint fingerprint;

    private ClientChunkSnapshot1_12(
            int cx, int cz, int worldHeight,
            boolean hasSkyLight, boolean allowEmptySectionSky,
            int[] biomeIds, int[] heightMap, SectionSnapshot[] sections,
            int nonEmptySectionMask,
            ClientWorldFingerprintIndex.ChunkFingerprint fingerprint) {
        this.cx = cx;
        this.cz = cz;
        this.worldHeight = worldHeight;
        this.hasSkyLight = hasSkyLight;
        this.allowEmptySectionSky = allowEmptySectionSky;
        this.biomeIds = biomeIds;
        this.heightMap = heightMap;
        this.sections = sections;
        this.nonEmptySectionMask = nonEmptySectionMask;
        this.fingerprint = fingerprint;
    }

    /**
     * Captures an immutable snapshot of {@code chunk}. Must be called on the client thread.
     */
    public static ClientChunkSnapshot1_12 capture(@NonNull World world, @NonNull Chunk chunk, @NonNull FGameRegistry registry) {
        WorldProvider provider = world.provider;
        boolean hasSkyLight = provider.hasSkyLight();
        boolean allowEmptySectionSky = hasSkyLight || provider.isNether() || provider.getDimensionType() == DimensionType.NETHER;
        int worldHeight = world.getHeight();

        byte[] rawBiomes = chunk.getBiomeArray();
        int[] biomeIds = new int[256];
        int plainsId = registry.biome2id(Biomes.PLAINS);
        for (int i = 0; i < 256; i++) {
            int rawId = rawBiomes[i] & 0xFF;
            if (rawId == 255) {
                biomeIds[i] = plainsId;
            } else {
                Biome biome = FastRegistry.getBiome(rawId, Biomes.PLAINS);
                biomeIds[i] = registry.biome2id(biome);
            }
        }

        int[] heightMap = Arrays.copyOf(chunk.getHeightMap(), 256);

        ExtendedBlockStorage[] rawSections = chunk.getBlockStorageArray();
        int sectionCount = Math.min(rawSections.length, 16);
        SectionSnapshot[] sections = new SectionSnapshot[sectionCount];
        int nonEmptyMask = 0;

        IBlockState airState = Blocks.AIR.getDefaultState();
        int airStateId = registry.state2id(airState);
        int bedrockStateId = registry.state2id(Blocks.BEDROCK.getDefaultState());

        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        int baseX = chunk.x << 4;
        int baseZ = chunk.z << 4;

        for (int sy = 0; sy < sectionCount; sy++) {
            ExtendedBlockStorage ebs = rawSections[sy];
            if (ebs == null) {
                continue;
            }

            int[] stateIds = null;
            boolean anyNonAir = false;
            if (!ebs.isEmpty()) {
                int[] buf = new int[4096];
                int baseY = sy << 4;

                for (int ly = 0; ly < 16; ly++) {
                    int wy = baseY + ly;
                    int yOff = ly << 8;
                    for (int lz = 0; lz < 16; lz++) {
                        int wz = baseZ + lz;
                        int yzOff = yOff | (lz << 4);
                        for (int lx = 0; lx < 16; lx++) {
                            IBlockState state = ebs.get(lx, ly, lz);
                            if (state == airState) {
                                buf[yzOff | lx] = airStateId;
                                continue;
                            }
                            anyNonAir = true;
                            mutablePos.setPos(baseX + lx, wy, wz);
                            IBlockState actual;
                            try {
                                actual = state.getActualState(world, mutablePos);
                            } catch (Throwable ignored) {
                                actual = state;
                            }
                            int id = registry.state2id(actual);
                            buf[yzOff | lx] = id >= 0 ? id : airStateId;
                        }
                    }
                }
                if (anyNonAir) {
                    stateIds = buf;
                    nonEmptyMask |= (1 << sy);
                }
            }

            // Always preserve light nibbles for non-null ExtendedBlockStorage sections (even air-only ones):
            // sections directly above torches/lava or beneath overhangs/caves carry valid blockLight/skyLight.
            NibbleArray bl = ebs.getBlockLight();
            byte[] blockLightCopy = bl != null && bl.getData() != null ? Arrays.copyOf(bl.getData(), bl.getData().length) : null;
            NibbleArray sl = hasSkyLight ? ebs.getSkyLight() : null;
            byte[] skyLightCopy = sl != null && sl.getData() != null ? Arrays.copyOf(sl.getData(), sl.getData().length) : null;

            sections[sy] = new SectionSnapshot(stateIds, blockLightCopy, skyLightCopy);
        }

        ClientWorldFingerprintIndex.ChunkFingerprint fp = computeFingerprint(
                chunk.x, chunk.z, sections, registry.extendedStateRegistryData(), bedrockStateId);

        return new ClientChunkSnapshot1_12(
                chunk.x, chunk.z, worldHeight,
                hasSkyLight, allowEmptySectionSky,
                biomeIds, heightMap, sections, nonEmptyMask, fp);
    }

    private static ClientWorldFingerprintIndex.ChunkFingerprint computeFingerprint(
            int cx, int cz,
            SectionSnapshot[] sections,
            FExtendedStateRegistryData stateData,
            int bedrockStateId) {
        long surfaceSig = 0L;
        for (int i = 0; i < 8; i++) {
            int lx = SURFACE_SAMPLE_X[i];
            int lz = SURFACE_SAMPLE_Z[i];
            int sample = 0;
            OUTER_TOP:
            for (int sy = sections.length - 1; sy >= 0; sy--) {
                SectionSnapshot sec = sections[sy];
                if (sec == null || sec.stateIds == null) {
                    continue;
                }
                int baseY = sy << 4;
                for (int ly = 15; ly >= 0; ly--) {
                    int id = sec.stateId(lx, ly, lz);
                    if (id != 0 && stateData.type(id) == BlockLevelConstants.BLOCK_TYPE_OPAQUE) {
                        sample = ClientWorldFingerprintIndex.packColumnSample(baseY + ly, id);
                        break OUTER_TOP;
                    }
                }
            }
            surfaceSig |= ((long) sample & 0xFFL) << (i << 3);
        }

        // Check bedrock pattern at Y=1..4 (seed-specific, virtually immutable in Overworld & Nether)
        long bedrockMask = 0L;
        int bedrockCount = 0;
        SectionSnapshot sec0 = sections.length > 0 ? sections[0] : null;
        if (sec0 != null && bedrockStateId > 0) {
            int bit = 0;
            for (int y = 1; y <= 4; y++) {
                for (int i = 0; i < 16; i++, bit++) {
                    if (sec0.stateId(BEDROCK_SAMPLE_X[i], y, BEDROCK_SAMPLE_Z[i]) == bedrockStateId) {
                        bedrockMask |= (1L << bit);
                        bedrockCount++;
                    }
                }
            }
        }

        if (bedrockCount >= 4) {
            return new ClientWorldFingerprintIndex.ChunkFingerprint(cx, cz, surfaceSig, bedrockMask, true);
        }

        // No bedrock (End / Skyblock / Void Lobby / custom terrain): sample lowest opaque blocks
        long deepSig = 0L;
        for (int i = 0; i < 8; i++) {
            int lx = SURFACE_SAMPLE_X[i];
            int lz = SURFACE_SAMPLE_Z[i];
            int sample = 0;
            OUTER_BOT:
            for (int sy = 0; sy < sections.length; sy++) {
                SectionSnapshot sec = sections[sy];
                if (sec == null || sec.stateIds == null) {
                    continue;
                }
                int baseY = sy << 4;
                for (int ly = 0; ly < 16; ly++) {
                    int id = sec.stateId(lx, ly, lz);
                    if (id != 0 && stateData.type(id) == BlockLevelConstants.BLOCK_TYPE_OPAQUE) {
                        sample = ClientWorldFingerprintIndex.packColumnSample(baseY + ly, id);
                        break OUTER_BOT;
                    }
                }
            }
            deepSig |= ((long) sample & 0xFFL) << (i << 3);
        }
        return new ClientWorldFingerprintIndex.ChunkFingerprint(cx, cz, surfaceSig, deepSig, false);
    }

    int getStateId(int lx, int y, int lz) {
        if (y < 0 || y >= this.worldHeight) {
            return 0;
        }
        int sy = y >> 4;
        if (sy < 0 || sy >= this.sections.length) {
            return 0;
        }
        SectionSnapshot sec = this.sections[sy];
        return sec != null ? sec.stateId(lx, y & 15, lz) : 0;
    }

    int getBiomeId(int lx, int lz) {
        return this.biomeIds[(lz << 4) | lx];
    }

    byte getPackedLight(int lx, int y, int lz) {
        if (y < 0) {
            return BlockLevelConstants.packLight(0, 0);
        }
        if (y >= this.worldHeight) {
            return this.allowEmptySectionSky
                    ? BlockLevelConstants.packLight(EnumSkyBlock.SKY.defaultLightValue, 0)
                    : BlockLevelConstants.packLight(0, 0);
        }
        int sy = y >> 4;
        SectionSnapshot sec = (sy >= 0 && sy < this.sections.length) ? this.sections[sy] : null;
        int skyLight;
        int blockLight;
        if (sec == null) {
            skyLight = this.allowEmptySectionSky && y >= this.heightMap[(lz << 4) | lx]
                    ? EnumSkyBlock.SKY.defaultLightValue
                    : 0;
            blockLight = 0;
        } else {
            int ly = y & 15;
            skyLight = this.hasSkyLight ? sec.skyLight(lx, ly, lz) : 0;
            blockLight = sec.blockLight(lx, ly, lz);
        }
        return BlockLevelConstants.packLight(skyLight, blockLight);
    }

    /**
     * Lightweight {@link FBlockLevel} backed by a 2x2 quad of immutable {@link ClientChunkSnapshot1_12}s
     * covering {@code (tileX - 1 .. tileX, tileZ - 1 .. tileZ)} for {@link net.daporkchop.fp2.core.engine.server.gen.exact.VanillaVoxelGenerator}.
     */
    public static final class QuadBlockLevel implements FBlockLevel {
        private final FGameRegistry registry;
        private final IntAxisAlignedBB dataLimits;
        private final int tileX;
        private final int tileZ;
        private final ClientChunkSnapshot1_12 c00; // (tileX - 1, tileZ - 1)
        private final ClientChunkSnapshot1_12 c01; // (tileX - 1, tileZ)
        private final ClientChunkSnapshot1_12 c10; // (tileX, tileZ - 1)
        private final ClientChunkSnapshot1_12 c11; // (tileX, tileZ)

        public QuadBlockLevel(
                @NonNull FGameRegistry registry,
                @NonNull IntAxisAlignedBB dataLimits,
                int tileX, int tileZ,
                @NonNull ClientChunkSnapshot1_12 c00,
                @NonNull ClientChunkSnapshot1_12 c01,
                @NonNull ClientChunkSnapshot1_12 c10,
                @NonNull ClientChunkSnapshot1_12 c11) {
            this.registry = registry;
            this.dataLimits = dataLimits;
            this.tileX = tileX;
            this.tileZ = tileZ;
            this.c00 = c00;
            this.c01 = c01;
            this.c10 = c10;
            this.c11 = c11;
        }

        private ClientChunkSnapshot1_12 chunkFor(int x, int z) {
            int cx = x >> 4;
            int cz = z >> 4;
            if (cx == this.tileX) {
                return cz == this.tileZ ? this.c11 : (cz == this.tileZ - 1 ? this.c10 : null);
            } else if (cx == this.tileX - 1) {
                return cz == this.tileZ ? this.c01 : (cz == this.tileZ - 1 ? this.c00 : null);
            }
            return null;
        }

        @Override
        public void close() {
        }

        @Override
        public FGameRegistry registry() {
            return this.registry;
        }

        @Override
        public boolean generationAllowed() {
            return false;
        }

        @Override
        public IntAxisAlignedBB dataLimits() {
            return this.dataLimits;
        }

        @Override
        public boolean containsAnyData(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            return true;
        }

        @Override
        public int getState(int x, int y, int z) throws GenerationNotAllowedException {
            ClientChunkSnapshot1_12 chunk = this.chunkFor(x, z);
            if (chunk == null) {
                return 0;
            }
            return chunk.getStateId(x & 15, y, z & 15);
        }

        @Override
        public int getBiome(int x, int y, int z) throws GenerationNotAllowedException {
            ClientChunkSnapshot1_12 chunk = this.chunkFor(x, z);
            if (chunk == null) {
                return 0;
            }
            return chunk.getBiomeId(x & 15, z & 15);
        }

        @Override
        public byte getLight(int x, int y, int z) throws GenerationNotAllowedException {
            ClientChunkSnapshot1_12 chunk = this.chunkFor(x, z);
            if (chunk == null) {
                return y >= this.dataLimits.maxY()
                        ? BlockLevelConstants.packLight(15, 0)
                        : BlockLevelConstants.packLight(0, 0);
            }
            return chunk.getPackedLight(x & 15, y, z & 15);
        }

        @Override
        public void multiGetDense(
                int originX, int originY, int originZ,
                int sizeX, int sizeY, int sizeZ,
                int[] states, int statesOff,
                int[] biomes, int biomesOff,
                byte[] lights, int lightsOff) throws GenerationNotAllowedException {
            BlockLevelConstants.validateDenseGridBounds(originX, originY, originZ, sizeX, sizeY, sizeZ);
            if (states == null && biomes == null && lights == null) {
                return;
            }

            int i = 0;
            for (int dx = 0; dx < sizeX; dx++) {
                int wx = originX + dx;
                int lx = wx & 15;
                int cx = wx >> 4;
                ClientChunkSnapshot1_12 colZ0 = cx == this.tileX ? this.c10 : (cx == this.tileX - 1 ? this.c00 : null);
                ClientChunkSnapshot1_12 colZ1 = cx == this.tileX ? this.c11 : (cx == this.tileX - 1 ? this.c01 : null);

                for (int dy = 0; dy < sizeY; dy++) {
                    int wy = originY + dy;
                    for (int dz = 0; dz < sizeZ; dz++, i++) {
                        int wz = originZ + dz;
                        int lz = wz & 15;
                        int cz = wz >> 4;
                        ClientChunkSnapshot1_12 chunk = cz == this.tileZ ? colZ1 : (cz == this.tileZ - 1 ? colZ0 : null);
                        if (chunk == null) {
                            if (states != null) {
                                states[statesOff + i] = 0;
                            }
                            if (biomes != null) {
                                biomes[biomesOff + i] = 0;
                            }
                            if (lights != null) {
                                lights[lightsOff + i] = wy >= this.dataLimits.maxY()
                                        ? BlockLevelConstants.packLight(15, 0)
                                        : BlockLevelConstants.packLight(0, 0);
                            }
                        } else {
                            if (states != null) {
                                states[statesOff + i] = chunk.getStateId(lx, wy, lz);
                            }
                            if (biomes != null) {
                                biomes[biomesOff + i] = chunk.getBiomeId(lx, lz);
                            }
                            if (lights != null) {
                                lights[lightsOff + i] = chunk.getPackedLight(lx, wy, lz);
                            }
                        }
                    }
                }
            }
        }
    }
}
