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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 构造「登录态断开（Login Disconnect）」数据包（单一真源）。
 *
 * <p>登录态客户端发包 id 恒为 {@code 0x00}，载荷为一个 JSON 文本组件（长度前缀的 UTF-8 字符串）。
 * 此格式在本仓覆盖的所有 MC 版本（1.16.5 ~ 26.x）登录阶段一致，且发生在压缩 / 加密协商之前，
 * 因此可以明文直接写给尚处登录态的客户端，由原版断开界面渲染我方给出的原因。
 *
 * <p>服务端（{@code ServerProxyRuntime}，拒绝裸登录 / 启动中 / 卡死 / 关服）与客户端本地代理
 * （{@code LocalZstdNet}，连不上 / 对端立即断开 / 无响应时）共用这一份编码逻辑。文本组件 JSON 由
 * {@link TextComponentJson} 构建。
 */
public final class LoginDisconnect {
    private LoginDisconnect() {
    }

    /**
     * 把纯文本 {@code message} 包成完整的登录态断开数据包字节（含包长前缀），可直接写入 socket。
     */
    public static byte[] buildPacket(String message) {
        return buildPacketFromJson(TextComponentJson.plain(message));
    }

    /** 把一个现成的 JSON 文本组件包成登录态断开数据包字节（含包长前缀）。 */
    public static byte[] buildPacketFromJson(String componentJson) {
        return PacketIo.framePacket(stringPacketPayload(0, componentJson));
    }

    /** 「VarInt 包 id + 长度前缀 UTF-8 字符串」的包体（登录断开 / status 响应都是这个形状）。 */
    public static byte[] stringPacketPayload(int packetId, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return ByteArrayOps.concat(VarIntCodec.encode(packetId), VarIntCodec.encode(bytes.length), bytes);
    }

    /**
     * 向尚处登录态的客户端写出一个断开包并 flush；失败只吞掉（连接随后会被关闭）。
     *
     * @return 是否成功写出
     */
    public static boolean trySend(OutputStream out, String message) {
        if (message == null || message.trim().isEmpty()) {
            return false;
        }
        return trySendJson(out, TextComponentJson.plain(message));
    }

    /** 同 {@link #trySend}，但载荷是现成的 JSON 文本组件（可带颜色 / 翻译键）。 */
    public static boolean trySendJson(OutputStream out, String componentJson) {
        if (out == null || componentJson == null || componentJson.isEmpty()) {
            return false;
        }
        try {
            out.write(buildPacketFromJson(componentJson));
            out.flush();
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }
}
