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

package net.daporkchop.fp2.core.client.cache;

import lombok.NonNull;
import lombok.experimental.UtilityClass;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Resolves filesystem-safe directory paths under {@code .minecraft/fp2_server_data/} for client-side remote server caching.
 */
@UtilityClass
public class ServerCachePaths {
    public static final String SERVER_DATA_DIR_NAME = "fp2_server_data";
    private static final int MAX_KEY_LENGTH = 80;
    private static final int TRUNCATED_PREFIX_LENGTH = 64;
    private static final String DEFAULT_MINECRAFT_PORT_SUFFIX = ":25565";

    private static final Set<String> WINDOWS_RESERVED_NAMES = new HashSet<>(Arrays.asList(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    ));

    /**
     * Resolves the root server data directory ({@code <gameDir>/fp2_server_data}).
     */
    public static Path rootDir(@NonNull Path gameDir) {
        return gameDir.resolve(SERVER_DATA_DIR_NAME);
    }

    /**
     * Resolves the dimension cache directory ({@code <gameDir>/fp2_server_data/<serverKey>/dim_<dimId>}).
     */
    public static Path dimensionDir(@NonNull Path gameDir, @NonNull String serverKey, int dimensionId) {
        return rootDir(gameDir).resolve(serverKey).resolve("dim_" + dimensionId);
    }

    /**
     * Builds a sanitized, filesystem-safe folder name for a remote server or LAN world.
     *
     * @param serverAddress raw server address (e.g. {@code 2b2t.org}, {@code play.example.com:25565}, {@code [::1]:25566})
     * @param serverName    optional display name (used for LAN worlds whose ports change every session)
     * @param isLan         whether this connection is a LAN world
     * @return a non-empty folder name safe on Windows, Linux, and macOS
     */
    public static String resolveServerKey(String serverAddress, String serverName, boolean isLan) {
        if (isLan) {
            String lanBase = serverName != null ? serverName.trim() : "";
            if (!lanBase.isEmpty()) {
                return sanitizeKey("lan_" + lanBase);
            }
            // Fallback: strip ephemeral LAN port from IP if no display name was provided
            String stripped = stripAnyPort(serverAddress != null ? serverAddress.trim() : "");
            return sanitizeKey(stripped.isEmpty() ? "lan_unknown" : "lan_" + stripped);
        }

        String addr = serverAddress != null ? serverAddress.trim() : "";
        if (addr.isEmpty() && serverName != null) {
            addr = serverName.trim();
        }
        if (addr.isEmpty()) {
            return "unknown_server";
        }
        return sanitizeKey(stripDefaultPort(addr));
    }

    /**
     * Strips the default Minecraft port suffix ({@code :25565}) from a host/IP string while preserving custom ports and bare IPv6 literals.
     */
    public static String stripDefaultPort(@NonNull String raw) {
        String trimmed = raw.trim();
        if (!trimmed.endsWith(DEFAULT_MINECRAFT_PORT_SUFFIX)) {
            return trimmed;
        }
        int suffixStart = trimmed.length() - DEFAULT_MINECRAFT_PORT_SUFFIX.length();
        if (suffixStart <= 0) {
            return trimmed;
        }
        // Bracketed IPv6: [::1]:25565 -> [::1]
        if (trimmed.charAt(0) == '[' && trimmed.charAt(suffixStart - 1) == ']') {
            return trimmed.substring(0, suffixStart);
        }
        // Hostname or IPv4: only strip if there is no earlier ':' (avoid corrupting bare IPv6 like ::25565)
        if (trimmed.indexOf(':') == suffixStart) {
            return trimmed.substring(0, suffixStart);
        }
        return trimmed;
    }

    private static String stripAnyPort(@NonNull String raw) {
        int colon = raw.lastIndexOf(':');
        if (colon > 0 && colon < raw.length() - 1) {
            if (raw.charAt(0) == '[') {
                int close = raw.indexOf(']');
                if (close > 0 && colon == close + 1) {
                    return raw.substring(0, close + 1);
                }
            } else if (raw.indexOf(':') == colon) {
                return raw.substring(0, colon);
            }
        }
        return raw;
    }

    /**
     * Sanitizes an arbitrary server identifier into a safe directory name.
     */
    public static String sanitizeKey(@NonNull String raw) {
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return "unknown_server";
        }

        StringBuilder sb = new StringBuilder(normalized.length());
        boolean prevUnderscore = false;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_';
            if (allowed) {
                if (c == '_') {
                    if (!prevUnderscore) {
                        sb.append('_');
                        prevUnderscore = true;
                    }
                } else {
                    sb.append(c);
                    prevUnderscore = false;
                }
            } else if (!prevUnderscore) {
                sb.append('_');
                prevUnderscore = true;
            }
        }

        // Trim leading/trailing dots and underscores (avoid ".", "..", and Windows trailing-dot issues)
        int start = 0;
        int end = sb.length();
        while (start < end && (sb.charAt(start) == '.' || sb.charAt(start) == '_')) {
            start++;
        }
        while (end > start && (sb.charAt(end - 1) == '.' || sb.charAt(end - 1) == '_')) {
            end--;
        }

        String cleaned = start < end ? sb.substring(start, end) : "";
        if (cleaned.isEmpty()) {
            cleaned = "srv_" + hexHash32(normalized);
        }

        // Guard against Windows reserved device names (e.g. "con", "nul", "com1.foo")
        int firstDot = cleaned.indexOf('.');
        String baseName = firstDot >= 0 ? cleaned.substring(0, firstDot) : cleaned;
        if (WINDOWS_RESERVED_NAMES.contains(baseName)) {
            cleaned = "srv_" + cleaned;
        }

        if (cleaned.length() > MAX_KEY_LENGTH) {
            String prefix = cleaned.substring(0, TRUNCATED_PREFIX_LENGTH);
            while (prefix.endsWith(".") || prefix.endsWith("_")) {
                prefix = prefix.substring(0, prefix.length() - 1);
            }
            if (prefix.isEmpty()) {
                prefix = "srv";
            }
            cleaned = prefix + '_' + hexHash32(normalized);
        }

        return cleaned;
    }

    private static String hexHash32(@NonNull String input) {
        // FNV-1a 32-bit hash for deterministic, short collision-resistant suffixes
        int hash = 0x811C9DC5;
        for (int i = 0; i < input.length(); i++) {
            hash ^= input.charAt(i);
            hash *= 0x01000193;
        }
        return String.format(Locale.ROOT, "%08x", hash);
    }
}
