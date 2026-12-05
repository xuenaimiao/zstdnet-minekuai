package cn.tohsaka.factory.zstdnet.proxy;

import cn.tohsaka.factory.zstdnet.auth.JsonTestSupport;
import cn.tohsaka.factory.zstdnet.auth.PremiumGuardAck;
import cn.tohsaka.factory.zstdnet.proxy.LocalZstdNet.NoProduceReason;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 客户端提示与诊断：错误码映射、账号会话失败归类、断开界面行、身份保护按钮条件。 */
class ConnectionDiagnosticsTest {

    // authlib 的异常按「类名」识别（不依赖 authlib 版本），这里用同名类模拟。
    static final class InvalidCredentialsException extends Exception {
        InvalidCredentialsException(String message) {
            super(message);
        }
    }

    static final class AuthenticationUnavailableException extends Exception {
        AuthenticationUnavailableException(String message) {
            super(message);
        }
    }

    @Test
    void noticeCodesSplitSilenceFromImmediateClose() {
        assertEquals("N04", LocalZstdNet.noticeCodeFor(NoProduceReason.NO_RESPONSE, true));
        assertEquals("N02", LocalZstdNet.noticeCodeFor(NoProduceReason.NO_RESPONSE, false));
        assertEquals("N03", LocalZstdNet.noticeCodeFor(NoProduceReason.SERVER_DROPPED, false));
        assertEquals("C01", LocalZstdNet.noticeCodeFor(NoProduceReason.NO_BACKEND, false));
    }

    @Test
    void ambiguousFailuresNeverClaimMissingZstdnet() {
        // 「对方立即断开」「没有回应」都不能说成「不是 ZstdNet 服务器」——那句只留给确有非 zstd 字节的 C01。
        String closed = LocalZstdNet.messageForNoProduce(NoProduceReason.NO_RESPONSE, false, "mc.example.com:25565", "3 h", null);
        assertTrue(JsonTestSupport.parse(closed) instanceof Map);
        assertTrue(closed.contains("zstdnet.disconnect.closed.title"));
        assertTrue(closed.contains("zstdnet.disconnect.hint.known_server"));
        assertFalse(closed.contains("not_zstd"));
        String silent = LocalZstdNet.messageForNoProduce(NoProduceReason.NO_RESPONSE, true, "a:1", null, new SocketTimeoutException("Read timed out"));
        assertTrue(silent.contains("zstdnet.disconnect.no_response.title"));
        assertFalse(silent.contains("not_zstd"));
        String notZstd = LocalZstdNet.messageForNoProduce(NoProduceReason.NO_BACKEND, false, "a:1", "3 h", null);
        assertTrue(notZstd.contains("zstdnet.disconnect.not_zstd.title"));
        assertFalse(notZstd.contains("known_server"));
    }

    @Test
    void unreachableMessagesDistinguishCauses() {
        assertTrue(LocalZstdNet.unreachableMessage("a:1", new ConnectException("Connection refused"), null).contains("unreachable.refused"));
        assertTrue(LocalZstdNet.unreachableMessage("a:1", new SocketTimeoutException("connect timed out"), null).contains("unreachable.timeout"));
        assertTrue(LocalZstdNet.unreachableMessage("a:1", new UnknownHostException("a"), null).contains("unreachable.dns"));
        assertTrue(LocalZstdNet.unreachableMessage("a:1", new IOException("x"), null).contains("unreachable.other"));
    }

    @Test
    void classifiesAuthFailuresByExceptionName() {
        assertEquals(ConnectionDiagnostics.AuthKind.INVALID_SESSION,
            ConnectionDiagnostics.classifyAuth(new RuntimeException(new InvalidCredentialsException("Invalid token"))));
        assertEquals(ConnectionDiagnostics.AuthKind.UNAVAILABLE,
            ConnectionDiagnostics.classifyAuth(new AuthenticationUnavailableException("down")));
        assertEquals(ConnectionDiagnostics.AuthKind.OTHER, ConnectionDiagnostics.classifyAuth(new IllegalStateException("x")));
        assertEquals("InvalidCredentialsException: Invalid token",
            ConnectionDiagnostics.describe(new RuntimeException(new InvalidCredentialsException("Invalid token"))));
    }

    @Test
    void downstreamOutcomeAttribution() {
        assertEquals(ConnectionDiagnostics.Outcome.SERVER_CLOSED, ConnectionDiagnostics.classifyDownstreamEnd(null));
        assertEquals(ConnectionDiagnostics.Outcome.SERVER_CLOSED, ConnectionDiagnostics.classifyDownstreamEnd(new EOFException()));
        assertEquals(ConnectionDiagnostics.Outcome.RESET, ConnectionDiagnostics.classifyDownstreamEnd(new SocketException("Connection reset")));
    }

    @Test
    void screenLinesFollowOutcomeAndFirstWins() {
        ConnectionDiagnostics.Session s = ConnectionDiagnostics.begin("mc.example.com:25565", "1.2.3.4:25565", "ZSTD");
        s.markEstablished();
        s.end(ConnectionDiagnostics.Outcome.SERVER_CLOSED, null);
        s.end(ConnectionDiagnostics.Outcome.RESET, new SocketException("Socket closed"));
        List<ConnectionDiagnostics.Line> lines = ConnectionDiagnostics.screenLines();
        assertEquals("zstdnet.diag.server_closed", lines.get(0).key());
        assertEquals("zstdnet.diag.route", lines.get(lines.size() - 1).key());
        assertTrue(lines.get(lines.size() - 1).secondary());
        assertTrue(ConnectionDiagnostics.clipboardReport().contains("SERVER_CLOSED"));
        assertNull(ConnectionDiagnostics.offlineIdentityRetryAddress());

        s.markGuardRejected();
        assertEquals("mc.example.com:25565", ConnectionDiagnostics.offlineIdentityRetryAddress());
    }

    @Test
    void guardCodeScannerFindsCodeAcrossBuffers() {
        LocalZstdNet.GuardCodeScanner scanner = new LocalZstdNet.GuardCodeScanner();
        byte[] a = "....[内置正版验证 · ZN-".getBytes(StandardCharsets.UTF_8);
        byte[] b = "A04]\"}".getBytes(StandardCharsets.UTF_8);
        assertFalse(scanner.scan(a, a.length));
        assertTrue(scanner.scan(b, b.length));
        LocalZstdNet.GuardCodeScanner other = new LocalZstdNet.GuardCodeScanner();
        byte[] c = "ZN-A03 only".getBytes(StandardCharsets.UTF_8);
        assertFalse(other.scan(c, c.length));
    }

    @Test
    void guardAckRoundTrip() {
        PremiumGuardAck.armClient("MC.Example.com:25565");
        assertFalse(PremiumGuardAck.takeClientArm("other:25565"));
        assertTrue(PremiumGuardAck.takeClientArm("mc.example.com:25565"));
        assertFalse(PremiumGuardAck.takeClientArm("mc.example.com:25565"));

        String host = "mc.example.com\0FML3\0" + "zstdnet-ccache=3" + PremiumGuardAck.handshakeSuffix();
        assertTrue(PremiumGuardAck.hasMarker(host));
        assertEquals("mc.example.com\0FML3\0zstdnet-ccache=3", PremiumGuardAck.strip(host));

        PremiumGuardAck.grant("Steve");
        assertTrue(PremiumGuardAck.consume("steve"));
        assertFalse(PremiumGuardAck.consume("steve"));
    }
}
