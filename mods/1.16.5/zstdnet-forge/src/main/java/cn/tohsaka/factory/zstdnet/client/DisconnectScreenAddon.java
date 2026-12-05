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
import com.mojang.blaze3d.matrix.MatrixStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.screen.ConnectingScreen;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.MainMenuScreen;
import net.minecraft.client.gui.screen.MultiplayerScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.button.Button;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.util.IReorderingProcessor;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TranslationTextComponent;
import net.minecraftforge.client.event.GuiScreenEvent;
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
 * 1.16.5（MCP 映射）版用 {@link GuiScreenEvent.InitGuiEvent.Post} / {@link GuiScreenEvent.DrawScreenEvent.Post}
 * 代替 Fabric 的 ScreenEvents；连接走 {@code ConnectingScreen} 构造器（1.16.5 没有静态 startConnecting）。
 */
public final class DisconnectScreenAddon {
    private static final int LINE_HEIGHT = 10;
    private static final int BUTTON_HEIGHT = 20;
    private static final int MARGIN = 6;

    /** 初始化时确有诊断、已挂上按钮的断开界面（弱引用，界面丢弃后自动释放）；只给这些界面画诊断行。仅渲染线程访问。 */
    private static final Set<Screen> HOOKED = Collections.newSetFromMap(new WeakHashMap<Screen, Boolean>());

    private DisconnectScreenAddon() {
    }

    public static void init() {
        MinecraftForge.EVENT_BUS.addListener(DisconnectScreenAddon::onScreenInit);
        MinecraftForge.EVENT_BUS.addListener(DisconnectScreenAddon::onScreenRender);
    }

    private static void onScreenInit(GuiScreenEvent.InitGuiEvent.Post event) {
        Screen screen = event.getGui();
        if (!(screen instanceof DisconnectedScreen)) {
            return;
        }
        if (ConnectionDiagnostics.screenLines().isEmpty()) {
            return;
        }
        addButtons(event, screen.width, screen.height);
        HOOKED.add(screen);
    }

    private static void onScreenRender(GuiScreenEvent.DrawScreenEvent.Post event) {
        Screen screen = event.getGui();
        if (!(screen instanceof DisconnectedScreen) || !HOOKED.contains(screen)) {
            return;
        }
        // 每帧都画：诊断行可能在界面打开期间变化（例如会话收尾稍晚于断开界面出现）。
        renderLines(event.getMatrixStack(), screen.width, screen.height);
    }

    private static void addButtons(GuiScreenEvent.InitGuiEvent.Post event, int width, int height) {
        int y = height - BUTTON_HEIGHT - MARGIN;
        Button copy = new Button(MARGIN, y, 110, BUTTON_HEIGHT, new TranslationTextComponent("zstdnet.diag.copy"), button -> {
            Minecraft.getInstance().keyboardListener.setClipboardString(ConnectionDiagnostics.clipboardReport());
            button.setMessage(new TranslationTextComponent("zstdnet.diag.copied"));
        });
        event.addWidget(copy);

        final String retryAddress = ConnectionDiagnostics.offlineIdentityRetryAddress();
        final String targetHost = ConnectScreenHooks.lastTargetHost();
        final int targetPort = ConnectScreenHooks.lastTargetPort();
        if (retryAddress != null && targetHost != null) {
            int w = 200;
            Button offline = new Button(width - w - MARGIN, y, w, BUTTON_HEIGHT, new TranslationTextComponent("zstdnet.diag.offline_identity"), button -> {
                PremiumGuardAck.armClient(retryAddress);
                ServerData data = ConnectScreenHooks.lastServerData();
                if (data == null) {
                    data = new ServerData(targetHost, targetHost + ":" + targetPort, false);
                }
                // 与 ClientProxyPublisher 一致：先 setServerData（供 HUD / 当前服判定），再用 (parent,mc,ip,port) 构造器连真实地址。
                // 不设 bypass：ConnectingScreen.connect 开头的 ConnectScreenHooks 钩子照常把它改投到本地代理。
                Minecraft mc = Minecraft.getInstance();
                Screen parent = new MultiplayerScreen(new MainMenuScreen());
                mc.setServerData(data);
                mc.displayGuiScreen(new ConnectingScreen(parent, mc, targetHost, targetPort));
            });
            event.addWidget(offline);
        }
    }

    private static void renderLines(MatrixStack matrixStack, int width, int height) {
        List<ConnectionDiagnostics.Line> lines = ConnectionDiagnostics.screenLines();
        if (lines.isEmpty()) {
            return;
        }
        FontRenderer font = Minecraft.getInstance().fontRenderer;
        int maxWidth = Math.max(100, width - 2 * MARGIN - 8);
        List<IReorderingProcessor> wrapped = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();
        for (ConnectionDiagnostics.Line line : lines) {
            ITextComponent text = new TranslationTextComponent(line.key(), line.args());
            int color = line.secondary() ? 0xFF707070 : 0xFFA0A0A0;
            for (IReorderingProcessor seq : font.trimStringToWidth(text, maxWidth)) {
                wrapped.add(seq);
                colors.add(color);
            }
        }
        int y = height - BUTTON_HEIGHT - MARGIN - 4 - wrapped.size() * LINE_HEIGHT;
        for (int i = 0; i < wrapped.size(); i++) {
            IReorderingProcessor seq = wrapped.get(i);
            // 1.16.5 的 AbstractGui 没有 IReorderingProcessor 版 drawCenteredString，照原版实现手动居中。
            // func_243245_a 即官方名 Font.width(FormattedCharSequence)（此 MCP 快照未命名）。
            float x = (float) (width / 2 - font.func_243245_a(seq) / 2);
            font.drawTextWithShadow(matrixStack, seq, x, (float) (y + i * LINE_HEIGHT), colors.get(i));
        }
    }
}
