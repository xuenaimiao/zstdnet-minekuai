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

import cn.tohsaka.factory.zstdnet.core.protocol.PacketIo;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * PROXY protocol（HAProxy）v1 / v2 入口头的解析与「是否采信」策略。
 *
 * <h2>三种模式（配置项 {@code proxy_protocol}）</h2>
 * <ul>
 *     <li>{@link Mode#OFF}：从不采信 PROXY 头。若连接确实带了头，照样剥掉（否则会把头当成游戏数据），
 *         来源地址用 socket 对端地址——与旧版 {@code trust_proxy_protocol=false} 完全一致。</li>
 *     <li>{@link Mode#OPTIONAL}：<b>混合模式</b>（issue #2：FRP 带头 + Natter/局域网直连不带头，共用一个端口）。
 *         来自 {@code trusted_proxy_ips} 的连接若带头就用头里的真实 IP；不带头就当普通直连。
 *         来自名单外的连接即使带了头也<b>不采信</b>（剥掉、按直连处理、记一次日志），既防伪造又绝不误断。</li>
 *     <li>{@link Mode#REQUIRED}：强制模式——只接受名单内、且带合法头的连接，其余一律拒绝。
 *         与旧版 {@code trust_proxy_protocol=true} 一致。</li>
 * </ul>
 *
 * <p>识别靠完整签名，误判几乎不可能：v2 是 12 字节二进制签名（首字节 0x0D 后跟 {@code \r\n\0\r\nQUIT\n}）；
 * v1 是 ASCII {@code "PROXY "}。ZSTD 客户端首字节是 0x28（zstd 帧魔数），原版握手首字节是包长 VarInt，
 * 二者都不可能与完整签名重合。v2 的 LOCAL 命令（健康检查）与 v1 的 {@code UNKNOWN} 按「带头但无地址」处理，
 * 来源回退到 socket 地址。</p>
 */
public final class ProxyProtocol {
    static final byte[] V2_SIGNATURE = new byte[]{
        0x0d, 0x0a, 0x0d, 0x0a, 0x00, 0x0d, 0x0a, 0x51, 0x55, 0x49, 0x54, 0x0a
    };
    private static final byte[] V1_PREFIX = "PROXY ".getBytes(StandardCharsets.US_ASCII);
    /** v1 规范上限：含 CRLF 共 107 字节。 */
    private static final int V1_MAX_LENGTH = 107;
    private static final int V2_MAX_PAYLOAD = 216;

    private ProxyProtocol() {
    }

    public enum Mode {
        OFF,
        OPTIONAL,
        REQUIRED;

        /** 解析配置值；无法识别时返回 {@code fallback}。 */
        public static Mode parse(String raw, Mode fallback) {
            if (raw == null) {
                return fallback;
            }
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "off":
                case "false":
                case "disabled":
                case "none":
                    return OFF;
                case "optional":
                case "auto":
                case "mixed":
                    return OPTIONAL;
                case "required":
                case "on":
                case "true":
                case "strict":
                    return REQUIRED;
                default:
                    return fallback;
            }
        }

        public String configValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 解析出的头。{@link #present} = 连接确实带了 PROXY 头；{@link #sourceIp} 为 null 表示头里没有可用地址。 */
    public static final class Header {
        static final Header ABSENT = new Header(false, 0, null, 0);

        final boolean present;
        final int version;
        final String sourceIp;
        final int sourcePort;

        Header(boolean present, int version, String sourceIp, int sourcePort) {
            this.present = present;
            this.version = version;
            this.sourceIp = sourceIp;
            this.sourcePort = sourcePort;
        }

        public boolean present() {
            return present;
        }

        public String sourceIp() {
            return sourceIp;
        }

        public int version() {
            return version;
        }
    }

    /** 采信决策结果：{@code sourceIp == null} 表示应拒绝该连接（仅 REQUIRED 模式会出现）。 */
    public static final class Decision {
        final String sourceIp;
        final String rejectReason;
        final boolean ignoredUntrustedHeader;

        private Decision(String sourceIp, String rejectReason, boolean ignoredUntrustedHeader) {
            this.sourceIp = sourceIp;
            this.rejectReason = rejectReason;
            this.ignoredUntrustedHeader = ignoredUntrustedHeader;
        }

        static Decision accept(String ip) {
            return new Decision(ip, null, false);
        }

        static Decision acceptIgnoringHeader(String ip) {
            return new Decision(ip, null, true);
        }

        static Decision reject(String reason) {
            return new Decision(null, reason, false);
        }

        public String sourceIp() {
            return sourceIp;
        }

        public String rejectReason() {
            return rejectReason;
        }

        public boolean ignoredUntrustedHeader() {
            return ignoredUntrustedHeader;
        }
    }

    /**
     * 按模式决定该连接的「真实来源 IP」。纯函数，便于单测。
     *
     * @param remoteIp socket 对端地址
     * @param header   入口头解析结果（未带头为 {@link Header#ABSENT}）
     */
    public static Decision decide(Mode mode, IpAllowList trusted, String remoteIp, Header header) {
        boolean trustedPeer = trusted != null && trusted.contains(remoteIp);
        boolean hasAddress = header != null && header.present && header.sourceIp != null && !header.sourceIp.isEmpty();
        switch (mode) {
            case REQUIRED:
                if (!trustedPeer) {
                    return Decision.reject("untrusted peer " + remoteIp + " (proxy_protocol=required, trusted_proxy_ips=" + trusted + ")");
                }
                if (header == null || !header.present) {
                    return Decision.reject("trusted peer " + remoteIp + " sent no PROXY header (proxy_protocol=required)");
                }
                return Decision.accept(hasAddress ? header.sourceIp : remoteIp);
            case OPTIONAL:
                if (header == null || !header.present) {
                    return Decision.accept(remoteIp);
                }
                if (!trustedPeer) {
                    return Decision.acceptIgnoringHeader(remoteIp);
                }
                return Decision.accept(hasAddress ? header.sourceIp : remoteIp);
            case OFF:
            default:
                return Decision.accept(remoteIp);
        }
    }

    /**
     * 若流首是 PROXY v1/v2 头则读掉并解析；否则把偷看的字节原样退回，返回 {@link Header#ABSENT}。
     * 头格式非法（签名对上但内容坏）时抛 {@link IOException}——这种连接本就无法继续解析。
     */
    public static Header read(PushbackInputStream in) throws IOException {
        byte[] first = new byte[V2_SIGNATURE.length];
        int n = readSome(in, first);
        if (n <= 0) {
            return Header.ABSENT;
        }
        if (n == V2_SIGNATURE.length && Arrays.equals(first, V2_SIGNATURE)) {
            return readV2(in);
        }
        if (n >= V1_PREFIX.length && startsWith(first, V1_PREFIX)) {
            return readV1(in, first, n);
        }
        in.unread(first, 0, n);
        return Header.ABSENT;
    }

    private static Header readV2(InputStream in) throws IOException {
        byte[] fixed = PacketIo.readFully(in, 4);
        int verCmd = fixed[0] & 0xFF;
        int famProto = fixed[1] & 0xFF;
        int payloadLen = ((fixed[2] & 0xFF) << 8) | (fixed[3] & 0xFF);
        if (payloadLen > V2_MAX_PAYLOAD) {
            throw new IOException("PROXY protocol v2 payload too large: " + payloadLen);
        }
        byte[] payload = PacketIo.readFully(in, payloadLen);
        int version = (verCmd & 0xF0) >> 4;
        int command = verCmd & 0x0F;
        int family = (famProto & 0xF0) >> 4;
        int protocol = famProto & 0x0F;
        if (version != 0x2) {
            throw new IOException("PROXY protocol v2 header has unsupported version " + version);
        }
        if (command != 0x1 || protocol != 0x1) {
            // LOCAL（健康检查）或非 TCP：带头但无可用地址 → 来源回退 socket 地址。
            return new Header(true, 2, null, 0);
        }
        if (family == 0x1 && payload.length >= 12) {
            return new Header(true, 2, ipString(payload, 0, 4), u16(payload, 8));
        }
        if (family == 0x2 && payload.length >= 36) {
            return new Header(true, 2, ipString(payload, 0, 16), u16(payload, 32));
        }
        return new Header(true, 2, null, 0);
    }

    private static Header readV1(PushbackInputStream in, byte[] head, int headLen) throws IOException {
        byte[] line = new byte[V1_MAX_LENGTH];
        System.arraycopy(head, 0, line, 0, headLen);
        int len = headLen;
        while (true) {
            if (len >= 2 && line[len - 2] == '\r' && line[len - 1] == '\n') {
                break;
            }
            if (len >= V1_MAX_LENGTH) {
                throw new IOException("PROXY protocol v1 header too long");
            }
            int b = in.read();
            if (b < 0) {
                throw new IOException("unexpected eof in PROXY protocol v1 header");
            }
            line[len++] = (byte) b;
        }
        Header header = parseV1Line(new String(line, 0, len - 2, StandardCharsets.US_ASCII));
        if (header == null) {
            throw new IOException("malformed PROXY protocol v1 header");
        }
        return header;
    }

    /** 解析去掉 CRLF 的 v1 行：{@code PROXY TCP4 src dst sport dport} / {@code PROXY UNKNOWN ...}。 */
    static Header parseV1Line(String text) {
        String[] parts = text.trim().split(" ");
        if (parts.length < 2 || !"PROXY".equals(parts[0])) {
            return null;
        }
        if ("UNKNOWN".equals(parts[1])) {
            return new Header(true, 1, null, 0);
        }
        if ((!"TCP4".equals(parts[1]) && !"TCP6".equals(parts[1])) || parts.length != 6) {
            return null;
        }
        if (IpAllowList.literalToBytes(parts[2]) == null) {
            return null;
        }
        int port;
        try {
            port = Integer.parseInt(parts[4]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (port < 0 || port > 65535) {
            return null;
        }
        return new Header(true, 1, normalizeIp(parts[2]), port);
    }

    private static String normalizeIp(String literal) {
        byte[] bytes = IpAllowList.literalToBytes(literal);
        if (bytes == null) {
            return literal;
        }
        try {
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (Exception e) {
            return literal;
        }
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** 尽量读满缓冲区（对端在发够之前就停发时按已读长度返回；EOF 且未读到任何字节返回 -1）。 */
    private static int readSome(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                return off == 0 ? -1 : off;
            }
            off += n;
            if (n == 0) {
                break;
            }
            // v1 头较短的「PROXY UNKNOWN\r\n」也有 15 字节 >= 12，足够；直连客户端的首包通常一次就到齐。
        }
        return off;
    }

    private static String ipString(byte[] data, int offset, int len) throws IOException {
        byte[] raw = Arrays.copyOfRange(data, offset, offset + len);
        return InetAddress.getByAddress(raw).getHostAddress();
    }

    private static int u16(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }
}
