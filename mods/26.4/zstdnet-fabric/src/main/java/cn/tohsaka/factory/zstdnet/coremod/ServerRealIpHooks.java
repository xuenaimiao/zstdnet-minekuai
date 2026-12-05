package cn.tohsaka.factory.zstdnet.coremod;

import net.minecraft.network.Connection;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

public final class ServerRealIpHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerRealIpHooks.class);
    private static final String MARKER = "\0zstdnet-real-ip\0";
    private static final String TOKEN_PREFIX = "zstdnet-real-ip=";
    private static final Map<Connection, SocketAddress> FORWARDED_ADDRESSES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<String> RECENT_RAW_HOST = new ThreadLocal<>();

    private ServerRealIpHooks() {
    }

    public static void applyForwardedAddress(Connection connection, ClientIntentionPacket packet) {
        SocketAddress backendAddress = connection == null ? null : connection.getRemoteAddress();
        if (connection == null || packet == null || !isTrustedLocalProxy(backendAddress)) {
            LOGGER.info("[zstdnet-server] skipped forwarded real IP hook because backend connection is not a trusted local proxy: {}", backendAddress);
            return;
        }

        String hostName = forwardedHostName(packet);
        String sourceIp = extractForwardedIp(hostName);
        if (sourceIp == null) {
            LOGGER.info("[zstdnet-server] no forwarded real IP marker in login handshake host '{}'", sanitizeHostForLog(hostName));
            return;
        }

        try {
            InetAddress address = InetAddress.getByName(sourceIp);
            int port = forwardedPort(backendAddress);
            SocketAddress forwarded = new InetSocketAddress(address, port);
            FORWARDED_ADDRESSES.put(connection, forwarded);
            replaceConnectionAddress(connection, forwarded);
            LOGGER.info("[zstdnet-server] forwarded backend connection address {} -> {}", backendAddress, forwarded);
        } catch (Exception e) {
            LOGGER.debug("[zstdnet-server] ignored invalid forwarded address '{}': {}", sourceIp, e.toString());
        }
    }

    /**
     * 26.4：原版 {@code handleIntention} 先把握手 host 按 {@code '?'} 拆成 {@code ServerConnectionDetails}
     * （连接 ID 等查询属性，{@code allowed-connection-ids} 据此放行）。本代理追加的 {@code \0zstdnet-…} 标记排在查询属性之后，
     * 不去掉就会并进最后一个属性值（如 {@code _id=abc\0zstdnet-real-ip=…}），开了连接 ID 的服务器会拒绝 ZstdNet 玩家。
     * 只用于「交给原版解析的 host」；包里的原始 hostName 不动，真实 IP 仍由 {@link #applyForwardedAddress} 从中读取。
     */
    public static String stripZstdnetMarkers(String hostName) {
        if (hostName == null) {
            return null;
        }
        int index = hostName.indexOf("\0zstdnet-");
        return index < 0 ? hostName : hostName.substring(0, index);
    }

    public static boolean isForwardedConnection(Connection connection) {
        return connection != null && FORWARDED_ADDRESSES.containsKey(connection);
    }

    public static SocketAddress getRemoteAddress(Connection connection, SocketAddress fallback) {
        SocketAddress forwarded = FORWARDED_ADDRESSES.get(connection);
        return forwarded != null ? forwarded : fallback;
    }

    public static String rememberRawHandshakeHostString(String hostName) {
        RECENT_RAW_HOST.remove();
        if (hostName != null) {
            RECENT_RAW_HOST.set(hostName);
        }
        return hostName;
    }

    private static String extractForwardedIp(String hostName) {
        if (hostName == null) {
            return null;
        }

        String[] parts = hostName.split("\0", -1);
        for (String part : parts) {
            if (!part.startsWith(TOKEN_PREFIX)) {
                continue;
            }
            String encoded = part.substring(TOKEN_PREFIX.length()).trim();
            if (encoded.isEmpty() || encoded.length() > 96) {
                return null;
            }
            try {
                return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        int markerIndex = hostName.lastIndexOf(MARKER);
        if (markerIndex < 0) {
            return null;
        }

        String value = hostName.substring(markerIndex + MARKER.length()).trim();
        if (value.isEmpty() || value.indexOf('\0') >= 0 || value.length() > 64) {
            return null;
        }
        return value;
    }

    private static String sanitizeHostForLog(String hostName) {
        if (hostName == null) {
            return "<null>";
        }
        String sanitized = hostName.replace('\0', '|');
        if (sanitized.length() > 120) {
            return sanitized.substring(0, 120) + "...";
        }
        return sanitized;
    }

    private static void replaceConnectionAddress(Connection connection, SocketAddress forwarded) {
        Class<?> type = connection.getClass();
        while (type != null) {
            for (Field field : type.getDeclaredFields()) {
                if (SocketAddress.class.isAssignableFrom(field.getType())) {
                    try {
                        field.setAccessible(true);
                        field.set(connection, forwarded);
                        return;
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        LOGGER.debug("[zstdnet-server] failed to replace Connection address field {}: {}", field.getName(), e.toString());
                    }
                }
            }
            type = type.getSuperclass();
        }
        LOGGER.warn("[zstdnet-server] could not find Connection SocketAddress field to replace.");
    }

    private static String forwardedHostName(ClientIntentionPacket packet) {
        String threadLocalHost = RECENT_RAW_HOST.get();
        RECENT_RAW_HOST.remove();
        if (threadLocalHost != null) {
            if (hasForwardedMarker(threadLocalHost)) {
                return threadLocalHost;
            }
        }
        return packet.hostName();
    }

    private static boolean hasForwardedMarker(String hostName) {
        return hostName != null && (hostName.contains(TOKEN_PREFIX) || hostName.contains(MARKER));
    }

    private static boolean isTrustedLocalProxy(SocketAddress address) {
        if (!(address instanceof InetSocketAddress inet)) {
            return false;
        }

        InetAddress ip = inet.getAddress();
        return ip != null && (ip.isLoopbackAddress() || ip.isAnyLocalAddress());
    }

    private static int forwardedPort(SocketAddress address) {
        if (address instanceof InetSocketAddress inet) {
            return inet.getPort();
        }
        return 0;
    }
}
