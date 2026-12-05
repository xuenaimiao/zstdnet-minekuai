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

package cn.tohsaka.factory.zstdnet.server;

import cn.tohsaka.factory.zstdnet.core.compress.DictionaryFiles;
import cn.tohsaka.factory.zstdnet.platform.Platforms;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

public final class ServerProxyConfigFile {
    private static final int DEFAULT_MINECRAFT_PORT = 25565;
    private static final int DEFAULT_ZSTD_PORT = 25565;
    private static final int DEFAULT_BACKEND_PORT = 25566;
    private static final int DEFAULT_VOICE_CHAT_PORT = 24454;
    private static final int DEFAULT_VOICE_CHAT_LISTEN_PORT = 24455;
    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;
    private static final String DEFAULT_LISTEN_HOST = "0.0.0.0";
    private static final String DEFAULT_TARGET_HOST = "127.0.0.1";
    private static final String DEFAULT_VOICE_CHAT_LISTEN = DEFAULT_LISTEN_HOST + ":" + DEFAULT_VOICE_CHAT_LISTEN_PORT;
    private static final String DEFAULT_VOICE_TRANSPORT = "tunnel";
    private static final String DEFAULT_TRUSTED_PROXY_IPS = "127.0.0.1,::1,0:0:0:0:0:0:0:1";
    private static final Set<String> KNOWN_KEYS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        "enabled",
        "auto_takeover",
        "listen",
        "target",
        "lan_compression",
        "voice_chat_passthrough",
        "voice_chat_listen",
        "voice_chat_target",
        "voice_transport",
        "extra_udp_ports",
        "level",
        "long_distance_matching",
        "window_log",
        "transform",
        "transform_max_version",
        "transform_coalesce_ms",
        "chunk_cache",
        "dictionary",
        "dictionary_auto",
        "dictionary_capture",
        "dictionary_train",
        "max_conn_per_ip",
        "max_req_per_window",
        "request_window",
        "ban_duration",
        "ban_permanent_after",
        "max_global_conn",
        "max_global_req_per_window",
        "max_login_per_window",
        "lockdown_duration",
        "lockdown_login_interval",
        "flood_bypass_ips",
        "flash_session",
        "handshake_timeout",
        "stats_interval",
        "flush_interval",
        "idle_timeout",
        "max_rate_per_conn_bps",
        "max_rate_global_bps",
        "burst_bytes",
        "proxy_protocol",
        "trusted_proxy_ips",
        "startup_notice",
        "freeze_notice_after",
        "real_ip_forwarding",
        "premium_verification",
        "premium_verification_mode",
        "premium_session_server",
        "premium_pass_real_ip",
        "premium_uuid_guard",
        "premium_uuid_guard_self_service"
    )));
    private static final String DEFAULT_PREMIUM_VERIFICATION = "auto";
    private static final String DEFAULT_PREMIUM_VERIFICATION_MODE = "lenient";

    private ServerProxyConfigFile() {
    }

    public static Path path() {
        return Platforms.get().configDir().resolve("zstdnet-server.properties");
    }

    /** 自动模式下训练产物的固定文件名。 */
    public static final String AUTO_TRAINED_DICT = "trained.dict";

    /**
     * 解析「当前实际生效的字典文件名」：显式 {@code dictionary=} 优先；否则当 {@code dictionary_auto=true}
     * 且已训练出 {@code trained.dict} 时回退到它。两处读字典的地方（运行时压缩 + play 阶段下发）都走这里，避免漂移。
     *
     * @return 字典文件名；都没有时返回空串
     */
    public static String resolveDictionaryName(Properties props, Path configDir) {
        String name = props.getProperty("dictionary", "").trim();
        if (!name.isEmpty()) {
            return name;
        }
        boolean auto = Boolean.parseBoolean(props.getProperty("dictionary_auto", "false").trim());
        if (auto && Files.isRegularFile(DictionaryFiles.dictDir(configDir).resolve(AUTO_TRAINED_DICT))) {
            return AUTO_TRAINED_DICT;
        }
        return "";
    }

    /**
     * 读取服务端当前实际生效的字典字节（供 play 阶段向客户端自动下发）。自动模式下训练完成后会自动返回 {@code trained.dict}。
     *
     * @return 字典字节；未配置或读取失败时返回 null
     */
    public static byte[] loadDictionaryBytes() {
        Path configDir = path().getParent();
        String name = resolveDictionaryName(loadProperties(), configDir);
        if (name.isEmpty()) {
            return null;
        }
        try {
            return DictionaryFiles.load(configDir, name);
        } catch (Exception ex) {
            return null;
        }
    }

    public static int readListenPort() {
        return parsePort(loadProperties().getProperty("listen", "0.0.0.0:" + DEFAULT_ZSTD_PORT), DEFAULT_ZSTD_PORT);
    }

    public static int readTargetPort() {
        return parsePort(loadProperties().getProperty("target", "127.0.0.1:" + DEFAULT_BACKEND_PORT), DEFAULT_BACKEND_PORT);
    }

    /**
     * 「开放到局域网」的存档主机是否启用 zstd 压缩代理。默认 {@code false}：局域网走原版直连，
     * 体验与不装 mod 一致；仅 FRP/内网穿透等「把开放到局域网的存档经隧道转发并压缩」的场景才设为 true。
     * 对专用服无影响（专用服始终压缩）。
     */
    public static boolean readLanCompression() {
        return Boolean.parseBoolean(loadProperties().getProperty("lan_compression", "false").trim());
    }

    public static int readVoiceListenPort() {
        return parsePort(loadProperties().getProperty("voice_chat_listen", DEFAULT_VOICE_CHAT_LISTEN), DEFAULT_VOICE_CHAT_LISTEN_PORT);
    }

    public static int readVoiceTargetPort() {
        return parsePort(loadProperties().getProperty("voice_chat_target", defaultVoiceChatTarget()), defaultVoiceChatTargetPort());
    }

    /** 内置正版验证总开关原始值（auto / on / off）。 */
    public static String readPremiumVerification() {
        return loadProperties().getProperty("premium_verification", DEFAULT_PREMIUM_VERIFICATION).trim();
    }

    /** 验证不通过策略原始值（lenient / strict）。 */
    public static String readPremiumVerificationMode() {
        return loadProperties().getProperty("premium_verification_mode", DEFAULT_PREMIUM_VERIFICATION_MODE).trim();
    }

    /** 会话服务基址（留空=Mojang 官方）。 */
    public static String readPremiumSessionServer() {
        return loadProperties().getProperty("premium_session_server", "").trim();
    }

    /** 核验时是否附带玩家真实 IP。 */
    public static boolean readPremiumPassRealIp() {
        return Boolean.parseBoolean(loadProperties().getProperty("premium_pass_real_ip", "false").trim());
    }

    /**
     * 插件端是否还原「经 zstd 代理进来的玩家」的真实 IP（默认开启）。
     * <p>仅插件端读取：mod 变体由 coremod/mixin（{@code zstdnet_server_real_ip}）恒定完成同一件事，与本项无关。
     */
    public static boolean readRealIpForwarding() {
        return Boolean.parseBoolean(loadProperties().getProperty("real_ip_forwarding", "true").trim());
    }

    /** 正版身份保护：曾正版进服的玩家名验证失败时拒绝而非静默降级离线（默认开启）。 */
    public static boolean readPremiumUuidGuard() {
        return Boolean.parseBoolean(loadProperties().getProperty("premium_uuid_guard", "true").trim());
    }

    public static boolean readPremiumGuardSelfService() {
        return Boolean.parseBoolean(loadProperties().getProperty("premium_uuid_guard_self_service", "true").trim());
    }

    public static void writeListenPort(int port) throws IOException {
        writePorts(port, null);
    }

    public static void writeTargetPort(int port) throws IOException {
        writePorts(null, port);
    }

    public static void writeVoiceTargetPort(int port) throws IOException {
        writeVoicePorts(null, port);
    }

    public static void writeVoiceListenPort(int port) throws IOException {
        writeVoicePorts(port, null);
    }

    public static void writePorts(Integer listenPort, Integer targetPort) throws IOException {
        Path path = path();
        Properties props = normalizeProperties(loadProperties());
        Files.createDirectories(path.getParent());

        String currentListen = props.getProperty("listen", DEFAULT_LISTEN_HOST + ":" + DEFAULT_ZSTD_PORT);
        String currentTarget = props.getProperty("target", DEFAULT_TARGET_HOST + ":" + DEFAULT_BACKEND_PORT);
        String listenHost = parseHost(currentListen, DEFAULT_LISTEN_HOST);
        String targetHost = parseHost(currentTarget, DEFAULT_TARGET_HOST);
        String listenValue = listenHost + ":" + (listenPort != null ? listenPort : parsePort(currentListen, DEFAULT_ZSTD_PORT));
        String targetValue = targetHost + ":" + (targetPort != null ? targetPort : parsePort(currentTarget, DEFAULT_BACKEND_PORT));
        props.setProperty("enabled", "true");
        props.putIfAbsent("auto_takeover", "false");
        props.setProperty("listen", listenValue);
        props.setProperty("target", targetValue);
        writeConfigWithComments(path, props, detectLineSeparator(path));
    }

    public static void writeVoicePorts(Integer listenPort, Integer targetPort) throws IOException {
        Path path = path();
        Properties props = normalizeProperties(loadProperties());
        Files.createDirectories(path.getParent());

        String currentListen = props.getProperty("voice_chat_listen", DEFAULT_VOICE_CHAT_LISTEN);
        String currentTarget = props.getProperty("voice_chat_target", defaultVoiceChatTarget());
        String listenHost = parseHost(currentListen, DEFAULT_LISTEN_HOST);
        String targetHost = parseHost(currentTarget, DEFAULT_TARGET_HOST);
        int resolvedTargetPort = targetPort != null ? targetPort : parsePort(currentTarget, DEFAULT_VOICE_CHAT_PORT);
        int resolvedListenPort = listenPort != null ? listenPort : parsePort(currentListen, DEFAULT_VOICE_CHAT_LISTEN_PORT);
        String listenValue = listenHost + ":" + resolvedListenPort;
        String targetValue = targetHost + ":" + resolvedTargetPort;
        props.setProperty("voice_chat_passthrough", "true");
        props.setProperty("voice_chat_listen", listenValue);
        props.setProperty("voice_chat_target", targetValue);
        writeConfigWithComments(path, props, detectLineSeparator(path));
    }

    public static void writeResolvedAutoTakeoverConfig(
        String listenHost,
        int listenPort,
        int targetPort
    ) throws IOException {
        Path path = path();
        Properties props = normalizeProperties(loadProperties());
        Files.createDirectories(path.getParent());

        props.setProperty("enabled", "true");
        props.setProperty("auto_takeover", "true");
        props.setProperty("listen", parseHost(listenHost, DEFAULT_LISTEN_HOST) + ":" + listenPort);
        props.setProperty("target", DEFAULT_TARGET_HOST + ":" + targetPort);
        writeConfigWithComments(path, props, detectLineSeparator(path));
    }

    /**
     * 写入「插件端」默认配置。插件端（Bukkit/Spigot/Paper、混合端）无法像 mod 那样在绑定前挪后端端口，
     * 所以必须 {@code auto_takeover=false}：MC 服务器照常占用 server-port 给原版玩家直连，
     * zstd 代理独占另一个监听端口、把解压后的流量转发回本机后端端口。插件 onEnable 时在配置缺失才调用一次，
     * 之后管理员可自行编辑此文件（带注释模板会保留）。
     *
     * @param listenPort  zstd 代理对外监听端口（需与后端端口不同）
     * @param backendPort 本机 Minecraft 后端端口（通常即 server.properties 的 server-port）
     */
    /**
     * 补齐配置文件里缺失的新增项：仅当确有已知项缺失时，才按带注释模板整体写回一次
     * （{@code normalizeProperties} 沿用现有取值、只为缺失项填默认，未知的自定义项也会保留）。
     * <p>老用户升级后无需删配置就能在文件里看到并读懂新增开关。
     *
     * @return 是否实际写回过
     */
    public static boolean backfillMissingKeys() throws IOException {
        Path path = path();
        if (!Files.exists(path)) {
            return false;
        }

        Properties raw = loadProperties();
        boolean missing = false;
        for (String key : KNOWN_KEYS) {
            if (raw.getProperty(key) == null) {
                missing = true;
                break;
            }
        }
        if (!missing) {
            return false;
        }

        writeConfigWithComments(path, raw, detectLineSeparator(path));
        return true;
    }

    public static void writePluginDefaults(int listenPort, int backendPort) throws IOException {
        Path path = path();
        Properties props = normalizeProperties(loadProperties());
        Files.createDirectories(path.getParent());

        props.setProperty("enabled", "true");
        props.setProperty("auto_takeover", "false");
        props.setProperty("listen", DEFAULT_LISTEN_HOST + ":" + listenPort);
        props.setProperty("target", DEFAULT_TARGET_HOST + ":" + backendPort);
        writeConfigWithComments(path, props, detectLineSeparator(path));
    }

    private static Properties loadProperties() {
        Properties props = new Properties();
        Path path = path();
        if (!Files.exists(path)) {
            props.setProperty("enabled", "true");
            props.setProperty("auto_takeover", "true");
            props.setProperty("listen", "0.0.0.0:" + DEFAULT_ZSTD_PORT);
            props.setProperty("target", "127.0.0.1:" + DEFAULT_BACKEND_PORT);
            props.setProperty("voice_chat_passthrough", "true");
            props.setProperty("voice_chat_listen", DEFAULT_VOICE_CHAT_LISTEN);
            props.setProperty("voice_chat_target", defaultVoiceChatTarget());
            // 新安装默认混合模式：本机 frp 带 PROXY 头的连接还原真实 IP，直连照常进服（issue #2）。
            props.setProperty("proxy_protocol", "optional");
            return props;
        }

        try {
            String text = stripUtf8Bom(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
            try (Reader reader = new StringReader(text)) {
                props.load(reader);
            }
        } catch (IOException ignored) {
        }
        return props;
    }

    private static Properties normalizeProperties(Properties rawProps) {
        Properties props = new Properties();
        if (rawProps != null) {
            props.putAll(rawProps);
        }

        props.remove("allow_raw_login");
        // 旧键 trust_proxy_protocol → 新键 proxy_protocol：老配置保持原行为（true=required，false=off），之后只写新键。
        if (props.getProperty("proxy_protocol") == null || props.getProperty("proxy_protocol").trim().isEmpty()) {
            boolean legacyTrust = Boolean.parseBoolean(props.getProperty("trust_proxy_protocol", "false").trim());
            props.setProperty("proxy_protocol", legacyTrust ? "required" : "off");
        }
        props.remove("trust_proxy_protocol");
        props.putIfAbsent("enabled", "true");
        props.putIfAbsent("auto_takeover", "true");
        props.putIfAbsent("listen", DEFAULT_LISTEN_HOST + ":" + DEFAULT_ZSTD_PORT);
        props.putIfAbsent("target", DEFAULT_TARGET_HOST + ":" + DEFAULT_BACKEND_PORT);
        props.putIfAbsent("lan_compression", "false");
        props.putIfAbsent("voice_chat_passthrough", "true");
        props.putIfAbsent("voice_chat_listen", DEFAULT_VOICE_CHAT_LISTEN);
        props.putIfAbsent("voice_chat_target", defaultVoiceChatTarget());
        props.putIfAbsent("voice_transport", DEFAULT_VOICE_TRANSPORT);
        props.putIfAbsent("extra_udp_ports", "");
        props.putIfAbsent("level", "9");
        props.putIfAbsent("long_distance_matching", "false");
        props.putIfAbsent("window_log", "0");
        props.putIfAbsent("transform", "false");
        props.putIfAbsent("transform_max_version", "3");
        props.putIfAbsent("transform_coalesce_ms", "0");
        props.putIfAbsent("chunk_cache", "auto");
        props.putIfAbsent("dictionary", "");
        props.putIfAbsent("dictionary_auto", "false");
        props.putIfAbsent("dictionary_capture", "false");
        props.putIfAbsent("dictionary_train", "false");
        props.putIfAbsent("max_conn_per_ip", "9999");
        props.putIfAbsent("max_req_per_window", "50");
        props.putIfAbsent("request_window", "10s");
        props.putIfAbsent("ban_duration", "1m");
        props.putIfAbsent("ban_permanent_after", "0");
        props.putIfAbsent("max_global_conn", "0");
        props.putIfAbsent("max_global_req_per_window", "0");
        props.putIfAbsent("max_login_per_window", "0");
        props.putIfAbsent("lockdown_duration", "20s");
        props.putIfAbsent("lockdown_login_interval", "2s");
        props.putIfAbsent("flood_bypass_ips", "");
        props.putIfAbsent("flash_session", "0");
        props.putIfAbsent("handshake_timeout", "0");
        props.putIfAbsent("stats_interval", "0s");
        props.putIfAbsent("flush_interval", "2ms");
        props.putIfAbsent("idle_timeout", "0");
        props.putIfAbsent("max_rate_per_conn_bps", "0");
        props.putIfAbsent("max_rate_global_bps", "0");
        props.putIfAbsent("burst_bytes", "262144");
        props.putIfAbsent("trusted_proxy_ips", DEFAULT_TRUSTED_PROXY_IPS);
        props.putIfAbsent("startup_notice", "true");
        props.putIfAbsent("freeze_notice_after", "10s");
        props.putIfAbsent("real_ip_forwarding", "true");
        props.putIfAbsent("premium_verification", DEFAULT_PREMIUM_VERIFICATION);
        props.putIfAbsent("premium_verification_mode", DEFAULT_PREMIUM_VERIFICATION_MODE);
        props.putIfAbsent("premium_session_server", "");
        props.putIfAbsent("premium_pass_real_ip", "false");
        props.putIfAbsent("premium_uuid_guard", "true");
        props.putIfAbsent("premium_uuid_guard_self_service", "true");
        return props;
    }

    private static String stripUtf8Bom(String text) {
        return !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    private static boolean isCommentFragmentKey(String key, String value) {
        String normalizedKey = stripLeading(key);
        if (normalizedKey.startsWith("#")
            || normalizedKey.startsWith("!")
            || normalizedKey.startsWith("\u00EF\u00BB\u00BF#")
            || normalizedKey.startsWith("\u00EF\u00BB\u00BF!")) {
            return true;
        }

        String normalizedValue = value == null ? "" : stripLeading(value);
        return normalizedKey.endsWith("#") && normalizedValue.startsWith("---");
    }

    /** Java 8 \u4E0B\u884C\u66FF\u4EE3 {@code String.stripLeading()}\uFF1A\u53BB\u6389\u5F00\u5934\u7684\uFF08Unicode\uFF09\u7A7A\u767D\u5B57\u7B26\u3002 */
    private static String stripLeading(String s) {
        int i = 0;
        int len = s.length();
        while (i < len && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return s.substring(i);
    }

    private static String detectLineSeparator(Path path) throws IOException {
        if (!Files.exists(path)) {
            return System.lineSeparator();
        }
        String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        return text.contains("\r\n") ? "\r\n" : "\n";
    }

    private static int defaultVoiceChatTargetPort() {
        return Platforms.get().isClient() ? DEFAULT_MINECRAFT_PORT : DEFAULT_VOICE_CHAT_PORT;
    }

    private static String defaultVoiceChatTarget() {
        return DEFAULT_TARGET_HOST + ":" + defaultVoiceChatTargetPort();
    }

    private static void writeConfigWithComments(Path path, Properties rawProps, String lineSeparator) throws IOException {
        Properties props = normalizeProperties(rawProps);
        StringBuilder builder = new StringBuilder(1024);
        appendLine(builder, "# ------------------------------------------------------------", lineSeparator);
        appendLine(builder, "# zstdnet 内置服务端配置（自动维护）", lineSeparator);
        appendLine(builder, "# 命令改端口和自动接管时，都会按这份带注释模板重新写回。", lineSeparator);
        appendLine(builder, "# 这样即使配置被更新，说明文字也会保留。", lineSeparator);
        appendLine(builder, "# ------------------------------------------------------------", lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 是否启用内置 zstd 代理。", lineSeparator);
        appendLine(builder, "enabled=" + props.getProperty("enabled"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 是否自动接管当前对外公开的游戏端口。", lineSeparator);
        appendLine(builder, "# 专用服开启后，会把 server.properties 的 server-port 作为公网入口，", lineSeparator);
        appendLine(builder, "# 再把真正的后端游戏端口自动挪到别的本地端口。", lineSeparator);
        appendLine(builder, "auto_takeover=" + props.getProperty("auto_takeover"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# zstd 公网监听入口。示例：0.0.0.0:25565", lineSeparator);
        appendLine(builder, "listen=" + props.getProperty("listen"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 后端 Minecraft 目标地址。示例：127.0.0.1:25566", lineSeparator);
        appendLine(builder, "target=" + props.getProperty("target"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 「开放到局域网」的存档主机是否启用 zstd 压缩代理。默认 false。", lineSeparator);
        appendLine(builder, "# 局域网带宽充裕、压缩无收益，默认关闭后「开放到局域网」走纯原版直连，", lineSeparator);
        appendLine(builder, "# 别的客户端能在多人列表里看到并直接进服，体验与不装 mod 一致。", lineSeparator);
        appendLine(builder, "# 仅当你要把「开放到局域网」的存档经 FRP/内网穿透隧道转发并压缩时，才设为 true。", lineSeparator);
        appendLine(builder, "# 对专用服无影响（专用服始终启用压缩，与此项无关）。", lineSeparator);
        appendLine(builder, "lan_compression=" + props.getProperty("lan_compression"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# ===== 内置正版（online-mode）账号验证 =====", lineSeparator);
        appendLine(builder, "# ZSTD 只能压缩明文，原版加密一旦开启压缩收益归零，所以 zstdnet 接管后后端必须以离线方式运行。", lineSeparator);
        appendLine(builder, "# 本功能在登录阶段用一条自定义查询让客户端本地向 Mojang 证明账号所有权（access token 不出客户端），", lineSeparator);
        appendLine(builder, "# 服务端再用 hasJoined 核验、拿到真实正版 UUID/皮肤——全程不开加密，压缩照常。无需再额外装 TrueUUID 等 mod。", lineSeparator);
        appendLine(builder, "#   auto（默认）：跟随 server.properties 的 online-mode——online-mode=true 即视为「要正版验证」，", lineSeparator);
        appendLine(builder, "#                自动开启验证并在运行时把后端切到离线（仅内存生效，不改你磁盘上的 online-mode）；", lineSeparator);
        appendLine(builder, "#                online-mode=false 则纯离线、不验证。", lineSeparator);
        appendLine(builder, "#   on：无论 online-mode 为何都强制开启验证。", lineSeparator);
        appendLine(builder, "#   off：强制关闭（纯离线）。若此时 online-mode=true，原版加密生效、压缩收益归零（会有 WARN 提示）。", lineSeparator);
        appendLine(builder, "# 注意：本组 premium_* 项仅在服务器【启动时】读取（加密是否开启是 initServer 一次性决定），", lineSeparator);
        appendLine(builder, "#       改动后需【重启服务器】才生效——运行中热重载本文件不会改变验证/加密状态。", lineSeparator);
        appendLine(builder, "premium_verification=" + props.getProperty("premium_verification"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 验证不通过（盗版客户端 / 没装 zstdnet / 客户端离线会话）时的处理：", lineSeparator);
        appendLine(builder, "#   lenient（默认·宽松）：正版玩家拿真实 UUID/皮肤，其余回落到离线 UUID 照常进服。", lineSeparator);
        appendLine(builder, "#   strict（严格·纯正版）：验证不通过一律拒绝，等价真正版服。", lineSeparator);
        appendLine(builder, "# lenient 下「曾正版进服的玩家」不会被静默降级——见下方 premium_uuid_guard（默认开启）。", lineSeparator);
        appendLine(builder, "premium_verification_mode=" + props.getProperty("premium_verification_mode"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 会话服务基址（支持逗号分隔多个，按序核验、命中即通过；serverId 为一次性 nonce，多问几家不会误判）。", lineSeparator);
        appendLine(builder, "# 留空=自动：Mojang 官方；若检测到服务端以 authlib-injector（-javaagent）启动，会自动把该皮肤站", lineSeparator);
        appendLine(builder, "#   一并纳入核验（皮肤站优先），LittleSkin / LinkSkin 等外置登录零配置即可用。", lineSeparator);
        appendLine(builder, "# 显式配置时完全按填写的列表来。条目可写：mojang（=官方）、皮肤站 API 根地址", lineSeparator);
        appendLine(builder, "#   （如 https://littleskin.cn/api/yggdrasil，缺 /sessionserver 路径会自动补）或完整 sessionserver 基址。", lineSeparator);
        appendLine(builder, "#   例：premium_session_server=https://littleskin.cn/api/yggdrasil,mojang", lineSeparator);
        appendLine(builder, "premium_session_server=" + props.getProperty("premium_session_server"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 正版身份保护（防背包/数据「丢失」）。默认 true。", lineSeparator);
        appendLine(builder, "# 开启后：凡曾以正版身份进入本服的玩家名，若本次正版会话校验未通过（启动器会话过期、盗版冒名等），", lineSeparator);
        appendLine(builder, "#   将被拒绝并明确提示「请重新登录启动器」，而不是按 lenient 静默回落离线 UUID——离线 UUID 加载不到", lineSeparator);
        appendLine(builder, "#   原先绑定正版 UUID 的存档，玩家侧表现为背包/进度被清空。", lineSeparator);
        appendLine(builder, "# 已验证名单自动维护于本文件同目录的 zstdnet-premium-players.properties，删除条目即解除对应玩家的保护。", lineSeparator);
        appendLine(builder, "premium_uuid_guard=" + props.getProperty("premium_uuid_guard"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 被正版身份保护拦下的玩家能否自助解除。默认 true。", lineSeparator);
        appendLine(builder, "# 开启后：拒绝界面会出现「改用离线身份进入」按钮，玩家点击即以全新的离线档案进入（原正版存档不会带过来，", lineSeparator);
        appendLine(builder, "#   也绝不会让离线账号沿用正版 UUID），并自动删除该名的正版记录，无需服主手动改文件。", lineSeparator);
        appendLine(builder, "# 注意：按钮对任何人都可用，冒名者也能以离线档案顶着该名字进服（拿不到原存档）。想严格防冒名请改成 false，", lineSeparator);
        appendLine(builder, "#   此时只能由管理员删除 zstdnet-premium-players.properties 中的条目来解除。", lineSeparator);
        appendLine(builder, "premium_uuid_guard_self_service=" + props.getProperty("premium_uuid_guard_self_service"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 核验时是否把玩家真实 IP 一并交给会话服（类似 prevent-proxy-connections）。默认 false。", lineSeparator);
        appendLine(builder, "# ★警告：会话服会把此 IP 与客户端调用 joinServer 的 HTTP 出口 IP 做匹配。本 mod 的主场景（FRP/NAT 穿透、", lineSeparator);
        appendLine(builder, "#   代理转发）下两者常不一致，开启后会导致【正版玩家被误判】（strict 拒绝 / lenient 静默降级离线身份）。", lineSeparator);
        appendLine(builder, "#   仅当你的代理能 100% 还原与客户端公网出口一致的 IP（如已正确配置 PROXY protocol v2 真实 IP 还原）时才开启。", lineSeparator);
        appendLine(builder, "premium_pass_real_ip=" + props.getProperty("premium_pass_real_ip"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 是否透传 Simple Voice Chat 的 UDP。", lineSeparator);
        appendLine(builder, "voice_chat_passthrough=" + props.getProperty("voice_chat_passthrough"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 语音聊天的公网 UDP 入口。留空时，单机 / LAN 会跟随当前开放端口；写了值就按配置走。", lineSeparator);
        appendLine(builder, "# /zstdport zstdvoice 会修改这个值。", lineSeparator);
        appendLine(builder, "voice_chat_listen=" + props.getProperty("voice_chat_listen"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 语音聊天的后端 UDP 目标。留空时，单机 / LAN 会指向当前 LAN 端口；写了值就按配置走。", lineSeparator);
        appendLine(builder, "# 专用服留空时默认指向本机 24454。", lineSeparator);
        appendLine(builder, "# /zstdport voice 会修改这个值。", lineSeparator);
        appendLine(builder, "voice_chat_target=" + props.getProperty("voice_chat_target"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 语音/UDP 模组的传输方式（零配置兼容 Simple Voice Chat、Plasmo Voice 等独立端口语音）。", lineSeparator);
        appendLine(builder, "#   tunnel（默认）：语音 UDP 也走 zstdnet 的公网入口端口（与游戏同一个端口），", lineSeparator);
        appendLine(builder, "#                  服务端按通道拆分后转给后端各语音端口。只需对外放行入口端口一个口。", lineSeparator);
        appendLine(builder, "#   bridge：客户端在本机直连「真实服务器同端口」的语音 UDP，服务端不额外中转；", lineSeparator);
        appendLine(builder, "#           需要你为该语音端口单独做公网放行/端口映射。", lineSeparator);
        appendLine(builder, "# 注意：使用本功能时，Simple Voice Chat 的 voice_host、Plasmo 的 [host.public].ip 必须留默认（空 / 0.0.0.0），", lineSeparator);
        appendLine(builder, "# 否则客户端会按你填的公网地址直连、绕过 zstdnet（服务端会记一条 WARN 提示）。", lineSeparator);
        appendLine(builder, "voice_transport=" + props.getProperty("voice_transport"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 额外需要透传的 UDP 端口（逗号分隔），用于自动探测覆盖不到的其它 UDP 模组。", lineSeparator);
        appendLine(builder, "# 例如：extra_udp_ports=24454,30000 。留空表示只用自动探测（SVC / Plasmo）。", lineSeparator);
        appendLine(builder, "extra_udp_ports=" + props.getProperty("extra_udp_ports"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# zstd 压缩等级（1-22，通常建议 3-9）。", lineSeparator);
        appendLine(builder, "level=" + props.getProperty("level"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 长距离匹配（LDM）：面向“同样的大结构在几分钟内反复出现”的高重复场景，", lineSeparator);
        appendLine(builder, "# 用更大的窗口捕捉默认窗口之外的重复，进一步降低带宽。默认关闭。", lineSeparator);
        appendLine(builder, "# 代价：每条连接、每个方向会多吃约 (2^window_log) 字节内存（见下），多人时在服务端累加。", lineSeparator);
        appendLine(builder, "long_distance_matching=" + props.getProperty("long_distance_matching"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# LDM 窗口大小，取 2 的幂的指数：0=保守默认(24≈16MiB)，24≈16MiB，25≈32MiB，27≈128MiB。", lineSeparator);
        appendLine(builder, "# 仅在 long_distance_matching=true 时生效。<=27 的帧任何客户端都能解码，对现有客户端线兼容；", lineSeparator);
        appendLine(builder, "# >27 需要客户端同步开启 long_distance_matching/window_log，否则会解码失败。", lineSeparator);
        appendLine(builder, "window_log=" + props.getProperty("window_log"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# ===== 实体包流变换（面向大量实体/生物，默认关闭）=====", lineSeparator);
        appendLine(builder, "# transform=true：在 ZSTD 之前对“服务端→客户端”的包流做可逆去交错，把实体移动/转头/速度以及", lineSeparator);
        appendLine(builder, "# 大量相似生物的元数据等高重复字段聚到一起，显著提升机械动力契约体、刷怪塔等高实体场景的压缩率。", lineSeparator);
        appendLine(builder, "# 仅在客户端也支持并 advertise 时才对该连接生效；对未升级客户端逐字节兼容、自动回退原样转发。", lineSeparator);
        appendLine(builder, "# 注意：使用字典的连接会优先走字典（该连接不变换），二者不冲突。", lineSeparator);
        appendLine(builder, "transform=" + props.getProperty("transform"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 变换最高版本：1=仅版本无关的去交错；2=+实体移动 SoA；3=+生物包分组。生效版本取两端较小值。", lineSeparator);
        appendLine(builder, "transform_max_version=" + props.getProperty("transform_max_version"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 合并窗口毫秒（预留，暂未启用）：未来用于把多个 flush 窗口合并成更大的块换取更高压缩率。当前恒按 0 处理。", lineSeparator);
        appendLine(builder, "transform_coalesce_ms=" + props.getProperty("transform_coalesce_ms"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# ===== 区块引用缓存 chunk_cache（面向大量重复区块/重访场景）=====", lineSeparator);
        appendLine(builder, "# auto（默认·推荐）：智能默认——客户端也支持时自动启用“区块引用去重”：相同区块重发只发 8 字节 REF 令牌，", lineSeparator);
        appendLine(builder, "#   客户端重放本地缓存的原始字节。仅在协商成功时对该连接生效；不支持/未升级的客户端逐字节透传，任何异常自动回退断线重连，绝不发错包。", lineSeparator);
        appendLine(builder, "#   跨会话：客户端把整发区块落盘，重连时用 manifest 声明已持有的区块，服务端对它们发 16 字节 WARM_REF（无需重传整块）——", lineSeparator);
        appendLine(builder, "#   这是相对 ZSTD/LDM（仅会话内、窗口内）真正不重叠的收益。auto 还会自适应旁路：连续若干全新区块不划算时暂停缓存、周期重探。", lineSeparator);
        appendLine(builder, "#   PATCH：同坐标区块发生小改动（放置方块/光照重算等）时，只发相对客户端已持有基线的字节级增量（DELTA），", lineSeparator);
        appendLine(builder, "#   客户端重建后逐位校验（hash 不符即断线重连，绝不发错包）；结构无关、版本安全。auto 在划算时自动叠加。", lineSeparator);
        appendLine(builder, "# ref：只做 REF/WARM_REF 引用去重，不做自适应旁路、不做 PATCH（确定性缓存）。", lineSeparator);
        appendLine(builder, "# full：REF + WARM_REF + 字节级 PATCH（确定性，不自适应旁路）。", lineSeparator);
        appendLine(builder, "# measure：仅测量、不改任何字节——在服务端日志打印“可被引用缓存去掉多少重复区块流量”，并区分", lineSeparator);
        appendLine(builder, "#   现有 ZSTD/LDM 窗口已能折叠的部分 与 窗口外/跨重连只有显式缓存才能拿到的边际部分。", lineSeparator);
        appendLine(builder, "# off：完全关闭，逐字节与历史一致、零开销。", lineSeparator);
        appendLine(builder, "chunk_cache=" + props.getProperty("chunk_cache"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# ===== 字典（开启可显著提升压缩率，全部默认关闭）=====", lineSeparator);
        appendLine(builder, "# 【推荐·一键全自动】dictionary_auto=true：服务器自动采样在线流量→样本够了自动后台训练→", lineSeparator);
        appendLine(builder, "# 训练完把字典「热插」启用（不断开任何在线连接），并下发给所有在线+新玩家。全程只改这一行，", lineSeparator);
        appendLine(builder, "# 无需再编辑文件、无需重启、无需手动分发。玩家拿到字典后被提示重连一次即享字典压缩。", lineSeparator);
        appendLine(builder, "# 通常两三名玩家正常进服一次即可达到训练门槛（无需任何人反复进出）；产物为 config/zstdnet/dict/trained.dict。", lineSeparator);
        appendLine(builder, "dictionary_auto=" + props.getProperty("dictionary_auto"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 【手动】指定训练字典文件名（相对 config/zstdnet/dict/ 目录，或绝对路径）。留空=不用字典。", lineSeparator);
        appendLine(builder, "# 显式设置时优先于 dictionary_auto。字典对“登录 registry/tag/recipe 爆发”和“海量小包”提升最大。", lineSeparator);
        appendLine(builder, "# 用了不同字典的客户端会被拒绝；服务端会自动把字典下发给玩家，一般无需手动分发。", lineSeparator);
        appendLine(builder, "dictionary=" + props.getProperty("dictionary"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 【手动制作-采样】开启后把每条连接开头的下行数据采样到 config/zstdnet/dict/samples/，", lineSeparator);
        appendLine(builder, "# 供训练字典使用（有大小上限，制作完请关闭）。dictionary_auto=true 时无需手动开这个。默认关闭。", lineSeparator);
        appendLine(builder, "dictionary_capture=" + props.getProperty("dictionary_capture"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 【手动制作-训练】设为 true 并保存，会用 samples/ 里的语料训练出 dict/trained.dict，", lineSeparator);
        appendLine(builder, "# 然后把 dictionary 改成 trained.dict、本项改回 false 即可启用。dictionary_auto=true 时无需手动开。默认关闭。", lineSeparator);
        appendLine(builder, "dictionary_train=" + props.getProperty("dictionary_train"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 单个 IP 的最大并发连接数。0 表示不限制。", lineSeparator);
        appendLine(builder, "max_conn_per_ip=" + props.getProperty("max_conn_per_ip"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 单个 IP 在 request_window 内允许的最大请求次数。<=0 表示不限制。", lineSeparator);
        appendLine(builder, "max_req_per_window=" + props.getProperty("max_req_per_window"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 请求计数时间窗口。", lineSeparator);
        appendLine(builder, "request_window=" + props.getProperty("request_window"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 超限后的封禁时长。", lineSeparator);
        appendLine(builder, "ban_duration=" + props.getProperty("ban_duration"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 全局同时连接上限。0 表示不限制。分布式假人换 IP 时，单 IP 限制拦不住，靠这项封顶。", lineSeparator);
        appendLine(builder, "max_global_conn=" + props.getProperty("max_global_conn"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 全服在 request_window 内允许的新连接次数。0 表示不限制。超限会进入登录 lockdown，不直接掐断 TCP。", lineSeparator);
        appendLine(builder, "max_global_req_per_window=" + props.getProperty("max_global_req_per_window"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 全服在 request_window 内允许的新登录（进服握手，不含 MOTD ping）次数。0 表示不限制。", lineSeparator);
        appendLine(builder, "max_login_per_window=" + props.getProperty("max_login_per_window"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 登录洪峰触发后，限制新登录的时长。状态 ping / MOTD 仍可通行。同一 IP 再进一次会放行。", lineSeparator);
        appendLine(builder, "lockdown_duration=" + props.getProperty("lockdown_duration"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# lockdown 期间，同一 IP 第一次被拒绝后，至少再等这么久，下一次连接才放行。0 表示第二次立刻放行。", lineSeparator);
        appendLine(builder, "lockdown_login_interval=" + props.getProperty("lockdown_login_interval"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 不受连接数和登录限速影响的 IP，逗号分隔。留空表示没有。", lineSeparator);
        appendLine(builder, "flood_bypass_ips=" + props.getProperty("flood_bypass_ips"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 进世界后多久内断开，就按 ban_duration 封这个 IP。用来挡住反复进入又秒退。0 表示关闭。", lineSeparator);
        appendLine(builder, "flash_session=" + props.getProperty("flash_session"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 同一 IP 累计封禁几次后直到重启都不再放行。第一次用 ban_duration，之后 5 倍、20 倍，到次数后一直封到重启。0 表示不升级。", lineSeparator);
        appendLine(builder, "ban_permanent_after=" + props.getProperty("ban_permanent_after"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 入口握手读超时。0 表示不额外限制。攻击时建议 15s-20s，过短会让真人看到连接中断。", lineSeparator);
        appendLine(builder, "handshake_timeout=" + props.getProperty("handshake_timeout"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 运行时统计日志输出间隔。0 表示关闭周期统计。", lineSeparator);
        appendLine(builder, "stats_interval=" + props.getProperty("stats_interval"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# zstd flush 间隔。0 或 0ms 表示每次写入都 flush。", lineSeparator);
        appendLine(builder, "flush_interval=" + props.getProperty("flush_interval"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 后端空闲超时。0 表示关闭超时。", lineSeparator);
        appendLine(builder, "idle_timeout=" + props.getProperty("idle_timeout"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 单连接带宽限制，单位字节/秒。0 表示不限制。", lineSeparator);
        appendLine(builder, "max_rate_per_conn_bps=" + props.getProperty("max_rate_per_conn_bps"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 全局总带宽限制，单位字节/秒。0 表示不限制。", lineSeparator);
        appendLine(builder, "max_rate_global_bps=" + props.getProperty("max_rate_global_bps"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 令牌桶突发容量，单位字节。", lineSeparator);
        appendLine(builder, "burst_bytes=" + props.getProperty("burst_bytes"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# frp / 反代发来的 PROXY protocol 头（v1 / v2 都支持）怎么处理，用来还原玩家真实 IP：", lineSeparator);
        appendLine(builder, "#   off      = 不采信（头会被剥掉，来源按连接地址算）。", lineSeparator);
        appendLine(builder, "#   optional = 混合模式（推荐）：trusted_proxy_ips 里的机器带头就用头里的真实 IP，不带头照常当直连；", lineSeparator);
        appendLine(builder, "#              名单外的机器即使带头也不采信（防伪造），但不会断开。frp 与 Natter/局域网直连可共用一个端口。", lineSeparator);
        appendLine(builder, "#   required = 强制：只接受名单内且带头的连接，其余一律拒绝（等同旧版 trust_proxy_protocol=true）。", lineSeparator);
        appendLine(builder, "proxy_protocol=" + props.getProperty("proxy_protocol"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 允许哪些机器转发“玩家真实 IP”给 zstdnet。逗号分隔，支持单个 IP 和 CIDR（IPv4 / IPv6），", lineSeparator);
        appendLine(builder, "# 例如：127.0.0.1,::1,192.168.1.0/24。frpc 和服务端在同一台机器时保持默认即可；", lineSeparator);
        appendLine(builder, "# frpc 在另一台机器时，填那台机器连到本服务器时使用的 IP 或网段。只认字面 IP，不解析域名。", lineSeparator);
        appendLine(builder, "trusted_proxy_ips=" + props.getProperty("trusted_proxy_ips"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 服务器状态提示。true 时 zstdnet 会在服务器启动早期就监听入口端口：启动完成前进来的玩家看到", lineSeparator);
        appendLine(builder, "# 「服务器正在启动（已用 x）」，关服过程中看到「服务器正在关闭或重启」，服务器列表也会显示对应状态，", lineSeparator);
        appendLine(builder, "# 而不是被误报成「没装 ZstdNet」。插件端同样生效。false = 关闭这些提示，恢复旧行为。", lineSeparator);
        appendLine(builder, "startup_notice=" + props.getProperty("startup_notice"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 服务器主线程停滞多久后，把「服务器主线程已 N 秒没有响应」如实告诉正在进服的玩家", lineSeparator);
        appendLine(builder, "#（只在后端一直没回应时才说，后端只要有回应就照常放行）。0 = 关闭。默认 10s。", lineSeparator);
        appendLine(builder, "freeze_notice_after=" + props.getProperty("freeze_notice_after"), lineSeparator);
        appendLine(builder, "", lineSeparator);

        appendLine(builder, "# 【插件端专用】是否把「经 zstd 代理进来的玩家」在后端还原成真实 IP。默认 true。", lineSeparator);
        appendLine(builder, "# 关掉的话，这些玩家在进服日志、/ban-ip、按 IP 风控的插件里都只显示 127.0.0.1", lineSeparator);
        appendLine(builder, "#（代理转发本就是从本机回环连后端）。开启后 zstdnet 会在服务器的 netty 监听上挂一个一次性处理器，", lineSeparator);
        appendLine(builder, "# 只读登录握手首帧、取出并剥掉 zstdnet 自己的真实 IP 标记，然后把该连接的地址改回真实地址。", lineSeparator);
        appendLine(builder, "# 只采信来自回环地址的连接，公网玩家直连 server-port 这条路径零开销、也伪造不了 IP。", lineSeparator);
        appendLine(builder, "# 若你的服务端内核特殊导致注入失败（日志会有 WARN），把它改成 false 即可彻底关闭。", lineSeparator);
        appendLine(builder, "# mod 版（Forge/NeoForge/Fabric）由 coremod/mixin 恒定完成同一件事，本项对 mod 版无效。", lineSeparator);
        appendLine(builder, "real_ip_forwarding=" + props.getProperty("real_ip_forwarding"), lineSeparator);

        LinkedHashSet<String> extraKeys = new LinkedHashSet<>();
        for (String key : rawProps.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key) && !"allow_raw_login".equals(key) && !"trust_proxy_protocol".equals(key)
                && !isCommentFragmentKey(key, rawProps.getProperty(key, ""))) {
                extraKeys.add(key);
            }
        }

        if (!extraKeys.isEmpty()) {
            appendLine(builder, "", lineSeparator);
            appendLine(builder, "# 从旧配置中保留下来的额外自定义字段。", lineSeparator);
            for (String key : extraKeys) {
                appendLine(builder, key + "=" + rawProps.getProperty(key, ""), lineSeparator);
            }
        }

        Files.write(path, withUtf8Bom(builder.toString()).getBytes(StandardCharsets.UTF_8));
    }

    private static void appendLine(StringBuilder builder, String line, String lineSeparator) {
        builder.append(line).append(lineSeparator);
    }

    private static String withUtf8Bom(String text) {
        return "\uFEFF" + stripUtf8Bom(text);
    }

    static String parseHost(String listen, String fallback) {
        String raw = listen == null ? "" : listen.trim();
        if (raw.isEmpty()) {
            return fallback;
        }

        if (raw.startsWith("[") && raw.contains("]")) {
            int end = raw.indexOf(']');
            return raw.substring(1, end).trim();
        }

        int idx = raw.lastIndexOf(':');
        if (idx > 0 && raw.indexOf(':') == idx) {
            return raw.substring(0, idx).trim();
        }
        return fallback;
    }

    static int parsePort(String listen, int fallback) {
        String raw = listen == null ? "" : listen.trim();
        try {
            if (raw.startsWith("[") && raw.contains("]")) {
                int end = raw.indexOf(']');
                if (end + 1 < raw.length() && raw.charAt(end + 1) == ':') {
                    return Integer.parseInt(raw.substring(end + 2).trim());
                }
                return fallback;
            }

            int idx = raw.lastIndexOf(':');
            if (idx > 0 && raw.indexOf(':') == idx) {
                return Integer.parseInt(raw.substring(idx + 1).trim());
            }
        } catch (NumberFormatException ignored) {
        }
        return fallback;
    }

}
