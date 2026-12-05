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

import cn.tohsaka.factory.zstdnet.platform.Platforms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 服务端「健康状态」（单 JVM 单例，不依赖 MC 类）：生命周期阶段 + 主线程心跳 + 启动耗时。
 *
 * <p>为什么需要：代理和游戏服务器跑在同一个 JVM 里，代理<b>本来就知道</b>服务器是在启动、卡死还是在关服，
 * 但以前不用这份信息，导致客户端只能笼统地猜「无响应 / 没装 ZstdNet」。现在由代理直接把真实状态告诉玩家：</p>
 * <ul>
 *     <li>{@link Phase#STARTING}：代理已提前监听公网端口，但游戏服务器还没启动完 → 「服务器正在启动（已用 x）」；</li>
 *     <li>{@link Phase#RUNNING} + 心跳停滞：主线程卡死 → 「服务器主线程已 N 秒没有响应」；</li>
 *     <li>{@link Phase#STOPPING}：关服流程中仍保留监听 → 「服务器正在关闭或重启」。</li>
 * </ul>
 *
 * <p>{@link Phase#UNKNOWN}（例如 Velocity，或者本 JVM 不是专用服）一律按「正常运行」处理，绝不拦截。
 * 心跳由各变体的服务器 tick 调 {@link #heartbeat()}；从未收到过心跳时 {@link #stalledMillis()} 恒为 0，
 * 所以缺心跳的平台（如 Folia 反射失败）只是没有卡死提示，不会误判。</p>
 */
public final class ServerHealth {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerHealth.class);
    private static final String STATE_FILE = "zstdnet-state.properties";
    private static final String KEY_LAST_BOOT_MS = "last_boot_ms";

    public enum Phase {
        /** 未接管生命周期（Velocity / 客户端 / 尚未初始化）：按正常运行处理。 */
        UNKNOWN,
        /** 代理已在监听，但游戏服务器尚未启动完成。 */
        STARTING,
        /** 游戏服务器已启动完成。 */
        RUNNING,
        /** 关服流程已开始。 */
        STOPPING
    }

    private static volatile Phase phase = Phase.UNKNOWN;
    private static volatile long phaseSinceMs = System.currentTimeMillis();
    private static volatile long startingSinceMs;
    /** 最近一次主线程心跳（System.nanoTime）；0 = 从未收到。 */
    private static volatile long lastHeartbeatNanos;
    /** 上次（或本次）启动耗时，毫秒；0 = 未知。 */
    private static volatile long lastBootMillis = -1L;

    private ServerHealth() {
    }

    public static Phase phase() {
        return phase;
    }

    public static long phaseSinceMillis() {
        return phaseSinceMs;
    }

    /** 标记「启动中」：代理提前监听时（mod 版在 mod 初始化，插件版在 onEnable）调用。 */
    public static synchronized void markStarting() {
        if (phase == Phase.STARTING) {
            return;
        }
        phase = Phase.STARTING;
        long now = System.currentTimeMillis();
        phaseSinceMs = now;
        startingSinceMs = now;
        lastHeartbeatNanos = 0L;
    }

    /** 标记「已启动」：服务器启动完成（ServerStarted / ServerLoadEvent）时调用；幂等。 */
    public static synchronized void markRunning() {
        if (phase == Phase.RUNNING) {
            return;
        }
        Phase previous = phase;
        phase = Phase.RUNNING;
        phaseSinceMs = System.currentTimeMillis();
        // 清零而不是记成「现在」：只有真正收到过 tick 心跳，才开始计算停滞时长。没有心跳的平台（Velocity /
        // Folia 反射失败 / 某个变体漏挂 tick）因此永远不会被误判成「卡死」。
        lastHeartbeatNanos = 0L;
        if (previous == Phase.STARTING || previous == Phase.UNKNOWN) {
            long boot = bootElapsedMillis(phaseSinceMs);
            if (boot > 0L) {
                lastBootMillis = boot;
                persistLastBoot(boot);
                LOGGER.info("[zstdnet-server] server ready after {} (players connecting during startup were told to wait).",
                    formatDuration(boot));
            }
        }
    }

    /** 标记「关服中」。 */
    public static synchronized void markStopping() {
        if (phase == Phase.STOPPING) {
            return;
        }
        phase = Phase.STOPPING;
        phaseSinceMs = System.currentTimeMillis();
    }

    /** 恢复为未接管（LAN / 单机世界不使用这些提示）。 */
    public static synchronized void reset() {
        phase = Phase.UNKNOWN;
        phaseSinceMs = System.currentTimeMillis();
        lastHeartbeatNanos = 0L;
    }

    /** 主线程心跳：由各变体的服务器 tick 调用（只写一个 volatile long，开销可忽略）。 */
    public static void heartbeat() {
        lastHeartbeatNanos = System.nanoTime();
    }

    /**
     * 主线程已停滞多久（毫秒）。只在 {@link Phase#RUNNING} 且收到过心跳时有意义，其余一律 0。
     */
    public static long stalledMillis() {
        if (phase != Phase.RUNNING) {
            return 0L;
        }
        long last = lastHeartbeatNanos;
        if (last == 0L) {
            return 0L;
        }
        long stalled = (System.nanoTime() - last) / 1_000_000L;
        return Math.max(0L, stalled);
    }

    /** 本次启动已用时（毫秒）：优先按 JVM 启动时间算（含模组加载），取不到则按 {@link #markStarting} 时刻。 */
    public static long bootElapsedMillis() {
        return bootElapsedMillis(System.currentTimeMillis());
    }

    private static long bootElapsedMillis(long now) {
        long jvmStart = jvmStartMillis();
        long base = jvmStart > 0L ? jvmStart : startingSinceMs;
        if (base <= 0L) {
            return 0L;
        }
        return Math.max(0L, now - base);
    }

    /** 上次启动总耗时（毫秒，持久化在 config/zstdnet-state.properties）；未知为 0。 */
    public static long lastBootMillis() {
        long cached = lastBootMillis;
        if (cached < 0L) {
            cached = readLastBoot();
            lastBootMillis = cached;
        }
        return cached;
    }

    private static long jvmStartMillis() {
        try {
            return java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Path stateFile() {
        return Platforms.get().configDir().resolve(STATE_FILE);
    }

    private static long readLastBoot() {
        try {
            Path path = stateFile();
            if (!Files.isRegularFile(path)) {
                return 0L;
            }
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(path)) {
                props.load(in);
            }
            return Math.max(0L, Long.parseLong(props.getProperty(KEY_LAST_BOOT_MS, "0").trim()));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void persistLastBoot(long bootMillis) {
        try {
            Path path = stateFile();
            Properties props = new Properties();
            if (Files.isRegularFile(path)) {
                try (InputStream in = Files.newInputStream(path)) {
                    props.load(in);
                }
            }
            props.setProperty(KEY_LAST_BOOT_MS, Long.toString(bootMillis));
            Files.createDirectories(path.getParent());
            try (OutputStream out = Files.newOutputStream(path)) {
                props.store(out, "ZstdNet runtime state (auto-maintained; safe to delete)");
            }
        } catch (Throwable e) {
            LOGGER.debug("[zstdnet-server] could not persist boot duration: {}", e.toString());
        }
    }

    /** 「1分23秒」/「45秒」这样的中文时长。 */
    public static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        if (seconds < 60L) {
            return seconds + "秒";
        }
        long minutes = seconds / 60L;
        long rest = seconds % 60L;
        return rest == 0L ? minutes + "分钟" : minutes + "分" + rest + "秒";
    }

    /** 「1m23s」/「45s」这样的英文时长。 */
    public static String formatDurationEn(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        if (seconds < 60L) {
            return seconds + "s";
        }
        long minutes = seconds / 60L;
        long rest = seconds % 60L;
        return rest == 0L ? minutes + "m" : minutes + "m" + rest + "s";
    }
}
