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

package cn.tohsaka.factory.zstdnet.auth;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「正版身份保护」的玩家自助解除：曾以正版进服的玩家改用离线账号后被保护拦下时，可在断开界面点
 * 「改用离线身份进入（全新档案）」，无需服主手动编辑 {@code zstdnet-premium-players.properties}。
 *
 * <h2>流程</h2>
 * <ol>
 *     <li>服务端拒绝文案带错误码 {@link #GUARD_CODE}；客户端本地代理在登录阶段的下行里认出它，断开界面因此显示按钮；</li>
 *     <li>玩家点按钮 → 客户端 {@link #armClient} 后重连，本地代理在握手 host 末尾追加 {@link #MARKER}；</li>
 *     <li>服务端代理剥掉该标记（不让后端看到），读出随后 login-start 里的玩家名并 {@link #grant} 一次性许可；</li>
 *     <li>登录挂钩里的保护判定 {@link #consume} 到许可 → 删除该名的正版记录、以离线身份放行。</li>
 * </ol>
 *
 * <p><b>安全边界</b>：这只允许「以全新的离线身份」进入（离线 UUID，拿不到原正版存档），绝不允许离线账号沿用正版 UUID
 * ——否则任何人报出这个名字就能拿走原玩家的背包。服主可用 {@code premium_uuid_guard_self_service=false} 关闭自助，
 * 恢复「只能由管理员删条目」的旧行为（想防止冒名者用该名字进服时应关闭）。</p>
 */
public final class PremiumGuardAck {
    /** 服务端拒绝文案里的错误码（客户端据此显示按钮）。 */
    public static final String GUARD_CODE = "ZN-A04";
    /** 握手 host 里的确认标记。 */
    public static final String MARKER = "zstdnet-guard-ack=";
    private static final long CLIENT_ARM_TTL_MS = 60_000L;
    private static final long SERVER_GRANT_TTL_MS = 60_000L;

    private static volatile String armedAddress;
    private static volatile long armedAtMs;
    private static final Map<String, Long> GRANTS = new ConcurrentHashMap<>();

    private PremiumGuardAck() {
    }

    // ------------------------------------------------------------------ 客户端

    /** 玩家点了「改用离线身份进入」：下一次连到 {@code address} 时带上确认标记（60 秒内有效、只用一次）。 */
    public static void armClient(String address) {
        armedAddress = normalize(address);
        armedAtMs = System.currentTimeMillis();
    }

    /** 本地代理建立 ZSTD 连接时调用：若为该地址布置过确认，取走并返回 true。 */
    public static boolean takeClientArm(String address) {
        String armed = armedAddress;
        if (armed == null || System.currentTimeMillis() - armedAtMs > CLIENT_ARM_TTL_MS) {
            return false;
        }
        if (!armed.equals(normalize(address))) {
            return false;
        }
        armedAddress = null;
        return true;
    }

    /** 握手 host 后缀片段。 */
    public static String handshakeSuffix() {
        return "\0" + MARKER + "1";
    }

    // ------------------------------------------------------------------ 服务端

    /** 握手 host 里是否带了确认标记。 */
    public static boolean hasMarker(String host) {
        return host != null && host.contains(MARKER);
    }

    /** 剥掉 {@code \0zstdnet-guard-ack=<v>}（连同前导分隔符），其余字段原样保留。 */
    public static String strip(String host) {
        if (host == null) {
            return null;
        }
        int idx = host.indexOf(MARKER);
        if (idx < 0) {
            return host;
        }
        int fieldStart = (idx > 0 && host.charAt(idx - 1) == '\0') ? idx - 1 : idx;
        int valEnd = host.indexOf('\0', idx + MARKER.length());
        if (valEnd < 0) {
            valEnd = host.length();
        }
        return host.substring(0, fieldStart) + host.substring(valEnd);
    }

    /** 服务端代理：该玩家名在本次登录确认「改用离线身份」。 */
    public static void grant(String username) {
        if (username == null || username.trim().isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        GRANTS.entrySet().removeIf(e -> now - e.getValue() > SERVER_GRANT_TTL_MS);
        GRANTS.put(username.trim().toLowerCase(Locale.ROOT), now);
    }

    /** 登录挂钩：取走该名的一次性许可。 */
    public static boolean consume(String username) {
        if (username == null) {
            return false;
        }
        Long at = GRANTS.remove(username.trim().toLowerCase(Locale.ROOT));
        return at != null && System.currentTimeMillis() - at <= SERVER_GRANT_TTL_MS;
    }

    private static String normalize(String address) {
        return address == null ? "" : address.trim().toLowerCase(Locale.ROOT);
    }
}
