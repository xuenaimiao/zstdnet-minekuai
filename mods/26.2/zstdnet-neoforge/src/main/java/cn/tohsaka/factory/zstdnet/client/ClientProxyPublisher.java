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

package cn.tohsaka.factory.zstdnet.client;

import cn.tohsaka.factory.zstdnet.ClientConfig;
import cn.tohsaka.factory.zstdnet.coremod.ConnectScreenHooks;
import cn.tohsaka.factory.zstdnet.core.compress.ClientDictionaryStore;
import cn.tohsaka.factory.zstdnet.core.compress.CompressionOptions;
import cn.tohsaka.factory.zstdnet.platform.Platforms;
import cn.tohsaka.factory.zstdnet.Branding;
import cn.tohsaka.factory.zstdnet.proxy.ConnectTargets;
import cn.tohsaka.factory.zstdnet.proxy.LocalZstdNet;
import cn.tohsaka.factory.zstdnet.proxy.RawFallbackNotice;
import cn.tohsaka.factory.zstdnet.proxy.ZstdProbe;
import cn.tohsaka.factory.zstdnet.server.ServerProxyBootstrap;
import cn.tohsaka.factory.zstdnet.server.ServerProxyConfigFile;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DirectJoinServerScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.MultiplayerOptionsScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ResolvedServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerNameResolver;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.LanServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.util.HttpUtil;
import com.mojang.blaze3d.platform.InputConstants;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Client-side runtime that keeps vanilla server entries untouched and only swaps
 * the actual connect target to a temporary local zstd proxy when the player joins.
 */
public final class ClientProxyPublisher {
    private static final int MIN_PORT = 1024;
    private static final int MAX_PORT = 65535;
    private static final int DEFAULT_BACKEND_PORT = 25566;
    // ARGB，alpha 必须写满：1.21.6 起文字渲染不再自动补 alpha，0x00E0E0E0 这类旧写法会画成完全透明（端口框看着是空的）。
    private static final int PORT_TEXT_NORMAL = 0xFFE0E0E0;
    private static final int PORT_TEXT_INVALID = 0xFFFF5555;
    private static final int HUD_SERVER_BACKGROUND = 0x90241208;
    private static final int HUD_SERVER_TITLE = 0xFFFFE1A3;
    private static final int HUD_SERVER_TEXT = 0xFFFFD08A;
    private static final int HUD_CLIENT_BACKGROUND = 0x90081224;
    private static final int HUD_CLIENT_TITLE = 0xFFA8E6FF;
    private static final int HUD_CLIENT_TEXT = 0xFF8FD3FF;
    private static final long REMOTE_HUD_SNAPSHOT_TTL_MS = 3000L;
    private static final Logger LOGGER = LoggerFactory.getLogger(ClientProxyPublisher.class);
    private static final ClientProxyPublisher INSTANCE = new ClientProxyPublisher();
    private static final Component BACKEND_PORT_LABEL = Component.translatable("zstdnet.share_to_lan.backend_port");
    private static final Component ZSTD_PORT_LABEL = Component.translatable("zstdnet.share_to_lan.zstd_port");
    private static final Component ZSTD_PORT_HELP = Component.translatable("zstdnet.share_to_lan.port_help");
    private static final Component ZSTD_PORT_INVALID = Component.translatable("zstdnet.share_to_lan.port_invalid");
    private static final Component ZSTD_PORT_UNAVAILABLE = Component.translatable("zstdnet.share_to_lan.port_unavailable");

    private final Object stateLock = new Object();
    private final Map<JoinMultiplayerScreen, JoinScreenState> joinScreens = new WeakHashMap<>();
    private final Map<DirectJoinServerScreen, DirectJoinState> directJoinScreens = new WeakHashMap<>();
    private final Map<Screen, ShareToLanState> shareToLanScreens = new WeakHashMap<>();

    private LocalZstdNet.ProxyHandle activeProxy;
    private LocalZstdNet.ProxyHandle activeSession;
    private boolean hudVisible = false;
    private static final long HUD_FORMAT_INTERVAL_MS = 250L;
    private static final String[] SIZE_UNITS = {"KB", "MB", "GB", "TB"};
    private long lastHudFormatMs;
    private String[] cachedHostLines;
    private String[] cachedClientLines;
    private boolean singleplayerLanHintShown;
    private Object lastListEntry;
    private long lastListClickTime;
    private ServerProxyBootstrap.ServerHudSnapshot remoteServerHudSnapshot;
    private long remoteServerHudSnapshotMillis;
    private String pendingVoiceTransport;
    private List<Integer> pendingVoicePorts;

