package dev.connectplus.config;

import net.lenni0451.optconfig.ConfigLoader;
import net.lenni0451.optconfig.provider.ConfigProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Upgrade incomplete CP files with the configuration library supplied by ViaProxy 3.5.0. */
class ConfigUpgradeTest {

    @Test
    void addingMotdPreservesThePreviousConfigValues(@TempDir final Path dir) throws IOException {
        final File file = dir.resolve("config.yml").toFile();
        new ConfigLoader<>(CPConfig.class).loadStatic(ConfigProvider.file(file));
        final String current = Files.readString(file.toPath());
        final String previous = current.replaceAll("(?m)^# Message shown in the multiplayer.*\\R?", "")
                .replaceAll("(?m)^motd:.*\\R?", "")
                .replace("language: en", "language: zh")
                .replace("switchTimeoutSeconds: 15", "switchTimeoutSeconds: 27")
                .replace("blockLocalTargets: true", "blockLocalTargets: false");
        Files.writeString(file.toPath(), previous);
        try {
            new ConfigLoader<>(CPConfig.class).loadStatic(ConfigProvider.file(file));
            assertEquals("zh", CPConfig.language);
            assertEquals(27, CPConfig.switchTimeoutSeconds);
            assertEquals(false, CPConfig.blockLocalTargets);
            assertTrue(Files.readString(file.toPath()).contains("motd:"));
        } finally {
            CPConfig.language = "en";
            CPConfig.switchTimeoutSeconds = 15;
            CPConfig.blockLocalTargets = true;
        }
    }

    private static final String OLD_CONFIG = """
            # Plugin mode: lobby (route players into the built-in lobby, default) or proxy (lobby disabled, plain ViaProxy behaviour)
            mode: lobby

            # Maximum seconds a seamless server switch may take before the player is switched back to the lobby
            switchTimeoutSeconds: 15

            # Rate limit: maximum connect attempts per player per minute
            maxConnectAttemptsPerMinute: 30

            # Maximum number of saved bookmarks per player
            maxBookmarksPerPlayer: 50

            # How to react when a target server sends a transfer packet: confirm (back to lobby for confirmation), follow or ignore
            transferPolicy: confirm
            """;

    @Test
    void outdatedConfigIsMergedWithoutLosingCustomValues(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("config.yml");
        Files.writeString(file, OLD_CONFIG.replace("switchTimeoutSeconds: 15", "switchTimeoutSeconds: 27"));
        try {
            AccessConfigDefaults.addMissingOptions(file);
            new ConfigLoader<>(CPConfig.class).loadStatic(ConfigProvider.file(file.toFile()));
            assertEquals(27, CPConfig.switchTimeoutSeconds);
            final String merged = Files.readString(file);
            assertTrue(merged.contains("switchTimeoutSeconds: 27"));
            assertTrue(merged.contains("kickPolicy:"));
            assertTrue(merged.contains("whitelist: false"));
        } finally {
            CPConfig.switchTimeoutSeconds = 15;
        }
    }

    @Test
    void viaProxyMigratesHostOptionsToTheSectionsReadByConnectPlus(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("viaproxy.yml");
        Files.writeString(file, """
                config-version: 1
                proxy-online-mode: true
                custom-favicon-path: server-icon.png
                backend-haproxy: true
                """);
        final var host = net.raphimc.viaproxy.protocoltranslator.viaproxy.ViaProxyConfig.create(file.toFile());
        assertTrue(host.getFrontend().isOnlineMode());
        assertEquals("server-icon.png", host.getFrontend().getMotd().getFaviconPath());
        assertTrue(host.getBackend().useHaProxy());
        assertTrue(Files.readString(file).contains("config-version: 2"));
    }
}
