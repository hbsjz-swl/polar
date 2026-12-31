package com.dlchm.dlc.tools;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeCacheTest {
    @TempDir Path workspace;

    @Test void finishedShellOnlyKeepsScratchThatHasContent() throws Exception {
        var root = workspace.toRealPath();
        Path empty, used;
        try (var scratch = RuntimeCache.scratch(root, "shell-", false)) {
            empty = scratch.directory();
        }
        assertFalse(Files.exists(empty));
        try (var scratch = RuntimeCache.scratch(root, "shell-", false)) {
            used = Files.writeString(scratch.directory().resolve("data"), "pending");
        }
        assertEquals("pending", Files.readString(used));
        assertTrue(Files.exists(used.resolveSibling(".polar-cache-lease")));
    }

    @Test void expiresOnlyFilesThatAreBothOldAndUnused() throws Exception {
        Path root = Files.createDirectory(workspace.resolve("cache"));
        Path expired = Files.writeString(root.resolve("expired.png"), "expired");
        Path used = Files.writeString(root.resolve("used.png"), "old, recently accessed");
        Path updated = Files.writeString(root.resolve("updated.png"), "updated");
        Instant age = Instant.now().minus(Duration.ofDays(4));
        Instant cutoff = Instant.now().minus(Duration.ofDays(3));
        timestamps(expired, age, age);
        timestamps(used, age, Instant.now());
        timestamps(updated, Instant.now(), age);

        RuntimeCache.prune(root, cutoff);

        assertFalse(Files.exists(expired));
        assertTrue(Files.exists(used));
        assertTrue(Files.exists(updated));
        assertTrue(Files.isDirectory(root));
    }

    @Test void leavesActiveScratchAloneAndDiscardsFinishedBrowserScratch() throws Exception {
        Path root = Files.createDirectory(workspace.resolve("cache"));
        Instant age = Instant.now().minus(Duration.ofDays(4));
        Path rootOfTask;
        Path data;
        try (var scratch = RuntimeCache.scratch(root, "browser-", true)) {
            rootOfTask = scratch.directory();
            data = Files.writeString(rootOfTask.resolve("driver.tmp"), "active");
            timestamps(data, age, age);
            Files.setLastModifiedTime(rootOfTask.resolve(".polar-cache-lease"), FileTime.from(age));
            RuntimeCache.prune(root, Instant.now().minus(Duration.ofDays(3)));
            assertTrue(Files.exists(data));
        }
        assertFalse(Files.exists(rootOfTask));
    }

    @Test void cacheDoesNotTraverseSymlinksOrRemoveBrowserState() throws Exception {
        Path profile = Files.createDirectory(workspace.resolve("profile"));
        Path state = Files.writeString(profile.resolve("Cookies"), "retained");
        Path cache = Files.createDirectory(profile.resolve("Cache"));
        Path discarded = Files.writeString(cache.resolve("renderer.bin"), "expired");
        Path outside = Files.createDirectory(workspace.resolve("outside"));
        Path userFile = Files.writeString(outside.resolve("document"), "retained");
        Instant age = Instant.now().minus(Duration.ofDays(4));
        timestamps(state, age, age);
        timestamps(discarded, age, age);
        timestamps(userFile, age, age);
        if (!System.getProperty("os.name").startsWith("Windows"))
            Files.createSymbolicLink(cache.resolve("link"), outside);

        BrowserCacheCleaner.prune(profile, Instant.now().minus(Duration.ofDays(3)));

        assertFalse(Files.exists(discarded));
        assertTrue(Files.exists(state));
        assertTrue(Files.exists(userFile));
    }

    private static void timestamps(Path path, Instant modified, Instant accessed) throws Exception {
        Files.getFileAttributeView(path, BasicFileAttributeView.class)
                .setTimes(FileTime.from(modified), FileTime.from(accessed), null);
    }
}
