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

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * 插件端引导：把 common 的 {@link ServerProxyRuntime} 接入 Bukkit 插件生命周期。
 * <p>
 * 本类与 {@code ServerProxyRuntime} 同包，因此可调用其包私有的 {@code start/stop/...} 方法
 * （与 Forge/Fabric 变体的 {@code ServerProxyBootstrap} 同理）。职责取专用服子集：
 * <ul>
 *   <li>{@code onEnable}：确保配置存在（缺失则写插件端默认，auto_takeover=false、独立监听端口）→ 启动代理；</li>
 *   <li>用独立守护线程周期轮询配置文件变更做热重载（不依赖服务端调度器，兼容 Folia 等多线程服务端）；</li>
 *   <li>{@code /zstdnet status|reload|start|stop} 管理命令。</li>
 * </ul>
 * 不做「拒绝原版直连后端」的逻辑——插件端 server-port 本就要给原版玩家直连。
 */
public final class ServerProxyBootstrap {

    private static final ServerProxyRuntime RUNTIME = new ServerProxyRuntime();
    /** 配置热重载轮询间隔（秒）。 */
    private static final long WATCH_INTERVAL_SECONDS = 5L;

    private static Plugin plugin;
    private static Logger logger;
    private static ScheduledExecutorService watcherExec;
    private static ScheduledFuture<?> watcher;
    private static volatile int backendPort;

    private ServerProxyBootstrap() {
    }

