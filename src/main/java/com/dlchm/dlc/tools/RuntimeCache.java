package com.dlchm.dlc.tools;

import com.dlchm.dlc.sandbox.SandboxPathResolver;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Retains only disposable Polar artifacts. Paths outside the declared cache roots are never scanned. */
@Component
public final class RuntimeCache {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(RuntimeCache.class);
    private static final Path HOME = Path.of(System.getProperty("user.home"), ".dlc").toAbsolutePath().normalize();
    private static final String LEASE = ".polar-cache-lease";
    private final Path workspace;
    private final Duration idle;

    public RuntimeCache(SandboxPathResolver paths, @Value("${dlc.cache.max-idle-days:3}") int idleDays) {
        workspace = realWorkspace(paths.getWorkspaceRoot());
        idle = Duration.ofDays(Math.max(1, idleDays));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() { clean(); }

    @Scheduled(fixedDelayString = "${dlc.cache.cleanup-interval-ms:3600000}",
               initialDelayString = "${dlc.cache.cleanup-interval-ms:3600000}")
    public synchronized void clean() {
        Instant cutoff = Instant.now().minus(idle);
        prune(HOME.resolve("tmp"), cutoff);
        prune(HOME.resolve("wechat_tmp"), cutoff);
        prune(workspace.resolve(".dlc/tmp"), cutoff);
        pruneRegisteredWorkspaces(cutoff);
        Path browser = HOME.resolve("browser");
        prune(browser.resolve("screenshots"), cutoff);
        prune(browser.resolve("worker-tmp"), cutoff);
        pruneBrowserWhenIdle(browser, cutoff);
        // The updater uses these directories for downloads and normally removes them on exit.
        if (plainDirectory(HOME)) {
            try (var entries = Files.newDirectoryStream(HOME, ".upgrade.*")) {
                for (Path entry : entries) {
                    if (entry.getFileName().toString().matches("\\.upgrade\\.[a-zA-Z0-9]{6}"))
                        prune(entry, cutoff, false);
                }
            } catch (IOException | SecurityException e) {
                log.debug("Cannot inspect abandoned upgrade cache: {}", e.getClass().getSimpleName());
            }
        }
    }

    private static void pruneBrowserWhenIdle(Path browser, Instant cutoff) {
        if (!plainDirectory(browser)) return;
        Path profile = browser.resolve("profile");
        try (var channel = FileChannel.open(browser.resolve("launch.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            Path headless = browser.resolve("headless-profile");
            if (lock == null || BrowserCacheCleaner.inUse(profile) || BrowserCacheCleaner.inUse(headless)) return;
            prune(browser.resolve("tmp"), cutoff);
            if (Files.isRegularFile(browser.resolve("chrome-startup.log"), LinkOption.NOFOLLOW_LINKS))
                removeExpiredFile(browser.resolve("chrome-startup.log"), cutoff);
            BrowserCacheCleaner.prune(profile, cutoff);
            BrowserCacheCleaner.prune(headless, cutoff);
        } catch (IOException | OverlappingFileLockException | SecurityException e) {
            log.debug("Browser cache cleanup skipped: {}", e.getClass().getSimpleName());
        }
    }

    /** Refresh the last-use timestamp even on filesystems mounted without automatic atime. */
    public static void observeBrowserScreenshot(Path file) {
        Path root = HOME.resolve("browser/screenshots");
        Path absolute = file.toAbsolutePath().normalize();
        if (!absolute.startsWith(root) || !plainDirectory(absolute.getParent())) return;
        try {
            if (Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
                Files.getFileAttributeView(absolute, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                        .setTimes(null, FileTime.from(Instant.now()), null);
            }
        } catch (IOException | SecurityException ignored) {
            // Reading a snapshot must still work even if its timestamps cannot be changed.
        }
    }

    /** Tool subprocesses get isolated scratch directories; an OS lock protects active runs. */
    static Scratch scratch(Path root, String prefix, boolean discardWhenDone) throws IOException {
        Path existing = root.toAbsolutePath().normalize();
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        if (!plainDirectory(existing)) throw new IOException("Temporary cache path must not use a symbolic link");
        Files.createDirectories(root);
        if (!plainDirectory(root)) throw new IOException("Temporary cache path must not use a symbolic link");
        Path directory = Files.createTempDirectory(root, prefix);
        Path lease = directory.resolve(LEASE);
        var channel = FileChannel.open(lease, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            return new Scratch(directory, discardWhenDone, channel, channel.lock());
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    static Scratch shellScratch(Path workspace) throws IOException {
        Path root = workspace.toRealPath().resolve(".dlc/tmp");
        Scratch scratch = scratch(root, "shell-", false);
        try {
            Path index = HOME.resolve("workspace-cache-roots");
            Files.createDirectories(index);
            if (plainDirectory(index)) {
                String path = root.toString();
                String id = UUID.nameUUIDFromBytes(path.getBytes(StandardCharsets.UTF_8)).toString();
                Files.writeString(index.resolve(id), path, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            }
        } catch (IOException | SecurityException e) {
            log.debug("Workspace cache registry unavailable: {}", e.getClass().getSimpleName());
        }
        return scratch;
    }

    private static void pruneRegisteredWorkspaces(Instant cutoff) {
        Path index = HOME.resolve("workspace-cache-roots");
        if (!plainDirectory(index)) return;
        try (var entries = Files.newDirectoryStream(index)) {
            for (Path entry : entries) {
                try {
                    if (!entry.getFileName().toString().matches("[0-9a-f-]{36}")
                            || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || Files.size(entry) > 8192)
                        continue;
                    Path root;
                    try (var in = Files.newInputStream(entry, LinkOption.NOFOLLOW_LINKS)) {
                        byte[] bytes = in.readNBytes(8193);
                        if (bytes.length > 8192) continue;
                        root = Path.of(new String(bytes, StandardCharsets.UTF_8));
                    }
                    if (!root.isAbsolute() || !root.equals(root.normalize()) || !root.endsWith(Path.of(".dlc", "tmp")))
                        continue;
                    prune(root, cutoff);
                    if (plainDirectory(root)) {
                        try (var files = Files.newDirectoryStream(root)) {
                            if (files.iterator().hasNext()) continue;
                        }
                    }
                    // The scan itself reads this file. Only registering actual shell activity
                    // should renew the registry entry, so use its modification time here.
                    if (Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff))
                        Files.deleteIfExists(entry);
                } catch (IOException | IllegalArgumentException | SecurityException ignored) {
                    // One unavailable workspace must not prevent cleaning the others.
                }
            }
        } catch (IOException | SecurityException e) {
            log.debug("Cannot read workspace cache registry: {}", e.getClass().getSimpleName());
        }
    }

    private static Path realWorkspace(Path path) {
        try { return path.toRealPath(); }
        catch (IOException | SecurityException e) { return path; }
    }

    record Scratch(Path directory, boolean discardWhenDone, FileChannel channel, FileLock lock)
            implements AutoCloseable {
        @Override public void close() {
            try {
                Files.setLastModifiedTime(directory.resolve(LEASE), FileTime.from(Instant.now()));
            } catch (IOException ignored) { }
            try {
                lock.close();
            } catch (IOException ignored) { }
            try {
                channel.close();
            } catch (IOException ignored) { }
            if (discardWhenDone) prune(directory, Instant.MAX, false);
            else discardEmptyScratch(directory);
        }
    }

    // Most shell commands never create temporary files. Do not retain an empty lease per invocation.
    private static void discardEmptyScratch(Path directory) {
        if (!plainDirectory(directory)) return;
        try {
            try (var entries = Files.newDirectoryStream(directory)) {
                for (Path path : entries) if (!path.getFileName().toString().equals(LEASE)) return;
            }
            Files.deleteIfExists(directory.resolve(LEASE));
            Files.deleteIfExists(directory);
        } catch (IOException | SecurityException ignored) {
            // A late writer or filesystem lock can leave the directory for the next scheduled pass.
        }
    }

    static void prune(Path root, Instant cutoff) { prune(root, cutoff, true); }

    static void prune(Path root, Instant cutoff, boolean keepRoot) {
        if (plainDirectory(root)) pruneDirectory(root, cutoff, keepRoot);
    }

    static boolean plainDirectory(Path path) {
        if (path == null || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            return path.toRealPath().equals(path.toAbsolutePath().normalize());
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    private static void pruneDirectory(Path directory, Instant cutoff, boolean keepRoot) {
        if (!plainDirectory(directory)) return;
        try {
            var attrs = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory()) return;
            Path lease = directory.resolve(LEASE);
            if (Files.exists(lease, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(lease, LinkOption.NOFOLLOW_LINKS)
                        || !Files.getLastModifiedTime(lease, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) return;
                try (var channel = FileChannel.open(lease, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                     var lock = channel.tryLock()) {
                    if (lock == null || !Files.getLastModifiedTime(lease, LinkOption.NOFOLLOW_LINKS)
                            .toInstant().isBefore(cutoff)) return;
                    if (!pruneChildren(directory, cutoff)) return;
                }
                if (!keepRoot) Files.deleteIfExists(lease);
            } else if (!pruneChildren(directory, cutoff)) return;
            if (!keepRoot && attrs.lastModifiedTime().toInstant().isBefore(cutoff)) Files.deleteIfExists(directory);
        } catch (NoSuchFileException | DirectoryNotEmptyException | OverlappingFileLockException ignored) {
            // Runtime data changed during the scan or is still in use.
        } catch (IOException | SecurityException e) {
            log.debug("Cache directory not pruned: {}", e.getClass().getSimpleName());
        }
    }

    private static boolean pruneChildren(Path directory, Instant cutoff) throws IOException {
        boolean empty = true;
        try (var children = Files.newDirectoryStream(directory)) {
            for (Path file : children) {
                if (file.getFileName().toString().equals(LEASE)) continue;
                if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                    pruneDirectory(file, cutoff, false);
                } else {
                    try { removeExpiredFile(file, cutoff); }
                    catch (IOException | SecurityException ignored) { }
                }
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) empty = false;
            }
        }
        return empty;
    }

    private static void removeExpiredFile(Path file, Instant cutoff) throws IOException {
        if (!plainDirectory(file.getParent())) return;
        var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isRegularFile() && attrs.lastAccessTime().toInstant().isBefore(cutoff)
                && attrs.lastModifiedTime().toInstant().isBefore(cutoff)) Files.deleteIfExists(file);
    }
}
