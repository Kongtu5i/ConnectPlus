package dev.connectplus.compat;

import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import com.mojang.authlib.GameProfile;
import com.viaversion.viaversion.api.minecraft.signature.storage.ChatSession1_19_0;
import com.viaversion.viaversion.api.minecraft.signature.storage.ChatSession1_19_1;
import com.viaversion.viaversion.api.minecraft.signature.storage.ChatSession1_19_3;
import dev.connectplus.accounts.CPAccount;

import javax.annotation.Nullable;
import net.lenni0451.mcping.MCPing;
import net.lenni0451.mcping.pings.sockets.impl.factories.TCPSocketFactory;
import net.raphimc.netminecraft.packet.impl.login.C2SLoginHelloPacket;
import net.raphimc.viaproxy.proxy.external_interface.ExternalInterface;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import net.raphimc.viaproxy.proxy.session.UserOptions;
import net.raphimc.viaproxy.util.AddressUtil;
import net.raphimc.viaproxy.util.StatusPingUtil;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.protocoltranslator.ProtocolTranslator;

import java.net.SocketAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Compat wrappers for the deeper ViaProxy internals the switch engine needs
 * (player data filling, protocol auto detection, address parsing, config reads).
 * Keeps the engine's own imports limited to ViaProxy's plugin-facing proxy API.
 */
public final class CompatSwitchSupport {

    private CompatSwitchSupport() {
    }

    /**
     * Fills the account's game profile and chat session data on the (new) p2s
     * connection's user connection, mirroring ViaProxy's original login flow.
     * May throw (e.g. {@code CloseAndReturn} via kickClient) on outdated tokens.
     */
    public static void fillPlayerData(final ProxyConnection proxyConnection) {
        ExternalInterface.fillPlayerData(proxyConnection);
    }

    /**
     * Backend-only identity reset: a null account alone leaves ViaProxy's previous
     * game profile and signed login hello intact. The original c2p owner identity
     * and the lobby's saved account are deliberately kept outside this reset.
     */
    public static void prepareOfflinePlayerData(final ProxyConnection proxyConnection, final String playerName) {
        final UUID offlineId = UUID.nameUUIDFromBytes(("OfflinePlayer:" + playerName).getBytes(StandardCharsets.UTF_8));
        proxyConnection.setGameProfile(new GameProfile(offlineId, playerName));
        proxyConnection.setLoginHelloPacket(new C2SLoginHelloPacket(playerName, null, null, null, offlineId));
        final var userConnection = proxyConnection.getUserConnection();
        if (userConnection != null) {
            userConnection.remove(ChatSession1_19_0.class);
            userConnection.remove(ChatSession1_19_1.class);
            userConnection.remove(ChatSession1_19_3.class);
        }
    }

    /**
     * Wraps the ConnectPlus account into ViaProxy's UserOptions for the backend login.
     */
    public static UserOptions userOptions(@Nullable final CPAccount account) {
        return new UserOptions(CpAccounts.unwrapViaProxyAccount(account));
    }

    /**
     * The public Auto Detect selector is a request to probe, not a wire protocol.
     * Its field is supported on official ViaProxy 3.5.0. Recognize
     * only that native placeholder and the plugin's unset (null) representation.
     */
    public static boolean isAutomaticVersion(@Nullable final ProtocolVersion version) {
        return version == null || version == ProtocolTranslator.AUTO_DETECT_PROTOCOL;
    }

    /**
     * Resolves the protocol version of a target server by a short status query;
     * throws a runtime exception on failure.
     *
     * <p>TCP queries use a regular socket: the host's MCPing SocketChannel reader
     * can spin on EOF instead of respecting its read timeout when a server closes
     * the status connection. Never block the switch on that reader for TCP targets.
     * Non-TCP addresses retain the host's transport support.</p>
     *
     */
    public static ProtocolVersion detectProtocolVersion(final SocketAddress address, final ProtocolVersion clientVersion) {
        ProtocolVersion advertised = null;
        RuntimeException probeFailure = null;
        try {
            advertised = detectAdvertisedProtocol(address, clientVersion);
        } catch (final RuntimeException failedClientProbe) {
            probeFailure = failedClientProbe;
        }
        if (advertised != null && advertised.getOriginalVersion() != clientVersion.getOriginalVersion()) return advertised;

        // Velocity's local status response echoes any supported querying client.
        // An unknown status protocol asks it to advertise its maximum instead.
        // This is a status-only probe: the actual login still uses the client's
        // protocol and ViaVersion's normal translation to the selected target.
        try {
            final var response = MCPing.pingModern(-1, true)
                    .tcpSocketFactory(new TCPSocketFactory())
                    .address(address).noResolve().timeout(3000, 3000).getSync();
            if (response != null && response.version != null && ProtocolVersion.isRegistered(response.version.protocol)) {
                final ProtocolVersion independent = ProtocolVersion.getProtocol(response.version.protocol);
                if (!isAutomaticVersion(independent)) return independent;
            }
        } catch (final RuntimeException unsupportedProbe) {
            if (probeFailure != null) probeFailure.addSuppressed(unsupportedProbe);
        }
        // Some servers reject unknown status handshakes. Keep a successful
        // original response, or report its failure; never invent a version.
        if (advertised != null) return advertised;
        throw probeFailure;
    }

    private static ProtocolVersion detectAdvertisedProtocol(final SocketAddress address, final ProtocolVersion probeVersion) {
        if (address instanceof InetSocketAddress) {
            final var response = MCPing.pingModern(probeVersion.getOriginalVersion(), true)
                    .tcpSocketFactory(new TCPSocketFactory())
                    .address(address).noResolve().timeout(3000, 3000).getSync();
            if (response == null || response.version == null) {
                throw new IllegalStateException("Protocol auto detection returned no server version");
            }
            if (response.version.protocol == probeVersion.getOriginalVersion()) return probeVersion;
            if (ProtocolVersion.isRegistered(response.version.protocol)) {
                return ProtocolVersion.getProtocol(response.version.protocol);
            }
            // Match the host's fallback for servers advertising a version name
            // instead of a registered protocol number (e.g. legacy servers).
            if (response.version.name != null) {
                for (final ProtocolVersion version : ProtocolVersion.getReversedProtocols()) {
                    for (final String name : version.getIncludedVersions()) {
                        if (response.version.name.contains(name)) return version;
                    }
                }
            }
            throw new IllegalStateException("Unable to detect the server version: "
                    + response.version.protocol + " (" + response.version.name + ")");
        }
        try {
            return StatusPingUtil.detectProtocolVersion(address, probeVersion)
                    .get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Protocol detection interrupted", e);
        } catch (final java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("Protocol auto detection failed", e);
        }
    }

    /**
     * Parses a {@code host:port} (or bare host) address for the given target version.
     */
    public static SocketAddress parseAddress(final String address, final ProtocolVersion version) {
        return AddressUtil.parse(dev.connectplus.session.ServerAddress.normalize(address), version);
    }

    /**
     * Human readable form of a socket address (for logs and the handshake address).
     */
    public static String toString(final SocketAddress address) {
        return AddressUtil.toString(address);
    }

    /**
     * The login hello packet the proxy replays towards backends and the lobby.
     */
    public static C2SLoginHelloPacket loginHello(final ProxyConnection proxyConnection) {
        return proxyConnection.getLoginHelloPacket();
    }

    /**
     * Whether ViaProxy is configured to send an HAProxy preamble to backends.
     */
    public static boolean useBackendHaProxy() {
        return ViaProxy.getConfig().getBackend().useHaProxy();
    }

}
