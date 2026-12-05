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

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * IP 白名单：支持单个 IP 与 CIDR（IPv4 / IPv6），例如 {@code 127.0.0.1, ::1, 192.168.1.0/24, 10.0.0.0/8}。
 *
 * <p>匹配前会把 IPv4 映射的 IPv6 地址（{@code ::ffff:1.2.3.4}）规范成 IPv4，所以双栈 socket 报上来的地址
 * 也能命中 IPv4 规则。只接受<b>字面 IP</b>（不做 DNS 解析，避免配置里的域名把每次连接都拖进 DNS 查询）；
 * 无法解析的条目会被跳过并通过 {@link #invalidEntries()} 报告，供启动日志提示。</p>
 */
public final class IpAllowList {
    private final List<Rule> rules;
    private final List<String> invalid;
    private final String source;

    private IpAllowList(List<Rule> rules, List<String> invalid, String source) {
        this.rules = rules;
        this.invalid = invalid;
        this.source = source;
    }

    /** 解析逗号 / 空白分隔的规则串；空串得到空名单（什么都不匹配）。 */
    public static IpAllowList parse(String raw) {
        List<Rule> rules = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        if (raw != null) {
            for (String token : raw.split("[,;\\s]+")) {
                String entry = token.trim();
                if (entry.isEmpty()) {
                    continue;
                }
                Rule rule = Rule.parse(entry);
                if (rule == null) {
                    invalid.add(entry);
                } else {
                    rules.add(rule);
                }
            }
        }
        return new IpAllowList(Collections.unmodifiableList(rules), Collections.unmodifiableList(invalid),
            raw == null ? "" : raw.trim());
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    public List<String> invalidEntries() {
        return invalid;
    }

    /** 判断字面 IP 是否命中名单；非法 / 空地址返回 false。 */
    public boolean contains(String ip) {
        if (ip == null || ip.trim().isEmpty() || rules.isEmpty()) {
            return false;
        }
        byte[] address = literalToBytes(ip.trim());
        if (address == null) {
            return false;
        }
        for (Rule rule : rules) {
            if (rule.matches(address)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return source;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof IpAllowList && Objects.equals(source, ((IpAllowList) o).source);
    }

    @Override
    public int hashCode() {
        return source.hashCode();
    }

    /** 字面 IP → 规范化字节（IPv4 映射的 IPv6 折叠成 4 字节）；非字面 IP 返回 null（绝不触发 DNS）。 */
    static byte[] literalToBytes(String literal) {
        String text = literal;
        if (text.startsWith("[") && text.endsWith("]")) {
            text = text.substring(1, text.length() - 1);
        }
        int zone = text.indexOf('%');
        if (zone >= 0) {
            text = text.substring(0, zone);
        }
        if (text.isEmpty()) {
            return null;
        }
        boolean looksV4 = text.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.');
        boolean looksV6 = text.indexOf(':') >= 0
            && text.chars().allMatch(c -> Character.digit(c, 16) >= 0 || c == ':' || c == '.');
        if (!looksV4 && !looksV6) {
            return null;
        }
        if (looksV4 && text.split("\\.", -1).length != 4) {
            return null;
        }
        try {
            InetAddress addr = InetAddress.getByName(text);
            byte[] bytes = addr.getAddress();
            if (addr instanceof Inet6Address && isV4Mapped(bytes)) {
                return Arrays.copyOfRange(bytes, 12, 16);
            }
            if (addr instanceof Inet4Address || bytes.length == 16) {
                return bytes;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isV4Mapped(byte[] b) {
        if (b.length != 16) {
            return false;
        }
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    private static final class Rule {
        private final byte[] network;
        private final int prefixBits;

        private Rule(byte[] network, int prefixBits) {
            this.network = network;
            this.prefixBits = prefixBits;
        }

        static Rule parse(String entry) {
            String addressPart = entry;
            int prefix = -1;
            int slash = entry.indexOf('/');
            if (slash >= 0) {
                addressPart = entry.substring(0, slash).trim();
                try {
                    prefix = Integer.parseInt(entry.substring(slash + 1).trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            byte[] bytes = literalToBytes(addressPart.toLowerCase(Locale.ROOT));
            if (bytes == null) {
                return null;
            }
            int maxBits = bytes.length * 8;
            if (prefix < 0) {
                prefix = maxBits;
            }
            // 写成 IPv4 映射形式的 IPv6 CIDR（::ffff:10.0.0.0/104）已被折叠成 IPv4，前缀相应减 96。
            if (bytes.length == 4 && prefix > 32 && addressPart.indexOf(':') >= 0) {
                prefix -= 96;
            }
            if (prefix < 0 || prefix > maxBits) {
                return null;
            }
            return new Rule(bytes, prefix);
        }

        boolean matches(byte[] address) {
            if (address.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int remainBits = prefixBits % 8;
            if (remainBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remainBits)) & 0xFF;
            return (address[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
