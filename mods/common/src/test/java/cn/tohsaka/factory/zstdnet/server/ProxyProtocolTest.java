package cn.tohsaka.factory.zstdnet.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** issue #2：PROXY v1/v2 解析 + off/optional/required 采信策略 + CIDR 白名单。 */
class ProxyProtocolTest {

    private static final IpAllowList LOOPBACK = IpAllowList.parse("127.0.0.1,::1");

    private static PushbackInputStream stream(byte[] data) {
        return new PushbackInputStream(new ByteArrayInputStream(data), 4096);
    }

    private static byte[] v2Tcp4(int a, int b, int c, int d, int srcPort) {
        byte[] out = new byte[16 + 12];
        System.arraycopy(ProxyProtocol.V2_SIGNATURE, 0, out, 0, 12);
        out[12] = 0x21; // v2, PROXY
        out[13] = 0x11; // AF_INET, STREAM
        out[14] = 0;
        out[15] = 12;
        out[16] = (byte) a;
        out[17] = (byte) b;
        out[18] = (byte) c;
        out[19] = (byte) d;
        out[20] = 127;
        out[21] = 0;
        out[22] = 0;
        out[23] = 1;
        out[24] = (byte) (srcPort >>> 8);
        out[25] = (byte) srcPort;
        out[26] = 0x63;
        out[27] = (byte) 0xDD;
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void readsV2Tcp4AndLeavesPayload() throws IOException {
        byte[] rest = new byte[]{0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 1, 2, 3};
        PushbackInputStream in = stream(concat(v2Tcp4(203, 0, 113, 7, 50000), rest));
        ProxyProtocol.Header header = ProxyProtocol.read(in);
        assertTrue(header.present());
        assertEquals(2, header.version());
        assertEquals("203.0.113.7", header.sourceIp());
        byte[] left = new byte[rest.length];
        assertEquals(rest.length, in.read(left));
        assertArrayEquals(rest, left);
    }

    @Test
    void readsV2LocalCommandAsPresentWithoutAddress() throws IOException {
        byte[] local = v2Tcp4(1, 2, 3, 4, 1);
        local[12] = 0x20; // v2, LOCAL
        ProxyProtocol.Header header = ProxyProtocol.read(stream(local));
        assertTrue(header.present());
        assertNull(header.sourceIp());
    }

    @Test
    void readsV1Tcp4AndUnknown() throws IOException {
        byte[] rest = "hello".getBytes(StandardCharsets.US_ASCII);
        PushbackInputStream in = stream(concat("PROXY TCP4 198.51.100.9 10.0.0.1 40000 25565\r\n".getBytes(StandardCharsets.US_ASCII), rest));
        ProxyProtocol.Header header = ProxyProtocol.read(in);
        assertTrue(header.present());
        assertEquals(1, header.version());
        assertEquals("198.51.100.9", header.sourceIp());
        byte[] left = new byte[rest.length];
        assertEquals(rest.length, in.read(left));
        assertArrayEquals(rest, left);

        ProxyProtocol.Header unknown = ProxyProtocol.read(stream("PROXY UNKNOWN\r\n".getBytes(StandardCharsets.US_ASCII)));
        assertTrue(unknown.present());
        assertNull(unknown.sourceIp());
    }

    @Test
    void directTrafficIsUntouched() throws IOException {
        byte[] zstd = new byte[]{0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x24, 0x10, 0, 0, 0, 0, 0, 0, 9, 9};
        PushbackInputStream in = stream(zstd);
        assertFalse(ProxyProtocol.read(in).present());
        byte[] left = new byte[zstd.length];
        assertEquals(zstd.length, in.read(left));
        assertArrayEquals(zstd, left);

        byte[] shortVanilla = new byte[]{0x05, 0x00, 0x01};
        PushbackInputStream in2 = stream(shortVanilla);
        assertFalse(ProxyProtocol.read(in2).present());
        byte[] left2 = new byte[3];
        assertEquals(3, in2.read(left2));
        assertArrayEquals(shortVanilla, left2);
    }

    @Test
    void parseV1RejectsGarbage() {
        assertNull(ProxyProtocol.parseV1Line("PROXY TCP4 not-an-ip 1.2.3.4 1 2"));
        assertNull(ProxyProtocol.parseV1Line("PROXY TCP4 1.2.3.4 1.2.3.4 99999 2"));
        assertNull(ProxyProtocol.parseV1Line("PROXY UDP4 1.2.3.4 1.2.3.4 1 2"));
    }

    @Test
    void optionalModeMixesProxiedAndDirect() {
        ProxyProtocol.Header frp = new ProxyProtocol.Header(true, 2, "203.0.113.7", 1);
        // 名单内 + 带头 → 真实 IP
        assertEquals("203.0.113.7", ProxyProtocol.decide(ProxyProtocol.Mode.OPTIONAL, LOOPBACK, "127.0.0.1", frp).sourceIp());
        // 不带头（Natter / 局域网直连）→ 直连地址，不拒绝
        assertEquals("198.51.100.2", ProxyProtocol.decide(ProxyProtocol.Mode.OPTIONAL, LOOPBACK, "198.51.100.2", ProxyProtocol.Header.ABSENT).sourceIp());
        // 名单外伪造头 → 不采信、也不拒绝
        ProxyProtocol.Decision spoof = ProxyProtocol.decide(ProxyProtocol.Mode.OPTIONAL, LOOPBACK, "198.51.100.2", frp);
        assertEquals("198.51.100.2", spoof.sourceIp());
        assertTrue(spoof.ignoredUntrustedHeader());
    }

    @Test
    void requiredModeMatchesLegacyTrueBehaviour() {
        ProxyProtocol.Header frp = new ProxyProtocol.Header(true, 2, "203.0.113.7", 1);
        assertEquals("203.0.113.7", ProxyProtocol.decide(ProxyProtocol.Mode.REQUIRED, LOOPBACK, "127.0.0.1", frp).sourceIp());
        assertNull(ProxyProtocol.decide(ProxyProtocol.Mode.REQUIRED, LOOPBACK, "127.0.0.1", ProxyProtocol.Header.ABSENT).sourceIp());
        assertNull(ProxyProtocol.decide(ProxyProtocol.Mode.REQUIRED, LOOPBACK, "198.51.100.2", frp).sourceIp());
    }

    @Test
    void offModeNeverTrustsHeader() {
        ProxyProtocol.Header frp = new ProxyProtocol.Header(true, 2, "203.0.113.7", 1);
        assertEquals("127.0.0.1", ProxyProtocol.decide(ProxyProtocol.Mode.OFF, LOOPBACK, "127.0.0.1", frp).sourceIp());
    }

    @Test
    void modeParsing() {
        assertEquals(ProxyProtocol.Mode.OPTIONAL, ProxyProtocol.Mode.parse(" Optional ", null));
        assertEquals(ProxyProtocol.Mode.REQUIRED, ProxyProtocol.Mode.parse("true", null));
        assertEquals(ProxyProtocol.Mode.OFF, ProxyProtocol.Mode.parse("off", null));
        assertNull(ProxyProtocol.Mode.parse("maybe", null));
    }

    @Test
    void allowListSupportsCidrAndIpv6() {
        IpAllowList list = IpAllowList.parse("127.0.0.1, 192.168.1.0/24, 10.0.0.0/8, ::1, 2001:db8::/32, bogus, 300.1.1.1");
        assertTrue(list.contains("127.0.0.1"));
        assertTrue(list.contains("192.168.1.77"));
        assertFalse(list.contains("192.168.2.1"));
        assertTrue(list.contains("10.255.0.3"));
        assertTrue(list.contains("::1"));
        assertTrue(list.contains("0:0:0:0:0:0:0:1"));
        assertTrue(list.contains("2001:db8:1::5"));
        assertFalse(list.contains("2001:db9::1"));
        // IPv4 映射的 IPv6（双栈 socket）也能命中 IPv4 规则
        assertTrue(list.contains("::ffff:192.168.1.5"));
        assertFalse(list.contains("example.com"));
        assertEquals(2, list.invalidEntries().size());
        assertTrue(IpAllowList.parse("").isEmpty());
    }
}
