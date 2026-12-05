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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 客户端「最近一次连接」诊断（单例，游戏实例同一时刻只有一条对外连接）。
 *
 * <p>为什么需要：原版断开界面只显示服务器给的原因或一句「连接中断」，玩家既分不清「是服务器踢的、网络断的、
 * 还是 ZstdNet 出问题」，也看不到真实异常。本地代理知道这条连接的真实结局，于是记在这里，由各变体在
 * DisconnectedScreen 底部渲染一两行灰字（{@link #screenLines}），并提供「复制诊断信息」（{@link #clipboardReport}）。</p>
 *
 * <p>归因原则：服务器发起的断开明确写「与 ZstdNet 无关、原因见上方」；只有压缩流损坏这类真正与 ZstdNet 相关的
 * 情况才说是 ZstdNet 层的问题。账号会话（joinServer）失败的真实原因也记在这里，避免被误认为 ZstdNet 故障。</p>
 */
public final class ConnectionDiagnostics {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConnectionDiagnostics.class);
    /** 断开后多久内在断开界面显示诊断行。 */
    private static final long SHOW_WINDOW_MS = 3L * 60L * 1000L;

    public enum Outcome {
        /** 连接仍在进行（断开界面先于本地代理收尾出现时）。 */
        ACTIVE,
        /** 服务器一侧正常关闭（踢出 / 关服 / 登录被拒，原因由服务器给出）。 */
        SERVER_CLOSED,
        /** 游戏客户端先关闭了连接（玩家退出 / 原版超时等）。 */
        CLIENT_CLOSED,
        /** 连接被重置（网络 / 中转节点断开、服务器进程退出）。 */
        RESET,
        /** 压缩数据流损坏（真正与 ZstdNet 层相关）。 */
        DECODE_ERROR,
        /** 本地代理根据失败情况合成了提示（错误码见 {@link Session#noticeCode}）。 */
        NOTICE
    }

    /** 一行要显示的诊断文本：翻译键 + 字符串参数（各变体转成 Component.translatable）。 */
    public static final class Line {
        private final String key;
        private final String[] args;
        private final boolean secondary;

        Line(String key, boolean secondary, String... args) {
            this.key = key;
            this.args = args == null ? new String[0] : args;
            this.secondary = secondary;
        }

        public String key() {
            return key;
        }

        public Object[] args() {
            return args.clone();
        }

        /** true = 次要信息（深灰）；false = 主诊断（灰）。 */
        public boolean secondary() {
            return secondary;
        }
    }

    public static final class Session {
        final String display;
        final String target;
        final String mode;
        final long startedMs;
        volatile boolean established;
        volatile long endedMs;
        volatile String detail;
        volatile String noticeCode;
        /** 服务器以「正版身份保护」拒绝了本次登录（下行里出现了 ZN-A04）。 */
        volatile boolean guardRejected;
        private final AtomicReference<Outcome> outcome = new AtomicReference<>(Outcome.ACTIVE);

        Session(String display, String target, String mode) {
            this.display = display;
            this.target = target;
            this.mode = mode;
            this.startedMs = System.currentTimeMillis();
        }

        public void markGuardRejected() {
            guardRejected = true;
        }

        /** 下行已产出有效数据（握手推进）。 */
        public void markEstablished() {
            established = true;
        }

        /** 先到先得：只记第一个结局（例如客户端先关闭后，随之而来的 socket 异常不再覆盖）。 */
        public void end(Outcome result, Throwable cause) {
            if (outcome.compareAndSet(Outcome.ACTIVE, result)) {
                endedMs = System.currentTimeMillis();
                detail = cause == null ? null : describe(cause);
            }
        }

        /** 本地代理合成了断开提示（覆盖此前的结局，提示本身就是结论）。 */
        public void notice(String code, Throwable cause) {
            outcome.set(Outcome.NOTICE);
            noticeCode = code;
            endedMs = System.currentTimeMillis();
            if (cause != null) {
                detail = describe(cause);
            }
        }

        public Outcome outcome() {
            return outcome.get();
        }
    }

    private static volatile Session last;
    private static volatile AuthFailure lastAuth;

    private ConnectionDiagnostics() {
    }

    public static Session begin(String display, String target, String mode) {
        Session session = new Session(display, target, mode);
        last = session;
        return session;
    }

    public static Session last() {
        return last;
    }

    /** 按异常类型给出下行结束的结局（null = 干净 EOF）。 */
    public static Outcome classifyDownstreamEnd(Throwable error) {
        if (error == null || error instanceof EOFException) {
            return Outcome.SERVER_CLOSED;
        }
        if (isDecodeError(error)) {
            return Outcome.DECODE_ERROR;
        }
        return Outcome.RESET;
    }

    static boolean isDecodeError(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            String name = cur.getClass().getName();
            if (name.contains("Zstd") || name.contains("zstd")) {
                return !(cur instanceof SocketException) && !(cur instanceof SocketTimeoutException);
            }
            if (cur == cur.getCause()) {
                break;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 账号会话（joinServer）

    public enum AuthKind {
        INVALID_SESSION("zstdnet.diag.auth.invalid_session"),
        UNAVAILABLE("zstdnet.diag.auth.unavailable"),
        NO_PRIVILEGE("zstdnet.diag.auth.no_privilege"),
        BANNED("zstdnet.diag.auth.banned"),
        OTHER("zstdnet.diag.auth.other");

        private final String key;

        AuthKind(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    public static final class AuthFailure {
        final AuthKind kind;
        final String message;
        final long atMs;

        AuthFailure(AuthKind kind, String message) {
            this.kind = kind;
            this.message = message;
            this.atMs = System.currentTimeMillis();
        }

        public AuthKind kind() {
            return kind;
        }

        public String message() {
            return message;
        }
    }

    /**
     * 记录客户端 {@code joinServer}（向会话服务器登记本次进服）失败的真实原因。以前这里只打 DEBUG 日志就吞掉了，
     * 服务端随后只能回一句「正版验证失败」，玩家看不到「是会话过期 / 验证服务器连不上」这些真正的原因。
     */
    public static void recordAuthFailure(Throwable error) {
        AuthKind kind = classifyAuth(error);
        String message = error == null ? "" : describe(error);
        lastAuth = new AuthFailure(kind, message);
        LOGGER.warn("[zstdnet-client] session join (joinServer) failed: {} ({}). If this server requires premium accounts, re-login in your launcher.",
            kind, message);
    }

    /** 本次成功登记会话：清掉陈旧的失败记录。 */
    public static void clearAuthFailure() {
        lastAuth = null;
    }

    public static AuthFailure lastAuthFailure() {
        return lastAuth;
    }

    static AuthKind classifyAuth(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            for (Class<?> c = cur.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                String name = c.getSimpleName();
                if (name.contains("InvalidCredentials")) {
                    return AuthKind.INVALID_SESSION;
                }
                if (name.contains("AuthenticationUnavailable")) {
                    return AuthKind.UNAVAILABLE;
                }
                if (name.contains("InsufficientPrivileges")) {
                    return AuthKind.NO_PRIVILEGE;
                }
                if (name.contains("UserBanned")) {
                    return AuthKind.BANNED;
                }
            }
            if (cur == cur.getCause()) {
                break;
            }
        }
        return AuthKind.OTHER;
    }

    // ------------------------------------------------------------------ 断开界面

    /**
     * 若刚才的登录被「正版身份保护」拒绝，返回该服务器地址（断开界面据此显示「改用离线身份进入」按钮）；否则 null。
     * 点击后调用 {@code PremiumGuardAck.armClient(address)} 再重连即可。
     */
    public static String offlineIdentityRetryAddress() {
        Session s = last;
        if (s == null || !s.guardRejected) {
            return null;
        }
        long reference = s.outcome() == Outcome.ACTIVE ? System.currentTimeMillis() : s.endedMs;
        return System.currentTimeMillis() - reference <= SHOW_WINDOW_MS ? s.display : null;
    }

    /** 断开界面要显示的诊断行；无需显示（不是经 ZstdNet 的连接 / 太久以前）时返回空表。 */
    public static List<Line> screenLines() {
        Session s = last;
        long now = System.currentTimeMillis();
        if (s == null) {
            return Collections.emptyList();
        }
        Outcome outcome = s.outcome();
        long reference = outcome == Outcome.ACTIVE ? now : s.endedMs;
        if (now - reference > SHOW_WINDOW_MS) {
            return Collections.emptyList();
        }
        List<Line> lines = new ArrayList<>(3);
        String detail = s.detail == null ? "" : s.detail;
        switch (outcome) {
            case SERVER_CLOSED:
                lines.add(new Line("zstdnet.diag.server_closed", false));
                break;
            case CLIENT_CLOSED:
                lines.add(new Line("zstdnet.diag.client_closed", false));
                break;
            case RESET:
                lines.add(new Line("zstdnet.diag.reset", false, detail));
                break;
            case DECODE_ERROR:
                lines.add(new Line("zstdnet.diag.decode_error", false, detail));
                break;
            case NOTICE:
                lines.add(new Line("zstdnet.diag.notice", false, s.noticeCode == null ? "?" : s.noticeCode));
                break;
            case ACTIVE:
            default:
                lines.add(new Line("zstdnet.diag.active", false));
                break;
        }
        AuthFailure auth = lastAuth;
        if (auth != null && auth.atMs >= s.startedMs - 1000L) {
            lines.add(new Line(auth.kind.key(), false, auth.message));
        }
        lines.add(new Line("zstdnet.diag.route", true, s.display, s.mode));
        return lines;
    }

    /** 「复制诊断信息」的纯文本（给服主 / 客服排查用；不含账号令牌等敏感信息）。 */
    public static String clipboardReport() {
        Session s = last;
        StringBuilder sb = new StringBuilder(512);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        sb.append("ZstdNet connection diagnostics / 连接诊断\n");
        sb.append("time: ").append(fmt.format(new Date())).append('\n');
        if (s == null) {
            sb.append("no ZstdNet connection recorded\n");
        } else {
            sb.append("server: ").append(s.display).append(" -> ").append(s.target).append('\n');
            sb.append("mode: ").append(s.mode).append('\n');
            sb.append("started: ").append(fmt.format(new Date(s.startedMs))).append('\n');
            sb.append("established: ").append(s.established).append('\n');
            Outcome outcome = s.outcome();
            sb.append("outcome: ").append(outcome);
            if (s.noticeCode != null) {
                sb.append(" (ZN-").append(s.noticeCode).append(')');
            }
            sb.append('\n');
            if (s.endedMs > 0L) {
                sb.append("duration: ").append(Math.max(0L, s.endedMs - s.startedMs) / 1000L).append("s\n");
            }
            if (s.detail != null) {
                sb.append("detail: ").append(s.detail).append('\n');
            }
            if (s.guardRejected) {
                sb.append("premium identity guard: rejected (ZN-A04)\n");
            }
            long known = KnownZstdServers.lastSuccessMillis(hostOf(s.display), portOf(s.display));
            if (known > 0L) {
                sb.append("last successful ZSTD session: ").append(fmt.format(new Date(known))).append('\n');
            }
        }
        AuthFailure auth = lastAuth;
        if (auth != null) {
            sb.append("session join: ").append(auth.kind).append(" (").append(auth.message).append(")\n");
        }
        sb.append("java: ").append(System.getProperty("java.version"))
            .append(" / os: ").append(System.getProperty("os.name")).append('\n');
        return sb.toString();
    }

    private static String hostOf(String hostPort) {
        int idx = hostPort == null ? -1 : hostPort.lastIndexOf(':');
        return idx > 0 ? hostPort.substring(0, idx) : String.valueOf(hostPort);
    }

    private static int portOf(String hostPort) {
        int idx = hostPort == null ? -1 : hostPort.lastIndexOf(':');
        try {
            return idx > 0 ? Integer.parseInt(hostPort.substring(idx + 1)) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 异常的一行描述：类名简写 + 消息（逐层取最内层有消息的 cause）。 */
    static String describe(Throwable error) {
        Throwable root = error;
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            root = cur;
            if (cur == cur.getCause()) {
                break;
            }
        }
        String name = root.getClass().getSimpleName();
        String msg = root.getMessage();
        if ((msg == null || msg.isEmpty()) && root != error) {
            msg = error.getMessage();
        }
        return msg == null || msg.isEmpty() ? name : name + ": " + msg;
    }
}
