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

package cn.tohsaka.factory.zstdnet.coremod;

import cn.tohsaka.factory.zstdnet.ClientConfig;
import cn.tohsaka.factory.zstdnet.core.compress.ClientDictionaryStore;
import cn.tohsaka.factory.zstdnet.core.compress.CompressionOptions;
import cn.tohsaka.factory.zstdnet.platform.Platforms;
import cn.tohsaka.factory.zstdnet.proxy.ConnectTargets;
import cn.tohsaka.factory.zstdnet.proxy.LocalZstdNet;
import cn.tohsaka.factory.zstdnet.proxy.RawFallbackNotice;
import cn.tohsaka.factory.zstdnet.proxy.ZstdProbe;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerAddress;
import net.minecraft.client.multiplayer.ServerData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Coremod 钩子，注入 {@code ConnectingScreen.connect(String, int)} 以保证一切对外连接都经过 ZstdNet 本地代理。
 * 这修复了 ServerRedirect 等以编程方式发起连接（绕过多人界面 UI 钩子）的 mod 的兼容性。
 * <p>
 * 1.16.5 与 1.18.2+ 不同：没有静态 {@code ConnectScreen.startConnecting(...,ServerAddress,...)}，连接由
 * {@code ConnectingScreen} 构造器读取 {@code serverData.serverIP} 后调用私有 {@code connect(String ip, int port)}
 * 发起。故 coremod 改注入 {@code connect(String,int)}，把 (ip,port) 交给本钩子重写为本地代理地址：
 * 钩子返回一个 {@link ServerAddress}，coremod 再取其 getIP()/getPort() 写回局部变量。
 */
