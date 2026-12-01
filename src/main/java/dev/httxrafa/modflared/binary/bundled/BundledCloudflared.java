package dev.httxrafa.modflared.binary.bundled;

import dev.httxrafa.modflared.Modflared;
import dev.httxrafa.modflared.binary.Cloudflared;
import dev.httxrafa.modflared.tunnel.RunningTunnel;
import dev.httxrafa.modflared.tunnel.manager.TunnelManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.Platform;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Patched variant: cloudflared binary is bundled inside the mod jar, so no
 * GitHub download is required at runtime. The matching binary is extracted
 * synchronously on startup into a directory that is both writable and
 * executable (important on Android where the sdcard / game dir is noexec).
 */
public class BundledCloudflared extends Cloudflared {

    public static final String BUNDLED_VERSION = "2026.11.2";

    private final String resourceName;
    private final String fileName;
    private final boolean tgz;
    private File binaryDir;
    private String execName;

    public BundledCloudflared(String version, String resourceName, String fileName, boolean tgz) {
        super(version);
        this.resourceName = resourceName;
        this.fileName = fileName;
        this.tgz = tgz;
    }

    @Override
    public CompletableFuture<Void> prepare() {
        // Extraction is performed synchronously in tryCreate(); nothing to do.
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public File getBinaryDir() {
        return binaryDir != null ? binaryDir : TunnelManager.DATA_FOLDER;
    }

    @Override
    public String[] buildCommand(RunningTunnel.@NotNull Access access) {
        String[] command = access.command(execName != null ? execName : fileName, false);
        // Always use the absolute path of the extracted binary. This avoids
        // relying on the working directory and sidesteps noexec game dirs.
        command[0] = new File(binaryDir != null ? binaryDir : TunnelManager.DATA_FOLDER,
                execName != null ? execName : fileName).getAbsolutePath();
        Modflared.LOGGER.info("[modflared-patch] command: {}", Arrays.toString(command).replace(",", ""));
        return command;
    }

    public File binaryRef() {
        return new File(binaryDir != null ? binaryDir : TunnelManager.DATA_FOLDER,
                execName != null ? execName : fileName);
    }

    /**
     * Selects the bundled binary for the current platform, extracts it into a
     * writable+executable directory, and returns a ready-to-use instance.
     */
    public static @Nullable BundledCloudflared tryCreate() {
        String res;
        String name;
        boolean tgz = false;
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();

        Platform platform = Platform.get();
        if (platform == Platform.WINDOWS) {
            res = "bin/cloudflared-windows-amd64.exe";
            name = "cloudflared-windows-amd64.exe";
        } else if (platform == Platform.MACOSX) {
            if (arch.contains("aarch64") || arch.contains("arm64")) {
                res = "bin/cloudflared-darwin-arm64.tgz";
                name = "cloudflared-darwin-arm64";
                tgz = true;
            } else {
                res = "bin/cloudflared-darwin-amd64.tgz";
                name = "cloudflared-darwin-amd64";
                tgz = true;
            }
        } else if (platform == Platform.LINUX) {
            if (arch.contains("aarch64") || arch.contains("arm64")) {
                res = "bin/cloudflared-linux-arm64";
                name = "cloudflared-linux-arm64";
            } else {
                res = "bin/cloudflared-linux-amd64";
                name = "cloudflared-linux-amd64";
            }
        } else {
            return null;
        }

        BundledCloudflared instance = new BundledCloudflared(BUNDLED_VERSION, res, name, tgz);
        try {
            instance.extract();
            instance.execName = name;
            Modflared.LOGGER.info("[modflared-patch] bundled cloudflared ready: {} in {} (os={}, arch={})",
                    name, instance.binaryDir, os, arch);
            return instance;
        } catch (Throwable t) {
            Modflared.LOGGER.error("[modflared-patch] failed to extract bundled cloudflared: " + res, t);
            return null;
        }
    }

    private void extract() throws IOException, InterruptedException {
        boolean android = isAndroid();
        List<Path> candidates = android ? androidCandidates() : desktopCandidates();

        IOException last = null;
        for (Path dir : candidates) {
            try {
                Files.createDirectories(dir);
                Path target = dir.resolve(fileName);
                // Reuse a previously extracted & executable binary if present.
                if (!Files.exists(target) || Files.size(target) <= 1024 || !isExecutable(target)) {
                    copyBinary(dir, target);
                }
                makeExecutable(target);
                if (!verifyExecutable(target)) {
                    throw new IOException("not executable: " + target);
                }
                this.binaryDir = dir.toFile();
                writeVersionFile(dir);
                return;
            } catch (IOException e) {
                last = e;
                Modflared.LOGGER.warn("[modflared-patch] binary dir {} unusable: {}", dir, e.getMessage());
            }
        }
        throw new IOException("No writable+executable directory found for cloudflared", last);
    }

    private void copyBinary(Path dir, Path target) throws IOException, InterruptedException {
        try (InputStream in = Modflared.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (in == null) {
                throw new IOException("Bundled resource not found: " + resourceName);
            }
            if (tgz) {
                Path tmpTgz = dir.resolve("__bundled_" + fileName + ".tgz");
                Files.copy(in, tmpTgz, StandardCopyOption.REPLACE_EXISTING);
                ProcessBuilder pb = new ProcessBuilder("tar", "-xzf", tmpTgz.toString(), "-C", dir.toString(), "cloudflared");
                pb.redirectErrorStream(true);
                Process p = pb.start();
                if (!p.waitFor(60, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    throw new IOException("tar extraction timed out");
                }
                if (p.exitValue() != 0) {
                    throw new IOException("tar extraction failed (exit " + p.exitValue() + ")");
                }
                Files.move(dir.resolve("cloudflared"), target, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(tmpTgz);
            } else {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private List<Path> desktopCandidates() {
        List<Path> list = new ArrayList<>();
        list.add(TunnelManager.DATA_FOLDER.toPath());
        return list;
    }

    private List<Path> androidCandidates() {
        List<Path> list = new ArrayList<>();
        // java.io.tmpdir on Pojav/FCL points to the app-private temp dir, which
        // the app owns (writable) and which is not mounted noexec. Try first.
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null && !tmp.isEmpty()) {
            Path t = Paths(tmp).resolve("modflared-bin");
            Modflared.LOGGER.info("[modflared-patch] candidate exec dir: java.io.tmpdir -> {}", t);
            list.add(t);
        }
        // App private files dir (user.home is often the app sandbox on Android).
        String home = System.getProperty("user.home");
        if (home != null && !home.isEmpty()) {
            Path h = Paths(home).resolve("modflared-bin");
            Modflared.LOGGER.info("[modflared-patch] candidate exec dir: user.home -> {}", h);
            list.add(h);
        }
        // Data-local/tmp is exec-capable but often only writable by shell; keep as fallback.
        list.add(Paths("/data/local/tmp/modflared"));
        // Last resort: game dir (may be noexec on Android, fine on desktop).
        list.add(TunnelManager.DATA_FOLDER.toPath());
        return list;
    }

    private static Path Paths(String s) {
        return java.nio.file.Paths.get(s);
    }

    private static boolean isAndroid() {
        String vendor = System.getProperty("java.vendor", "").toLowerCase();
        String home = System.getProperty("java.home", "").toLowerCase();
        String os = System.getProperty("os.name", "").toLowerCase();
        return vendor.contains("android") || home.contains("/data/") || os.contains("android")
                || System.getenv("POJAV_HOME") != null || System.getenv("POJAVEXEC") != null;
    }

    private static boolean isExecutable(Path p) {
        try {
            var perms = Files.getPosixFilePermissions(p);
            return perms.contains(PosixFilePermission.OWNER_EXECUTE);
        } catch (Exception e) {
            return p.toFile().canExecute();
        }
    }

    private void makeExecutable(Path path) throws IOException {
        try {
            var permissions = Files.getPosixFilePermissions(path);
            permissions.add(PosixFilePermission.OWNER_EXECUTE);
            permissions.add(PosixFilePermission.GROUP_EXECUTE);
            permissions.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException e) {
            path.toFile().setExecutable(true, false);
        }
    }

    /** Actually run the binary with --version to prove the mount allows execution. */
    private boolean verifyExecutable(Path target) {
        try {
            ProcessBuilder pb = new ProcessBuilder(target.toAbsolutePath().toString(), "--version");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean done = p.waitFor(20, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return false;
            }
            int code = p.exitValue();
            if (code == 0) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line = r.readLine();
                    Modflared.LOGGER.info("[modflared-patch] verified binary at {}: {}", target, line);
                }
            }
            return code == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void writeVersionFile(Path dir) throws IOException {
        Path versionFile = dir.resolve("version.json");
        String json = "{\"version\":\"" + BUNDLED_VERSION + "\"}";
        Files.writeString(versionFile, json, StandardCharsets.UTF_8);
    }
}
