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

import cn.tohsaka.factory.zstdnet.auth.MojangPremiumVerifier.VerifiedProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「登录阶段正版验证」的服务端编排门面：各变体登录挂钩（coremod {@code PremiumAuthServerHooks} /
 * Fabric {@code PremiumAuthSync}）统一走这里，保持核验与失败处置策略只有一份实现。
 * <ul>
 *   <li>{@link #verify}：按 {@link PremiumAuthState#sessionBaseUrls()} 逐个会话服核验（Mojang 官方 /
 *       authlib-injector 皮肤站可并存，serverId 一次性 nonce 保证只有玩家真正 join 过的那家会返回 200，
 *       多问几家不会误判），命中后登记进 {@link PremiumPlayerRegistry}（正版身份保护名单）。</li>
 *   <li>{@link #rejectionMessage}：核验失败时的处置决策——strict 一律拒绝；lenient 下若该玩家名
 *       此前曾以正版身份进服且 {@code premium_uuid_guard} 开启，同样拒绝并明确提示（防止静默回落
 *       离线 UUID 导致背包/数据丢失），其余照旧宽松放行。</li>
 * </ul>
 */
public final class PremiumVerificationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PremiumVerificationService.class);

    /** 最近一次核验失败的成因（按小写玩家名暂存 60s，供随后的 {@link #rejectionMessage} 选文案）。 */
    private static final Map<String, Failure> LAST_FAILURE = new ConcurrentHashMap<>();
    private static final long FAILURE_TTL_MS = 60_000L;

    private PremiumVerificationService() {
    }

    private static final class Failure {
        final MojangPremiumVerifier.Failure kind;
        final String detail;
        final long atMs = System.currentTimeMillis();

        Failure(MojangPremiumVerifier.Failure kind, String detail) {
            this.kind = kind;
            this.detail = detail;
        }
    }

    /**
     * 按配置的会话服基址列表逐一核验；命中即返回正版档案并登记身份保护名单，全部未命中返回 {@code null}。
     * 未命中时记下失败成因：只要有一家明确答复「没登记」就算玩家侧会话问题，全都连不上才算验证服务器问题。
     */
    public static VerifiedProfile verify(String username, String serverId, String clientIp) {
        List<String> bases = PremiumAuthState.sessionBaseUrls();
        MojangPremiumVerifier.Failure worst = MojangPremiumVerifier.Failure.SERVICE_ERROR;
        StringBuilder details = new StringBuilder();
        for (String base : bases) {
            MojangPremiumVerifier.Outcome outcome = MojangPremiumVerifier.verifyDetailed(
                base, username, serverId, clientIp, MojangPremiumVerifier.defaultFetcher());
            VerifiedProfile profile = outcome.profile();
            if (profile != null) {
                if (bases.size() > 1) {
                    LOGGER.info("[zstdnet-server] premium session of {} confirmed by {}", profile.name(), base);
                }
                PremiumPlayerRegistry.recordVerified(profile.name(), profile.id());
                if (username != null) {
                    LAST_FAILURE.remove(username.trim().toLowerCase(Locale.ROOT));
                }
                return profile;
            }
            if (outcome.failure() == MojangPremiumVerifier.Failure.NOT_JOINED) {
                worst = MojangPremiumVerifier.Failure.NOT_JOINED;
            }
            if (outcome.detail() != null) {
                if (details.length() > 0) {
                    details.append("; ");
                }
                details.append(outcome.detail());
            }
        }
        if (username != null && !username.trim().isEmpty()) {
            long now = System.currentTimeMillis();
            LAST_FAILURE.entrySet().removeIf(e -> now - e.getValue().atMs > FAILURE_TTL_MS);
            LAST_FAILURE.put(username.trim().toLowerCase(Locale.ROOT), new Failure(worst, details.toString()));
        }
        LOGGER.info("[zstdnet-server] premium session of {} not confirmed ({}): {}", username, worst, details);
        return null;
    }

    /**
     * 核验失败时的处置：返回 {@code null} 表示宽松放行（离线身份照常进服）；
     * 返回非空字符串表示应断开连接并把该消息展示给玩家。日志在本方法内统一打印。
     */
    public static String rejectionMessage(String username, String reason) {
        UUID recorded = (username == null || username.trim().isEmpty())
            ? null
            : PremiumPlayerRegistry.recordedUuid(username);
        Decision decision = decide(PremiumAuthState.isStrict(), PremiumAuthState.uuidGuardEnabled(), recorded);
        Failure failure = username == null ? null : LAST_FAILURE.remove(username.trim().toLowerCase(Locale.ROOT));
        boolean serviceError = failure != null && failure.kind == MojangPremiumVerifier.Failure.SERVICE_ERROR
            && System.currentTimeMillis() - failure.atMs <= FAILURE_TTL_MS;
        String detail = failure != null && failure.detail != null && !failure.detail.isEmpty() ? failure.detail : reason;
        switch (decision) {
            case STRICT_REJECT:
                LOGGER.info("[zstdnet-server] rejected login of {} (strict premium): {}", username, detail);
                return serviceError ? serviceUnavailableMessage(detail) : strictMessage(detail);
            case GUARD_REJECT:
                if (PremiumAuthState.guardSelfServiceEnabled() && PremiumGuardAck.consume(username)) {
                    PremiumPlayerRegistry.forget(username);
                    LOGGER.info("[zstdnet-server] {} chose to continue with an OFFLINE identity (new profile) from the disconnect screen; premium guard entry {} removed (premium_uuid_guard_self_service=true).",
                        username, recorded);
                    return null;
                }
                LOGGER.info(
                    "[zstdnet-server] rejected login (premium identity guard): {} previously verified as {} but this session failed verification ({}). Remove the entry from {} to lift the guard.",
                    username, recorded, detail, PremiumPlayerRegistry.FILE_NAME);
                return serviceError ? serviceUnavailableMessage(detail) : guardMessage(username, detail, PremiumAuthState.guardSelfServiceEnabled());
            case ALLOW_OFFLINE:
            default:
                LOGGER.info("[zstdnet-server] premium verification not satisfied for {} ({}); proceeding with offline identity (lenient).", username, detail);
                return null;
        }
    }

    /** 纯决策函数（便于单测）：strict 恒拒绝；否则仅当保护开启且该名有正版记录时拒绝。 */
    static Decision decide(boolean strict, boolean uuidGuard, UUID recordedPremiumUuid) {
        if (strict) {
            return Decision.STRICT_REJECT;
        }
        if (uuidGuard && recordedPremiumUuid != null) {
            return Decision.GUARD_REJECT;
        }
        return Decision.ALLOW_OFFLINE;
    }

    // 文案原则：标题写「真实原因」（账号会话没通过 / 验证服务器连不上），明确这是账号问题而不是网络或 ZstdNet 的问题；
    // ZstdNet 只出现在末行错误码。错误码 A02/A03/A04 与 README「提示与错误码」一节同步。

    static String strictMessage(String detail) {
        return "登录失败：你的账号没有通过正版验证\n\n"
            + "本服务器只允许正版（或服主指定的皮肤站）账号进入，而会话服务器没有确认你这次的登录。\n"
            + "常见原因：启动器里的登录已过期（请在启动器中重新登录账号）、使用了离线账号，或外置登录账号不属于本服的验证服务器。\n"
            + "这是账号问题，不是网络或 ZstdNet 的问题。\n"
            + detailLine(detail)
            + "\nLogin failed: your account was not verified as premium. Re-login in your launcher; offline accounts are not allowed here.\n"
            + "[内置正版验证 · ZN-A03]";
    }

    static String serviceUnavailableMessage(String detail) {
        return "登录失败：暂时无法连接正版验证服务器\n\n"
            + "服务器向会话服务器核验你的账号时没有得到答复（验证服务器故障或服务器网络问题），不是你的账号问题。\n"
            + "请稍后重试；若持续出现，请联系服主。\n"
            + detailLine(detail)
            + "\nLogin failed: the session server could not be reached to verify your account. Please retry later.\n"
            + "[内置正版验证 · ZN-A02]";
    }

    static String guardMessage(String username) {
        return guardMessage(username, null, false);
    }

    static String guardMessage(String username, String detail, boolean selfService) {
        String fix = selfService
            ? "• 如果你仍在使用正版账号：请在启动器（HMCL / PCL 等）中重新登录账号后再进入，存档会原样保留；\n"
                + "• 如果你已改用离线账号：可点击下方「改用离线身份进入」按钮，将以全新的离线档案进入\n"
                + "  （原正版档案的背包/进度不会带过来），无需服主处理。\n"
            : "请在启动器（HMCL / PCL 等）中重新登录账号后重试；如确需以离线身份进入，请联系管理员删除\n"
                + "config/" + PremiumPlayerRegistry.FILE_NAME + " 中的对应条目。\n";
        return "登录被阻止：玩家名 " + username + " 此前以正版身份进入过本服\n\n"
            + "但这次的正版会话校验没有通过。为防止你以离线身份进入后加载不到原来的正版存档（背包/数据看似丢失），已阻止本次登录。\n"
            + fix
            + detailLine(detail)
            + "\nPremium session check failed, but \"" + username + "\" previously joined as a verified premium account.\n"
            + "Login blocked to protect your inventory/player data — please re-login in your launcher and retry.\n"
            + "[内置正版验证 · " + PremiumGuardAck.GUARD_CODE + "]";
    }

    private static String detailLine(String detail) {
        return detail == null || detail.trim().isEmpty() ? "" : "详情：" + detail.trim() + "\n";
    }

    enum Decision {
        STRICT_REJECT,
        GUARD_REJECT,
        ALLOW_OFFLINE
    }
}