    /**
     * 插件 onEnable 时调用：准备配置、启动代理、注册配置热重载轮询。
     */
    public static void initBukkit(Plugin pl) {
        plugin = pl;
        logger = pl.getLogger();
        backendPort = Bukkit.getServer().getPort();

        ensureConfig(backendPort);
        if (serverAlreadyLoaded()) {
            // 运行中被插件管理器（PlugMan 等）单独加载：服务器早已启动完成，直接按正常状态启动。
            RUNTIME.start(backendPort);
        } else {
            // load: STARTUP —— 世界加载前就开始监听：启动完成前进来的玩家会看到「服务器正在启动（已用 x）」，
            // 服务器列表也显示「启动中」，而不是连不上 / 被误报成没装 ZstdNet。ServerLoadEvent 时转为正常转发。
            RUNTIME.startDuringBoot(backendPort);
        }
        logProxyState("started");
        startHeartbeat(pl);

        // 用独立守护线程轮询配置磁盘变更：代理 start/stop 自带 lifecycleLock，tick() 只触碰 RUNTIME 与 logger、
        // 不触碰任何 Bukkit API，因此与服务端线程模型无关——Spigot/Paper/Purpur/Folia/混合端 全部通用，
        // 不依赖 Bukkit 调度器（Folia 已移除旧调度器的同步方法）。
        watcherExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "zstdnet-bukkit-config-watcher");
            t.setDaemon(true);
            return t;
        });
        watcher = watcherExec.scheduleWithFixedDelay(
            ServerProxyBootstrap::tick, WATCH_INTERVAL_SECONDS, WATCH_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** 服务器启动完成（ServerLoadEvent）：结束「启动中」提示，按最新语音插件配置重算 UDP 转发。 */
    public static void onServerLoaded() {
        RUNTIME.markServerReady();
        logger.info("[zstdnet] server finished loading; the proxy now forwards players to the backend.");
    }

    /** onEnable 时服务器是否早已启动完成（STARTUP 阶段还没有任何世界）。 */
    public static boolean serverAlreadyLoaded() {
        try {
            return !Bukkit.getWorlds().isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 主线程心跳（每 tick 一次）：服务器卡死时代理据此如实告诉进服玩家「主线程已 N 秒没有响应」。
     * Folia 没有全局主线程、也移除了旧调度器，改用 GlobalRegionScheduler（反射调用，编译期不依赖 Folia API）；
     * 两种都挂不上时只是没有卡死提示，绝不会误判（见 ServerHealth.stalledMillis）。
     */
    private static void startHeartbeat(Plugin pl) {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            java.util.function.Consumer<Object> task = ignored -> ServerHealth.heartbeat();
            scheduler.getClass().getMethod("runAtFixedRate", Plugin.class, java.util.function.Consumer.class, long.class, long.class)
                .invoke(scheduler, pl, task, 1L, 1L);
            return;
        } catch (ClassNotFoundException notFolia) {
            // 非 Folia：走普通调度器。
        } catch (Throwable e) {
            logger.info("[zstdnet] main-thread heartbeat unavailable on this server (" + e + "); freeze notices are disabled.");
            return;
        }
        try {
            Bukkit.getScheduler().runTaskTimer(pl, ServerHealth::heartbeat, 1L, 1L);
        } catch (Throwable e) {
            logger.info("[zstdnet] main-thread heartbeat unavailable on this server (" + e + "); freeze notices are disabled.");
        }
    }

    /**
     * 当前生效的语音端口计划（供插件端 {@code network.VoicePortSync} 下发给 ZstdNet 客户端 mod）。
     * 代理未启动时返回空计划。
     */
    public static VoicePortPlan currentVoicePortPlan() {
        return RUNTIME.currentVoicePortPlan();
    }

    /**
     * 插件 onDisable 时调用：停止轮询并关闭代理。
     */
    public static void shutdown() {
        if (watcher != null) {
            watcher.cancel(false);
            watcher = null;
        }
        if (watcherExec != null) {
            watcherExec.shutdownNow();
            watcherExec = null;
        }
        if (isServerStopping()) {
            // 整服关闭：保留监听到 JVM 退出，期间进来的玩家看到「服务器正在关闭或重启」。
            RUNTIME.beginShutdown();
        } else {
            // 仅本插件被卸载 / 重载（/reload、插件管理器）：必须立刻释放端口，否则重新启用时绑不上。
            RUNTIME.stop();
        }
    }

    /** Paper 的 Bukkit.isStopping()（Spigot 没有该 API，按「非整服关闭」处理）。 */
    private static boolean isServerStopping() {
        try {
            Object value = Bukkit.class.getMethod("isStopping").invoke(null);
            return value instanceof Boolean && (Boolean) value;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureConfig(int backend) {
        if (Files.exists(ServerProxyConfigFile.path())) {
            // 老配置缺新增项时按带注释模板补齐一次（沿用现有取值），否则升级后服主看不到新开关。
            try {
                if (ServerProxyConfigFile.backfillMissingKeys()) {
                    logger.info("[zstdnet] added newly introduced options to " + ServerProxyConfigFile.path()
                        + " (existing values kept).");
                }
            } catch (IOException e) {
                logger.warning("[zstdnet] failed to backfill new config options: " + e);
            }
            return;
        }
        int listenPort = backend + 1;
        try {
            ServerProxyConfigFile.writePluginDefaults(listenPort, backend);
            logger.info("[zstdnet] generated default config: " + ServerProxyConfigFile.path());
            logger.info("[zstdnet] listen=0.0.0.0:" + listenPort + " -> backend=127.0.0.1:" + backend
                + " (auto_takeover=false). Point ZstdNet mod clients at port " + listenPort
                + "; vanilla players keep using " + backend + ".");
        } catch (IOException e) {
            logger.warning("[zstdnet] failed to write default config, falling back to runtime defaults: " + e);
        }
    }

    private static void tick() {
        try {
            if (RUNTIME.configChangedOnDisk()) {
                logger.info("[zstdnet] config changed on disk, reloading proxy.");
                RUNTIME.stop();
                startForCurrentPhase();
                logProxyState("reloaded");
            }
        } catch (RuntimeException e) {
            logger.warning("[zstdnet] config reload failed: " + e);
        }
    }

    /** 重启代理时保持当前生命周期阶段（启动中重载不能把服务器误标成「已启动」）。 */
    private static void startForCurrentPhase() {
        if (ServerHealth.phase() == ServerHealth.Phase.STARTING) {
            RUNTIME.startDuringBoot(backendPort);
        } else {
            RUNTIME.start(backendPort);
        }
    }

    private static void logProxyState(String action) {
        ServerProxyRuntime.HudSnapshot s = RUNTIME.hudSnapshot();
        if (RUNTIME.isRunning() && s != null) {
            logger.info("[zstdnet] proxy " + action + ": listen " + s.listenHost() + ":" + s.listenPort()
                + " -> backend 127.0.0.1:" + backendPort + " (ZstdNet powered by minekuai.com).");
            // 额外打印一段「两端口说明」横幅：明确告诉服主哪个是给普通玩家的正常端口、哪个是给装了
            // ZstdNet 客户端 mod 的玩家的压缩代理端口（双语，避免控制台中文乱码时也能读懂端口信息）。
            logPortBanner(s);
        } else {
            logger.warning("[zstdnet] proxy did not start. Check listen/target in " + ServerProxyConfigFile.path()
                + " (the listen port must differ from the Minecraft server-port and be free).");
        }
    }

    /**
     * 服务器启动（及配置热重载）后额外打印的端口说明横幅。
     * <p>「正常端口」= MC 后端 server-port，未装 mod 的原版玩家直连；
     * 「代理端口」= 本插件的 zstd 监听端口，装了 ZstdNet 客户端 mod 的玩家连这个即可获得压缩。
     * 两类玩家进入同一个后端、同一个世界，可正常一起游玩。
     */
    private static void logPortBanner(ServerProxyRuntime.HudSnapshot s) {
        logger.info("[zstdnet] ==================== ZstdNet ====================");
        logger.info("[zstdnet] 压缩代理已就绪 / compression proxy ready:");
        logger.info("[zstdnet]   正常端口 Normal port : " + backendPort
            + "   <- 未装 mod 的玩家直接连这个 (vanilla players, no mod)");
        logger.info("[zstdnet]   代理端口 Proxy  port : " + s.listenPort()
            + "   <- 装了 ZstdNet 客户端 mod 的玩家连这个 (mod clients; bind " + s.listenHost() + ")");
        logger.info("[zstdnet] 两类玩家进入同一个后端、同一个世界，可正常一起游玩。"
            + " (both kinds of players share the same world)");
        logger.info("[zstdnet] 提示: 要让 mod 玩家真正压缩省流量，后端需 online-mode=false"
            + " (插件端不做正版验证 / plugin cannot verify premium accounts)。");
        logger.info("[zstdnet] powered by minekuai.com");
        logger.info("[zstdnet] =================================================");
    }

    /**
     * 处理 {@code /zstdnet} 管理命令（由插件主类的 onCommand 转发）。
     */
    public static boolean handleCommand(CommandSender sender, String[] args) {
        if (!sender.hasPermission("zstdnet.admin")) {
            sender.sendMessage("§cYou don't have permission to manage ZstdNet.");
            return true;
        }

        String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> sendStatus(sender);
            case "reload" -> {
                RUNTIME.stop();
                startForCurrentPhase();
                sender.sendMessage(RUNTIME.isRunning()
                    ? "§a[ZstdNet] proxy reloaded."
                    : "§c[ZstdNet] reload failed; check the config and console log.");
            }
            case "start" -> {
                if (RUNTIME.isRunning()) {
                    sender.sendMessage("§e[ZstdNet] proxy already running.");
                } else {
                    startForCurrentPhase();
                    sender.sendMessage(RUNTIME.isRunning()
                        ? "§a[ZstdNet] proxy started."
                        : "§c[ZstdNet] start failed; check the config and console log.");
                }
            }
            case "stop" -> {
                RUNTIME.stop();
                sender.sendMessage("§a[ZstdNet] proxy stopped.");
            }
            default -> sender.sendMessage("§e[ZstdNet] usage: /zstdnet <status|reload|start|stop>");
        }
        return true;
    }

    private static void sendStatus(CommandSender sender) {
        if (!RUNTIME.isRunning()) {
            sender.sendMessage("§e[ZstdNet] proxy is NOT running. backend server-port=" + backendPort
                + ". Check " + ServerProxyConfigFile.path() + ".");
            return;
        }
        ServerProxyRuntime.HudSnapshot s = RUNTIME.hudSnapshot();
        if (s == null) {
            sender.sendMessage("§a[ZstdNet] proxy running (no traffic stats yet).");
            return;
        }
        sender.sendMessage("§a[ZstdNet] running §7| listen §f" + s.listenHost() + ":" + s.listenPort()
            + " §7-> backend §f127.0.0.1:" + backendPort);
        sender.sendMessage("§7connections=§f" + s.connections()
            + " §7ratio=§f" + String.format(Locale.ROOT, "%.1f%%", s.ratioPercent())
            + " §7down zstd/raw=§f" + s.zstdDownRate() + "/" + s.rawDownRate() + " B/s");
    }
}
