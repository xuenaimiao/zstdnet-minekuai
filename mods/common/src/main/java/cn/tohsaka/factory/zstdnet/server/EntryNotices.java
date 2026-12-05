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

import cn.tohsaka.factory.zstdnet.core.protocol.TextComponentJson;
import cn.tohsaka.factory.zstdnet.core.protocol.TextComponentJson.MessageBuilder;

/**
 * 服务端代理「代为转告」给玩家的提示（单一真源）：登录断开文案 + 合成的服务器列表 status 响应。
 *
 * <p>原则（与客户端 {@code LocalZstdNet} 一致）：</p>
 * <ul>
 *     <li><b>标题写真实原因</b>（服务器在启动 / 卡死 / 关服 / 后端进程没在跑），ZstdNet 只出现在深灰页脚
 *         「ZstdNet 诊断 · 错误码」——这些都不是 ZstdNet 的故障，只是 ZstdNet 恰好站在中间、知道真相；</li>
 *     <li>服务器自己给出的踢出原因（白名单 / 封禁 / 模组不匹配 / 登录插件）<b>不经过这里</b>，原样透传；</li>
 *     <li>服务端合成的提示用<b>中英双语字面文本</b>：客户端可能是旧版 ZstdNet（语言文件里没有新键），
 *         也可能是没装 ZstdNet 的原版客户端，字面文本在所有版本都能正确显示。</li>
 * </ul>
 *
 * <p>错误码表（README「提示与错误码」一节同步维护）：S01 启动中 · S02 主线程卡死 · S03 关服中 ·
 * S04 后端游戏服务器没在运行 · F01 连接高峰限流 · R01 原版客户端连到 ZSTD 端口 · C02 压缩数据不兼容。</p>
 */
public final class EntryNotices {
    private EntryNotices() {
    }

    static final String CODE_STARTING = "S01";
    static final String CODE_FROZEN = "S02";
    static final String CODE_STOPPING = "S03";
    static final String CODE_BACKEND_DOWN = "S04";
    static final String CODE_FLOOD = "F01";
    static final String CODE_RAW_CLIENT = "R01";
    static final String CODE_INCOMPATIBLE = "C02";

    private static String footer(String code) {
        return "ZstdNet 诊断 · ZN-" + code + "（由 ZstdNet 代为转告，并非 ZstdNet 故障）";
    }

    private static String footerZstdnetIssue(String code) {
        return "ZstdNet 诊断 · ZN-" + code;
    }

    /** S01：服务器正在启动。 */
    public static String starting(long elapsedMs, long lastBootMs) {
        String eta = lastBootMs > 0L
            ? "，上次启动用时约 " + ServerHealth.formatDuration(lastBootMs)
            : "";
        String etaEn = lastBootMs > 0L
            ? ", last boot took about " + ServerHealth.formatDurationEn(lastBootMs)
            : "";
        return new MessageBuilder()
            .title("服务器正在启动")
            .body("游戏服务器还没有准备好（已启动 " + ServerHealth.formatDuration(elapsedMs) + eta + "）。")
            .body("请稍等片刻后再进入。")
            .gap()
            .detail("The server is still starting (" + ServerHealth.formatDurationEn(elapsedMs) + " so far" + etaEn
                + "). Please wait a moment and try again.")
            .gap()
            .footer(footer(CODE_STARTING))
            .build();
    }

    /** S02：服务器主线程卡死。 */
    public static String frozen(long stalledMs) {
        String seconds = String.valueOf(Math.max(1L, stalledMs / 1000L));
        return new MessageBuilder()
            .title("服务器主线程已 " + seconds + " 秒没有响应")
            .body("游戏服务器卡住了（世界严重卡顿、正在保存大量数据，或即将崩溃），暂时无法处理登录。")
            .body("这不是网络问题，也不是 ZstdNet 的问题。请稍后重试；若持续出现，请通知服主查看服务器后台日志。")
            .gap()
            .detail("The server's main thread has not responded for " + seconds
                + "s (heavy lag, saving, or about to crash). This is not a network or ZstdNet problem; please tell the server admin.")
            .gap()
            .footer(footer(CODE_FROZEN))
            .build();
    }

    /** S03：服务器正在关闭 / 重启。 */
    public static String stopping() {
        return new MessageBuilder()
            .title("服务器正在关闭或重启")
            .body("请稍后再进入。")
            .gap()
            .detail("The server is shutting down or restarting. Please try again later.")
            .gap()
            .footer(footer(CODE_STOPPING))
            .build();
    }

