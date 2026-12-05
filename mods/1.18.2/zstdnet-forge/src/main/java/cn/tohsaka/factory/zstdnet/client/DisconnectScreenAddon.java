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

import cn.tohsaka.factory.zstdnet.auth.PremiumGuardAck;
import cn.tohsaka.factory.zstdnet.coremod.ConnectScreenHooks;
import cn.tohsaka.factory.zstdnet.proxy.ConnectionDiagnostics;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiComponent;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TranslatableComponent;
import net.minecraft.util.FormattedCharSequence;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 原版断开界面（DisconnectedScreen）的 ZstdNet 附加信息：
 * <ul>
 *     <li>底部一两行灰字诊断：断开是谁发起的（服务器踢出 → 明确「与 ZstdNet 无关」）、连接被重置 / 压缩流损坏的真实异常、
 *         启动器账号会话校验失败的真实原因（见 {@link ConnectionDiagnostics#screenLines()}）；</li>
 *     <li>「复制诊断信息」按钮：把完整诊断复制到剪贴板，方便发给服主 / 客服；</li>
 *     <li>被「正版身份保护」拒绝（ZN-A04）时额外显示「改用离线身份进入（全新档案）」：点了就带确认标记重连，
 *         服务端（premium_uuid_guard_self_service=true 时）删除该名的正版记录、以全新离线档案放行，不用服主手动改文件。</li>
 * </ul>
 * 只在最近一次连接确实经过 ZstdNet 本地代理时出现；纯原版连接的断开界面不受影响。
 * <p>
 * Forge 版用事件总线的 {@link ScreenEvent.InitScreenEvent.Post} / {@link ScreenEvent.DrawScreenEvent.Post} 代替 Fabric 的 ScreenEvents
 * （1.18.2 的事件名，1.19 才改为 Init / Render）；1.18.2 还没有 GuiGraphics / Button.builder / Component.translatable，
 * 用 PoseStack + GuiComponent 绘制、按钮走构造器、文本用 TranslatableComponent。
 */
public final class DisconnectScreenAddon {
    private static final int LINE_HEIGHT = 10;
    private static final int BUTTON_HEIGHT = 20;
    private static final int MARGIN = 6;

    /** 初始化时确有诊断、已挂上按钮的断开界面（弱引用，界面丢弃后自动释放）；只给这些界面画诊断行。仅渲染线程访问。 */
    private static final Set<Screen> HOOKED = Collections.newSetFromMap(new WeakHashMap<>());

    private DisconnectScreenAddon() {
    }

    public static void init() {
        MinecraftForge.EVENT_BUS.addListener(DisconnectScreenAddon::onScreenInit);
        MinecraftForge.EVENT_BUS.addListener(DisconnectScreenAddon::onScreenRender);
    }

    private static void onScreenInit(ScreenEvent.InitScreenEvent.Post event) {
        Screen screen = event.getScreen();
        if (!(screen instanceof DisconnectedScreen)) {
            return;
        }
        if (ConnectionDiagnostics.screenLines().isEmpty()) {
            return;
        }
        addButtons(event, screen.width, screen.height);
        HOOKED.add(screen);
    }

    private static void onScreenRender(ScreenEvent.DrawScreenEvent.Post event) {
        Screen screen = event.getScreen();
        if (!(screen instanceof DisconnectedScreen) || !HOOKED.contains(screen)) {
            return;
        }
        // 每帧都画：诊断行可能在界面打开期间变化（例如会话收尾稍晚于断开界面出现）。
        renderLines(event.getPoseStack(), screen.width, screen.height);
    }

    private static void addButtons(ScreenEvent.InitScreenEvent.Post event, int width, int height) {
        int y = height - BUTTON_HEIGHT - MARGIN;
        Button copy = new Button(MARGIN, y, 110, BUTTON_HEIGHT, new TranslatableComponent("zstdnet.diag.copy"), button -> {
            Minecraft.getInstance().keyboardHandler.setClipboard(ConnectionDiagnostics.clipboardReport());
            button.setMessage(new TranslatableComponent("zstdnet.diag.copied"));
        });
        event.addListener(copy);

        String retryAddress = ConnectionDiagnostics.offlineIdentityRetryAddress();
        ServerAddress target = ConnectScreenHooks.lastTarget();
        if (retryAddress != null && target != null) {
            int w = 200;
            Button offline = new Button(width - w - MARGIN, y, w, BUTTON_HEIGHT, new TranslatableComponent("zstdnet.diag.offline_identity"), button -> {
                PremiumGuardAck.armClient(retryAddress);
                ServerData data = ConnectScreenHooks.lastServerData();
                if (data == null) {
                    data = new ServerData(target.getHost(), target.getHost() + ":" + target.getPort(), false);
                }
                // 走正常的 startConnecting：方法体开头的 ConnectScreenHooks 钩子照常把它改投到本地代理。
                Screen parent = new JoinMultiplayerScreen(new TitleScreen());
                ConnectScreen.startConnecting(parent, Minecraft.getInstance(), target, data);
            });
            event.addListener(offline);
        }
    }

    private static void renderLines(PoseStack poseStack, int width, int height) {
        List<ConnectionDiagnostics.Line> lines = ConnectionDiagnostics.screenLines();
        if (lines.isEmpty()) {
            return;
        }
        Font font = Minecraft.getInstance().font;
        int maxWidth = Math.max(100, width - 2 * MARGIN - 8);
        List<FormattedCharSequence> wrapped = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();
        for (ConnectionDiagnostics.Line line : lines) {
            Component text = new TranslatableComponent(line.key(), line.args());
            int color = line.secondary() ? 0xFF707070 : 0xFFA0A0A0;
            for (FormattedCharSequence seq : font.split(text, maxWidth)) {
                wrapped.add(seq);
                colors.add(color);
            }
        }
        int y = height - BUTTON_HEIGHT - MARGIN - 4 - wrapped.size() * LINE_HEIGHT;
        for (int i = 0; i < wrapped.size(); i++) {
            GuiComponent.drawCenteredString(poseStack, font, wrapped.get(i), width / 2, y + i * LINE_HEIGHT, colors.get(i));
        }
    }
}
