package cn.tohsaka.factory.zstdnet.server;

import cn.tohsaka.factory.zstdnet.core.compress.CompressionOptions;
import cn.tohsaka.factory.zstdnet.core.protocol.PacketIo;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntCodec;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntRead;
import cn.tohsaka.factory.zstdnet.platform.Platform;
import cn.tohsaka.factory.zstdnet.platform.Platforms;
import cn.tohsaka.factory.zstdnet.proxy.LocalZstdNet;
import cn.tohsaka.factory.zstdnet.proxy.ZstdProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：服务器「启动中 / 主线程卡死 / 后端没在跑」时，代理代为转告的真实原因能经本地代理完整送到客户端，
 * 服务器列表 ping 也拿到对应状态（而不是被误报成「没装 ZstdNet」/「无响应」）。
 */
class ServerProxyRuntimeStateNoticeTest {

    private static final int PROTOCOL = 767;

    private Platform previousPlatform;
    private Path configDir;
    private ServerProxyRuntime runtime;
    private LocalZstdNet.ProxyHandle proxy;
    private ServerSocket backend;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        configDir = dir;
        previousPlatform = Platforms.get();
        Platforms.set(new Platform() {
            @Override
            public Path configDir() {
                return dir;
            }

            @Override
            public boolean isClient() {
                return false;
            }
        });
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) {
            try {
                proxy.close();
            } catch (Exception ignored) {
            }
        }
        if (runtime != null) {
            runtime.stop();
        }
        if (backend != null) {
            try {
                backend.close();
            } catch (IOException ignored) {
            }
        }
        DedicatedAutoPortState.clear();
        ServerHealth.reset();
        Platforms.set(previousPlatform);
        LocalZstdNet.configureClientCache(true, true, 0L);
    }

    private int startRuntime(boolean booting, String extraConfig) throws IOException {
        backend = new ServerSocket();
        backend.bind(new InetSocketAddress("127.0.0.1", 0));
        int listenPort = freePort();
        Files.write(configDir.resolve("zstdnet-server.properties"),
            ("enabled=true\nauto_takeover=true\n" + extraConfig).getBytes(StandardCharsets.UTF_8));
        DedicatedAutoPortState.set(new AutoPortPlan("127.0.0.1", listenPort, "127.0.0.1", backend.getLocalPort()));
        runtime = new ServerProxyRuntime();
        if (booting) {
            runtime.startDuringBoot(backend.getLocalPort());
        } else {
            runtime.start(backend.getLocalPort());
        }
        assertTrue(runtime.isRunning(), "server proxy should be listening");
        LocalZstdNet.configureClientCache(true, false, 0L);
        proxy = LocalZstdNet.start(
            "127.0.0.1", listenPort,
            "127.0.0.1", listenPort,
            "127.0.0.1", listenPort,
            3, CompressionOptions.none(), LocalZstdNet.Mode.ZSTD);
        return listenPort;
    }

    /** 经本地代理登录，读到的第一个包应是登录断开（id 0），返回其 JSON。 */
    private String loginAndReadDisconnect(int timeoutMs) throws IOException {
        try (Socket game = new Socket("127.0.0.1", proxy.localPort())) {
            game.setSoTimeout(timeoutMs);
            OutputStream out = game.getOutputStream();
            InputStream in = game.getInputStream();
            PacketIo.writePacket(out, handshake(PROTOCOL, "localhost", 25565, 2));
            PacketIo.writePacket(out, loginStart("Steve"));
            out.flush();
            return readStringPacket(PacketIo.readPacket(in));
        }
    }

    @Test
    void startingServerTellsPlayersToWait() throws Exception {
        int listenPort = startRuntime(true, "");

        // ZstdProbe 必须判为 ZSTD（启动中也会回压缩 status），否则会被错误地回退成原版直连。
        assertEquals(ZstdProbe.Result.ZSTD, ZstdProbe.probe("127.0.0.1", listenPort, 2000, 3000));

        String json = loginAndReadDisconnect(5000);
        assertTrue(json.contains("ZN-S01"), json);
        assertTrue(json.contains("服务器正在启动"), json);

        // 原版服务器列表 ping：合成「启动中」MOTD。
        try (Socket ping = new Socket("127.0.0.1", listenPort)) {
            ping.setSoTimeout(5000);
            OutputStream out = ping.getOutputStream();
            PacketIo.writePacket(out, handshake(PROTOCOL, "localhost", listenPort, 1));
            PacketIo.writePacket(out, VarIntCodec.encode(0));
            out.flush();
            String status = readStringPacket(PacketIo.readPacket(ping.getInputStream()));
            assertTrue(status.contains("\"protocol\":-1"), status);
            assertTrue(status.contains("启动中"), status);
        }

        // 启动完成后转为正常转发：同一个监听端口，后端开始收到连接。
        runtime.markServerReady();
        assertEquals(ServerHealth.Phase.RUNNING, ServerHealth.phase());
        backend.setSoTimeout(5000);
        try (Socket game = new Socket("127.0.0.1", proxy.localPort())) {
            OutputStream out = game.getOutputStream();
            PacketIo.writePacket(out, handshake(PROTOCOL, "localhost", 25565, 2));
            PacketIo.writePacket(out, loginStart("Steve"));
            out.flush();
            try (Socket accepted = backend.accept()) {
                accepted.setSoTimeout(5000);
                byte[] forwardedHandshake = PacketIo.readPacket(accepted.getInputStream());
                assertTrue(forwardedHandshake.length > 0);
            }
        }
    }

    @Test
    void earlyEntryListensDuringBootAndIsPromotedInPlace() throws Exception {
        backend = new ServerSocket();
        backend.bind(new InetSocketAddress("127.0.0.1", 0));
        int listenPort = freePort();
        Files.write(configDir.resolve("zstdnet-server.properties"),
            ("enabled=true\nauto_takeover=false\nlisten=127.0.0.1:" + listenPort
                + "\ntarget=127.0.0.1:" + backend.getLocalPort() + "\n").getBytes(StandardCharsets.UTF_8));
        runtime = new ServerProxyRuntime();
        runtime.prepareEarlyEntry(); // mod 初始化时
        assertTrue(runtime.isRunning(), "startup listener should be bound before the server starts");
        assertEquals(ServerHealth.Phase.STARTING, ServerHealth.phase());
        LocalZstdNet.configureClientCache(true, false, 0L);
        proxy = LocalZstdNet.start("127.0.0.1", listenPort, "127.0.0.1", listenPort, "127.0.0.1", listenPort,
            3, CompressionOptions.none(), LocalZstdNet.Mode.ZSTD);

        assertTrue(loginAndReadDisconnect(5000).contains("ZN-S01"));

        runtime.start(backend.getLocalPort()); // ServerStarted：就地转正（同一个监听 socket）
        assertEquals(ServerHealth.Phase.RUNNING, ServerHealth.phase());
        backend.setSoTimeout(5000);
        try (Socket game = new Socket("127.0.0.1", proxy.localPort())) {
            OutputStream out = game.getOutputStream();
            PacketIo.writePacket(out, handshake(PROTOCOL, "localhost", 25565, 2));
            PacketIo.writePacket(out, loginStart("Steve"));
            out.flush();
            try (Socket accepted = backend.accept()) {
                accepted.setSoTimeout(5000);
                assertTrue(PacketIo.readPacket(accepted.getInputStream()).length > 0);
            }
        }
    }

    @Test
    void frozenMainThreadIsReportedBeforeClientTimeout() throws Exception {
        startRuntime(false, "freeze_notice_after=1s\n");
        ServerHealth.heartbeat(); // 主线程跳过一次，然后「卡住」
        Thread silentBackend = new Thread(() -> {
            try (Socket s = backend.accept()) {
                // 后端（网络线程）收下连接但主线程卡死：一个字节都不回。
                s.setSoTimeout(10_000);
                while (s.getInputStream().read() >= 0) {
                    // drain
                }
            } catch (IOException ignored) {
            }
        }, "silent-backend");
        silentBackend.setDaemon(true);
        silentBackend.start();

        long start = System.nanoTime();
        String json = loginAndReadDisconnect(12_000);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(json.contains("ZN-S02"), json);
        assertTrue(json.contains("秒没有响应"), json);
        assertTrue(elapsedMs < 10_000, "freeze notice took " + elapsedMs + " ms");
    }

    @Test
    void backendDownIsReportedAsServerNotRunning() throws Exception {
        startRuntime(false, "");
        backend.close(); // 游戏进程没在跑：拨号被拒
        String json = loginAndReadDisconnect(8000);
        assertTrue(json.contains("ZN-S04"), json);
        assertTrue(json.contains("游戏服务器没有在运行"), json);
    }

    // ---- helpers ----

    private static String readStringPacket(byte[] packet) {
        VarIntRead id = VarIntCodec.read(packet, 0, packet.length);
        assertEquals(0, id.value(), "expected packet id 0");
        VarIntRead len = VarIntCodec.read(packet, id.next(), packet.length);
        return new String(packet, len.next(), len.value(), StandardCharsets.UTF_8);
    }

    private static int freePort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static byte[] handshake(int protocol, String host, int port, int nextState) {
        byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
        return concat(
            VarIntCodec.encode(0x00),
            VarIntCodec.encode(protocol),
            VarIntCodec.encode(hostBytes.length),
            hostBytes,
            new byte[]{(byte) (port >>> 8), (byte) port},
            VarIntCodec.encode(nextState));
    }

    private static byte[] loginStart(String name) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        return concat(VarIntCodec.encode(0x00), VarIntCodec.encode(nameBytes.length), nameBytes, new byte[16]);
    }

    private static byte[] concat(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] a : arrays) {
            out.write(a, 0, a.length);
        }
        return out.toByteArray();
    }
}
