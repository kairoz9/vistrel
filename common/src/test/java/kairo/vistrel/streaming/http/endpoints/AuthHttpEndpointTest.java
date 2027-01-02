package kairo.vistrel.streaming.http.endpoints;

import io.netty.buffer.ByteBuf;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.SessionCookies;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.signaling.SignalingTestSupport;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 认证端点测试：口令换 Cookie、登录态查询、429 节流与改密语义
 */
class AuthHttpEndpointTest extends SignalingTestSupport {
    private static String cookieGetRequest(String path, String cookie) {
        return "GET "
                + path
                + " HTTP/1.1\r\nHost: embedded\r\nCookie: "
                + SessionCookies.COOKIE_NAME
                + "="
                + cookie
                + "\r\n\r\n";
    }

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
    void testAuthEndpointPasswordExchangeAndSessionCheck() {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        String denied = httpRaw(server, authPost(""));
        Assertions.assertTrue(denied.startsWith("HTTP/1.1 401"), "启用口令时空口令须 401: " + denied);

        String unauthenticatedCheck = httpGet(server, "/api/auth");
        Assertions.assertTrue(
                unauthenticatedCheck.startsWith("HTTP/1.1 401"),
                "无 Cookie 查询登录态必须 401: " + unauthenticatedCheck
        );

        String exchange = httpRaw(server, authPost("pass123"));
        Assertions.assertTrue(exchange.startsWith("HTTP/1.1 200"), "正确口令应换得 Cookie: " + exchange);
        Assertions.assertTrue(exchange.contains("\"ok\":true"), exchange);
        Assertions.assertFalse(exchange.contains("\"token\""), "响应体不得再返回令牌: " + exchange);
        String setCookie = exchange.substring(exchange.toLowerCase().indexOf("set-cookie:"));
        Assertions.assertTrue(setCookie.contains(SessionCookies.COOKIE_NAME + "="), setCookie);
        Assertions.assertTrue(setCookie.contains("HttpOnly"), setCookie);
        Assertions.assertTrue(setCookie.contains("SameSite=Strict"), setCookie);
        Assertions.assertTrue(setCookie.contains("Path=/"), setCookie);
        Assertions.assertTrue(setCookie.contains("Max-Age=604800"), setCookie);
        String cookie = cookieFromSetCookie(exchange);
        Assertions.assertNotNull(cookie, "必须下发 vistrel_auth Cookie: " + exchange);

        String authenticatedCheck = httpRaw(server, cookieGetRequest("/api/auth", cookie));
        Assertions.assertTrue(
                authenticatedCheck.startsWith("HTTP/1.1 200"),
                "有效 Cookie 查询登录态应 200: " + authenticatedCheck
        );
        Assertions.assertTrue(authenticatedCheck.contains("\"ok\":true"), authenticatedCheck);

        setPassword("   ");
        String open = httpRaw(server, authPost(""));
        Assertions.assertTrue(open.startsWith("HTTP/1.1 200"), "空口令即免认证: " + open);
        Assertions.assertNotNull(cookieFromSetCookie(open), "空口令登录也应下发 Cookie");

        String disabledCheck = httpGet(server, "/api/auth");
        Assertions.assertTrue(disabledCheck.startsWith("HTTP/1.1 200"), "禁用口令时无 Cookie 查询应直接放行: " + disabledCheck);
        Assertions.assertNotNull(cookieFromSetCookie(disabledCheck), "禁用口令时查询应补发 Cookie");
    }

    @Test
    void testSecureRequestIssuesSecureCookie() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "pass123");
        HttpRoute exchange =
                auth
            .routes()
            .stream()
            .filter(route -> route.matches("POST", "/api/auth"))
            .findFirst()
            .orElseThrow();
        byte[] body = "{\"password\":\"pass123\"}".getBytes(StandardCharsets.UTF_8);
        HttpResponse response = exchange.handle(
                new HttpRequest("POST", "/api/auth", Map.of("origin", "https://embedded"), body, null, true)
        );
        Assertions.assertInstanceOf(HttpResponse.Bytes.class, response);
        String setCookie = ((HttpResponse.Bytes) response).headers().get("set-cookie");
        Assertions.assertNotNull(setCookie, "HTTPS 请求必须签发 Set-Cookie");
        Assertions.assertTrue(setCookie.contains("; Secure"), "可信 HTTPS 代理请求必须追加 Secure 属性: " + setCookie);

        HttpResponse plain = exchange.handle(
                new HttpRequest("POST", "/api/auth", Map.of("origin", "http://embedded"), body, null, false)
        );
        String plainCookie = ((HttpResponse.Bytes) plain).headers().get("set-cookie");
        Assertions.assertNotNull(plainCookie, "HTTP 请求也必须签发 Set-Cookie");
        Assertions.assertFalse(plainCookie.contains("; Secure"), "明文 HTTP 请求不得带 Secure 属性: " + plainCookie);
    }

    @Test
    void testPasswordChangeRotatesCookiesAndRequiresNewPassword() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession session = authenticatedSession(server);
        try {
            Path file = tempDir.resolve("shot.png");
            Files.write(file, new byte[] {1, 2, 3});
            String url = publishAndReadDownloadEvent(server, session.channel(), file).get("url").getAsString();
            Assertions.assertTrue(
                    cookieGet(server, url, session.cookie()).startsWith("HTTP/1.1 200 OK"),
                    "有效 Cookie 应能下载"
            );
            setPassword("changed");
            SessionCookies.rotateKey();
            Assertions.assertTrue(
                    cookieGet(server, url, session.cookie()).startsWith("HTTP/1.1 401"),
                    "改密轮换密钥后旧 Cookie 必须失效"
            );
            Assertions.assertTrue(httpRaw(server, authPost("pass123")).startsWith("HTTP/1.1 401"), "旧口令不得再换取 Cookie");
            String login = httpRaw(server, authPost("changed"));
            Assertions.assertTrue(login.startsWith("HTTP/1.1 200"), "新口令应可换取 Cookie: " + login);
            String freshCookie = cookieFromSetCookie(login);
            Assertions.assertNotNull(freshCookie, "新登录必须下发 Cookie");
            Assertions.assertTrue(
                    cookieGet(server, url, freshCookie).startsWith("HTTP/1.1 200 OK"),
                    "新 Cookie 应能访问受保护下载接口"
            );
        } finally {
            session.channel().finishAndReleaseAll();
        }
    }
}
