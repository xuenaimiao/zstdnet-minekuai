package cn.tohsaka.factory.zstdnet.mixin;

import cn.tohsaka.factory.zstdnet.coremod.ServerRealIpHooks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.Connection;
import net.minecraft.network.ServerConnectionDetails;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.server.network.ServerHandshakePacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerHandshakePacketListenerImpl.class)
public abstract class ServerHandshakePacketListenerImplMixin {
    @Shadow
    @Final
    private Connection connection;

    @Inject(method = "handleIntention", at = @At("HEAD"))
    private void zstdnet$applyForwardedAddress(ClientIntentionPacket packet, CallbackInfo ci) {
        ServerRealIpHooks.applyForwardedAddress(this.connection, packet);
    }

    /**
     * 26.4：交给原版解析连接 ID / 查询属性的握手包去掉 {@code \0zstdnet-…} 标记（见
     * {@link ServerRealIpHooks#stripZstdnetMarkers}）。用 WrapOperation 而非 Redirect，与同样包这处调用的模组可共存。
     */
    @WrapOperation(
        method = "handleIntention",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/network/ServerConnectionDetails;fromIntentPacket(Lnet/minecraft/network/protocol/handshake/ClientIntentionPacket;)Lnet/minecraft/network/ServerConnectionDetails;")
    )
    private ServerConnectionDetails zstdnet$parseWithoutMarkers(ClientIntentionPacket packet, Operation<ServerConnectionDetails> original) {
        String host = packet.hostName();
        String cleaned = ServerRealIpHooks.stripZstdnetMarkers(host);
        if (cleaned == null || cleaned.equals(host)) {
            return original.call(packet);
        }
        return original.call(new ClientIntentionPacket(packet.protocolVersion(), cleaned, packet.port(), packet.intention()));
    }
}
