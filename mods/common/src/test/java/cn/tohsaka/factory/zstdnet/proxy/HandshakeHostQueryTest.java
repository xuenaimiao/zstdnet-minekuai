package cn.tohsaka.factory.zstdnet.proxy;

import cn.tohsaka.factory.zstdnet.core.protocol.VarIntCodec;
import cn.tohsaka.factory.zstdnet.core.protocol.VarIntRead;
import cn.tohsaka.factory.zstdnet.core.transform.TransformOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MC 26.4 的握手 host 可带查询属性（{@code host?_id=…}，服务端 allowed-connection-ids 据此放行）：
 * 本地代理把目标改写成真实服务器时必须原样保留，且放在 {@code \0} 后缀（FML / zstdnet 标记）之前。
 */
class HandshakeHostQueryTest {

    @BeforeEach
    void setUp() {
        // 不追加区块缓存标记，便于逐字比对改写后的 host。
        LocalZstdNet.configureClientCache(false, false, 0L);
        LocalZstdNet.configureClientTransform(TransformOptions.disabled());
    }

    @AfterEach
    void tearDown() {
        LocalZstdNet.configureClientCache(true, true, 0L);
    }

    @Test
    void extractsQueryBeforeNullSuffix() {
        assertEquals("", LocalZstdNet.extractHandshakeHostQuery("example.com"));
        assertEquals("", LocalZstdNet.extractHandshakeHostQuery("example.com\0FML3\0"));
        assertEquals("?_id=abc", LocalZstdNet.extractHandshakeHostQuery("127.0.0.1?_id=abc"));
        assertEquals("?_id=abc&x=1", LocalZstdNet.extractHandshakeHostQuery("127.0.0.1?_id=abc&x=1\0FML3\0"));
        // '?' 只出现在 \0 后缀里（不是查询属性）：不提取。
        assertEquals("", LocalZstdNet.extractHandshakeHostQuery("127.0.0.1\0weird?x"));
        assertEquals("", LocalZstdNet.extractHandshakeHostQuery(null));
    }

    @Test
    void rewriteKeepsQueryAndReplacesHost() {
        byte[] rewritten = LocalZstdNet.rewriteHandshakeDestination(handshake("127.0.0.1?_id=abc", 51234), "mc.example.com", 25565);
        assertEquals("mc.example.com?_id=abc", hostOf(rewritten));
        assertEquals(25565, portOf(rewritten));
    }

    @Test
    void rewriteWithoutQueryIsUnchangedBehaviour() {
        byte[] rewritten = LocalZstdNet.rewriteHandshakeDestination(handshake("127.0.0.1", 51234), "mc.example.com", 25565);
        assertEquals("mc.example.com", hostOf(rewritten));
    }

    private static byte[] handshake(String host, int port) {
        byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, VarIntCodec.encode(0x00));
        write(out, VarIntCodec.encode(775));
        write(out, VarIntCodec.encode(hostBytes.length));
        write(out, hostBytes);
        out.write((port >>> 8) & 0xFF);
        out.write(port & 0xFF);
        write(out, VarIntCodec.encode(2));
        return out.toByteArray();
    }

    private static String hostOf(byte[] payload) {
        VarIntRead id = VarIntCodec.read(payload, 0);
        VarIntRead protocol = VarIntCodec.read(payload, id.next());
        VarIntRead len = VarIntCodec.read(payload, protocol.next());
        return new String(payload, len.next(), len.value(), StandardCharsets.UTF_8);
    }

    private static int portOf(byte[] payload) {
        VarIntRead id = VarIntCodec.read(payload, 0);
        VarIntRead protocol = VarIntCodec.read(payload, id.next());
        VarIntRead len = VarIntCodec.read(payload, protocol.next());
        int at = len.next() + len.value();
        return ((payload[at] & 0xFF) << 8) | (payload[at + 1] & 0xFF);
    }

    private static void write(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }
}
