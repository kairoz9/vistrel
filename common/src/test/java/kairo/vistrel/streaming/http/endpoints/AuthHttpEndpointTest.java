package kairo.vistrel.streaming.http.endpoints;

import kairo.vistrel.streaming.signaling.SignalingTestSupport;
import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 认证端点测试：口令换令牌、429 节流与改密语义
 */
class AuthHttpEndpointTest extends SignalingTestSupport {
    @Test
    void testWrongPasswordExchangeReturns401AndThrottles() {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        String request = authPost("WRONG");
        for (int i = 0; i < 5; i++) {
            String response = httpRaw(server, request);
            Assertions.assertTrue(response.startsWith("HTTP/1.1 401"), "错密码必须 401: " + response);
            Assertions.assertTrue(response.contains("\"code\":\"unauthorized\""), response);
        }
        String banned = httpRaw(server, request);
        Assertions.assertTrue(banned.startsWith("HTTP/1.1 429"), "连续失败后必须进入冷却: " + banned);
        Assertions.assertTrue(hasHeader(banned, "Content-Type: application/json"), "429 必须返回 JSON: " + banned);
        Assertions.assertTrue(banned.contains("\"code\":\"too_many_requests\""), "429 必须带结构化错误码: " + banned);
        String decoded = new String(banned.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        Assertions.assertTrue(decoded.contains("认证请求过于频繁"), "429 必须携带限流文案: " + decoded);
    }

    @Test
    void testAuthEndpointPasswordExchange() {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        String denied = httpRaw(server, authPost(""));
        Assertions.assertTrue(denied.startsWith("HTTP/1.1 401"), "启用口令时空口令须 401: " + denied);

        String exchange = httpRaw(server, authPost("pass123"));
        Assertions.assertTrue(exchange.startsWith("HTTP/1.1 200"), "正确口令应换得令牌: " + exchange);
        Assertions.assertTrue(exchange.contains("\"ok\":true"), exchange);
        Assertions.assertTrue(exchange.contains("\"token\":\""), exchange);

        setPassword("   ");
        String open = httpRaw(server, authPost(""));
        Assertions.assertTrue(open.startsWith("HTTP/1.1 200"), "空口令即免认证: " + open);
        Assertions.assertTrue(open.contains("\"token\":\""), open);
    }

    @Test
    void testPasswordChangeKeepsActiveSessionAndRequiresNewPassword() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession session = authenticatedSession(server);
        try {
            Path file = tempDir.resolve("shot.png");
            Files.write(file, new byte[] {1, 2, 3});
            String url = publishAndReadDownloadEvent(server, session.channel(), file).get("url").getAsString();
            Assertions.assertTrue(bearerGet(server, url, session.token()).startsWith("HTTP/1.1 200 OK"), "有效令牌应能下载");
            setPassword("changed");
            Assertions.assertTrue(session.channel().isActive(), "改密不得切断当前活跃 WS 会话");
            Assertions.assertTrue(
                    bearerGet(server, url, session.token()).startsWith("HTTP/1.1 200 OK"),
                    "改密不得使既有会话令牌失效"
            );
            sendOffer(session.channel());
            ByteBuf answer = session.channel().readOutbound();
            Assertions.assertNotNull(answer, "改密后既有活跃会话仍可协商 offer");
            answer.release();
            Assertions.assertTrue(httpRaw(server, authPost("pass123")).startsWith("HTTP/1.1 401"), "旧口令不得再换取令牌");
            Assertions.assertTrue(httpRaw(server, authPost("changed")).startsWith("HTTP/1.1 200"), "新口令应可换取令牌");
        } finally {
            session.channel().finishAndReleaseAll();
        }
    }
}
