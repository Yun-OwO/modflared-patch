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
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Patched variant: cloudflared binary is bundled inside the mod jar, so no
 * GitHub download is required at runtime. The matching binary is extracted
 * into the mod data folder synchronously on startup.
 */
public class BundledCloudflared extends Cloudflared {

    public static final String BUNDLED_VERSION = "2026.11.2";

    private final String resourceName;
    private final String fileName;
    private final boolean tgz;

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
    public String[] buildCommand(RunningTunnel.@NotNull Access access) {
        var command = access.command(fileName, true);
        Modflared.LOGGER.info("[modflared-patch] command: {}", Arrays.toString(command).replace(",", ""));
        if (Platform.get() == Platform.WINDOWS) {
            command[0] = "\"" + TunnelManager.DATA_FOLDER.getAbsolutePath() + "\\" + command[0] + "\"";
        }
        return command;
    }

    public File binaryRef() {
        return new File(TunnelManager.DATA_FOLDER, fileName);
    }

    /**
     * Selects the bundled binary for the current platform, extracts it (and
     * writes version.json so Modflared considers the binary installed), and
     * returns a ready-to-use instance. Returns null if no binary matches.
     */
    public static @Nullable BundledCloudflared tryCreate() {
        String res;
        String name;
        boolean tgz = false;
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();

        Platform platform = Platform.get();
        if (platform == Platform.WINDOWS) {
            // Windows x86_64 and ARM64 both use the amd64 binary (it is emulated).
            if (arch.contains("aarch64") || arch.contains("arm64")) {
                res = "bin/cloudflared-windows-amd64.exe";
                name = "cloudflared-windows-amd64.exe";
            } else {
                res = "bin/cloudflared-windows-amd64.exe";
                name = "cloudflared-windows-amd64.exe";
            }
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
            Modflared.LOGGER.info("[modflared-patch] bundled cloudflared ready: {} (os={}, arch={})", name, os, arch);
            return instance;
        } catch (Throwable t) {
            Modflared.LOGGER.error("[modflared-patch] failed to extract bundled cloudflared: " + res, t);
            return null;
        }
    }

    private void extract() throws IOException, InterruptedException {
        Path dataDir = TunnelManager.DATA_FOLDER.toPath();
        Files.createDirectories(dataDir);
        Path target = dataDir.resolve(fileName);

        // If already extracted, reuse it (avoid re-extracting 40MB every launch).
        if (Files.exists(target) && Files.size(target) > 1024) {
            makeExecutable(target);
            writeVersionFile();
            return;
        }

        try (InputStream in = Modflared.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (in == null) {
                throw new IOException("Bundled resource not found: " + resourceName);
            }
            if (tgz) {
                // macOS releases are .tgz archives: unpack to a temp tar, then extract the cloudflared file.
                Path tmpTgz = dataDir.resolve("__bundled_" + fileName + ".tgz");
                Files.copy(in, tmpTgz, StandardCopyOption.REPLACE_EXISTING);
                ProcessBuilder pb = new ProcessBuilder("tar", "-xzf", tmpTgz.toString(), "-C", dataDir.toString(), "cloudflared");
                pb.redirectErrorStream(true);
                Process p = pb.start();
                boolean done = p.waitFor(60, TimeUnit.SECONDS);
                if (!done) {
                    p.destroyForcibly();
                    throw new IOException("tar extraction timed out");
                }
                if (p.exitValue() != 0) {
                    throw new IOException("tar extraction failed (exit " + p.exitValue() + ")");
                }
                Path unpacked = dataDir.resolve("cloudflared");
                Files.move(unpacked, target, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(tmpTgz);
            } else {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        makeExecutable(target);
        writeVersionFile();
    }

    private void writeVersionFile() throws IOException {
        Path versionFile = TunnelManager.DATA_FOLDER.toPath().resolve("version.json");
        // Minimal marker so DownloadedCloudflared.isInstalled() would also be satisfied if ever consulted.
        String json = "{\"version\":\"" + BUNDLED_VERSION + "\"}";
        Files.writeString(versionFile, json, StandardCharsets.UTF_8);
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
}
