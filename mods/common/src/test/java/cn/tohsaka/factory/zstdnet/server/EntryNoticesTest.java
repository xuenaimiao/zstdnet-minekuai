package cn.tohsaka.factory.zstdnet.server;

import cn.tohsaka.factory.zstdnet.auth.JsonTestSupport;
import cn.tohsaka.factory.zstdnet.core.protocol.LoginDisconnect;
import cn.tohsaka.factory.zstdnet.core.protocol.TextComponentJson;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntCodec;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntRead;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 服务端「代为转告」的提示：必须是合法 JSON 文本组件，标题写真实原因、页脚带错误码。 */
class EntryNoticesTest {

    private static void assertValidComponent(String json, String mustContain) {
        Object parsed = JsonTestSupport.parse(json);
        assertTrue(parsed instanceof Map, json);
        assertTrue(json.contains(mustContain), json);
    }

    @Test
    void loginNoticesAreValidJsonWithCodes() {
        assertValidComponent(EntryNotices.starting(83_000L, 190_000L), "ZN-S01");
        assertValidComponent(EntryNotices.starting(5_000L, 0L), "服务器正在启动");
        assertValidComponent(EntryNotices.frozen(37_000L), "37");
        assertValidComponent(EntryNotices.frozen(37_000L), "ZN-S02");
        assertValidComponent(EntryNotices.stopping(), "ZN-S03");
        assertValidComponent(EntryNotices.backendDown("后端端口 127.0.0.1:25566 拒绝连接（Connection refused）"), "ZN-S04");
        assertValidComponent(EntryNotices.floodLockdown(), "ZN-F01");
        assertValidComponent(EntryNotices.rawClient(), "ZN-R01");
        assertValidComponent(EntryNotices.incompatible("ZstdIOException: \"bad\" frame\n"), "ZN-C02");
    }

    @Test
    void stateNoticesDoNotBlameZstdnet() {
        // 启动中 / 卡死 / 关服不是 ZstdNet 的故障：页脚必须写明「并非 ZstdNet 故障」。
        assertTrue(EntryNotices.starting(1000L, 0L).contains("并非 ZstdNet 故障"));
        assertTrue(EntryNotices.frozen(20_000L).contains("并非 ZstdNet 故障"));
        assertTrue(EntryNotices.stopping().contains("并非 ZstdNet 故障"));
    }

    @Test
    void statusJsonUsesIncompatibleProtocolAndValidDescription() {
        String json = EntryNotices.startingStatus(61_000L, 0L);
        Map<?, ?> root = (Map<?, ?>) JsonTestSupport.parse(json);
        Map<?, ?> version = (Map<?, ?>) root.get("version");
        assertEquals(-1L, ((Number) version.get("protocol")).longValue());
        assertTrue(root.get("description") instanceof Map);
        assertValidComponent(EntryNotices.frozenStatus(12_000L), "12");
        assertValidComponent(EntryNotices.stoppingStatus(), "Stopping");
    }

    @Test
    void loginDisconnectPacketCarriesJsonVerbatim() {
        String json = EntryNotices.stopping();
        byte[] packet = LoginDisconnect.buildPacketFromJson(json);
        VarIntRead length = VarIntCodec.read(packet, 0, packet.length);
        assertEquals(packet.length - length.next(), length.value());
        VarIntRead id = VarIntCodec.read(packet, length.next(), packet.length);
        assertEquals(0, id.value());
        VarIntRead strLen = VarIntCodec.read(packet, id.next(), packet.length);
        assertEquals(json, new String(packet, strLen.next(), strLen.value(), StandardCharsets.UTF_8));
    }

    @Test
    void messageBuilderSeparatesSectionsAndEscapes() {
        String json = new TextComponentJson.MessageBuilder()
            .title("A \"quoted\" title")
            .body("body\\path")
            .gap()
            .footer("foot")
            .build();
        assertTrue(JsonTestSupport.parse(json) instanceof Map);
        assertTrue(json.contains("\\\"quoted\\\""));
        assertTrue(json.contains("\"bold\":true"));
        String translated = TextComponentJson.translate("zstdnet.disconnect.footer", null, TextComponentJson.DARK_GRAY, false, "N02");
        assertTrue(JsonTestSupport.parse(translated) instanceof Map);
        assertFalse(translated.contains("fallback"));
    }

    @Test
    void loginStartNameParsesAllVersions() {
        byte[] name = "Steve".getBytes(StandardCharsets.UTF_8);
        byte[] legacy = new byte[2 + name.length];
        legacy[0] = 0;
        legacy[1] = (byte) name.length;
        System.arraycopy(name, 0, legacy, 2, name.length);
        assertEquals("Steve", ServerProxyRuntime.loginStartName(legacy));
        // 1.20.2+：名字后面还跟着 16 字节 UUID
        byte[] modern = new byte[legacy.length + 16];
        System.arraycopy(legacy, 0, modern, 0, legacy.length);
        assertEquals("Steve", ServerProxyRuntime.loginStartName(modern));
        assertNull(ServerProxyRuntime.loginStartName(new byte[]{1, 2}));
        assertNull(ServerProxyRuntime.loginStartName(null));
    }
}
