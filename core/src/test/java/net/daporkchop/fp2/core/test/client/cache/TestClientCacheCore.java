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

package net.daporkchop.fp2.core.test.client.cache;

import net.daporkchop.fp2.core.client.cache.ClientWorldFingerprintIndex;
import net.daporkchop.fp2.core.client.cache.ClientWorldFingerprintIndex.ChunkFingerprint;
import net.daporkchop.fp2.core.client.cache.ClientWorldFingerprintIndex.SpawnPoint;
import net.daporkchop.fp2.core.client.cache.ServerCachePaths;
import net.daporkchop.fp2.core.config.FP2Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for client-only multiplayer caching config, path sanitization, and proxy multi-world fingerprinting.
 */
public class TestClientCacheCore {
    @Test
    public void testConfigDefaultsRoundtripAndMerge() {
        FP2Config def = FP2Config.DEFAULT_CONFIG;
        assertTrue(def.clientSideCaching(), "clientSideCaching should default to true");

        // Legacy config JSON lacking clientSideCaching should default to true via private constructor
        String legacyJson = FP2Config.toJson(def).replace("\"clientSideCaching\":true,", "").replace(",\"clientSideCaching\":true", "");
        assertFalse(legacyJson.contains("clientSideCaching"));
        FP2Config parsedLegacy = FP2Config.fromJson(legacyJson);
        assertNotNull(parsedLegacy);
        assertTrue(parsedLegacy.clientSideCaching());

        // Disabled roundtrip + clone + merge
        FP2Config disabled = def.withClientSideCaching(false);
        assertFalse(disabled.clientSideCaching());
        assertFalse(disabled.clone().clientSideCaching());
        assertFalse(FP2Config.fromJson(FP2Config.toJson(disabled)).clientSideCaching());
        assertFalse(FP2Config.merge(def, disabled).clientSideCaching());
        assertTrue(FP2Config.merge(disabled, def).clientSideCaching());
    }

    @Test
    public void testServerCachePathSanitization() {
        assertEquals("2b2t.org", ServerCachePaths.resolveServerKey("2B2T.ORG", null, false));
        assertEquals("2b2t.org", ServerCachePaths.resolveServerKey("2b2t.org:25565", null, false));
        assertEquals("play.example.com_25566", ServerCachePaths.resolveServerKey("play.example.com:25566", null, false));
        assertEquals("1", ServerCachePaths.resolveServerKey("[::1]:25565", null, false));
        assertEquals("1_25566", ServerCachePaths.resolveServerKey("[::1]:25566", null, false));

        // LAN uses server name, ignoring ephemeral port
        String lanA = ServerCachePaths.resolveServerKey("192.168.1.5:51234", "Steve - Survival", true);
        String lanB = ServerCachePaths.resolveServerKey("192.168.1.5:60999", "Steve - Survival", true);
        assertEquals(lanA, lanB);
        assertTrue(lanA.startsWith("lan_"));

        // Windows reserved names & traversal
        assertEquals("srv_con", ServerCachePaths.sanitizeKey("CON"));
        assertEquals("srv_nul.txt", ServerCachePaths.sanitizeKey("nul.txt"));
        assertEquals("srv_com1", ServerCachePaths.sanitizeKey("com1"));
        assertFalse(ServerCachePaths.sanitizeKey("..").equals(".."));
        assertFalse(ServerCachePaths.sanitizeKey(".").equals("."));
        assertFalse(ServerCachePaths.sanitizeKey("foo...").endsWith("."));
        assertEquals("unknown_server", ServerCachePaths.resolveServerKey("", "", false));

        // Long hostnames are capped deterministically without colliding
        String longA = "very-long-subdomain-name-that-exceeds-eighty-characters-easily-part-one-alpha.example.com";
        String longB = "very-long-subdomain-name-that-exceeds-eighty-characters-easily-part-one-beta.example.com";
        String keyA = ServerCachePaths.resolveServerKey(longA, null, false);
        String keyB = ServerCachePaths.resolveServerKey(longB, null, false);
        assertTrue(keyA.length() <= 80);
        assertTrue(keyB.length() <= 80);
        assertNotEquals(keyA, keyB);
    }

