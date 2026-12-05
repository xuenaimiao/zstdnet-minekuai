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

import cn.tohsaka.factory.zstdnet.platform.Platforms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/**
 * 客户端「服务器记忆」：记下每个地址最近一次<b>成功</b>走通 ZSTD 的时间（config/zstdnet-known-servers.properties）。
 *
 * <p>用途：连接失败时如果这个地址前不久还在正常使用 ZstdNet，就能有把握地告诉玩家「这次大概率是服务器在启动 /
 * 重启 / 已关闭」，而不是让玩家怀疑「是不是没装 ZstdNet」。只存「地址 → 时间戳」，不存任何账号信息。</p>
 */
public final class KnownZstdServers {
    private static final Logger LOGGER = LoggerFactory.getLogger(KnownZstdServers.class);
    private static final String FILE = "zstdnet-known-servers.properties";
    /** 同一地址两次落盘的最小间隔（避免每次进服都写文件）。 */
    private static final long PERSIST_INTERVAL_MS = 60L * 60L * 1000L;
    /** 超过这么久的记录不再作为「近期正常」的证据。 */
    public static final long RECENT_WINDOW_MS = 30L * 24L * 60L * 60L * 1000L;

    private static Properties cache;

    private KnownZstdServers() {
    }

    static String key(String host, int port) {
        String h = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h + ":" + port;
    }

    /** 记录一次成功（ZSTD 下行已产出有效数据）。 */
    public static synchronized void recordSuccess(String host, int port) {
        try {
            Properties props = load();
            String k = key(host, port);
            long now = System.currentTimeMillis();
            long previous = parse(props.getProperty(k));
            if (now - previous < PERSIST_INTERVAL_MS) {
                return;
            }
            props.setProperty(k, Long.toString(now));
            Path path = file();
            Files.createDirectories(path.getParent());
            try (OutputStream out = Files.newOutputStream(path)) {
                props.store(out, "ZstdNet: last time each server address worked over ZSTD (auto-maintained; safe to delete)");
            }
        } catch (Throwable e) {
            LOGGER.debug("zstdnet: could not persist known server: {}", e.toString());
        }
    }

    /** 该地址最近一次成功的时间（毫秒）；从未成功 / 过期返回 0。 */
    public static synchronized long lastSuccessMillis(String host, int port) {
        try {
            long value = parse(load().getProperty(key(host, port)));
            return System.currentTimeMillis() - value <= RECENT_WINDOW_MS ? value : 0L;
        } catch (Throwable e) {
            return 0L;
        }
    }

    private static long parse(String raw) {
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static Path file() {
        return Platforms.get().configDir().resolve(FILE);
    }

    private static Properties load() {
        if (cache != null) {
            return cache;
        }
        Properties props = new Properties();
        try {
            Path path = file();
            if (Files.isRegularFile(path)) {
                try (InputStream in = Files.newInputStream(path)) {
                    props.load(in);
                }
            }
        } catch (Throwable ignored) {
        }
        cache = props;
        return props;
    }

    /** 「3 小时」「2 天」这样的相对时间参数（中英文由语言文件里的句式承载，这里只出数字 + 单位缩写）。 */
    public static String ago(long millis) {
        long minutes = Math.max(1L, millis / 60_000L);
        if (minutes < 60L) {
            return minutes + " min";
        }
        long hours = minutes / 60L;
        if (hours < 48L) {
            return hours + " h";
        }
        return (hours / 24L) + " d";
    }
}