    /** S04：代理在线，但后端游戏服务器拨号失败。 */
    public static String backendDown(String cause) {
        MessageBuilder b = new MessageBuilder()
            .title("游戏服务器没有在运行")
            .body("ZstdNet 代理在线，但后端游戏服务器拒绝了连接（进程可能已退出、崩溃或正在重启）。")
            .body("请稍后重试；若持续出现，请通知服主检查服务器后台。");
        if (cause != null && !cause.isEmpty()) {
            b.detail("详情：" + cause);
        }
        return b.gap()
            .detail("The ZstdNet proxy is up, but the game server behind it refused the connection (it may have exited, crashed or be restarting).")
            .gap()
            .footer(footer(CODE_BACKEND_DOWN))
            .build();
    }

    /** F01：连接高峰限流（lockdown）。 */
    public static String floodLockdown() {
        return new MessageBuilder()
            .title("服务器正在拦截连接高峰")
            .body("请稍等片刻，再用同一个网络进一次。")
            .gap()
            .detail("The server is limiting a connection flood. Wait a moment, then reconnect once from the same network.")
            .gap()
            .footer(footer(CODE_FLOOD))
            .build();
    }

    /**
     * R01：没装 ZstdNet 的原版客户端直连了 ZSTD 入口端口。除了「找管理员」，再给出麦块联机玩家可以自助解决的两条路径
     * （用整合包广场的现成客户端 / 自行下载 MOD），免得玩家卡在这一步只能开工单。
     */
    public static String rawClient() {
        return new MessageBuilder()
            .title("进入这个服务器需要安装 ZstdNet")
            .body("当前服务器启用了 ZSTD 连接，请联系服务器管理员获取正确的连接方式。")
            .gap()
            .body("如果您使用的是麦块联机服务器，请使用整合包广场提供的客户端，我们已经配置好 mod 可以直接进入。")
            .body("如果您仍需要使用自己的客户端，您可以在控制台左侧「网络优化」处下载最新版本的 ZSTD MOD，放入您的 mods 文件夹即可。")
            .gap()
            .detail("This server requires the ZstdNet mod on the client. Ask the server admin for the right way to connect.")
            .gap()
            .footer(footerZstdnetIssue(CODE_RAW_CLIENT))
            .build();
    }

    /** C02：读不懂客户端发来的压缩握手（客户端 / 服务端 ZstdNet 数据格式不兼容）。 */
    public static String incompatible(String cause) {
        MessageBuilder b = new MessageBuilder()
            .title("压缩连接握手失败")
            .body("服务器无法解析你的客户端发来的压缩数据，通常是客户端与服务器的 ZstdNet 版本差距过大。")
            .body("请把客户端的 ZstdNet 更新到与服务器一致的版本后重试。");
        if (cause != null && !cause.isEmpty()) {
            b.detail("详情：" + cause);
        }
        return b.gap()
            .detail("The server could not decode your client's compressed handshake. Update ZstdNet on your client to match the server.")
            .gap()
            .footer(footerZstdnetIssue(CODE_INCOMPATIBLE))
            .build();
    }

    // ---------------------------------------------------------------- status（服务器列表）

    /**
     * 合成一份服务器列表 status 响应 JSON。版本号故意填 {@code -1}：所有客户端都会判为「版本不兼容」，
     * 于是在列表右侧用<b>红字</b>显示 {@code versionName}（而不是信号格），状态一眼可见；MOTD 写具体原因。
     */
    public static String statusJson(String versionName, String motdLine1, String motdLine2, int maxPlayers) {
        String description = TextComponentJson.join(java.util.Arrays.asList(
            TextComponentJson.text(motdLine1, TextComponentJson.GOLD, false),
            TextComponentJson.plain("\n"),
            TextComponentJson.text(motdLine2, TextComponentJson.GRAY, false)
        ));
        return "{\"version\":{\"name\":\"" + TextComponentJson.escape(versionName) + "\",\"protocol\":-1},"
            + "\"players\":{\"max\":" + Math.max(0, maxPlayers) + ",\"online\":0},"
            + "\"description\":" + description + "}";
    }

    public static String startingStatus(long elapsedMs, long lastBootMs) {
        String eta = lastBootMs > 0L ? " · 上次约 " + ServerHealth.formatDuration(lastBootMs) : "";
        return statusJson(
            "启动中 Starting",
            "服务器启动中… 已用 " + ServerHealth.formatDuration(elapsedMs) + eta,
            "Server is starting, please wait · ZstdNet",
            0
        );
    }

    public static String frozenStatus(long stalledMs) {
        return statusJson(
            "卡顿中 Not responding",
            "服务器主线程已 " + Math.max(1L, stalledMs / 1000L) + " 秒无响应（卡顿/保存/即将崩溃）",
            "Server main thread is not responding · ZstdNet",
            0
        );
    }

    public static String stoppingStatus() {
        return statusJson(
            "关闭中 Stopping",
            "服务器正在关闭或重启…",
            "Server is shutting down or restarting · ZstdNet",
            0
        );
    }
}
