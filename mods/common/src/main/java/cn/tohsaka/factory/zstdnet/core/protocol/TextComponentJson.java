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

package cn.tohsaka.factory.zstdnet.core.protocol;

import java.util.Locale;

/**
 * 原版「JSON 文本组件」的极简构建器（单一真源）：登录断开包、合成的 status 响应 MOTD 都用它出 JSON。
 *
 * <p>只用 1.7 起就稳定的字段（{@code text} / {@code translate} / {@code with} / {@code extra} /
 * {@code color} / {@code bold}），本仓覆盖的 1.16.5 ~ 26.x 全部能解析。{@code fallback}（1.19.4+）
 * 在更老的版本里会被静默忽略，所以可以无条件带上。</p>
 *
 * <p>提示的分层约定（见 {@link MessageBuilder}）：黄色加粗标题 = 发生了什么；白色正文 = 怎么办；
 * 灰色详情 = 证据（异常 / 耗时 / 地址）；深灰页脚 = 「ZstdNet 诊断 · 错误码」。标题永远写<b>真实原因</b>，
 * ZstdNet 只出现在页脚，避免玩家把服务器自己的问题误认为 ZstdNet 的问题。</p>
 */
public final class TextComponentJson {
    public static final String YELLOW = "yellow";
    public static final String WHITE = "white";
    public static final String GRAY = "gray";
    public static final String DARK_GRAY = "dark_gray";
    public static final String AQUA = "aqua";
    public static final String RED = "red";
    public static final String GOLD = "gold";
    public static final String GREEN = "green";

    private TextComponentJson() {
    }

    /** 纯文本组件 {@code {"text":"..."}}。 */
    public static String plain(String text) {
        return "{\"text\":\"" + escape(text == null ? "" : text) + "\"}";
    }

    /** 带颜色/加粗的纯文本组件。 */
    public static String text(String text, String color, boolean bold) {
        StringBuilder sb = new StringBuilder(32 + (text == null ? 0 : text.length()));
        sb.append("{\"text\":\"").append(escape(text == null ? "" : text)).append('"');
        appendStyle(sb, color, bold);
        return sb.append('}').toString();
    }

    /**
     * 可翻译组件：客户端装了 ZstdNet（语言文件里有该键）时按玩家语言显示；否则显示 {@code fallback}
     * （1.19.4+；更老版本缺键时会原样显示键名，所以只给「客户端一定装了本模组」的场景用）。
     */
    public static String translate(String key, String fallback, String color, boolean bold, String... args) {
        StringBuilder sb = new StringBuilder(64);
        sb.append("{\"translate\":\"").append(escape(key)).append('"');
        if (fallback != null) {
            sb.append(",\"fallback\":\"").append(escape(fallback)).append('"');
        }
        if (args != null && args.length > 0) {
            sb.append(",\"with\":[");
            for (int i = 0; i < args.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"text\":\"").append(escape(args[i] == null ? "" : args[i])).append("\"}");
            }
            sb.append(']');
        }
        appendStyle(sb, color, bold);
        return sb.append('}').toString();
    }

    /** 把若干组件拼成一个根组件（{@code {"text":"","extra":[...]}}）。 */
    public static String join(Iterable<String> parts) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"text\":\"\",\"extra\":[");
        boolean first = true;
        for (String part : parts) {
            if (part == null || part.isEmpty()) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            sb.append(part);
            first = false;
        }
        if (first) {
            sb.append("{\"text\":\"\"}");
        }
        return sb.append("]}").toString();
    }

    private static void appendStyle(StringBuilder sb, String color, boolean bold) {
        if (color != null && !color.isEmpty()) {
            sb.append(",\"color\":\"").append(color).append('"');
        }
        if (bold) {
            sb.append(",\"bold\":true");
        }
    }

    /** JSON 字符串转义（不含两侧引号）。 */
    public static String escape(String text) {
        StringBuilder builder = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '\\':
                    builder.append("\\\\");
                    break;
                case '"':
                    builder.append("\\\"");
                    break;
                case '\b':
                    builder.append("\\b");
                    break;
                case '\f':
                    builder.append("\\f");
                    break;
                case '\n':
                    builder.append("\\n");
                    break;
                case '\r':
                    builder.append("\\r");
                    break;
                case '\t':
                    builder.append("\\t");
                    break;
                default: {
                    if (ch < 0x20) {
                        builder.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        builder.append(ch);
                    }
                    break;
                }
            }
        }
        return builder.toString();
    }

    /**
     * 分层提示构建器：按「标题 / 正文 / 详情 / 页脚」逐段追加，段与段之间自动换行。
     * 每段既可以是字面文本（服务端合成：中英双语，客户端可能没有本模组语言文件），
     * 也可以是翻译键（客户端本地代理合成：客户端一定有语言文件，按玩家语言显示）。
     */
    public static final class MessageBuilder {
        private final java.util.List<String> parts = new java.util.ArrayList<>();
        private boolean needsBreak;

        public MessageBuilder title(String text) {
            return literal(text, YELLOW, true);
        }

        public MessageBuilder body(String text) {
            return literal(text, WHITE, false);
        }

        public MessageBuilder detail(String text) {
            return literal(text, GRAY, false);
        }

        public MessageBuilder footer(String text) {
            return literal(text, DARK_GRAY, false);
        }

        /** 空一行（段落间距）。 */
        public MessageBuilder gap() {
            if (!parts.isEmpty()) {
                parts.add(plain(needsBreak ? "\n\n" : "\n"));
                needsBreak = false;
            }
            return this;
        }

        public MessageBuilder literal(String text, String color, boolean bold) {
            if (text == null || text.isEmpty()) {
                return this;
            }
            breakIfNeeded();
            parts.add(text(text, color, bold));
            needsBreak = true;
            return this;
        }

        public MessageBuilder translated(String key, String fallback, String color, boolean bold, String... args) {
            breakIfNeeded();
            parts.add(translate(key, fallback, color, bold, args));
            needsBreak = true;
            return this;
        }

        private void breakIfNeeded() {
            if (needsBreak) {
                parts.add(plain("\n"));
            }
        }

        public String build() {
            return join(parts);
        }
    }
}