public final class ConnectScreenHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConnectScreenHooks.class);
    private static volatile boolean bypassing;
    private static volatile LocalZstdNet.ProxyHandle currentProxy;
    private static final Object LOCK = new Object();

    private ConnectScreenHooks() {
    }

    /**
     * 标记下一次 connect 调用为「已代理」（由 ClientProxyPublisher 在自己构造 ConnectingScreen 前调用）。
     */
    public static void setBypass(boolean bypass) {
        bypassing = bypass;
    }

    /**
     * 最近一次连接的真实服务器地址 / 条目（断开界面「改用离线身份进入」按钮据此重连）。
     * 1.16.5 的 {@link ServerAddress} 构造器私有、{@code fromString} 不认不带方括号的 IPv6，故主机 / 端口分开存。
     */
    private static volatile String lastHost;
    private static volatile int lastPort;
    private static volatile ServerData lastServerData;

    public static String lastTargetHost() {
        return lastHost;
    }

    public static int lastTargetPort() {
        return lastPort;
    }

    public static ServerData lastServerData() {
        return lastServerData;
    }

    /**
     * 登记一次连接的真实目标。钩子在 {@code connect(ip, port)} 开头自动登记；ClientProxyPublisher 直接连本地代理时
     * 钩子只看到 127.0.0.1，由它显式登记。本机地址（本地代理自身）不记。仅客户端主线程调用。
     */
    public static void rememberTarget(String host, int port, ServerData serverData) {
        if (host == null || "127.0.0.1".equals(host) || "localhost".equals(host)) {
            return;
        }
        lastServerData = serverData;
        lastPort = port;
        lastHost = host;
    }

    /**
     * 由 coremod 在 {@code ConnectingScreen.connect(ip, port)} 开头调用。
     * 返回一个可能改写过的 {@link ServerAddress}：若需接管则指向本地 zstd 代理，否则原样返回 (ip:port)。
     */
    public static ServerAddress interceptConnect(String ip, int port) {
        // connect(ip,port) 拿不到 ServerData：ConnectingScreen(parent,mc,serverData) 构造器调用 connect 前已 setServerData，
        // 取当前条目即可（仅作显示用；重连目标始终是这里的 ip:port）。
        rememberTarget(ip, port, Minecraft.getInstance().getCurrentServerData());
        ServerAddress original = ServerAddress.fromString(ip + ":" + port);
        if (bypassing) {
            bypassing = false;
            return original;
        }
        if (ip == null) {
            return original;
        }

        // 不代理本机连接（已代理或本地）。
        if ("127.0.0.1".equals(ip) || "localhost".equals(ip) || "::1".equals(ip)) {
            return original;
        }

        String remoteAddr = ip + ":" + port;
        InetSocketAddress resolved;
        try {
            // 1.16.5 无 ServerNameResolver/ResolvedServerAddress；用 InetAddress 直接解析 A 记录用于 LAN 判定。
            resolved = new InetSocketAddress(InetAddress.getByName(ip), port);
        } catch (Exception e) {
            return original;
        }

        // 局域网/本机/私网目标：默认直连，不接管（与 ClientProxyPublisher.connect 一致）。
        if (ConnectTargets.isDirectLanTarget(resolved) && !ClientConfig.compressLan()) {
            return original;
        }

        String connectHost = resolved.getHostString();
        if (connectHost == null || connectHost.trim().isEmpty()) {
            connectHost = ip;
        }

        // 新的连接决策开始：清掉上一次连接可能残留的回退提示。
        RawFallbackNotice.clear();

        // 回退兼容（raw_fallback，默认开）：对端不说 ZSTD（樱花等联机映射的原版端口）→ 不接管，原样直连；
        // 连不上（可能离线）→ 照常接管，保留既有的登录期友好报错。与 ClientProxyPublisher.connect 一致。
        if (ClientConfig.rawFallback()
            && ZstdProbe.probe(connectHost, port) == ZstdProbe.Result.NO_ZSTD) {
            boolean knownRelay = ConnectTargets.isKnownRelayHost(ip) || ConnectTargets.isKnownRelayHost(connectHost);
            LOGGER.info("zstdnet: intercepted connect {} does not speak ZSTD -> keep vanilla direct connection (knownRelay={})", remoteAddr, knownRelay);
            RawFallbackNotice.arm(remoteAddr, knownRelay);
            return original;
        }

        try {
            synchronized (LOCK) {
                closeCurrentProxy();
                CompressionOptions compression = ClientDictionaryStore.resolveFor(
                    Platforms.get().configDir(), remoteAddr, ClientConfig.compression());
                LocalZstdNet.configureClientTransform(ClientConfig.transform());
                LocalZstdNet.configureClientCache(ClientConfig.cacheEnabled(), ClientConfig.cachePersist(), ClientConfig.cachePersistBytes());
                LocalZstdNet.ProxyHandle proxy = LocalZstdNet.start(
                    connectHost,
                    port,
                    connectHost,
                    port,
                    connectHost,
                    port,
                    ClientConfig.getLevel(),
                    compression,
                    LocalZstdNet.Mode.ZSTD
                );
                currentProxy = proxy;
                String localAddr = "127.0.0.1:" + proxy.localPort();
                LOGGER.info("zstdnet: intercepted programmatic connect {} -> local {}", remoteAddr, localAddr);
                return ServerAddress.fromString(localAddr);
            }
        } catch (IOException e) {
            LOGGER.warn("zstdnet: failed to start proxy for intercepted connect {}: {}", remoteAddr, e.toString());
            return original;
        }
    }

    /**
     * coremod 辅助：取 {@link ServerAddress} 的主机串。由注入到 {@code ConnectingScreen.connect} 的字节码调用，
     * 以避免在 coremod 里直接生成对混淆 {@code ServerAddress.getIP()} 的调用（其 SRG 名运行期才定）——
     * 本方法是普通 Java，经 reobf 后 {@code getIP()} 会被正确映射到运行期名。
     */
    public static String hostOf(ServerAddress address) {
        return address.getIP();
    }

    /** coremod 辅助：取 {@link ServerAddress} 的端口。理由同 {@link #hostOf(ServerAddress)}。 */
    public static int portOf(ServerAddress address) {
        return address.getPort();
    }

    public static LocalZstdNet.ProxyHandle takeProxy() {
        synchronized (LOCK) {
            LocalZstdNet.ProxyHandle proxy = currentProxy;
            currentProxy = null;
            return proxy;
        }
    }

    private static void closeCurrentProxy() {
        if (currentProxy != null) {
            try {
                currentProxy.close();
            } catch (Exception ignored) {
            }
            currentProxy = null;
        }
    }
}