    private ClientProxyPublisher() {
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "zstdnet-client-shutdown"));
    }

    public static void init(ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.CLIENT, ClientConfig.SPEC);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onScreenInit);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onScreenClosing);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onKeyPressed);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onMousePressed);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onScreenOpening);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onClientLogin);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onClientLogout);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onRenderGui);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onScreenRenderPre);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onScreenRender);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onClientTick);
        NeoForge.EVENT_BUS.addListener(INSTANCE::onRegisterClientCommands);
        LOGGER.info("zstdnet client runtime initialized");
    }

    public static void acceptRemoteServerHudSnapshot(ServerProxyBootstrap.ServerHudSnapshot snapshot) {
        INSTANCE.updateRemoteServerHudSnapshot(snapshot);
    }

    /** 收到服务端下发的语音端口列表后，在本机本地代理上为这些端口开监听（见 VoicePortSync）。 */
    public static void acceptVoicePortList(String transport, List<Integer> ports) {
        INSTANCE.applyVoicePortList(transport, ports);
    }

    private void onScreenInit(ScreenEvent.Init.Post event) {
        Screen screen = event.getScreen();
        List<?> listeners = event.getListenersList();

        if (screen instanceof JoinMultiplayerScreen joinScreen) {
            JoinScreenState state = JoinScreenState.from(listeners);
            synchronized (stateLock) {
                joinScreens.put(joinScreen, state);
            }
            LOGGER.debug("zstdnet: hooked multiplayer screen");
            return;
        }

        if (screen instanceof DirectJoinServerScreen directJoinScreen) {
            DirectJoinState state = DirectJoinState.from(listeners);
            synchronized (stateLock) {
                directJoinScreens.put(directJoinScreen, state);
            }
            LOGGER.debug("zstdnet: hooked direct-join screen");
            return;
        }

        if (isShareToLanLikeScreen(screen)) {
            ShareToLanState state = attachShareToLanState(screen, event, listeners);
            if (state != null) {
                synchronized (stateLock) {
                    shareToLanScreens.put(screen, state);
                }
                LOGGER.debug("zstdnet: hooked share-to-lan screen {}", screen.getClass().getName());
            }
        }
    }

    private void onScreenClosing(ScreenEvent.Closing event) {
        Screen screen = event.getScreen();
        synchronized (stateLock) {
            if (screen instanceof JoinMultiplayerScreen joinScreen) {
                joinScreens.remove(joinScreen);
            } else if (screen instanceof DirectJoinServerScreen directJoinScreen) {
                directJoinScreens.remove(directJoinScreen);
            } else if (isShareToLanLikeScreen(screen)) {
                shareToLanScreens.remove(screen);
            }
        }
    }

    private void onScreenOpening(ScreenEvent.Opening event) {
        if (event.getNewScreen() instanceof ConnectScreen) {
            adoptInterceptedProxy();
        }
        if (event.getCurrentScreen() instanceof ConnectScreen && event.getNewScreen() != null) {
            releaseActiveProxyListener();
        }
    }

    private void onClientLogin(ClientPlayerNetworkEvent.LoggingIn event) {
        synchronized (stateLock) {
            adoptInterceptedProxyLocked();
            if (activeProxy != null) {
                activeSession = activeProxy;
            }
            if (activeSession != null && pendingVoicePorts != null) {
                activeSession.armVoicePorts(pendingVoiceTransport, pendingVoicePorts);
            }
        }
    }

    private void onClientLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        synchronized (stateLock) {
            closeActiveSessionLocked();
            remoteServerHudSnapshot = null;
            remoteServerHudSnapshotMillis = 0L;
            pendingVoiceTransport = null;
            pendingVoicePorts = null;
        }
    }

    private void applyVoicePortList(String transport, List<Integer> ports) {
        synchronized (stateLock) {
            pendingVoiceTransport = transport;
            pendingVoicePorts = ports;
            LocalZstdNet.ProxyHandle session = activeSession != null ? activeSession : activeProxy;
            if (session != null) {
                session.armVoicePorts(transport, ports);
            }
        }
    }

    private void onClientTick(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        maybeShowRawFallbackNotice(minecraft);
        boolean inSingleplayerWorld = minecraft.player != null && minecraft.getSingleplayerServer() != null;
        if (!inSingleplayerWorld) {
            singleplayerLanHintShown = false;
            return;
        }
        if (singleplayerLanHintShown) {
            return;
        }

        sendClientMessage(Component.translatable("zstdnet.singleplayer.lan_hint"));
        sendClientMessage(Component.translatable("zstdnet.singleplayer.lan_command_hint"));
        singleplayerLanHintShown = true;
    }

    /** raw_fallback 直连进服后，把「服务器没有 ZstdNet、本次未压缩」的提示打进聊天栏（每次连接只打一次）。 */
    private void maybeShowRawFallbackNotice(Minecraft minecraft) {
        if (minecraft.player == null || minecraft.getCurrentServer() == null) {
            return;
        }
        RawFallbackNotice.Notice notice = RawFallbackNotice.take();
        if (notice == null) {
            return;
        }
        sendClientMessage(Component.translatable(
            notice.knownRelay() ? "zstdnet.fallback.relay_notice" : "zstdnet.fallback.notice",
            notice.address()
        ));
        sendClientMessage(Component.translatable("zstdnet.fallback.hint"));
    }

    private void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        // 26.2 移除 Options.hideGui；F1 隐藏 HUD 的状态搬到 Gui.hud（net.minecraft.client.gui.Hud）的 isHidden()。
        if (minecraft.player == null || minecraft.gui.hud.isHidden()) {
            return;
        }
        boolean remoteServer = minecraft.getCurrentServer() != null;
        if (!remoteServer) {
            synchronized (stateLock) {
                closeActiveSessionLocked();
                closeActiveProxyLocked();
            }
        }

        LocalZstdNet.ProxyHandle session;
        synchronized (stateLock) {
            if (!hudVisible) {
                return;
            }
            session = remoteServer ? activeSession : null;
        }
        // HUD 隐藏时已在上方提前返回；放到此处再取主机快照，连服且 HUD 关闭时省去每帧的快照与同步开销。
        ServerProxyBootstrap.ServerHudSnapshot hostSnapshot = visibleHostSnapshot();
        if (session == null && hostSnapshot == null) {
            return;
        }
        // 统计每 ~500ms 才更新一次：HUD 文案按 HUD_FORMAT_INTERVAL_MS 节流重建，避免每帧 I18n.get + String.format + 数组分配。
        long hudNow = System.currentTimeMillis();
        boolean hudRefresh = (hudNow - lastHudFormatMs) >= HUD_FORMAT_INTERVAL_MS;
        if (hudRefresh) {
            lastHudFormatMs = hudNow;
        }
        GuiGraphicsExtractor gui = event.getGuiGraphics();
        int y = 8;

        y = renderHudPanel(gui, minecraft, y, Branding.HUD_LINES, 0x90123A12, 0xFFFFE066, 0xFFC8F0A0);

        if (hostSnapshot != null) {
            if (hudRefresh || cachedHostLines == null) {
                String hostMode = translateServerHudMode(hostSnapshot.mode());
                cachedHostLines = new String[]{
                    I18n.get("zstdnet.hud.host.title", hostMode, hostSnapshot.listenHost(), hostSnapshot.listenPort()),
                    I18n.get("zstdnet.hud.server.zstd_rate", formatRate(hostSnapshot.zstdDownRate()), formatRate(hostSnapshot.zstdUpRate())),
                    I18n.get("zstdnet.hud.server.raw_rate", formatRate(hostSnapshot.rawDownRate()), formatRate(hostSnapshot.rawUpRate())),
                    I18n.get("zstdnet.hud.server.zstd_total", formatSize(hostSnapshot.zstdBytes())),
                    I18n.get("zstdnet.hud.server.raw_total", formatSize(hostSnapshot.rawBytes())),
                    I18n.get("zstdnet.hud.server.ratio", formatPercent(hostSnapshot.ratioPercent())),
                    I18n.get("zstdnet.hud.connections", hostSnapshot.connections())
                };
            }
            y = renderHudPanel(gui, minecraft, y, cachedHostLines, HUD_SERVER_BACKGROUND, HUD_SERVER_TITLE, HUD_SERVER_TEXT);
        } else {
            cachedHostLines = null;
        }

        if (session != null) {
            if (hudRefresh || cachedClientLines == null) {
                LocalZstdNet.StatsSnapshot stats = session.statsSnapshot();
                String clientMode = translateClientHudMode(stats.mode());
                java.util.List<String> clientLines = new java.util.ArrayList<>(5);
                clientLines.add(I18n.get("zstdnet.hud.client.title", clientMode, stats.remoteHost(), stats.remotePort()));
                clientLines.add(I18n.get("zstdnet.hud.client.wire", formatRate(stats.wireUpRate()), formatRate(stats.wireDownRate())));
                clientLines.add(I18n.get("zstdnet.hud.client.raw", formatRate(stats.rawUpRate()), formatRate(stats.rawDownRate())));
                clientLines.add(I18n.get(
                    "zstdnet.hud.total_ratio",
                    formatSize(stats.wireUpBytes() + stats.wireDownBytes()),
                    formatSize(stats.rawUpBytes() + stats.rawDownBytes()),
                    formatPercent(stats.ratioPercent())
                ));
                if (stats.hasCacheActivity()) {
                    clientLines.add(I18n.get("zstdnet.hud.client.cache",
                        stats.cacheRefHits(), stats.cacheWarmHits(), stats.cachePatchHits(),
                        formatSize(stats.cacheSavedBytes())));
                }
                cachedClientLines = clientLines.toArray(new String[0]);
            }
            renderHudPanel(gui, minecraft, y, cachedClientLines, HUD_CLIENT_BACKGROUND, HUD_CLIENT_TITLE, HUD_CLIENT_TEXT);
        } else {
            cachedClientLines = null;
        }
    }

    private void onScreenRender(ScreenEvent.Render.Post event) {
        Screen shareToLanScreen = event.getScreen();
        if (!isShareToLanLikeScreen(shareToLanScreen)) {
            return;
        }

        ShareToLanState state = getShareToLanState(shareToLanScreen);
        if (state == null) {
            return;
        }

        syncShareToLanState(state);

        GuiGraphicsExtractor gui = event.getGuiGraphics();
        int labelX = state.zstdPortEdit.getX();
        int labelY = state.zstdPortEdit.getY() - 10;
        gui.text(Minecraft.getInstance().font, ZSTD_PORT_LABEL, labelX, labelY, 0xFFFFFFFF);
    }

    private void onScreenRenderPre(ScreenEvent.Render.Pre event) {
        Screen screen = event.getScreen();
        if (isShareToLanLikeScreen(screen)) {
            ensureShareToLanWidgetAttached(screen);
        }
    }

    private void ensureShareToLanWidgetAttached(Screen shareToLanScreen) {
        ShareToLanState state = getShareToLanState(shareToLanScreen);
        if (state != null) {
            ensureShareToLanWidgetAttached(shareToLanScreen, state);
        }
    }

    private void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
            Commands.literal("zstdhud")
                .executes(this::showHudStatus)
                .then(Commands.literal("on").executes(context -> setHudVisible(context, true)))
                .then(Commands.literal("off").executes(context -> setHudVisible(context, false)))
                .then(Commands.literal("toggle").executes(this::toggleHudVisible))
        );
        event.getDispatcher().register(buildPortCommand("zstdport"));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildPortCommand(String literal) {
        return Commands.literal(literal)
            .executes(this::showPortStatus)
            .then(Commands.literal("show").executes(this::showPortStatus))
            .then(
                Commands.literal("zstd")
                    .requires(source -> canEditPortConfig())
                    .then(
                        Commands.argument("port", IntegerArgumentType.integer(MIN_PORT, MAX_PORT))
                            .executes(this::setZstdPort)
                    )
            )
            .then(
                Commands.literal("game")
                    .requires(source -> canEditPortConfig())
                    .then(
                        Commands.argument("port", IntegerArgumentType.integer(MIN_PORT, MAX_PORT))
                            .executes(this::setGamePort)
                    )
            )
            .then(buildVoiceTargetBranch("voice"))
            .then(buildVoiceListenBranch("zstdvoice"));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildVoiceTargetBranch(String literal) {
        return Commands.literal(literal)
            .requires(source -> canEditPortConfig())
            .executes(this::showVoicePortStatus)
            .then(Commands.argument("port", IntegerArgumentType.integer(MIN_PORT, MAX_PORT))
                .executes(this::setVoicePort));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildVoiceListenBranch(String literal) {
        return Commands.literal(literal)
            .requires(source -> canEditPortConfig())
            .executes(this::showVoicePortStatus)
            .then(Commands.argument("port", IntegerArgumentType.integer(MIN_PORT, MAX_PORT))
                .executes(this::setVoiceListenPort));
    }

    private void onKeyPressed(ScreenEvent.KeyPressed.Pre event) {
        Screen screen = event.getScreen();

        if (screen instanceof JoinMultiplayerScreen joinScreen) {
            if (!event.getKeyEvent().isSelection()) {
                return;
            }
            if (connectSelected(joinScreen)) {
                event.setCanceled(true);
            }
            return;
        }

        if (screen instanceof DirectJoinServerScreen directJoinScreen) {
            if (event.getKeyCode() != 257 && event.getKeyCode() != 335) {
                return;
            }
            DirectJoinState state = getDirectJoinState(directJoinScreen);
            if (state == null || state.ipEdit == null || state.selectButton == null || !state.selectButton.active) {
                return;
            }
            if (screen.getFocused() != state.ipEdit) {
                return;
            }
            if (connectDirect(directJoinScreen, state)) {
                event.setCanceled(true);
            }
            return;
        }

        if (isShareToLanLikeScreen(screen)) {
            if (event.getKeyCode() != 257 && event.getKeyCode() != 335) {
                return;
            }
            ShareToLanState state = getShareToLanState(screen);
            if (state == null || !state.vanillaStartButton.active) {
                return;
            }
            if (prepareLanWorldPublish(state)) {
                state.vanillaStartButton.onPress(new KeyEvent(InputConstants.KEY_RETURN, 0, 0));
            }
            event.setCanceled(true);
        }
    }

    private void onMousePressed(ScreenEvent.MouseButtonPressed.Pre event) {
        if (event.getButton() != 0) {
            return;
        }

        Screen screen = event.getScreen();

        if (screen instanceof JoinMultiplayerScreen joinScreen) {
            JoinScreenState state = getJoinScreenState(joinScreen);
            if (state == null) {
                return;
            }

            if (state.selectButton != null && state.selectButton.active && state.selectButton.isMouseOver(event.getMouseX(), event.getMouseY())) {
                if (connectSelected(joinScreen)) {
                    event.setCanceled(true);
                }
                return;
            }

            if (state.serverList == null || !state.serverList.isMouseOver(event.getMouseX(), event.getMouseY())) {
                return;
            }

            ServerSelectionList.Entry entry = hoveredEntry(state.serverList, event.getMouseX(), event.getMouseY());
            if (entry == null) {
                return;
            }

            long now = System.currentTimeMillis();
            boolean isDoubleClick = entry == lastListEntry && (now - lastListClickTime) < 250L;
            double rowOffsetX = event.getMouseX() - state.serverList.getRowLeft();
            boolean isJoinIconClick = entry instanceof ServerSelectionList.OnlineServerEntry
                && rowOffsetX > 16.0D
                && rowOffsetX < 32.0D;
            lastListEntry = entry;
            lastListClickTime = now;

            if (!isDoubleClick && !isJoinIconClick) {
                return;
            }

            if (connectEntry(joinScreen, entry)) {
                event.setCanceled(true);
            }
            return;
        }

        if (screen instanceof DirectJoinServerScreen directJoinScreen) {
            DirectJoinState state = getDirectJoinState(directJoinScreen);
            if (state == null || state.selectButton == null || !state.selectButton.active) {
                return;
            }
            if (state.selectButton.isMouseOver(event.getMouseX(), event.getMouseY()) && connectDirect(directJoinScreen, state)) {
                event.setCanceled(true);
            }
            return;
        }

        if (isShareToLanLikeScreen(screen)) {
            ShareToLanState state = getShareToLanState(screen);
            if (state == null || !state.vanillaStartButton.active) {
                return;
            }
            if (state.vanillaStartButton.isMouseOver(event.getMouseX(), event.getMouseY()) && !prepareLanWorldPublish(state)) {
                event.setCanceled(true);
            }
        }
    }

    private boolean connectSelected(JoinMultiplayerScreen screen) {
        JoinScreenState state = getJoinScreenState(screen);
        if (state == null || state.serverList == null) {
            return false;
        }
        ServerSelectionList.Entry entry = state.serverList.getSelected();
        return connectEntry(screen, entry);
    }

    private boolean connectEntry(Screen parent, ServerSelectionList.Entry entry) {
        if (entry instanceof ServerSelectionList.OnlineServerEntry onlineEntry) {
            return connect(parent, onlineEntry.getServerData());
        }
        if (entry instanceof ServerSelectionList.NetworkServerEntry networkEntry) {
            LanServer lanServer = readLanServer(networkEntry);
            if (lanServer == null) {
                return false;
            }
            return connect(parent, new ServerData(lanServer.getMotd(), lanServer.getAddress(), ServerData.Type.LAN));
        }
        return false;
    }

    /**
     * 26.1 起 {@code NetworkServerEntry#getServerData()} 被移除，仅保留 protected 字段 {@code serverData}
     * （类型 {@link LanServer}）。NeoForge 没有 mixin，且本变体未配置 AccessTransformer，故用反射读取该字段。
     */
    private static LanServer readLanServer(ServerSelectionList.NetworkServerEntry entry) {
        Class<?> type = entry.getClass();
        while (type != null) {
            for (Field field : type.getDeclaredFields()) {
                if (LanServer.class.isAssignableFrom(field.getType())) {
                    try {
                        field.setAccessible(true);
                        Object value = field.get(entry);
                        if (value instanceof LanServer lanServer) {
                            return lanServer;
                        }
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        LOGGER.debug("zstdnet: failed to read LanServer field {}: {}", field.getName(), e.toString());
                    }
                }
            }
            type = type.getSuperclass();
        }
        LOGGER.warn("zstdnet: could not read NetworkServerEntry LanServer field via reflection.");
        return null;
    }

    private boolean connectDirect(DirectJoinServerScreen screen, DirectJoinState state) {
        if (state.ipEdit == null) {
            return false;
        }
        String raw = normalizeAddress(state.ipEdit.getValue());
        if (raw.isEmpty() || !ServerAddress.isValidAddress(raw)) {
            return false;
        }
        return connect(screen, resolveDirectJoinServer(raw));
    }

    private boolean connect(Screen parent, ServerData serverData) {
        String remoteAddr = normalizeAddress(serverData.ip);
        if (remoteAddr.isEmpty() || !ServerAddress.isValidAddress(remoteAddr)) {
            LOGGER.warn("zstdnet: invalid remote address {}", serverData.ip);
            return false;
        }

        RemoteTarget remote = resolveRemoteTarget(remoteAddr);
        if (remote == null) {
            LOGGER.warn("zstdnet: failed to resolve remote target {}", remoteAddr);
            return false;
        }

        // 新的连接决策开始：清掉上一次连接可能残留的回退提示，避免串到本次服务器。
        RawFallbackNotice.clear();

        // 局域网/本机/私网目标：默认直连，不起压缩代理；仅 compress_lan 显式开启时才压缩。
        if (remote.directLan() && !ClientConfig.compressLan()) {
            serverData.ip = remoteAddr;
            LOGGER.info("zstdnet: LAN/loopback target {} -> direct connection (compression off)", remoteAddr);
            ConnectScreenHooks.setBypass(true);
            ConnectScreen.startConnecting(parent, Minecraft.getInstance(), ServerAddress.parseString(remoteAddr), serverData, false, null);
            return true;
        }

        // 回退兼容（raw_fallback，默认开）：接管前先探测服务端是否真的会说 ZSTD。樱花frp 等联机映射
        // 把「原版局域网端口」映到公网时，目标端口后面并没有 ZstdNet 服务端，强制 ZSTD 只会把玩家挡在门外。
        // 探测确认对端不说 ZSTD（NO_ZSTD）→ 改用原版直连进入，进服后聊天栏提示；
        // 探测连不上（UNREACHABLE，服务器可能离线）→ 仍走 ZSTD 代理，保留既有的登录期友好报错。
        if (ClientConfig.rawFallback()
            && ZstdProbe.probe(remote.connectHost(), remote.connectPort()) == ZstdProbe.Result.NO_ZSTD) {
            boolean knownRelay = ConnectTargets.isKnownRelayHost(LocalZstdNet.HostPort.parse(remoteAddr).host())
                || ConnectTargets.isKnownRelayHost(remote.connectHost());
            serverData.ip = remoteAddr;
            LOGGER.info("zstdnet: {} does not speak ZSTD -> vanilla direct connection (knownRelay={})", remoteAddr, knownRelay);
            RawFallbackNotice.arm(remoteAddr, knownRelay);
            ConnectScreenHooks.setBypass(true);
            ConnectScreen.startConnecting(parent, Minecraft.getInstance(), ServerAddress.parseString(remoteAddr), serverData, false, null);
            return true;
        }

        LocalZstdNet.ProxyHandle proxy;

        try {
            synchronized (stateLock) {
                closeActiveProxyLocked();
                closeActiveSessionLocked();
                CompressionOptions compression = ClientDictionaryStore.resolveFor(
                    Platforms.get().configDir(), remoteAddr, ClientConfig.compression());
                LocalZstdNet.configureClientTransform(ClientConfig.transform());
                LocalZstdNet.configureClientCache(ClientConfig.cacheEnabled(), ClientConfig.cachePersist(), ClientConfig.cachePersistBytes());
                proxy = LocalZstdNet.start(
                    remote.connectHost(),
                    remote.connectPort(),
                    remote.connectHost(),
                    remote.connectPort(),
                    remote.presentedHost(),
                    remote.presentedPort(),
                    ClientConfig.getLevel(),
                    compression,
                    LocalZstdNet.Mode.ZSTD
                );
                activeProxy = proxy;
            }
        } catch (IOException e) {
            LOGGER.error("zstdnet: failed to start local proxy for {}", remoteAddr, e);
            return false;
        }

        serverData.ip = remoteAddr;
        String localAddr = "127.0.0.1:" + proxy.localPort();
        LOGGER.info("zstdnet: {} -> {} via local {}", safe(serverData.name), remoteAddr, localAddr);
        // 传真实服务器地址给 startConnecting，由方法体开头的 ConnectScreenHooks 钩子改投到本地代理：
        // 包在 startConnecting 外层的模组（AutoModpack 5 按它记录整合包来源）看到的就是固定的真实地址，
        // 而不是每次都变的 127.0.0.1:随机端口（否则 AMP 每次进服都弹「新服务器地址」并断开，永远进不去）。
        ConnectScreenHooks.redirectNext(ServerAddress.parseString(localAddr));
        ConnectScreen.startConnecting(parent, Minecraft.getInstance(), ServerAddress.parseString(remoteAddr), serverData, false, null);
        if (ConnectScreenHooks.takeUnusedRedirect() != null) {
            LOGGER.warn("zstdnet: connect-screen hook did not consume the local proxy redirect for {}; this join may bypass the proxy", remoteAddr);
        }
        return true;
    }

    private JoinScreenState getJoinScreenState(JoinMultiplayerScreen screen) {
        synchronized (stateLock) {
            return joinScreens.get(screen);
        }
    }

    private DirectJoinState getDirectJoinState(DirectJoinServerScreen screen) {
        synchronized (stateLock) {
            return directJoinScreens.get(screen);
        }
    }

    private ShareToLanState getShareToLanState(Screen screen) {
        synchronized (stateLock) {
            return shareToLanScreens.get(screen);
        }
    }

    private ServerSelectionList.Entry hoveredEntry(ServerSelectionList list, double mouseX, double mouseY) {
        for (ServerSelectionList.Entry entry : list.children()) {
            if (entry != null && entry.isMouseOver(mouseX, mouseY)) {
                return entry;
            }
        }
        return null;
    }

    private void closeActiveProxy() {
        synchronized (stateLock) {
            closeActiveProxyLocked();
        }
    }

    private void adoptInterceptedProxy() {
        synchronized (stateLock) {
            adoptInterceptedProxyLocked();
        }
    }

    private void adoptInterceptedProxyLocked() {
        LocalZstdNet.ProxyHandle intercepted = ConnectScreenHooks.takeProxy();
        if (intercepted == null) {
            return;
        }

        closeActiveProxyLocked();
        closeActiveSessionLocked();
        activeProxy = intercepted;
        LOGGER.info("zstdnet: adopted intercepted programmatic proxy on local {}", intercepted.localPort());
    }

    private void releaseActiveProxyListener() {
        synchronized (stateLock) {
            if (activeProxy == null) {
                return;
            }
            try {
                LOGGER.info(
                    "zstdnet: releasing local proxy TCP listener on 127.0.0.1:{} while keeping active session resources",
                    activeProxy.localPort()
                );
                activeProxy.closeListener();
            } catch (Exception ignored) {
            }
        }
    }

    private void closeActiveProxyLocked() {
        if (activeProxy == null) {
            return;
        }
        try {
            activeProxy.close();
        } catch (Exception ignored) {
        }
        activeProxy = null;
    }

    private void closeActiveSessionLocked() {
        if (activeSession == null) {
            return;
        }
        if (activeSession != activeProxy) {
            try {
                activeSession.close();
            } catch (Exception ignored) {
            }
        }
        activeSession = null;
    }

    private void shutdown() {
        synchronized (stateLock) {
            closeActiveProxyLocked();
            closeActiveSessionLocked();
        }
    }

    private int showHudStatus(CommandContext<CommandSourceStack> context) {
        boolean visible;
        synchronized (stateLock) {
            visible = hudVisible;
        }
        sendClientMessage(Component.translatable("zstdnet.command.hud.status", visible ? "ON" : "OFF"));
        return 1;
    }

    private int setHudVisible(CommandContext<CommandSourceStack> context, boolean visible) {
        synchronized (stateLock) {
            hudVisible = visible;
        }
        sendClientMessage(Component.translatable(visible ? "zstdnet.command.hud.enabled" : "zstdnet.command.hud.disabled"));
        return 1;
    }

    private int toggleHudVisible(CommandContext<CommandSourceStack> context) {
        boolean visible;
        synchronized (stateLock) {
            hudVisible = !hudVisible;
            visible = hudVisible;
        }
        sendClientMessage(Component.translatable(visible ? "zstdnet.command.hud.enabled" : "zstdnet.command.hud.disabled"));
        return 1;
    }

    private int showPortStatus(CommandContext<CommandSourceStack> context) {
        sendClientMessage(Component.translatable(
            "zstdnet.command.port.status",
            ServerProxyConfigFile.readListenPort(),
            ServerProxyConfigFile.readTargetPort()
        ));
        return 1;
    }

    private int showVoicePortStatus(CommandContext<CommandSourceStack> context) {
        sendClientMessage(Component.translatable(
            "zstdnet.command.port.voice_status",
            ServerProxyConfigFile.readVoiceListenPort(),
            ServerProxyConfigFile.readVoiceTargetPort()
        ));
        return 1;
    }

    private int setZstdPort(CommandContext<CommandSourceStack> context) {
        if (!canEditPortConfig()) {
            sendClientMessage(Component.translatable("zstdnet.command.port.no_permission"));
            return 0;
        }

        int port = IntegerArgumentType.getInteger(context, "port");
        int currentPort = ServerProxyConfigFile.readListenPort();
        if (port != currentPort && !HttpUtil.isPortAvailable(port)) {
            sendClientMessage(ZSTD_PORT_UNAVAILABLE);
            return 0;
        }
        try {
            ServerProxyConfigFile.writeListenPort(port);
        } catch (IOException e) {
            LOGGER.error("zstdnet: failed to update zstd listen port {}", port, e);
            sendClientMessage(Component.translatable("zstdnet.command.port.write_failed"));
            return 0;
        }
        sendClientMessage(Component.translatable(
            isLanPublished() ? "zstdnet.command.port.zstd_reloaded" : "zstdnet.command.port.zstd_set",
            port
        ));
        return 1;
    }

    private int setGamePort(CommandContext<CommandSourceStack> context) {
        if (!canEditPortConfig()) {
            sendClientMessage(Component.translatable("zstdnet.command.port.no_permission"));
            return 0;
        }

        int port = IntegerArgumentType.getInteger(context, "port");
        try {
            ServerProxyConfigFile.writeTargetPort(port);
        } catch (IOException e) {
            LOGGER.error("zstdnet: failed to update game target port {}", port, e);
            sendClientMessage(Component.translatable("zstdnet.command.port.write_failed"));
            return 0;
        }
        sendClientMessage(Component.translatable(
            isLanPublished() ? "zstdnet.command.port.game_set_reopen" : "zstdnet.command.port.game_set",
            port
        ));
        return 1;
    }

    private int setVoicePort(CommandContext<CommandSourceStack> context) {
        if (!canEditPortConfig()) {
            sendClientMessage(Component.translatable("zstdnet.command.voice.no_permission"));
            return 0;
        }

        int port = IntegerArgumentType.getInteger(context, "port");
        try {
            ServerProxyConfigFile.writeVoiceTargetPort(port);
        } catch (IOException e) {
            LOGGER.error("zstdnet: failed to update voice target port {}", port, e);
            sendClientMessage(Component.translatable("zstdnet.command.voice.write_failed"));
            return 0;
        }
        sendClientMessage(Component.translatable(
            "zstdnet.command.port.voice_target_set",
            ServerProxyConfigFile.readVoiceTargetPort()
        ));
        return 1;
    }

    private int setVoiceListenPort(CommandContext<CommandSourceStack> context) {
        if (!canEditPortConfig()) {
            sendClientMessage(Component.translatable("zstdnet.command.voice.no_permission"));
            return 0;
        }

        int port = IntegerArgumentType.getInteger(context, "port");
        try {
            ServerProxyConfigFile.writeVoiceListenPort(port);
        } catch (IOException e) {
            LOGGER.error("zstdnet: failed to update voice listen port {}", port, e);
            sendClientMessage(Component.translatable("zstdnet.command.voice.write_failed"));
            return 0;
        }
        sendClientMessage(Component.translatable(
            "zstdnet.command.port.voice_listen_set",
            ServerProxyConfigFile.readVoiceListenPort()
        ));
        return 1;
    }

    private boolean canEditPortConfig() {
        Minecraft minecraft = Minecraft.getInstance();
        return minecraft.player != null
            && minecraft.getSingleplayerServer() != null
            && minecraft.player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    private boolean isLanPublished() {
        Minecraft minecraft = Minecraft.getInstance();
        return minecraft.getSingleplayerServer() != null && minecraft.getSingleplayerServer().isPublished();
    }

    private ServerData resolveDirectJoinServer(String remoteAddr) {
        Minecraft minecraft = Minecraft.getInstance();
        ServerList serverList = new ServerList(minecraft);
        serverList.load();

        ServerData existing = serverList.get(remoteAddr);
        if (existing != null) {
            return existing;
        }

        ServerData created = new ServerData(I18n.get("selectServer.defaultName"), remoteAddr, ServerData.Type.OTHER);
        serverList.add(created, true);
        serverList.save();
        return created;
    }

    private RemoteTarget resolveRemoteTarget(String remoteAddr) {
        ServerAddress requested = ServerAddress.parseString(remoteAddr);
        if (requested == null || requested.getHost().isBlank()) {
            return null;
        }

        ResolvedServerAddress resolved = ServerNameResolver.DEFAULT.resolveAddress(requested).orElse(null);
        if (resolved == null) {
            return null;
        }

        String connectHost = resolved.asInetSocketAddress().getHostString();
        if (connectHost == null || connectHost.isBlank()) {
            connectHost = resolved.getHostName();
        }
        if (connectHost == null || connectHost.isBlank()) {
            connectHost = requested.getHost();
        }

        return new RemoteTarget(
            connectHost,
            resolved.getPort(),
            connectHost,
            resolved.getPort(),
            ConnectTargets.isDirectLanTarget(resolved.asInetSocketAddress())
        );
    }

    private static String normalizeAddress(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static boolean isSelectButton(Button button) {
        return button != null && Objects.equals(button.getMessage().getString(), I18n.get("selectServer.select"));
    }

    private static boolean isLanStartButton(Button button) {
        return button != null && Objects.equals(button.getMessage().getString(), I18n.get("lanServer.start"));
    }

    private static boolean isLanPortEdit(EditBox editBox) {
        return editBox != null && Objects.equals(editBox.getMessage().getString(), I18n.get("lanServer.port"));
    }

    private static boolean looksLikeVanillaLanPortEdit(EditBox editBox, Screen screen) {
        if (editBox == null) {
            return false;
        }
        return editBox.getWidth() == 150
            && editBox.getHeight() == 20
            && editBox.getY() == 160
            && Math.abs(editBox.getX() - (screen.width / 2 - 75)) <= 4;
    }

    private static EditBox findBackendPortEdit(List<?> listeners, Screen screen) {
        EditBox exact = null;
        EditBox fallback = null;

        for (Object listener : listeners) {
            if (!(listener instanceof EditBox editBox)) {
                continue;
            }
            if (isLanPortEdit(editBox)) {
                return editBox;
            }
            if (looksLikeVanillaLanPortEdit(editBox, screen)) {
                exact = editBox;
            }
            if (fallback == null || editBox.getY() < fallback.getY() || (editBox.getY() == fallback.getY() && editBox.getX() < fallback.getX())) {
                fallback = editBox;
            }
        }

        return exact != null ? exact : fallback;
    }

    private static int findLowestEditBoxBottom(List<?> listeners) {
        int bottom = Integer.MIN_VALUE;
        for (Object listener : listeners) {
            if (listener instanceof EditBox editBox) {
                bottom = Math.max(bottom, editBox.getY() + editBox.getHeight());
            }
        }
        return bottom;
    }

    private static Integer tryReadPort(EditBox editBox) {
        if (editBox == null) {
            return null;
        }
        String raw = editBox.getValue();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int port = Integer.parseInt(raw.trim());
            return port >= MIN_PORT && port <= MAX_PORT ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "unnamed" : value.trim();
    }

    private static boolean isShareToLanLikeScreen(Screen screen) {
        // 26.2 删除 ShareToLanScreen，「开放到局域网」界面并入 MultiplayerOptionsScreen（同一界面改名）。
        if (screen instanceof MultiplayerOptionsScreen) {
            return true;
        }
        String className = screen.getClass().getName().toLowerCase(Locale.ROOT);
        return className.contains("sharetolan") || className.contains("multiplayeroptions");
    }

    private static void sendClientMessage(Component message) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player != null) {
            minecraft.player.sendSystemMessage(message);
        } else {
            LOGGER.info(message.getString());
        }
    }

    private void updateRemoteServerHudSnapshot(ServerProxyBootstrap.ServerHudSnapshot snapshot) {
        synchronized (stateLock) {
            remoteServerHudSnapshot = snapshot;
            remoteServerHudSnapshotMillis = System.currentTimeMillis();
        }
    }

    private ServerProxyBootstrap.ServerHudSnapshot visibleHostSnapshot() {
        ServerProxyBootstrap.ServerHudSnapshot localSnapshot = ServerProxyBootstrap.currentHudSnapshot();
        if (localSnapshot != null) {
            return localSnapshot;
        }

        synchronized (stateLock) {
            if (remoteServerHudSnapshot == null) {
                return null;
            }
            if (System.currentTimeMillis() - remoteServerHudSnapshotMillis > REMOTE_HUD_SNAPSHOT_TTL_MS) {
                remoteServerHudSnapshot = null;
                remoteServerHudSnapshotMillis = 0L;
                return null;
            }
            return remoteServerHudSnapshot;
        }
    }

    private static String formatRate(long bytesPerSecond) {
        return formatSize(bytesPerSecond) + "/s";
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }

        String[] units = SIZE_UNITS;
        double value = bytes / 1024.0D;
        int unit = 0;
        while (value >= 1024.0D && unit < units.length - 1) {
            value /= 1024.0D;
            unit++;
        }
        return String.format("%.1f %s", value, units[unit]);
    }

    private static int renderHudPanel(
        GuiGraphicsExtractor gui,
        Minecraft minecraft,
        int startY,
        String[] lines,
        int backgroundColor,
        int titleColor,
        int textColor
    ) {
        int x = 8;
        int y = startY;
        int lineHeight = 10;
        int width = 0;
        for (String line : lines) {
            width = Math.max(width, minecraft.font.width(line));
        }
        width += 8;
        int height = lineHeight * lines.length + 6;

        gui.fill(x - 3, y - 3, x - 3 + width, y - 3 + height, backgroundColor);
        for (int i = 0; i < lines.length; i++) {
            int color = i == 0 ? titleColor : textColor;
            gui.text(minecraft.font, lines[i], x, y + lineHeight * i, color);
        }
        return y + height + 4;
    }

    private static String translateServerHudMode(String mode) {
        if (mode == null) {
            return "";
        }
        return switch (mode) {
            case "DEDICATED" -> I18n.get("zstdnet.hud.mode.dedicated");
            case "LAN" -> I18n.get("zstdnet.hud.mode.lan");
            default -> mode;
        };
    }

    private static String translateClientHudMode(LocalZstdNet.Mode mode) {
        if (mode == null) {
            return "";
        }
        return switch (mode) {
            case AUTO -> I18n.get("zstdnet.hud.mode.auto");
            case RAW -> I18n.get("zstdnet.hud.mode.raw");
            case ZSTD -> I18n.get("zstdnet.hud.mode.zstd");
        };
    }

    private static String formatPercent(double value) {
        return String.format("%.2f%%", value);
    }

    private ShareToLanState attachShareToLanState(Screen screen, ScreenEvent.Init.Post event, List<?> listeners) {
        ShareToLanState existing = getShareToLanState(screen);
        if (existing != null) {
            event.removeListener(existing.zstdPortEdit);
        }

        // 局域网默认直连：不注入 Zstd 端口框，「开放到局域网」保持纯原版界面。
        if (!ClientConfig.compressLan()) {
            return null;
        }

        EditBox backendPortEdit = findBackendPortEdit(listeners, screen);
        applyDefaultBackendPort(backendPortEdit);
        Button vanillaStartButton = null;
        for (Object listener : listeners) {
            if (listener instanceof Button button && isLanStartButton(button)) {
                vanillaStartButton = button;
            }
        }

        if (vanillaStartButton == null) {
            return null;
        }

        int preferredZstdPort = ServerProxyConfigFile.readListenPort();
        int defaultBackendPort = resolveBackendPortForLan(backendPortEdit, preferredZstdPort);
        int defaultZstdPort = findAvailableZstdPort(preferredZstdPort, defaultBackendPort);
        int zstdFieldWidth = 150;
        int zstdFieldHeight = 20;
        int zstdFieldX = screen.width / 2 - zstdFieldWidth / 2;
        int zstdFieldY = vanillaStartButton.getY() - 28;
        if (backendPortEdit != null) {
            zstdFieldWidth = backendPortEdit.getWidth();
            zstdFieldHeight = backendPortEdit.getHeight();
            zstdFieldX = Math.max(8, backendPortEdit.getX() - zstdFieldWidth - 8);
            zstdFieldY = backendPortEdit.getY();
        } else {
            int lowestEditBottom = findLowestEditBoxBottom(listeners);
            if (lowestEditBottom != Integer.MIN_VALUE) {
                zstdFieldY = Math.min(lowestEditBottom + 28, vanillaStartButton.getY() - 28);
            }
        }
        EditBox zstdPortEdit = new EditBox(
            screen.getMinecraft().font,
            zstdFieldX,
            zstdFieldY,
            zstdFieldWidth,
            zstdFieldHeight,
            ZSTD_PORT_LABEL
        );
        zstdPortEdit.setMaxLength(5);
        zstdPortEdit.setValue(String.valueOf(defaultZstdPort));
        zstdPortEdit.setHint(Component.translatable("zstdnet.share_to_lan.zstd_port_auto", defaultZstdPort).withStyle(ChatFormatting.DARK_GRAY));
        zstdPortEdit.setTooltip(Tooltip.create(ZSTD_PORT_HELP));
        zstdPortEdit.setFocused(false);

        ShareToLanState state = new ShareToLanState(backendPortEdit, vanillaStartButton, zstdPortEdit, defaultZstdPort);
        zstdPortEdit.setResponder(raw -> applyZstdPortResponse(state, raw));
        applyZstdPortResponse(state, zstdPortEdit.getValue());

        event.addListener(zstdPortEdit);
        return state;
    }

    private void applyDefaultBackendPort(EditBox backendPortEdit) {
        if (backendPortEdit == null) {
            return;
        }
        String current = backendPortEdit.getValue();
        if (current != null && !current.isBlank()) {
            return;
        }
        backendPortEdit.setHint(Component.translatable("zstdnet.share_to_lan.backend_port_auto").withStyle(ChatFormatting.DARK_GRAY));
    }

    private void applyZstdPortResponse(ShareToLanState state, String raw) {
        PortValidation validation = validateZstdPort(raw, state.defaultZstdPort, state.backendPortEdit);
        state.zstdPort = validation.port();
        state.zstdError = validation.error();
        state.zstdPortEdit.setTextColor(validation.error() == null ? PORT_TEXT_NORMAL : PORT_TEXT_INVALID);
        state.zstdPortEdit.setTooltip(Tooltip.create(validation.error() == null ? ZSTD_PORT_HELP : validation.error()));
        syncShareToLanState(state);
    }

    private void syncShareToLanState(ShareToLanState state) {
        state.zstdPortEdit.setTooltip(Tooltip.create(state.zstdError == null ? ZSTD_PORT_HELP : state.zstdError));
    }

    private static void ensureShareToLanWidgetAttached(Screen screen, ShareToLanState state) {
        if (!reattachWidgetToScreenLists(screen, state.zstdPortEdit)) {
            LOGGER.debug("zstdnet: failed to reattach share-to-lan zstd port field");
        }
    }

    private static boolean reattachWidgetToScreenLists(Screen screen, EditBox widget) {
        boolean attached = false;
        for (Class<?> type = Screen.class; type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!Collection.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(screen);
                    if (value instanceof List<?> list) {
                        attached |= addWidgetToRawList(list, widget);
                    }
                } catch (IllegalAccessException | RuntimeException e) {
                    LOGGER.debug("zstdnet: failed to inspect screen widget list for share-to-lan field", e);
                }
            }
        }
        return screen.children().contains(widget);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean addWidgetToRawList(List list, EditBox widget) {
        if (list.contains(widget)) {
            return false;
        }
        list.add(widget);
        return true;
    }

    private PortValidation validateZstdPort(String raw, int fallbackPort, EditBox backendPortEdit) {
        String text = raw == null ? "" : raw.trim();
        int port = fallbackPort;

        if (!text.isEmpty()) {
            try {
                port = Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return new PortValidation(fallbackPort, ZSTD_PORT_INVALID);
            }
        }

        if (port < MIN_PORT || port > MAX_PORT) {
            return new PortValidation(fallbackPort, ZSTD_PORT_INVALID);
        }
        if (!isZstdPortAvailable(port, resolveBackendPortForLan(backendPortEdit, port))) {
            return new PortValidation(port, ZSTD_PORT_UNAVAILABLE);
        }
        return new PortValidation(port, null);
    }

    private static int findAvailableZstdPort(int preferredPort, Integer reservedPort) {
        int startPort = clampPort(preferredPort);
        for (int port = startPort; port <= MAX_PORT; port++) {
            if (isZstdPortAvailable(port, reservedPort)) {
                return port;
            }
        }
        for (int port = MIN_PORT; port < startPort; port++) {
            if (isZstdPortAvailable(port, reservedPort)) {
                return port;
            }
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            int port = socket.getLocalPort();
            return isReservedZstdPort(port, reservedPort) ? startPort : port;
        } catch (IOException e) {
            return startPort;
        }
    }

    private static boolean isZstdPortAvailable(int port, Integer reservedPort) {
        return !isReservedZstdPort(port, reservedPort) && HttpUtil.isPortAvailable(port);
    }

    private static boolean isReservedZstdPort(int port, Integer reservedPort) {
        return Objects.equals(port, reservedPort);
    }

    private static int resolveBackendPortForLan(EditBox backendPortEdit, int zstdPort) {
        Integer backendPort = tryReadPort(backendPortEdit);
        if (backendPort != null) {
            return backendPort;
        }
        return findAvailableBackendPort(ServerProxyConfigFile.readTargetPort(), zstdPort);
    }

    private static int findAvailableBackendPort(int preferredPort, int reservedPort) {
        int startPort = clampPort(preferredPort);
        if (isBackendPortAvailable(startPort, reservedPort)) {
            return startPort;
        }
        int defaultPort = clampPort(DEFAULT_BACKEND_PORT);
        if (isBackendPortAvailable(defaultPort, reservedPort)) {
            return defaultPort;
        }
        for (int port = Math.max(MIN_PORT, startPort + 1); port <= MAX_PORT; port++) {
            if (isBackendPortAvailable(port, reservedPort)) {
                return port;
            }
        }
        for (int port = MIN_PORT; port < startPort; port++) {
            if (isBackendPortAvailable(port, reservedPort)) {
                return port;
            }
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            int port = socket.getLocalPort();
            return port == reservedPort ? startPort : port;
        } catch (IOException e) {
            return startPort;
        }
    }

    private static boolean isBackendPortAvailable(int port, int reservedPort) {
        return port != reservedPort && HttpUtil.isPortAvailable(port);
    }

    private static int clampPort(int port) {
        return Math.max(MIN_PORT, Math.min(MAX_PORT, port));
    }

    private boolean prepareLanWorldPublish(ShareToLanState state) {
        syncShareToLanState(state);
        applyZstdPortResponse(state, state.zstdPortEdit.getValue());
        if (state.zstdError != null) {
            return false;
        }
        int backendPort = resolveBackendPortForLan(state.backendPortEdit, state.zstdPort);
        if (state.backendPortEdit != null && (state.backendPortEdit.getValue() == null || state.backendPortEdit.getValue().isBlank())) {
            state.backendPortEdit.setValue(String.valueOf(backendPort));
        }
        try {
            ServerProxyConfigFile.writePorts(state.zstdPort, backendPort);
        } catch (IOException e) {
            LOGGER.error("zstdnet: failed to write LAN zstd port {}", state.zstdPort, e);
            sendClientMessage(Component.translatable("zstdnet.share_to_lan.write_failed"));
            return false;
        }
        return true;
    }

    private static final class JoinScreenState {
        private final ServerSelectionList serverList;
        private final Button selectButton;

        private JoinScreenState(ServerSelectionList serverList, Button selectButton) {
            this.serverList = serverList;
            this.selectButton = selectButton;
        }

        private static JoinScreenState from(List<?> listeners) {
            ServerSelectionList list = null;
            Button select = null;

            for (Object listener : listeners) {
                if (listener instanceof ServerSelectionList foundList) {
                    list = foundList;
                } else if (listener instanceof Button button && isSelectButton(button)) {
                    select = button;
                }
            }

            return new JoinScreenState(list, select);
        }
    }

    private static final class DirectJoinState {
        private final EditBox ipEdit;
        private final Button selectButton;

        private DirectJoinState(EditBox ipEdit, Button selectButton) {
            this.ipEdit = ipEdit;
            this.selectButton = selectButton;
        }

        private static DirectJoinState from(List<?> listeners) {
            EditBox ipEdit = null;
            Button select = null;

            for (Object listener : listeners) {
                if (listener instanceof EditBox editBox) {
                    ipEdit = editBox;
                } else if (listener instanceof Button button && isSelectButton(button)) {
                    select = button;
                }
            }

            return new DirectJoinState(ipEdit, select);
        }
    }

    private static final class ShareToLanState {
        private final EditBox backendPortEdit;
        private final Button vanillaStartButton;
        private final EditBox zstdPortEdit;
        private final int defaultZstdPort;
        private Component zstdError;
        private int zstdPort;

        private ShareToLanState(
            EditBox backendPortEdit,
            Button vanillaStartButton,
            EditBox zstdPortEdit,
            int defaultZstdPort
        ) {
            this.backendPortEdit = backendPortEdit;
            this.vanillaStartButton = vanillaStartButton;
            this.zstdPortEdit = zstdPortEdit;
            this.defaultZstdPort = defaultZstdPort;
            this.zstdPort = defaultZstdPort;
        }
    }

    private record PortValidation(int port, Component error) {
    }

    private record RemoteTarget(String connectHost, int connectPort, String presentedHost, int presentedPort, boolean directLan) {
    }
}