    private static long makeSurfaceSig(int seed) {
        long sig = 0L;
        for (int i = 0; i < 8; i++) {
            int sample = ClientWorldFingerprintIndex.packColumnSample(64 + ((seed + i * 7) & 31), 10 + ((seed * 3 + i) & 63));
            sig |= ((long) sample & 0xFFL) << (i << 3);
        }
        return sig;
    }

    private static long makeBedrockMask(long seed) {
        long x = seed ^ 0x9E3779B97F4A7C15L;
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 31);
    }

    @Test
    public void testSingleWorldConsistencyAndBaseEdits(@TempDir Path tempDir) throws IOException {
        Path dimDir = tempDir.resolve("dim_0");
        SpawnPoint spawn = new SpawnPoint(0, 64, 0);

        List<ChunkFingerprint> initial = Arrays.asList(
                new ChunkFingerprint(0, 0, makeSurfaceSig(1), makeBedrockMask(101), true),
                new ChunkFingerprint(1, 0, makeSurfaceSig(2), makeBedrockMask(102), true),
                new ChunkFingerprint(0, 1, makeSurfaceSig(3), makeBedrockMask(103), true),
                new ChunkFingerprint(1, 1, makeSurfaceSig(4), makeBedrockMask(104), true)
        );

        ClientWorldFingerprintIndex w0 = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", spawn, initial);
        assertEquals("world_0", w0.worldDir().getFileName().toString());

        // Reconnect at unexplored distant region on same 2b2t server (0 overlap, same spawn) -> must stay in world_0
        List<ChunkFingerprint> farRegion = Arrays.asList(
                new ChunkFingerprint(1000, -500, makeSurfaceSig(50), makeBedrockMask(500), true),
                new ChunkFingerprint(1001, -500, makeSurfaceSig(51), makeBedrockMask(501), true)
        );
        ClientWorldFingerprintIndex w0Far = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", spawn, farRegion);
        assertEquals(w0.worldDir(), w0Far.worldDir());

        // Player completely replaces surface at (0,0)..(1,1) with a mega-base, bedrock untouched -> STILL matches world_0!
        List<ChunkFingerprint> editedSurface = Arrays.asList(
                new ChunkFingerprint(0, 0, makeSurfaceSig(991), makeBedrockMask(101), true),
                new ChunkFingerprint(1, 0, makeSurfaceSig(992), makeBedrockMask(102), true),
                new ChunkFingerprint(0, 1, makeSurfaceSig(993), makeBedrockMask(103), true),
                new ChunkFingerprint(1, 1, makeSurfaceSig(994), makeBedrockMask(104), true)
        );
        ClientWorldFingerprintIndex w0Edited = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", new SpawnPoint(12, 70, -8), editedSurface);
        assertEquals(w0.worldDir(), w0Edited.worldDir(), "Intact bedrock pattern should match world_0 even after surface mega-base + /setworldspawn");
    }

    @Test
    public void testProxyMultiWorldSeparation(@TempDir Path tempDir) throws IOException {
        Path dimDir = tempDir.resolve("dim_0");
        SpawnPoint sharedSpawn = new SpawnPoint(0, 64, 0);

        // 1. Join proxy Lobby at (0,0) with bedrock & quartz blocks
        List<ChunkFingerprint> lobbyChunks = Arrays.asList(
                new ChunkFingerprint(0, 0, makeSurfaceSig(10), makeBedrockMask(1000), true),
                new ChunkFingerprint(1, 0, makeSurfaceSig(11), makeBedrockMask(1001), true),
                new ChunkFingerprint(0, 1, makeSurfaceSig(12), makeBedrockMask(1002), true),
                new ChunkFingerprint(1, 1, makeSurfaceSig(13), makeBedrockMask(1003), true)
        );
        ClientWorldFingerprintIndex lobby = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", sharedSpawn, lobbyChunks);
        assertEquals("world_0", lobby.worldDir().getFileName().toString());

        // 2. Switch to Survival on same proxy, SAME spawn (0,64,0), completely different terrain/bedrock -> world_1!
        List<ChunkFingerprint> survivalChunks = Arrays.asList(
                new ChunkFingerprint(0, 0, makeSurfaceSig(200), makeBedrockMask(2000), true),
                new ChunkFingerprint(1, 0, makeSurfaceSig(201), makeBedrockMask(2001), true),
                new ChunkFingerprint(0, 1, makeSurfaceSig(202), makeBedrockMask(2002), true),
                new ChunkFingerprint(1, 1, makeSurfaceSig(203), makeBedrockMask(2003), true)
        );
        ClientWorldFingerprintIndex survival = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", sharedSpawn, survivalChunks);
        assertEquals("world_1", survival.worldDir().getFileName().toString());

        // 3. Switch to Skyblock on same proxy, different spawn & no bedrock -> world_2!
        List<ChunkFingerprint> skyblockChunks = Arrays.asList(
                new ChunkFingerprint(50, 50, makeSurfaceSig(300), makeSurfaceSig(301), false),
                new ChunkFingerprint(51, 50, makeSurfaceSig(302), makeSurfaceSig(303), false)
        );
        ClientWorldFingerprintIndex skyblock = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", new SpawnPoint(800, 100, 800), skyblockChunks);
        assertEquals("world_2", skyblock.worldDir().getFileName().toString());

        // 4. Switch to Flat Creative world with same spawn (0,64,0) -> world_3 due to worldType mismatch!
        ClientWorldFingerprintIndex creative = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "flat", sharedSpawn, Collections.emptyList());
        assertEquals("world_3", creative.worldDir().getFileName().toString());

        // 5. Return to Lobby, Survival, and Skyblock -> each resolves back to its exact folder!
        assertEquals(lobby.worldDir(), ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", sharedSpawn, lobbyChunks).worldDir());
        assertEquals(survival.worldDir(), ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", sharedSpawn, survivalChunks).worldDir());
        assertEquals(skyblock.worldDir(), ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", new SpawnPoint(800, 100, 800), skyblockChunks).worldDir());

        // 6. Verify live conflict detection on in-place proxy switch
        ClientWorldFingerprintIndex.MatchSummary conflict = lobby.evaluate(survivalChunks);
        assertTrue(conflict.isDefiniteConflict(), "Survival chunks should register as definite conflict against Lobby index");

        // 7. Verify hasBetterExistingWorld detects existing sub-world on zero-overlap spawn/terrain switch
        assertTrue(ClientWorldFingerprintIndex.hasBetterExistingWorld(
                dimDir, lobby.worldDir(), "default", new SpawnPoint(800, 100, 800), Collections.emptyList()));
        assertTrue(ClientWorldFingerprintIndex.hasBetterExistingWorld(
                dimDir, lobby.worldDir(), "default", sharedSpawn, survivalChunks));
        assertFalse(ClientWorldFingerprintIndex.hasBetterExistingWorld(
                dimDir, lobby.worldDir(), "default", new SpawnPoint(9999, 64, 9999), Collections.emptyList()));
    }

    @Test
    public void testNetherEndPortalWithoutSpawnDoesNotShatterCache(@TempDir Path tempDir) throws IOException {
        Path dimDir = tempDir.resolve("dim_-1");

        // Enter Nether via portal A (MC 1.12.2 transferPlayerToDimension sends NO SPacketSpawnPosition -> spawnPoint == null)
        List<ChunkFingerprint> portalA = Arrays.asList(
                new ChunkFingerprint(0, 0, makeSurfaceSig(1), makeBedrockMask(11), true),
                new ChunkFingerprint(1, 0, makeSurfaceSig(2), makeBedrockMask(12), true)
        );
        ClientWorldFingerprintIndex w0 = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", null, portalA);
        assertEquals("world_0", w0.worldDir().getFileName().toString());

        // Enter Nether via distant portal B (0 overlap, spawnPoint == null) -> MUST reuse world_0, not create world_1!
        List<ChunkFingerprint> portalB = Arrays.asList(
                new ChunkFingerprint(500, -300, makeSurfaceSig(50), makeBedrockMask(51), true),
                new ChunkFingerprint(501, -300, makeSurfaceSig(51), makeBedrockMask(52), true)
        );
        ClientWorldFingerprintIndex w0B = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", null, portalB);
        assertEquals(w0.worldDir(), w0B.worldDir(), "Distant Nether portal with null spawnPoint must reuse world_0");

        // Log back in directly inside Nether at another distant location (SPacketSpawnPosition IS sent on login) -> still world_0!
        List<ChunkFingerprint> directLogin = Arrays.asList(
                new ChunkFingerprint(-400, 700, makeSurfaceSig(80), makeBedrockMask(81), true)
        );
        ClientWorldFingerprintIndex w0C = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", new SpawnPoint(0, 64, 0), directLogin);
        assertEquals(w0.worldDir(), w0C.worldDir(), "Direct login into spawnless Nether world_0 must reuse world_0");
    }

    @Test
    public void testIdenticalOceanSurfaceWithDifferentBedrockSplits(@TempDir Path tempDir) throws IOException {
        Path dimDir = tempDir.resolve("dim_0");
        SpawnPoint spawn = new SpawnPoint(0, 64, 0);
        long identicalOceanSurface = makeSurfaceSig(42);

        // Two completely different Overworld seeds that happen to have identical flat ocean/plains surface at (0,0)
        List<ChunkFingerprint> worldA = Arrays.asList(
                new ChunkFingerprint(0, 0, identicalOceanSurface, makeBedrockMask(1111), true),
                new ChunkFingerprint(1, 0, identicalOceanSurface, makeBedrockMask(1112), true),
                new ChunkFingerprint(0, 1, identicalOceanSurface, makeBedrockMask(1113), true),
                new ChunkFingerprint(1, 1, identicalOceanSurface, makeBedrockMask(1114), true)
        );
        List<ChunkFingerprint> worldB = Arrays.asList(
                new ChunkFingerprint(0, 0, identicalOceanSurface, makeBedrockMask(2221), true),
                new ChunkFingerprint(1, 0, identicalOceanSurface, makeBedrockMask(2222), true),
                new ChunkFingerprint(0, 1, identicalOceanSurface, makeBedrockMask(2223), true),
                new ChunkFingerprint(1, 1, identicalOceanSurface, makeBedrockMask(2224), true)
        );

        ClientWorldFingerprintIndex a = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", spawn, worldA);
        ClientWorldFingerprintIndex b = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", spawn, worldB);
        assertNotEquals(a.worldDir(), b.worldDir(), "Different noisy bedrock patterns must split even when surface matches 100%");

        // Uniform solid bedrock (all 64 bits set) falls back to surface comparison
        ChunkFingerprint solidA = new ChunkFingerprint(0, 0, makeSurfaceSig(1), -1L, true);
        ChunkFingerprint solidB = new ChunkFingerprint(0, 0, makeSurfaceSig(99), -1L, true);
        assertTrue(ClientWorldFingerprintIndex.compareChunks(solidA, solidB) < 0.25d,
                "Uniform solid bedrock should fall back to surface comparison");
    }

    @Test
    public void testCorruptMetadataRecovery(@TempDir Path tempDir) throws IOException {
        Path dimDir = tempDir.resolve("dim_1");
        Path corruptWorld = dimDir.resolve("world_0");
        Files.createDirectories(corruptWorld);
        Files.write(corruptWorld.resolve("meta.dat"), new byte[]{ 1, 2, 3, 4, 5 });
        Files.write(corruptWorld.resolve("chunks.fp"), new byte[]{ 9, 8, 7 });

        List<ChunkFingerprint> endChunks = Arrays.asList(
                new ChunkFingerprint(0, 0, makeSurfaceSig(40), makeSurfaceSig(41), false),
                new ChunkFingerprint(1, 0, makeSurfaceSig(42), makeSurfaceSig(43), false)
        );
        ClientWorldFingerprintIndex resolved = ClientWorldFingerprintIndex.resolveOrCreate(dimDir, "default", new SpawnPoint(0, 64, 0), endChunks);
        assertNotNull(resolved);
        assertEquals(2, resolved.chunkCount());
    }
}
