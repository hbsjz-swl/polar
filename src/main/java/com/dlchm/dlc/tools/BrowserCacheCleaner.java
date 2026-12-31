package com.dlchm.dlc.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Prunes disposable data in DLC's dedicated Chrome profile, preserving login state. */
final class BrowserCacheCleaner {
    private static final Set<String> CACHE_DIRS = Set.of(
            "Cache", "Code Cache", "GPUCache", "GrShaderCache", "ShaderCache",
            "DawnCache", "Media Cache", "CacheStorage");

    private BrowserCacheCleaner() { }

    static void prune(Path profile, Instant cutoff) {
        if (!RuntimeCache.plainDirectory(profile) || inUse(profile)) return;
        try (var paths = Files.walk(profile, 6)) {
            List<Path> caches = paths
                    .filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> CACHE_DIRS.contains(p.getFileName().toString()))
                    .toList();
            for (Path cache : caches) RuntimeCache.prune(cache, cutoff, false);
        } catch (IOException ignored) {
            // Cache cleanup is best effort and must never block agent startup.
        }
    }

    static boolean inUse(Path profile) {
        String profileArg = "--user-data-dir=" + profile;
        try (var processes = ProcessHandle.allProcesses()) {
            return processes.anyMatch(p -> p.info().commandLine().orElse("").contains(profileArg));
        } catch (RuntimeException e) {
            return true;
        }
    }
}
