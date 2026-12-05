/*
 * Copyright (c) 2026 wish (original author, MIT — https://github.com/wish131400/zstdnet)
 * Copyright (c) 2026 xuenai · 麦块联机 / MineKuai (https://minekuai.com)
 *
 * This file is part of ZstdNet.
 *
 * ZstdNet is a derivative work of the MIT-licensed ZstdNet by wish. wish's
 * original portions remain under the MIT License (see the LICENSE file); that
 * upstream grant is preserved and not revoked.
 *
 * This project as a whole — and all modifications and additions by xuenai — is
 * licensed under the Creative Commons Attribution-NonCommercial-ShareAlike 4.0
 * International License (CC BY-NC-SA 4.0). You may share and adapt it for
 * NON-COMMERCIAL purposes only, must give appropriate credit and retain the
 * copyright notices above, and must distribute your contributions under this
 * same license (share-alike, source included).
 *
 * You should have received a copy of the license along with ZstdNet.
 * If not, see <https://creativecommons.org/licenses/by-nc-sa/4.0/>.
 */

package cn.tohsaka.factory.zstdnet.proxy;

import cn.tohsaka.factory.zstdnet.core.compress.CompressionOptions;
import cn.tohsaka.factory.zstdnet.core.compress.ZstdStreams;
import cn.tohsaka.factory.zstdnet.core.io.StreamTransfer;
import cn.tohsaka.factory.zstdnet.core.protocol.ByteArrayOps;
import cn.tohsaka.factory.zstdnet.core.protocol.LoginDisconnect;
import cn.tohsaka.factory.zstdnet.core.protocol.TextComponentJson;
import cn.tohsaka.factory.zstdnet.auth.PremiumGuardAck;
import cn.tohsaka.factory.zstdnet.core.protocol.PacketIo;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntCodec;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntRead;
import cn.tohsaka.factory.zstdnet.core.protocol.VoiceTunnelFrame;
import cn.tohsaka.factory.zstdnet.core.cache.CacheStats;
import cn.tohsaka.factory.zstdnet.core.cache.CacheUntransformingInputStream;
import cn.tohsaka.factory.zstdnet.core.cache.ChunkCacheFormat;
import cn.tohsaka.factory.zstdnet.core.cache.ChunkCacheHandshake;
import cn.tohsaka.factory.zstdnet.core.cache.ChunkCacheStore;
import cn.tohsaka.factory.zstdnet.core.cache.ChunkManifest;
import cn.tohsaka.factory.zstdnet.core.cache.Hash128;
import cn.tohsaka.factory.zstdnet.core.transform.TransformHandshake;
import cn.tohsaka.factory.zstdnet.core.transform.TransformOptions;
import cn.tohsaka.factory.zstdnet.core.transform.UntransformingInputStream;
import cn.tohsaka.factory.zstdnet.platform.Platforms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class LocalZstdNet {
    private static final Logger LOGGER = LoggerFactory.getLogger(LocalZstdNet.class);
    private static final int UDP_BUF_SIZE = 65535;
    private static final AtomicInteger WORKER_SEQ = new AtomicInteger(1);
    private static final AtomicInteger ACCEPT_SEQ = new AtomicInteger(1);
    private static final AtomicInteger UDP_SEQ = new AtomicInteger(1);

    // 当前活跃的客户端本地代理监听端口（127.0.0.1:port）。每个 ProxyHandle 在创建时登记、close 时撤销。
    // 客户端补丁点据此识别「本连接是 ZstdNet 本地代理（明文，不走 AES）」——见 {@link #isLocalProxyEndpoint}。
    private static final Set<Integer> ACTIVE_LOCAL_PROXY_PORTS = ConcurrentHashMap.newKeySet();
    private static final ExecutorService WORKERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "zstdnet-worker-" + WORKER_SEQ.getAndIncrement());
        t.setDaemon(true);
        // 后台压缩/转发线程降低优先级，CPU 紧张时让位给客户端渲染线程（不改变压缩 level）。
        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
        return t;
    });

    // 客户端变换偏好（实体包流去交错）。默认关闭=不 advertise、不安装逆向包装，与历史逐字节一致、零开销。
    // 全局而非逐连接：一个游戏实例只有一份客户端配置。各变体在客户端配置(重)加载时调用 configureClientTransform。
    private static volatile TransformOptions clientTransform = TransformOptions.disabled();

    // 客户端区块引用缓存（CRC）偏好。默认开启=advertise ccache 并安装逆向包装——“自动默认、协商后自动启用”。
    // 仅在服务端也启用并实际下发 CRC 流（ZNCR 魔数）时才生效；否则逆向流自检 MAGIC 不符即原样透传，与历史逐字节一致。
    private static volatile boolean clientCacheEnabled = true;
    // 跨会话持久化（v2）：默认开启=把整发区块落盘到 config/zstdnet-cache/<server>/，重连时发 manifest 让服务端
    // 对已持有区块发 WARM_REF（跨会话省传）。关掉只退化为会话内 REF（仍线兼容、仍 fail-closed）。
    private static volatile boolean clientCachePersist = true;
    private static volatile long clientCachePersistBytes = ChunkCacheFormat.DEFAULT_PERSIST_BYTES;

    // 登录态友好断开提示：客户端装了 ZstdNet 而连接在登录阶段失败时，原版只会显示无原因的「连接中断」。
    // 本地代理据此主动合成一个登录断开包，让玩家在原版断开界面看到明确原因。
    //
    // 原则：标题写「真实发生了什么」（连不上 / 对方立即断开 / 没有回应 / 握手中断），ZstdNet 只出现在页脚错误码；
    // 绝不把「成因模糊」的情况一律说成「没装 ZstdNet」——服务器还在启动、刚崩溃、隧道后面没开服都会表现为同样的字节。
    // 只有对端确实回了 >=4 个明显非 zstd 的字节（ZN-C01），才说「这个地址后面不是 ZstdNet 服务器」。
    // 文案走翻译键（客户端一定带着本模组的语言文件），按玩家语言显示；见 assets/zstdnet/lang。
    static final String CODE_UNREACHABLE = "N01";
    static final String CODE_CLOSED = "N02";
    static final String CODE_DROPPED = "N03";
    static final String CODE_NO_RESPONSE = "N04";
    static final String CODE_NOT_ZSTD = "C01";

    /** 拼一条分层提示：标题（黄）/ 正文（白）/ 可选的「近期正常」提示（青）/ 详情（灰）/ 页脚错误码（深灰）。 */
    private static String noticeJson(String code, String titleKey, String bodyKey, String[] bodyArgs,
                                     String knownHint, String detail) {
        TextComponentJson.MessageBuilder b = new TextComponentJson.MessageBuilder()
            .translated(titleKey, null, TextComponentJson.YELLOW, true)
            .translated(bodyKey, null, TextComponentJson.WHITE, false, bodyArgs);
        if (knownHint != null) {
            b.translated("zstdnet.disconnect.hint.known_server", null, TextComponentJson.AQUA, false, knownHint);
        }
        if (detail != null && !detail.isEmpty()) {
            b.translated("zstdnet.disconnect.detail", null, TextComponentJson.GRAY, false, detail);
        }
        return b.gap()
            .translated("zstdnet.disconnect.footer", null, TextComponentJson.DARK_GRAY, false, code)
            .build();
    }

    /** 该地址近期是否正常走通过 ZSTD；是则返回「多久以前」，否则 null。 */
    private static String knownServerHint(String displayHost, int displayPort) {
        long last = KnownZstdServers.lastSuccessMillis(displayHost, displayPort);
        return last > 0L ? KnownZstdServers.ago(System.currentTimeMillis() - last) : null;
    }

    /** N01：连不上（按异常类型细分：拒绝 / 超时 / 域名解析失败 / 其它）。 */
    static String unreachableMessage(String address, IOException error, String knownHint) {
        String bodyKey;
        String[] args;
        if (error instanceof UnknownHostException) {
            bodyKey = "zstdnet.disconnect.unreachable.dns";
            args = new String[]{address};
        } else if (error instanceof ConnectException) {
            bodyKey = "zstdnet.disconnect.unreachable.refused";
            args = new String[]{address};
        } else if (error instanceof SocketTimeoutException) {
            bodyKey = "zstdnet.disconnect.unreachable.timeout";
            args = new String[]{address};
        } else {
            bodyKey = "zstdnet.disconnect.unreachable.other";
            args = new String[]{address};
        }
        return noticeJson(CODE_UNREACHABLE, "zstdnet.disconnect.unreachable.title", bodyKey, args,
            knownHint, ConnectionDiagnostics.describe(error));
    }

    /**
     * 「整条下行无有效产出」时的失败模式判别结果。把分类与具体文案解耦，便于单测断言意图而非措辞。
     * 见 {@link #classifyNoProduce} / {@link #messageForNoProduce}。
     */
    enum NoProduceReason {
        /** 对端一字节都没回：成因模糊（没装 / 重启 / 崩溃），中性提示、两种可能并列。 */
        NO_RESPONSE,
        /** 对端回了真 zstd 帧字节却解不出有效内容：后端多半在登录握手期间崩了 / 断了。 */
        SERVER_DROPPED,
        /** 对端回了 >=4 个明显非 zstd 的字节：确有证据对端不会说 ZSTD（真没装 / 没启用）。 */
        NO_BACKEND
    }

    // 登录期下行读超时：对端接受了 TCP 却迟迟不回任何有效数据（服务器卡死 / 冻结 / 死循环 / 后端崩在握手中），
    // 不能让客户端永远卡在「正在连接…」。超时后抛 SocketTimeoutException → 落到 classifyNoProduce 给中性原因。
    // 一旦收到首个有效下行字节（握手已正常推进）即清零该超时——play 阶段下行可合法长时间空闲，留着会误断。
    // 取值低于原版客户端 30s 读超时，以便我方更友好的提示先于原版「连接超时」出现。
    private static final int LOGIN_RESPONSE_TIMEOUT_MS = 15_000;

    public enum Mode {
        AUTO,
        RAW,
        ZSTD
    }

    private LocalZstdNet() {
    }

    /** 设置客户端变换偏好（由各变体在客户端配置加载时调用）；null 视为关闭。 */
    public static void configureClientTransform(TransformOptions options) {
        clientTransform = options == null ? TransformOptions.disabled() : options;
    }

    /** 设置客户端区块引用缓存偏好（由各变体在客户端配置加载时调用）；默认开启。 */
    public static void configureClientCache(boolean enabled) {
        clientCacheEnabled = enabled;
    }

    /**
     * 设置客户端区块引用缓存偏好 + 跨会话持久化（由各变体在客户端配置加载时调用）。
     *
     * @param enabled     是否启用 CRC（advertise + 安装逆向包装）
     * @param persist     是否跨会话落盘持久化（关掉则仅会话内 REF）
     * @param persistBytes 持久缓存字节预算（磁盘 + 内存 warm 共用；&lt;=0 用默认值）
     */
    public static void configureClientCache(boolean enabled, boolean persist, long persistBytes) {
        clientCacheEnabled = enabled;
        clientCachePersist = persist;
        clientCachePersistBytes = persistBytes > 0 ? persistBytes : ChunkCacheFormat.DEFAULT_PERSIST_BYTES;
    }

    public static ProxyHandle start(String remoteHost, int remotePort, int level, Mode requestedMode) throws IOException {
        return start(remoteHost, remotePort, remoteHost, remotePort, remoteHost, remotePort, level, CompressionOptions.none(), requestedMode);
    }

    public static ProxyHandle start(
        String remoteHost,
        int remotePort,
        String presentedHost,
        int presentedPort,
        int level,
        Mode requestedMode
    ) throws IOException {
        return start(remoteHost, remotePort, remoteHost, remotePort, presentedHost, presentedPort, level, CompressionOptions.none(), requestedMode);
    }

    public static ProxyHandle start(
        String remoteHost,
        int remotePort,
        String statusHost,
        int statusPort,
        String presentedHost,
        int presentedPort,
        int level,
        Mode requestedMode
    ) throws IOException {
        return start(remoteHost, remotePort, statusHost, statusPort, presentedHost, presentedPort, level, CompressionOptions.none(), requestedMode);
    }

    public static ProxyHandle start(
        String remoteHost,
        int remotePort,
        String statusHost,
        int statusPort,
        String presentedHost,
        int presentedPort,
        int level,
        CompressionOptions compression,
        Mode requestedMode
    ) throws IOException {
        CompressionOptions options = compression == null ? CompressionOptions.none() : compression;
        ServerSocket listener = new ServerSocket();
        listener.bind(new InetSocketAddress("127.0.0.1", 0));

        Mode resolvedMode = resolveMode(remoteHost, remotePort, requestedMode);
        LOGGER.info(
            "zstdnet: TCP local proxy armed {} -> {}:{} (status {}:{}, presented {}:{}, mode {})",
            listener.getLocalSocketAddress(),
            remoteHost,
            remotePort,
            statusHost,
            statusPort,
            presentedHost,
            presentedPort,
            resolvedMode
        );
        AtomicBoolean running = new AtomicBoolean(true);
        ProxyStats stats = new ProxyStats();
        Thread acceptThread = new Thread(
            () -> acceptLoop(listener, running, remoteHost, remotePort, statusHost, statusPort, presentedHost, presentedPort, level, options, resolvedMode, stats),
            "zstdnet-accept-" + ACCEPT_SEQ.getAndIncrement() + "-" + remoteHost + ":" + remotePort
        );
        acceptThread.setDaemon(true);
        acceptThread.start();

        UdpForwarder udpForwarder = startUdpForwarder(remoteHost, remotePort, listener.getLocalPort());

        return new ProxyHandle(listener, running, acceptThread, udpForwarder, resolvedMode, remoteHost, remotePort, stats);
    }

    /**
     * 判断 {@code address} 是否为当前活跃的 ZstdNet 客户端本地代理端点（环回地址 + 已登记的本地监听端口）。
     * <p>
     * 客户端补丁点用它识别「本连接由 ZstdNet 接管（明文转发，永不开 AES）」，从而在原版那些以
     * {@code Connection.isEncrypted()} 作为「安全连接」判定的地方（如 TAB 列表头像绘制门控）把代理连接
     * 视作安全连接——否则正版玩家的 TAB 头像会因连接未加密而被原版隐藏。仅影响走本地代理的连接，
     * 直连/非环回连接行为不变。
     */
    public static boolean isLocalProxyEndpoint(SocketAddress address) {
        if (!(address instanceof InetSocketAddress)) {
            return false;
        }
        InetSocketAddress inet = (InetSocketAddress) address;
        InetAddress ip = inet.getAddress();
        if (ip == null || !ip.isLoopbackAddress()) {
            return false;
        }
        return ACTIVE_LOCAL_PROXY_PORTS.contains(inet.getPort());
    }

    private static UdpForwarder startUdpForwarder(String remoteHost, int remotePort, int localPort) {
        try {
            UdpForwarder forwarder = new UdpForwarder(remoteHost, remotePort, localPort);
            forwarder.start();
            LOGGER.info("zstdnet: UDP passthrough armed 127.0.0.1:{} -> {}:{}", localPort, remoteHost, remotePort);
            return forwarder;
        } catch (IOException e) {
            LOGGER.warn("zstdnet: UDP passthrough disabled on 127.0.0.1:{} -> {}:{}: {}", localPort, remoteHost, remotePort, e.toString());
            return null;
        }
    }

    private static Mode resolveMode(String remoteHost, int remotePort, Mode requestedMode) {
        if (requestedMode == null || requestedMode == Mode.AUTO) {
            Mode picked = probeRawStatus(remoteHost, remotePort) ? Mode.RAW : Mode.ZSTD;
            LOGGER.info("zstdnet: auto mode {}:{} -> {}", remoteHost, remotePort, picked);
            return picked;
        }
        return requestedMode;
    }

    private static boolean probeRawStatus(String remoteHost, int remotePort) {
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress(remoteHost, remotePort), 1500);
            probe.setSoTimeout(1500);

            byte[] hostBytes = remoteHost.getBytes(StandardCharsets.UTF_8);
            byte[] handshakePayload = ByteArrayOps.concat(
                VarIntCodec.encode(0),
                VarIntCodec.encode(763),
                VarIntCodec.encode(hostBytes.length),
                hostBytes,
                new byte[]{(byte) (remotePort >>> 8), (byte) remotePort},
                VarIntCodec.encode(1)
            );

            PacketIo.writePacket(probe.getOutputStream(), handshakePayload);
            PacketIo.writePacket(probe.getOutputStream(), VarIntCodec.encode(0));

            byte[] firstPacket = PacketIo.readPacket(probe.getInputStream());
            if (firstPacket.length == 0) {
                return false;
            }

            VarIntRead packetId = VarIntCodec.read(firstPacket, 0);
            if (packetId == null || packetId.value() != 0) {
                return false;
            }

            VarIntRead jsonLength = VarIntCodec.read(firstPacket, packetId.next());
            if (jsonLength == null || jsonLength.value() < 0) {
                return false;
            }

            return jsonLength.next() + jsonLength.value() <= firstPacket.length;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void acceptLoop(
        ServerSocket listener,
        AtomicBoolean running,
        String remoteHost,
        int remotePort,
        String statusHost,
        int statusPort,
        String presentedHost,
        int presentedPort,
        int level,
        CompressionOptions compression,
        Mode mode,
        ProxyStats stats
    ) {
        LOGGER.info(
            "zstdnet: TCP accept loop waiting on {} for {}:{} (mode {})",
            listener.getLocalSocketAddress(),
            remoteHost,
            remotePort,
            mode
        );
        while (running.get()) {
            try {
                Socket localClient = listener.accept();
                LOGGER.info(
                    "zstdnet: TCP accepted local client {} -> {} for {}:{}",
                    localClient.getRemoteSocketAddress(),
                    localClient.getLocalSocketAddress(),
                    remoteHost,
                    remotePort
                );
                WORKERS.execute(() -> handleConnection(
                    localClient,
                    remoteHost,
                    remotePort,
                    statusHost,
                    statusPort,
                    presentedHost,
                    presentedPort,
                    level,
                    compression,
                    mode,
                    stats
                ));
            } catch (SocketException e) {
                if (running.get()) {
                    LOGGER.warn("zstdnet: accept failed: {}", e.toString());
                }
                return;
            } catch (Exception e) {
                LOGGER.warn("zstdnet: accept failed: {}", e.toString());
            }
        }
    }

    private static void handleConnection(
        Socket localClient,
        String remoteHost,
        int remotePort,
        String statusHost,
        int statusPort,
        String presentedHost,
        int presentedPort,
        int level,
        CompressionOptions compression,
        Mode mode,
        ProxyStats stats
    ) {
        try {
            localClient.setTcpNoDelay(true);
            localClient.setSoTimeout(5000);
            LOGGER.info(
                "zstdnet: waiting for Minecraft handshake from {} for {}:{}",
                localClient.getRemoteSocketAddress(),
                remoteHost,
                remotePort
            );
            byte[] handshake = readPacketWithRetry(localClient.getInputStream(), 5000);
            if (handshake.length == 0) {
                LOGGER.warn("zstdnet: handshake timeout from {} for {}:{}", localClient.getRemoteSocketAddress(), remoteHost, remotePort);
                closeQuietly(localClient);
                return;
            }

            localClient.setSoTimeout(0);
            byte[] rewrittenHandshake = rewriteHandshakeDestination(handshake, presentedHost, presentedPort);
            Integer nextState = extractHandshakeNextState(handshake);
            boolean isStatus = nextState != null && nextState == 1;
            LOGGER.info(
                "zstdnet: Minecraft handshake received from {} for {}:{} nextState={} mode={} status={} firstPacketBytes={}",
                localClient.getRemoteSocketAddress(),
                remoteHost,
                remotePort,
                nextState,
                mode,
                isStatus,
                handshake.length
            );

            if (isStatus) {
                handleRawConnection(localClient, statusHost, statusPort, rewrittenHandshake, stats);
                return;
            }

            if (mode == Mode.RAW) {
                handleRawConnection(localClient, remoteHost, remotePort, rewrittenHandshake, stats);
            } else {
                // 玩家在断开界面点了「改用离线身份进入」（正版身份保护的自助解除）：本次登录握手带上确认标记。
                String display = displayAddress(remoteHost, remotePort, presentedHost, presentedPort);
                if (PremiumGuardAck.takeClientArm(display)) {
                    LOGGER.info("zstdnet: sending offline-identity confirmation to {}", display);
                    rewrittenHandshake = rewriteHandshakeDestination(handshake, presentedHost, presentedPort, true);
                }
                handleZstdConnection(localClient, remoteHost, remotePort, presentedHost, presentedPort,
                    level, compression, rewrittenHandshake, stats);
            }
        } catch (Exception e) {
            LOGGER.warn(
                "zstdnet: local proxy failed for {} while targeting {}:{}: {}",
                localClient.getRemoteSocketAddress(),
                remoteHost,
                remotePort,
                e.toString(),
                e
            );
            closeQuietly(localClient);
        }
    }

    private static void handleRawConnection(
        Socket localClient,
        String remoteHost,
        int remotePort,
        byte[] firstPacket,
        ProxyStats stats
    ) throws Exception {
        try (Socket client = localClient; Socket upstream = new Socket()) {
            LOGGER.info(
                "zstdnet: opening RAW upstream {} -> {}:{}",
                client.getRemoteSocketAddress(),
                remoteHost,
                remotePort
            );
            upstream.connect(new InetSocketAddress(remoteHost, remotePort), 5000);
            upstream.setTcpNoDelay(true);
            upstream.setSoTimeout(0);
            LOGGER.info(
                "zstdnet: RAW upstream connected local {} -> remote {}",
                upstream.getLocalSocketAddress(),
                upstream.getRemoteSocketAddress()
            );

            OutputStream upstreamOut = new CountingOutputStream(upstream.getOutputStream(), stats::addClientToServerRawPassthrough);
            PacketIo.writePacket(upstreamOut, firstPacket);
            upstreamOut.flush();

            Future<?> upstreamWriter = WORKERS.submit(() -> {
                try {
                    StreamTransfer.copyAndFlush(client.getInputStream(), upstreamOut);
                } catch (Exception ignored) {
                } finally {
                    try {
                        upstream.shutdownOutput();
                    } catch (Exception ignored) {
                    }
                }
            });

            Future<?> downstreamWriter = WORKERS.submit(() -> {
                try {
                    StreamTransfer.copyAndFlush(
                        new CountingInputStream(upstream.getInputStream(), stats::addServerToClientRawPassthrough),
                        client.getOutputStream()
                    );
                } catch (Exception ignored) {
                } finally {
                    try {
                        client.shutdownOutput();
                    } catch (Exception ignored) {
                    }
                }
            });

            upstreamWriter.get();
            downstreamWriter.get();
        }
    }

    private static void handleZstdConnection(
        Socket localClient,
        String remoteHost,
        int remotePort,
        String presentedHost,
        int presentedPort,
        int level,
        CompressionOptions compression,
        byte[] firstPacket,
        ProxyStats stats
    ) throws Exception {
        AndroidZstdNativeLoader.prepare(LOGGER);
        CompressionOptions options = compression == null ? CompressionOptions.none() : compression;
        // 下行解压用本端配置的同一本字典：服务端会回显客户端在上行“亮明”的字典（见 ServerProxyRuntime 协商）。
        byte[] clientDict = options.hasDictionary() ? options.dictionary() : null;
        final String displayHost = presentedHost == null || presentedHost.isEmpty() ? remoteHost : presentedHost;
        final int displayPort = presentedPort > 0 ? presentedPort : remotePort;
        final String displayAddress = displayAddress(remoteHost, remotePort, presentedHost, presentedPort);
        final ConnectionDiagnostics.Session session =
            ConnectionDiagnostics.begin(displayAddress, remoteHost + ":" + remotePort, "ZSTD");
        try (Socket client = localClient; Socket upstream = new Socket()) {
            LOGGER.info(
                "zstdnet: opening ZSTD upstream {} -> {}:{} level {}",
                client.getRemoteSocketAddress(),
                remoteHost,
                remotePort,
                level
            );
            try {
                upstream.connect(new InetSocketAddress(remoteHost, remotePort), 5000);
            } catch (IOException connectErr) {
                // 拨号失败：按异常类型给登录态客户端一个明确原因（拒绝 / 超时 / 域名解析失败），而不是原版无原因的「连接中断」。
                LOGGER.warn("zstdnet: ZSTD upstream connect failed {}:{}: {}", remoteHost, remotePort, connectErr.toString());
                session.notice(CODE_UNREACHABLE, connectErr);
                LoginDisconnect.trySendJson(client.getOutputStream(),
                    unreachableMessage(displayAddress, connectErr, knownServerHint(displayHost, displayPort)));
                return;
            }
            upstream.setTcpNoDelay(true);
            // 登录期给读超时（卡死的服务器不会回数据也不会断 TCP）；收到首个有效下行字节后会清零（见下方下行 worker）。
            upstream.setSoTimeout(LOGIN_RESPONSE_TIMEOUT_MS);
            LOGGER.info(
                "zstdnet: ZSTD upstream connected local {} -> remote {}",
                upstream.getLocalSocketAddress(),
                upstream.getRemoteSocketAddress()
            );

            // 跨会话持久化（v2）：打开本服务器的磁盘缓存，取本会话 warm 快照。其键集就是要发给服务端的 manifest，
            // 也是 WARM_REF 重放的来源。持久化关闭 / 首连无缓存时为空——此时不发 manifest（见下方写出处的线兼容说明）。
            final ChunkCacheStore cacheStore = (clientCacheEnabled && clientCachePersist)
                ? ChunkCacheStore.open(remoteHost, remotePort, clientCachePersistBytes)
                : null;
            final Map<Hash128, byte[]> warmSnapshot = cacheStore != null ? cacheStore.snapshotWarm() : Collections.emptyMap();

            Future<?> upstreamWriter = WORKERS.submit(() -> {
                try (OutputStream zstdOut = ZstdStreams.newCompressor(
                    new CountingOutputStream(upstream.getOutputStream(), stats::addClientToServerZstd),
                    level,
                    options,
                    options.hasDictionary()
                )) {
                    OutputStream countedRawOut = new CountingOutputStream(zstdOut, stats::addClientToServerRaw);
                    PacketIo.writePacket(countedRawOut, firstPacket);
                    // 跨会话 manifest：仅当本会话确有可声明的持久区块（warm 非空）时才在握手后插一帧 ZNCM。
                    // 线兼容关键不变量：warm 非空 ⟺ 之前曾对“这台服务器”成功跑过 CRC（解码端只在解 ZNCR 的 FULL/PATCH
                    // 时写穿透落盘），故对端必是会 consume manifest 的当前版服务端 → 安全。warm 为空（首连 / 未升级或不支持
                    // 的服务端 / 持久化关闭）时绝不发：空 manifest 零收益，却会被尚未实现 consume 的旧版服务端当作 login-start
                    // 转发给后端而断登录。缺帧时当前版服务端的自纠错路径会把下一帧当 login-start 转发，连接照常。
                    if (clientCacheEnabled
                        && ChunkCacheFormat.MAX_SUPPORTED_VERSION >= ChunkCacheFormat.VERSION_MANIFEST
                        && !warmSnapshot.isEmpty()) {
                        PacketIo.writePacket(countedRawOut, ChunkManifest.encode(warmSnapshot.keySet()));
                    }
                    countedRawOut.flush();
                    StreamTransfer.copyAndFlush(client.getInputStream(), countedRawOut);
                    // 游戏客户端先关了连接（玩家退出 / 原版超时 / 收到踢出包后关闭）：先到先得地记下结局。
                    session.end(ConnectionDiagnostics.Outcome.CLIENT_CLOSED, null);
                } catch (Exception upErr) {
                    LOGGER.debug("zstdnet: ZSTD upstream writer ended for {}: {}", displayAddress, upErr.toString());
                } finally {
                    try {
                        upstream.shutdownOutput();
                    } catch (Exception ignored) {
                    }
                }
            });

            // 探测对端是否真的会说 ZSTD：登录阶段若一个有效解压字节都没收到（首帧非 zstd 帧 / 直接 EOF），
            // 说明握手没正常完成。但成因有多种（对端没装 ZstdNet / 后端崩溃重启 / FRP 背后后端已死），绝不能一律
            // 报「未安装 zstd」——否则服务器异常崩溃时会被误判。下面用 MagicSniffingInputStream 旁路记录对端实际回了
            // 什么字节，在 finally 里按失败模式选措辞（见 classifyNoProduce）。
            // 一旦透传过任意有效字节就锁死 producedAny：之后即便对端发来的是正常的服务端断开，也原样透传、绝不再覆盖。
            final AtomicBoolean producedAny = new AtomicBoolean(false);
            final MagicSniffingInputStream sniffer = new MagicSniffingInputStream(upstream.getInputStream());
            Future<?> downstreamWriter = WORKERS.submit(() -> {
                OutputStream clientOut = null;
                Exception downErr = null;
                try (InputStream zstdIn = ZstdStreams.newDecompressor(
                    new CountingInputStream(sniffer, stats::addServerToClientZstd),
                    options,
                    clientDict
                )) {
                    clientOut = new CountingOutputStream(client.getOutputStream(), stats::addServerToClientRaw);
                    // 启用变换 / CRC 时套上逆向包装；各层 MAGIC 自检：服务端实际未用该层则原样透传，不破坏字节。
                    // CRC 在最外层（与服务端编码端 CRC-在-zstd-之前 对称）；CRC 与实体变换服务端互斥，故至多一层生效、另一层透传。
                    InputStream downstream = zstdIn;
                    if (clientTransform.enabled()) {
                        downstream = new UntransformingInputStream(downstream);
                    }
                    if (clientCacheEnabled) {
                        downstream = new CacheUntransformingInputStream(
                            downstream, ChunkCacheFormat.DEFAULT_CACHE_BYTES, warmSnapshot, cacheStore, stats.cacheStats);
                    }
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    GuardCodeScanner guardScanner = new GuardCodeScanner();
                    while ((n = downstream.read(buf)) >= 0) {
                        if (n > 0) {
                            // 登录阶段（尚未压缩 / 加密）的下行里若出现正版身份保护的错误码，记下来：断开界面据此显示
                            // 「改用离线身份进入」按钮。只扫前 256KB，进入游戏后不再有任何开销。
                            if (guardScanner.scan(buf, n)) {
                                session.markGuardRejected();
                            }
                            if (producedAny.compareAndSet(false, true)) {
                                // 首个有效下行字节=握手已正常推进：撤掉登录期读超时，进入 play 阶段（play 下行可合法长时间空闲）。
                                try {
                                    upstream.setSoTimeout(0);
                                } catch (SocketException ignored) {
                                }
                                session.markEstablished();
                                KnownZstdServers.recordSuccess(displayHost, displayPort);
                            }
                            clientOut.write(buf, 0, n);
                            clientOut.flush();
                        }
                    }
                } catch (Exception e) {
                    downErr = e;
                } finally {
                    if (clientOut != null && !producedAny.get()) {
                        // 整条下行从未产出有效字节。按对端实际回了什么字节判别成因，给客户端一个不误导的原因。
                        // （sniffer 与 finally 在同一下行 worker 线程读写，无需跨线程同步。）
                        NoProduceReason reason =
                            classifyNoProduce(sniffer.rawSeen(), sniffer.firstBytes(), sniffer.firstLen());
                        boolean timedOut = isTimeout(downErr);
                        String code = noticeCodeFor(reason, timedOut);
                        LOGGER.warn("zstdnet: ZSTD session to {} produced no data ({}, timedOut={}, rawSeen={}): {}",
                            displayAddress, reason, timedOut, sniffer.rawSeen(), downErr == null ? "eof" : downErr.toString());
                        session.notice(code, downErr);
                        LoginDisconnect.trySendJson(clientOut, messageForNoProduce(reason, timedOut, displayAddress,
                            knownServerHint(displayHost, displayPort), downErr));
                    } else if (producedAny.get()) {
                        session.end(ConnectionDiagnostics.classifyDownstreamEnd(downErr), downErr);
                        if (downErr != null && ConnectionDiagnostics.isDecodeError(downErr)) {
                            LOGGER.warn("zstdnet: ZSTD stream from {} is corrupt: {}", displayAddress, downErr.toString());
                        }
                    }
                    try {
                        client.shutdownOutput();
                    } catch (Exception ignored) {
                    }
                }
            });

            upstreamWriter.get();
            downstreamWriter.get();
        }
    }

    /**
     * 在「整条下行无有效产出」时，按对端（服务端）实际回了哪些原始字节判别失败模式。纯函数，便于单测。
     *
     * @param rawSeen  从对端 socket 读到的原始字节总数（解压前）
     * @param first    首 &le;4 个原始字节
     * @param firstLen first 中实际有效的字节数
     */
    static NoProduceReason classifyNoProduce(long rawSeen, byte[] first, int firstLen) {
        if (rawSeen <= 0 || firstLen <= 0) {
            // 对端一字节都没回：可能没装 / 没启用，也可能正在重启 / 崩溃 / 卡死。模糊 → 中性。
            return NoProduceReason.NO_RESPONSE;
        }
        if (firstLen < 4) {
            // 只回了 1~3 字节就断：太少，无法确证是不是 zstd 帧。保守归中性，避免把崩溃误说成「没装」。
            return NoProduceReason.NO_RESPONSE;
        }
        if (ZstdStreams.startsWithFrameMagic(first, firstLen)) {
            // 回了真 zstd 帧的开头却没解出有效内容：后端多半在握手期间崩了 / 断了。
            return NoProduceReason.SERVER_DROPPED;
        }
        // 回了 >=4 个明显非 zstd 的字节：确有证据对端不会说 ZSTD。
        return NoProduceReason.NO_BACKEND;
    }

    /** 失败模式 → 错误码。NO_RESPONSE 再按「读超时（对方一直沉默）」与「对方立即断开」细分。 */
    static String noticeCodeFor(NoProduceReason reason, boolean timedOut) {
        switch (reason) {
            case SERVER_DROPPED:
                return CODE_DROPPED;
            case NO_BACKEND:
                return CODE_NOT_ZSTD;
            case NO_RESPONSE:
            default:
                return timedOut ? CODE_NO_RESPONSE : CODE_CLOSED;
        }
    }

    /** 把失败模式映射到给客户端的断开文案（JSON 文本组件）。 */
    static String messageForNoProduce(NoProduceReason reason, boolean timedOut, String address,
                                      String knownHint, Throwable error) {
        String detail = error == null ? null : ConnectionDiagnostics.describe(error);
        switch (reason) {
            case SERVER_DROPPED:
                return noticeJson(CODE_DROPPED, "zstdnet.disconnect.dropped.title", "zstdnet.disconnect.dropped.body",
                    new String[]{address}, knownHint, detail);
            case NO_BACKEND:
                // 对端确实回了非 zstd 数据：这里才允许说「不是 ZstdNet 服务器」。近期正常记录在此不适用（已有确凿反证）。
                return noticeJson(CODE_NOT_ZSTD, "zstdnet.disconnect.not_zstd.title", "zstdnet.disconnect.not_zstd.body",
                    new String[]{address}, null, detail);
            case NO_RESPONSE:
            default:
                if (timedOut) {
                    return noticeJson(CODE_NO_RESPONSE, "zstdnet.disconnect.no_response.title", "zstdnet.disconnect.no_response.body",
                        new String[]{address, String.valueOf(LOGIN_RESPONSE_TIMEOUT_MS / 1000)}, knownHint, null);
                }
                return noticeJson(CODE_CLOSED, "zstdnet.disconnect.closed.title", "zstdnet.disconnect.closed.body",
                    new String[]{address}, knownHint, detail);
        }
    }

    /** 异常链上是否有 socket 读超时（可能被 zstd-jni 的解压流包过一层）。 */
    static boolean isTimeout(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException) {
                return true;
            }
            if (cur == cur.getCause()) {
                break;
            }
        }
        return false;
    }

    /** 在下行前 256KB 里查找正版身份保护错误码（ASCII，跨缓冲区边界也能命中）。单线程使用。 */
    static final class GuardCodeScanner {
        private static final byte[] NEEDLE = PremiumGuardAck.GUARD_CODE.getBytes(StandardCharsets.US_ASCII);
        private static final long LIMIT = 256 * 1024;
        private final byte[] tail = new byte[NEEDLE.length - 1];
        private int tailLen;
        private long scanned;
        private boolean found;

        boolean scan(byte[] buf, int len) {
            if (found || scanned >= LIMIT) {
                return false;
            }
            scanned += len;
            byte[] window = new byte[tailLen + len];
            System.arraycopy(tail, 0, window, 0, tailLen);
            System.arraycopy(buf, 0, window, tailLen, len);
            outer:
            for (int i = 0; i + NEEDLE.length <= window.length; i++) {
                for (int j = 0; j < NEEDLE.length; j++) {
                    if (window[i + j] != NEEDLE[j]) {
                        continue outer;
                    }
                }
                found = true;
                return true;
            }
            tailLen = Math.min(tail.length, window.length);
            System.arraycopy(window, window.length - tailLen, tail, 0, tailLen);
            return false;
        }
    }

    /**
     * 旁路嗅探流：被动记录从对端读到的原始字节总数与首 4 字节，用于在「整条下行无有效产出」时判别失败模式。
     * 透传不改变任何字节、无超时、无阻塞 peek。由下行 worker 单线程读写，故字段无需 volatile。
     */
    static final class MagicSniffingInputStream extends FilterInputStream {
        private long rawSeen;
        private final byte[] firstBytes = new byte[4];
        private int firstLen;

        MagicSniffingInputStream(InputStream in) {
            super(Objects.requireNonNull(in));
        }

        private void capture(byte[] b, int off, int len) {
            rawSeen += len;
            for (int i = 0; i < len && firstLen < firstBytes.length; i++) {
                firstBytes[firstLen++] = b[off + i];
            }
        }

        @Override
        public int read() throws IOException {
            int v = in.read();
            if (v >= 0) {
                rawSeen++;
                if (firstLen < firstBytes.length) {
                    firstBytes[firstLen++] = (byte) v;
                }
            }
            return v;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                capture(b, off, n);
            }
            return n;
        }

        long rawSeen() {
            return rawSeen;
        }

        byte[] firstBytes() {
            return firstBytes;
        }

        int firstLen() {
            return firstLen;
        }
    }

    private static byte[] readPacketWithRetry(InputStream in, int maxWaitMillis) throws IOException {
        long deadline = System.currentTimeMillis() + Math.max(200L, maxWaitMillis);
        byte[] prefix = new byte[5];
        int prefixLength = 0;
        Integer payloadLength = null;
        int payloadStart = -1;
        byte[] payload = null;
        int payloadRead = 0;

        while (System.currentTimeMillis() < deadline) {
            try {
                int next = in.read();
                if (next < 0) {
                    if (prefixLength == 0 && payloadRead == 0) {
                        return new byte[0];
                    }
                    throw new EOFException("unexpected eof during packet read");
                }

                if (payloadLength == null) {
                    if (prefixLength >= prefix.length) {
                        throw new IOException("packet length varint too large");
                    }
                    prefix[prefixLength++] = (byte) next;
                    VarIntRead packetLength = VarIntCodec.read(prefix, 0, prefixLength);
                    if (packetLength != null) {
                        payloadLength = packetLength.value();
                        payloadStart = packetLength.next();
                        if (payloadLength <= 0) {
                            return new byte[0];
                        }
                        payload = new byte[payloadLength];
                        int extra = prefixLength - payloadStart;
                        if (extra > 0) {
                            System.arraycopy(prefix, payloadStart, payload, 0, extra);
                            payloadRead = extra;
                        }
                    }
                } else {
                    payload[payloadRead++] = (byte) next;
                }

                if (payloadLength != null && payloadRead >= payloadLength) {
                    return payload;
                }
            } catch (SocketTimeoutException ignored) {
            } catch (SocketException e) {
                String message = e.getMessage();
                if (message != null && message.toLowerCase().contains("timed out")) {
                    continue;
                }
                throw e;
            }
        }

        return new byte[0];
    }

    private static Integer extractHandshakeNextState(byte[] handshakePayload) {
        VarIntRead packetId = VarIntCodec.read(handshakePayload, 0);
        if (packetId == null || packetId.value() != 0) {
            return null;
        }

        VarIntRead protocol = VarIntCodec.read(handshakePayload, packetId.next());
        if (protocol == null) {
            return null;
        }

        VarIntRead hostLength = VarIntCodec.read(handshakePayload, protocol.next());
        if (hostLength == null || hostLength.value() < 0) {
            return null;
        }

        int afterHost = hostLength.next() + hostLength.value();
        int afterPort = afterHost + 2;
        if (afterPort > handshakePayload.length) {
            return null;
        }

        VarIntRead nextState = VarIntCodec.read(handshakePayload, afterPort);
        return nextState == null ? null : nextState.value();
    }

    /** 本地代理对外展示的服务器地址（玩家填写的地址；缺省回落实际连接目标）。 */
    static String displayAddress(String remoteHost, int remotePort, String presentedHost, int presentedPort) {
        String host = presentedHost == null || presentedHost.isEmpty() ? remoteHost : presentedHost;
        int port = presentedPort > 0 ? presentedPort : remotePort;
        return host + ":" + port;
    }

    static byte[] rewriteHandshakeDestination(byte[] handshakePayload, String host, int port) {
        return rewriteHandshakeDestination(handshakePayload, host, port, false);
    }

    private static byte[] rewriteHandshakeDestination(byte[] handshakePayload, String host, int port, boolean guardAck) {
        if (handshakePayload == null || handshakePayload.length == 0 || host == null || host.trim().isEmpty()) {
            return handshakePayload;
        }

        VarIntRead packetId = VarIntCodec.read(handshakePayload, 0);
        if (packetId == null || packetId.value() != 0) {
            return handshakePayload;
        }

        VarIntRead protocol = VarIntCodec.read(handshakePayload, packetId.next());
        if (protocol == null) {
            return handshakePayload;
        }

        VarIntRead hostLength = VarIntCodec.read(handshakePayload, protocol.next());
        if (hostLength == null || hostLength.value() < 0) {
            return handshakePayload;
        }

        int hostStart = hostLength.next();
        int hostEnd = hostStart + hostLength.value();
        int portStart = hostEnd;
        int portEnd = portStart + 2;
        if (portEnd > handshakePayload.length) {
            return handshakePayload;
        }

        String originalHost = new String(handshakePayload, hostStart, hostLength.value(), StandardCharsets.UTF_8);
        String hostQuery = extractHandshakeHostQuery(originalHost);
        String hostSuffix = Platforms.get().adjustHandshakeHostSuffix(extractHandshakeHostSuffix(originalHost));
        // advertise 本端支持的最高变换版本（服务端据此决定是否对下行变换）。默认关闭时不追加，握手与历史一致。
        TransformOptions ct = clientTransform;
        if (ct.enabled()) {
            hostSuffix = hostSuffix + TransformHandshake.advertiseSuffix(ct.maxVersion());
        }
        // advertise 区块引用缓存能力（服务端据此决定是否对下行启用 CRC）。默认开启 → 自动协商；与 xform 标记独立共存。
        if (clientCacheEnabled) {
            hostSuffix = hostSuffix + ChunkCacheHandshake.advertiseSuffix(ChunkCacheFormat.MAX_SUPPORTED_VERSION);
        }
        if (guardAck) {
            hostSuffix = hostSuffix + PremiumGuardAck.handshakeSuffix();
        }
        byte[] hostBytes = (host + hostQuery + hostSuffix).getBytes(StandardCharsets.UTF_8);
        return ByteArrayOps.concat(
            ByteArrayOps.slice(handshakePayload, 0, protocol.next()),
            VarIntCodec.encode(hostBytes.length),
            hostBytes,
            new byte[]{(byte) (port >>> 8), (byte) port},
            ByteArrayOps.slice(handshakePayload, portEnd, handshakePayload.length)
        );
    }

    /**
     * MC 26.4+ 的握手 host 可带查询属性 {@code host?props}：连接 ID（{@code id@host} → {@code _id}）、{@code _o} 原始地址等，
     * 位于主机名之后、{@code \0} 后缀之前。改写目标主机时要原样保留，服务端的 {@code allowed-connection-ids} 据此放行。
     * 旧版本的 host 里不会出现 {@code '?'}（主机名不含该字符），所以对旧版本是空串、行为不变。
     */
    static String extractHandshakeHostQuery(String originalHost) {
        if (originalHost == null || originalHost.isEmpty()) {
            return "";
        }
        int nul = originalHost.indexOf('\0');
        String head = nul < 0 ? originalHost : originalHost.substring(0, nul);
        int query = head.indexOf('?');
        return query < 0 ? "" : head.substring(query);
    }

    private static String extractHandshakeHostSuffix(String originalHost) {
        if (originalHost == null || originalHost.isEmpty()) {
            return "";
        }
        int markerIndex = originalHost.indexOf('\0');
        if (markerIndex < 0) {
            return "";
        }
        return originalHost.substring(markerIndex);
    }

    private static void closeQuietly(Socket socket) {
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static final class UdpForwarder {
        private static final long SESSION_IDLE_TIMEOUT_MS = 60_000L;

        private final String remoteHost;
        private final int remotePort;
        private final int localPort;
        private final AtomicBoolean running = new AtomicBoolean();
        private final Map<SocketAddress, UdpSession> sessions = new ConcurrentHashMap<>();
        private DatagramSocket localSocket;
        private InetSocketAddress target;
        private Thread forwardThread;

        private UdpForwarder(String remoteHost, int remotePort, int localPort) {
            this.remoteHost = remoteHost;
            this.remotePort = remotePort;
            this.localPort = localPort;
        }

        private void start() throws IOException {
            localSocket = new DatagramSocket(null);
            localSocket.setReuseAddress(true);
            localSocket.bind(new InetSocketAddress("127.0.0.1", localPort));

            target = new InetSocketAddress(remoteHost, remotePort);
            running.set(true);

            forwardThread = new Thread(this::forwardLoop, "zstdnet-udp-fwd-" + UDP_SEQ.getAndIncrement() + "-" + remoteHost + ":" + remotePort);
            forwardThread.setDaemon(true);
            forwardThread.start();
        }

        private void stop() {
            running.set(false);
            if (localSocket != null) {
                localSocket.close();
            }
            sessions.values().forEach(UdpSession::stop);
            sessions.clear();
            joinQuietly(forwardThread);
        }

        private void forwardLoop() {
            byte[] buf = new byte[UDP_BUF_SIZE];

            while (running.get()) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    localSocket.receive(packet);

                    byte[] data = new byte[packet.getLength()];
                    System.arraycopy(packet.getData(), packet.getOffset(), data, 0, packet.getLength());
                    sessionFor(packet.getSocketAddress()).send(data);
                    cleanupExpiredSessions();
                } catch (SocketException e) {
                    if (running.get()) {
                        LOGGER.debug("zstdnet: UDP passthrough forward socket closed: {}", e.toString());
                    }
                    return;
                } catch (IOException e) {
                    if (running.get()) {
                        LOGGER.debug("zstdnet: UDP passthrough forward error: {}", e.toString());
                    }
                }
            }
        }

        private UdpSession sessionFor(SocketAddress clientAddress) throws IOException {
            UdpSession existing = sessions.get(clientAddress);
            if (existing != null) {
                return existing;
            }

            UdpSession created = new UdpSession(clientAddress);
            UdpSession raced = sessions.putIfAbsent(clientAddress, created);
            if (raced != null) {
                created.stop();
                return raced;
            }

            created.start();
            return created;
        }

        private void cleanupExpiredSessions() {
            long now = System.currentTimeMillis();
            sessions.entrySet().removeIf(entry -> {
                UdpSession session = entry.getValue();
                if (now - session.lastActivityMs() <= SESSION_IDLE_TIMEOUT_MS) {
                    return false;
                }
                session.stop();
                return true;
            });
        }

        private final class UdpSession {
            private final SocketAddress clientAddress;
            private final DatagramSocket upstreamSocket;
            private volatile long lastActivityMs = System.currentTimeMillis();
            private Thread returnThread;

            private UdpSession(SocketAddress clientAddress) throws SocketException {
                this.clientAddress = clientAddress;
                this.upstreamSocket = new DatagramSocket();
            }

            private void start() {
                returnThread = new Thread(this::returnLoop, "zstdnet-udp-ret-" + UDP_SEQ.getAndIncrement() + "-" + remoteHost + ":" + remotePort);
                returnThread.setDaemon(true);
                returnThread.start();
            }

            private void send(byte[] data) throws IOException {
                lastActivityMs = System.currentTimeMillis();
                upstreamSocket.send(new DatagramPacket(data, data.length, target));
            }

            private long lastActivityMs() {
                return lastActivityMs;
            }

            private void stop() {
                upstreamSocket.close();
                joinQuietly(returnThread);
            }

            private void returnLoop() {
                byte[] buf = new byte[UDP_BUF_SIZE];

                while (running.get() && !upstreamSocket.isClosed()) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buf, buf.length);
                        upstreamSocket.receive(packet);
                        lastActivityMs = System.currentTimeMillis();

                        byte[] data = new byte[packet.getLength()];
                        System.arraycopy(packet.getData(), packet.getOffset(), data, 0, packet.getLength());
                        localSocket.send(new DatagramPacket(data, data.length, clientAddress));
                    } catch (SocketException e) {
                        if (running.get()) {
                            LOGGER.debug("zstdnet: UDP passthrough return socket closed: {}", e.toString());
                        }
                        return;
                    } catch (IOException e) {
                        if (running.get()) {
                            LOGGER.debug("zstdnet: UDP passthrough return error: {}", e.toString());
                        }
                    }
                }
            }
        }

        private void joinQuietly(Thread thread) {
            if (thread == null) {
                return;
            }
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 客户端「单端口语音隧道」转发器（tunnel 模式）。
     *
     * <p>在 {@code 127.0.0.1:<语音端口>} 监听语音 mod 发来的 UDP（语音 mod 把服务器地址解析成了本地代理的
     * 127.0.0.1，端口取自它自己的握手），加上 {@link VoiceTunnelFrame} 包头后发往 zstdnet 的公网入口端口
     * （与游戏 UDP 同一个端口）；回程剥头后投回语音 mod。服务端按 channelId 拆分到后端对应语音端口。</p>
     */
    private static final class VoiceTunnelForwarder {
        private static final long SESSION_IDLE_TIMEOUT_MS = 60_000L;

        private final String remoteHost;
        private final int entryPort;
        private final int localPort;
        private final int channelId;
        private final AtomicBoolean running = new AtomicBoolean();
        private final Map<SocketAddress, Session> sessions = new ConcurrentHashMap<>();
        private DatagramSocket localSocket;
        private InetSocketAddress entry;
        private Thread forwardThread;

        private VoiceTunnelForwarder(String remoteHost, int entryPort, int localPort, int channelId) {
            this.remoteHost = remoteHost;
            this.entryPort = entryPort;
            this.localPort = localPort;
            this.channelId = channelId;
        }

        private void start() throws IOException {
            localSocket = new DatagramSocket(null);
            localSocket.setReuseAddress(true);
            localSocket.bind(new InetSocketAddress("127.0.0.1", localPort));

            entry = new InetSocketAddress(remoteHost, entryPort);
            running.set(true);

            forwardThread = new Thread(
                this::forwardLoop,
                "zstdnet-voice-fwd-" + UDP_SEQ.getAndIncrement() + "-ch" + channelId + "-" + localPort
            );
            forwardThread.setDaemon(true);
            forwardThread.start();
        }

        private void stop() {
            running.set(false);
            if (localSocket != null) {
                localSocket.close();
            }
            sessions.values().forEach(Session::stop);
            sessions.clear();
            joinQuietly(forwardThread);
        }

        private void forwardLoop() {
            byte[] buf = new byte[UDP_BUF_SIZE];
            while (running.get()) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    localSocket.receive(packet);

                    byte[] framed = VoiceTunnelFrame.wrap(channelId, packet.getData(), packet.getOffset(), packet.getLength());
                    sessionFor(packet.getSocketAddress()).send(framed);
                    cleanupExpiredSessions();
                } catch (SocketException e) {
                    if (running.get()) {
                        LOGGER.debug("zstdnet: voice tunnel forward socket closed: {}", e.toString());
                    }
                    return;
                } catch (IOException e) {
                    if (running.get()) {
                        LOGGER.debug("zstdnet: voice tunnel forward error: {}", e.toString());
                    }
                }
            }
        }

        private Session sessionFor(SocketAddress clientAddress) throws IOException {
            Session existing = sessions.get(clientAddress);
            if (existing != null) {
                return existing;
            }
            Session created = new Session(clientAddress);
            Session raced = sessions.putIfAbsent(clientAddress, created);
            if (raced != null) {
                created.stop();
                return raced;
            }
            created.start();
            return created;
        }

        private void cleanupExpiredSessions() {
            long now = System.currentTimeMillis();
            sessions.entrySet().removeIf(entry -> {
                Session session = entry.getValue();
                if (now - session.lastActivityMs <= SESSION_IDLE_TIMEOUT_MS) {
                    return false;
                }
                session.stop();
                return true;
            });
        }

        private void joinQuietly(Thread thread) {
            if (thread == null) {
                return;
            }
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private final class Session {
            private final SocketAddress clientAddress;
            private final DatagramSocket upstreamSocket;
            private volatile long lastActivityMs = System.currentTimeMillis();
            private Thread returnThread;

            private Session(SocketAddress clientAddress) throws SocketException {
                this.clientAddress = clientAddress;
                this.upstreamSocket = new DatagramSocket();
            }

            private void start() {
                returnThread = new Thread(
                    this::returnLoop,
                    "zstdnet-voice-ret-" + UDP_SEQ.getAndIncrement() + "-ch" + channelId + "-" + localPort
                );
                returnThread.setDaemon(true);
                returnThread.start();
            }

            private void send(byte[] framed) throws IOException {
                lastActivityMs = System.currentTimeMillis();
                upstreamSocket.send(new DatagramPacket(framed, framed.length, entry));
            }

            private void stop() {
                upstreamSocket.close();
                joinQuietly(returnThread);
            }

            private void returnLoop() {
                byte[] buf = new byte[UDP_BUF_SIZE];
                while (running.get() && !upstreamSocket.isClosed()) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buf, buf.length);
                        upstreamSocket.receive(packet);
                        lastActivityMs = System.currentTimeMillis();

                        // 只接受属于本通道的 ZV1 回程帧，剥头后投回语音 mod。
                        if (!VoiceTunnelFrame.isFrame(packet.getData(), packet.getOffset(), packet.getLength())
                            || VoiceTunnelFrame.channelId(packet.getData(), packet.getOffset()) != channelId) {
                            continue;
                        }
                        int payloadOff = packet.getOffset() + VoiceTunnelFrame.HEADER_LEN;
                        int payloadLen = packet.getLength() - VoiceTunnelFrame.HEADER_LEN;
                        byte[] data = new byte[payloadLen];
                        System.arraycopy(packet.getData(), payloadOff, data, 0, payloadLen);
                        localSocket.send(new DatagramPacket(data, data.length, clientAddress));
                    } catch (SocketException e) {
                        if (running.get()) {
                            LOGGER.debug("zstdnet: voice tunnel return socket closed: {}", e.toString());
                        }
                        return;
                    } catch (IOException e) {
                        if (running.get()) {
                            LOGGER.debug("zstdnet: voice tunnel return error: {}", e.toString());
                        }
                    }
                }
            }
        }
    }

    public static final class HostPort {
        private final String host;
        private final int port;

        public HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }

        public String host() {
            return this.host;
        }

        public int port() {
            return this.port;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof HostPort)) {
                return false;
            }
            HostPort other = (HostPort) o;
            return this.port == other.port && Objects.equals(this.host, other.host);
        }

        @Override
        public int hashCode() {
            return Objects.hash(host, port);
        }

        @Override
        public String toString() {
            return "HostPort[host=" + host + ", port=" + port + "]";
        }

        public static HostPort parse(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                throw new IllegalArgumentException("empty addr");
            }

            String value = raw.trim();
            if (value.startsWith("[") && value.contains("]")) {
                int end = value.indexOf(']');
                String host = value.substring(1, end);
                if (end + 1 < value.length() && value.charAt(end + 1) == ':') {
                    int port = Integer.parseInt(value.substring(end + 2).trim());
                    return new HostPort(host, port);
                }
                return new HostPort(host, 25565);
            }

            int lastColon = value.lastIndexOf(':');
            int firstColon = value.indexOf(':');
            if (lastColon > 0 && firstColon == lastColon) {
                String host = value.substring(0, lastColon).trim();
                int port = Integer.parseInt(value.substring(lastColon + 1).trim());
                return new HostPort(host, port);
            }

            return new HostPort(value, 25565);
        }
    }

    public static final class ProxyHandle implements AutoCloseable {
        private final ServerSocket listener;
        private final AtomicBoolean running;
        private final Thread acceptThread;
        private final UdpForwarder udpForwarder;
        private final Mode mode;
        private final String remoteHost;
        private final int remotePort;
        private final ProxyStats stats;
        private final int localPort;
        private final Object voiceLock = new Object();
        private final List<Runnable> voiceStops = new ArrayList<>();

        private ProxyHandle(
            ServerSocket listener,
            AtomicBoolean running,
            Thread acceptThread,
            UdpForwarder udpForwarder,
            Mode mode,
            String remoteHost,
            int remotePort,
            ProxyStats stats
        ) {
            this.listener = listener;
            this.running = running;
            this.acceptThread = acceptThread;
            this.udpForwarder = udpForwarder;
            this.mode = mode;
            this.remoteHost = remoteHost;
            this.remotePort = remotePort;
            this.stats = stats;
            // 端口在构造时定格（即便之后只关 listener 而保留会话，localPort() 仍稳定可用）。
            this.localPort = listener.getLocalPort();
            ACTIVE_LOCAL_PROXY_PORTS.add(this.localPort);
        }

        public int localPort() {
            return localPort;
        }

        public Mode mode() {
            return mode;
        }

        public String remoteHost() {
            return remoteHost;
        }

        public int remotePort() {
            return remotePort;
        }

        public StatsSnapshot statsSnapshot() {
            return stats.snapshot(mode, remoteHost, remotePort);
        }

        /**
         * 按服务端下发的语音端口计划，在本机为每个语音端口开监听（零配置兼容各类语音 mod）。
         * 可重复调用（先全部撤销再重建），由服务端在玩家进服后下发触发（见各变体 VoicePortSync）。
         *
         * @param transport {@code tunnel}（语音也走入口端口）或 {@code bridge}（直连真实服务器同端口）
         * @param ports     服务端探测到的语音端口（有序，下标即隧道 channelId）
         */
        public void armVoicePorts(String transport, List<Integer> ports) {
            synchronized (voiceLock) {
                disarmVoicePortsLocked();
                if (ports == null || ports.isEmpty()) {
                    return;
                }
                boolean bridge = "bridge".equalsIgnoreCase(transport);
                for (int i = 0; i < ports.size(); i++) {
                    int voicePort = ports.get(i);
                    if (voicePort < 1 || voicePort > 65535) {
                        continue;
                    }
                    try {
                        voiceStops.add(bridge ? startVoiceBridge(voicePort) : startVoiceTunnel(i, voicePort));
                    } catch (IOException e) {
                        LOGGER.warn("zstdnet: failed to arm voice port {} ({}): {}", voicePort, bridge ? "bridge" : "tunnel", e.toString());
                    }
                }
            }
        }

        /** 撤销所有已开的语音监听（断开连接 / 重新下发时调用）。 */
        public void disarmVoicePorts() {
            synchronized (voiceLock) {
                disarmVoicePortsLocked();
            }
        }

        private void disarmVoicePortsLocked() {
            for (Runnable stop : voiceStops) {
                try {
                    stop.run();
                } catch (Exception ignored) {
                }
            }
            voiceStops.clear();
        }

        private Runnable startVoiceBridge(int voicePort) throws IOException {
            UdpForwarder forwarder = new UdpForwarder(remoteHost, voicePort, voicePort);
            forwarder.start();
            LOGGER.info("zstdnet: voice bridge armed 127.0.0.1:{} -> {}:{}", voicePort, remoteHost, voicePort);
            return forwarder::stop;
        }

        private Runnable startVoiceTunnel(int channelId, int voicePort) throws IOException {
            VoiceTunnelForwarder forwarder = new VoiceTunnelForwarder(remoteHost, remotePort, voicePort, channelId);
            forwarder.start();
            LOGGER.info("zstdnet: voice tunnel armed 127.0.0.1:{} -> {}:{} (channel {})", voicePort, remoteHost, remotePort, channelId);
            return forwarder::stop;
        }

        public void closeListener() {
            int localPort = localPort();
            boolean wasRunning = running.getAndSet(false);
            LOGGER.info(
                "zstdnet: closing TCP listener 127.0.0.1:{} -> {}:{} (wasRunning={})",
                localPort,
                remoteHost,
                remotePort,
                wasRunning
            );
            try {
                listener.close();
            } catch (IOException ignored) {
            }
            try {
                acceptThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            ACTIVE_LOCAL_PROXY_PORTS.remove(localPort);
            running.set(false);
            disarmVoicePorts();
            if (udpForwarder != null) {
                udpForwarder.stop();
            }
            closeListener();
        }
    }

    public static final class StatsSnapshot {
        private final Mode mode;
        private final String remoteHost;
        private final int remotePort;
        private final long rawUpBytes;
        private final long rawDownBytes;
        private final long wireUpBytes;
        private final long wireDownBytes;
        private final long rawUpRate;
        private final long rawDownRate;
        private final long wireUpRate;
        private final long wireDownRate;
        private final double ratioPercent;
        private final long cacheRefHits;
        private final long cacheWarmHits;
        private final long cachePatchHits;
        private final long cacheSavedBytes;

        public StatsSnapshot(
            Mode mode,
            String remoteHost,
            int remotePort,
            long rawUpBytes,
            long rawDownBytes,
            long wireUpBytes,
            long wireDownBytes,
            long rawUpRate,
            long rawDownRate,
            long wireUpRate,
            long wireDownRate,
            double ratioPercent,
            long cacheRefHits,
            long cacheWarmHits,
            long cachePatchHits,
            long cacheSavedBytes
        ) {
            this.mode = mode;
            this.remoteHost = remoteHost;
            this.remotePort = remotePort;
            this.rawUpBytes = rawUpBytes;
            this.rawDownBytes = rawDownBytes;
            this.wireUpBytes = wireUpBytes;
            this.wireDownBytes = wireDownBytes;
            this.rawUpRate = rawUpRate;
            this.rawDownRate = rawDownRate;
            this.wireUpRate = wireUpRate;
            this.wireDownRate = wireDownRate;
            this.ratioPercent = ratioPercent;
            this.cacheRefHits = cacheRefHits;
            this.cacheWarmHits = cacheWarmHits;
            this.cachePatchHits = cachePatchHits;
            this.cacheSavedBytes = cacheSavedBytes;
        }

        public Mode mode() {
            return this.mode;
        }

        public String remoteHost() {
            return this.remoteHost;
        }

        public int remotePort() {
            return this.remotePort;
        }

        public long rawUpBytes() {
            return this.rawUpBytes;
        }

        public long rawDownBytes() {
            return this.rawDownBytes;
        }

        public long wireUpBytes() {
            return this.wireUpBytes;
        }

        public long wireDownBytes() {
            return this.wireDownBytes;
        }

        public long rawUpRate() {
            return this.rawUpRate;
        }

        public long rawDownRate() {
            return this.rawDownRate;
        }

        public long wireUpRate() {
            return this.wireUpRate;
        }

        public long wireDownRate() {
            return this.wireDownRate;
        }

        public double ratioPercent() {
            return this.ratioPercent;
        }

        public long cacheRefHits() {
            return this.cacheRefHits;
        }

        public long cacheWarmHits() {
            return this.cacheWarmHits;
        }

        public long cachePatchHits() {
            return this.cachePatchHits;
        }

        public long cacheSavedBytes() {
            return this.cacheSavedBytes;
        }

        /** 区块引用缓存是否产生过收益（任一 REF/WARM/PATCH 命中）。 */
        public boolean hasCacheActivity() {
            return cacheRefHits > 0 || cacheWarmHits > 0 || cachePatchHits > 0;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof StatsSnapshot)) {
                return false;
            }
            StatsSnapshot other = (StatsSnapshot) o;
            return this.remotePort == other.remotePort
                && this.rawUpBytes == other.rawUpBytes
                && this.rawDownBytes == other.rawDownBytes
                && this.wireUpBytes == other.wireUpBytes
                && this.wireDownBytes == other.wireDownBytes
                && this.rawUpRate == other.rawUpRate
                && this.rawDownRate == other.rawDownRate
                && this.wireUpRate == other.wireUpRate
                && this.wireDownRate == other.wireDownRate
                && Double.compare(this.ratioPercent, other.ratioPercent) == 0
                && this.cacheRefHits == other.cacheRefHits
                && this.cacheWarmHits == other.cacheWarmHits
                && this.cachePatchHits == other.cachePatchHits
                && this.cacheSavedBytes == other.cacheSavedBytes
                && Objects.equals(this.mode, other.mode)
                && Objects.equals(this.remoteHost, other.remoteHost);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                mode,
                remoteHost,
                remotePort,
                rawUpBytes,
                rawDownBytes,
                wireUpBytes,
                wireDownBytes,
                rawUpRate,
                rawDownRate,
                wireUpRate,
                wireDownRate,
                ratioPercent,
                cacheRefHits,
                cacheWarmHits,
                cachePatchHits,
                cacheSavedBytes
            );
        }

        @Override
        public String toString() {
            return "StatsSnapshot[mode=" + mode
                + ", remoteHost=" + remoteHost
                + ", remotePort=" + remotePort
                + ", rawUpBytes=" + rawUpBytes
                + ", rawDownBytes=" + rawDownBytes
                + ", wireUpBytes=" + wireUpBytes
                + ", wireDownBytes=" + wireDownBytes
                + ", rawUpRate=" + rawUpRate
                + ", rawDownRate=" + rawDownRate
                + ", wireUpRate=" + wireUpRate
                + ", wireDownRate=" + wireDownRate
                + ", ratioPercent=" + ratioPercent
                + ", cacheRefHits=" + cacheRefHits
                + ", cacheWarmHits=" + cacheWarmHits
                + ", cachePatchHits=" + cachePatchHits
                + ", cacheSavedBytes=" + cacheSavedBytes + "]";
        }
    }

    private static final class ProxyStats {
        private static final long RATE_SAMPLE_INTERVAL_MS = 500L;

        private final AtomicLong rawUpBytes = new AtomicLong();
        private final AtomicLong rawDownBytes = new AtomicLong();
        private final AtomicLong wireUpBytes = new AtomicLong();
        private final AtomicLong wireDownBytes = new AtomicLong();
        /** 客户端区块引用缓存命中计数（由各连接的 CacheUntransformingInputStream 旁路更新）。 */
        private final CacheStats cacheStats = new CacheStats();

        private volatile long sampleAtMs = System.currentTimeMillis();
        private volatile long sampledRawUpBytes;
        private volatile long sampledRawDownBytes;
        private volatile long sampledWireUpBytes;
        private volatile long sampledWireDownBytes;
        private volatile long rawUpRate;
        private volatile long rawDownRate;
        private volatile long wireUpRate;
        private volatile long wireDownRate;

        private void addClientToServerRaw(long bytes) {
            if (bytes > 0) {
                rawUpBytes.addAndGet(bytes);
            }
        }

        private void addServerToClientRaw(long bytes) {
            if (bytes > 0) {
                rawDownBytes.addAndGet(bytes);
            }
        }

        private void addClientToServerZstd(long bytes) {
            if (bytes > 0) {
                wireUpBytes.addAndGet(bytes);
            }
        }

        private void addServerToClientZstd(long bytes) {
            if (bytes > 0) {
                wireDownBytes.addAndGet(bytes);
            }
        }

        private void addClientToServerRawPassthrough(long bytes) {
            if (bytes > 0) {
                rawUpBytes.addAndGet(bytes);
                wireUpBytes.addAndGet(bytes);
            }
        }

        private void addServerToClientRawPassthrough(long bytes) {
            if (bytes > 0) {
                rawDownBytes.addAndGet(bytes);
                wireDownBytes.addAndGet(bytes);
            }
        }

        private synchronized StatsSnapshot snapshot(Mode mode, String remoteHost, int remotePort) {
            long now = System.currentTimeMillis();
            long currentRawUp = rawUpBytes.get();
            long currentRawDown = rawDownBytes.get();
            long currentWireUp = wireUpBytes.get();
            long currentWireDown = wireDownBytes.get();

            long elapsedMs = now - sampleAtMs;
            if (elapsedMs >= RATE_SAMPLE_INTERVAL_MS) {
                rawUpRate = scaleRate(currentRawUp - sampledRawUpBytes, elapsedMs);
                rawDownRate = scaleRate(currentRawDown - sampledRawDownBytes, elapsedMs);
                wireUpRate = scaleRate(currentWireUp - sampledWireUpBytes, elapsedMs);
                wireDownRate = scaleRate(currentWireDown - sampledWireDownBytes, elapsedMs);

                sampledRawUpBytes = currentRawUp;
                sampledRawDownBytes = currentRawDown;
                sampledWireUpBytes = currentWireUp;
                sampledWireDownBytes = currentWireDown;
                sampleAtMs = now;
            }

            long totalRaw = currentRawUp + currentRawDown;
            long totalWire = currentWireUp + currentWireDown;
            double ratio = totalRaw <= 0 ? 0.0D : (double) totalWire * 100.0D / (double) totalRaw;
            return new StatsSnapshot(
                mode,
                remoteHost,
                remotePort,
                currentRawUp,
                currentRawDown,
                currentWireUp,
                currentWireDown,
                rawUpRate,
                rawDownRate,
                wireUpRate,
                wireDownRate,
                ratio,
                cacheStats.refHits(),
                cacheStats.warmHits(),
                cacheStats.patchHits(),
                cacheStats.savedBytes()
            );
        }

        private long scaleRate(long deltaBytes, long elapsedMs) {
            if (deltaBytes <= 0 || elapsedMs <= 0) {
                return 0L;
            }
            return Math.max(0L, Math.round(deltaBytes * (1000.0D / elapsedMs)));
        }
    }

    private static final class CountingInputStream extends InputStream {
        private final InputStream delegate;
        private final Counter counter;

        private CountingInputStream(InputStream delegate, Counter counter) {
            this.delegate = Objects.requireNonNull(delegate);
            this.counter = Objects.requireNonNull(counter);
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value >= 0) {
                counter.add(1);
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int read = delegate.read(b, off, len);
            if (read > 0) {
                counter.add(read);
            }
            return read;
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final Counter counter;

        private CountingOutputStream(OutputStream delegate, Counter counter) {
            this.delegate = Objects.requireNonNull(delegate);
            this.counter = Objects.requireNonNull(counter);
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            counter.add(1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            if (len > 0) {
                counter.add(len);
            }
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }
    }

    @FunctionalInterface
    private interface Counter {
        void add(long bytes);
    }
}
