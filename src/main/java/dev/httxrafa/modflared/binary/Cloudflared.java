package dev.httxrafa.modflared.binary;

import dev.httxrafa.modflared.Modflared;
import dev.httxrafa.modflared.binary.bundled.BundledCloudflared;
import dev.httxrafa.modflared.binary.download.DownloadedCloudflared;
import dev.httxrafa.modflared.binary.local.LocalCloudflared;
import dev.httxrafa.modflared.tunnel.RunningTunnel;
import dev.httxrafa.modflared.tunnel.manager.TunnelManager;

import java.io.File;
import java.util.concurrent.CompletableFuture;

public abstract class Cloudflared {

    protected volatile String version;

    public Cloudflared(String version) {
        this.version = version;
    }

    public abstract CompletableFuture<Void> prepare();

    public abstract String[] buildCommand(RunningTunnel.Access access);

    /** Directory containing the executable binary and used as its working directory. */
    public File getBinaryDir() {
        return TunnelManager.DATA_FOLDER;
    }

    public static CompletableFuture<Cloudflared> create() {
        // Patched: prefer the bundled binary (no network, synchronous extraction).
        var bundled = BundledCloudflared.tryCreate();
        if (bundled != null) return CompletableFuture.completedFuture(bundled);

        // Then a system-installed cloudflared.
        var local = LocalCloudflared.tryCreate();
        if(local != null) return CompletableFuture.completedFuture(local);

        // Last resort (original behaviour): download from GitHub.
        return DownloadedCloudflared.tryCreate();
    }

    public RunningTunnel createTunnel(RunningTunnel.Access access) {
        try {
            return RunningTunnel.createTunnel(this, access).get();
        } catch (Exception exception) {
            Modflared.LOGGER.error("Failed to create tunnel", exception);
            return null;
        }
    }

}
