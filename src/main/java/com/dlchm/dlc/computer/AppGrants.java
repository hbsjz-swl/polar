package com.dlchm.dlc.computer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

/** A grant is for one model origin and one installed executable, never a window title. */
final class AppGrants {
    enum Decision { DENY, ONCE, TASK, ALWAYS }
    record App(String id, String description) {}

    private final Path directory;
    private final String destination;
    private final Set<String> task = new HashSet<>();

    AppGrants(String destination, Path directory) {
        this.destination = destination;
        this.directory = directory;
    }

    static Path directory() {
        return Path.of(System.getProperty("user.home"), ".dlc", "computer-grants");
    }

    App process(long pid) {
        return ProcessHandle.of(pid).flatMap(p -> p.info().command())
                .map(Path::of).map(this::executable).orElse(null);
    }

    App executable(Path path) {
        if (path == null || !path.isAbsolute()) return null;
        try {
            Path real = path.toRealPath();
            var attr = Files.readAttributes(real, BasicFileAttributes.class);
            if (!attr.isRegularFile() || !Files.isExecutable(real)) return null;
            String key = destination + "\0" + real + "\0" + attr.fileKey()
                    + "\0" + attr.size() + "\0" + attr.lastModifiedTime();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return new App(HexFormat.of().formatHex(digest, 0, 12), destination + "  " + real);
        } catch (IOException | SecurityException e) {
            return null; // An unverified target always needs a one-off review.
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean allows(App app) {
        if (app == null) return false;
        if (task.contains(app.id())) return true;
        Path file = directory.resolve(app.id());
        try {
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(file) < 8192 && Files.readString(file).equals(app.description());
        } catch (IOException e) {
            return false;
        }
    }

    void remember(App app, Decision decision) throws IOException {
        if (app == null) return;
        if (decision == Decision.TASK) task.add(app.id());
        if (decision != Decision.ALWAYS) return;
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) throw new IOException("应用授权目录不能是符号链接");
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Path temp = Files.createTempFile(directory, ".pending", ".tmp");
        try {
            Files.writeString(temp, app.description());
            Files.move(temp, directory.resolve(app.id()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static String manage(Path directory, String revoke) throws IOException {
        if (revoke != null && !revoke.matches("all|[0-9a-f]{24}"))
            return "用法 /computer revoke <授权ID|all>";
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return "没有已保存的应用授权。";
        StringBuilder result = new StringBuilder();
        try (var files = Files.list(directory)) {
            for (Path file : files.sorted().toList()) {
                String id = file.getFileName().toString();
                if (!id.matches("[0-9a-f]{24}") || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                if (revoke == null) {
                    if (Files.size(file) < 8192) result.append(id).append("  ")
                            .append(Files.readString(file).replaceAll("[\\p{Cc}\\p{Cf}]", " ")).append('\n');
                } else if (revoke.equals("all") || id.equals(revoke)) {
                    Files.deleteIfExists(file);
                    result.append("已撤销 ").append(id).append('\n');
                }
            }
        }
        return result.isEmpty() ? "没有匹配的应用授权。" : result.toString().strip();
    }
}
