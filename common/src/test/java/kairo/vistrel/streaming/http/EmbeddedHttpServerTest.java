package kairo.vistrel.streaming.http;

import kairo.vistrel.streaming.signaling.SignalingTestSupport;
import kairo.vistrel.streaming.http.EmbeddedHttpServer;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import io.netty.channel.ChannelHandler;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 嵌入式 HTTP 宿主测试：绑定地址、停服端口释放与线程组回收
 */
class EmbeddedHttpServerTest extends SignalingTestSupport {
    @Test
    void testLoopbackForwardedForResolvedForRequest() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        TestServer server = newRouteServer(List.of(HttpRoute.get("/api/client-ip", request -> {
            seen.set(request.clientIp());
            return new HttpResponse.Bytes(
                    HttpResponseStatus.OK,
                    "text/plain",
                    request.clientIp().getBytes(StandardCharsets.UTF_8)
            );
        })));
        try {
            server.start("127.0.0.1", 0);
            try (Socket socket = new Socket("127.0.0.1", server.boundPort())) {
                socket.setSoTimeout(3000);
                socket
                    .getOutputStream()
                    .write(("GET /api/client-ip HTTP/1.1\r\nHost: embedded\r\n"
                            + "X-Forwarded-For: 198.51.100.7\r\n"
                            + "X-Forwarded-For: 203.0.113.9, 127.0.0.1\r\n"
                            + "Connection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1)
                    );
                socket.getOutputStream().flush();
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                Assertions.assertTrue(response.startsWith("HTTP/1.1 200 OK"), response);
                Assertions.assertTrue(response.endsWith("203.0.113.9"), response);
            }
            Assertions.assertEquals("203.0.113.9", seen.get(), "回环代理请求必须使用 X-Forwarded-For 最右非回环地址");
            try (Socket socket = new Socket("127.0.0.1", server.boundPort())) {
                socket.setSoTimeout(3000);
                socket
                    .getOutputStream()
                    .write(("GET /api/client-ip HTTP/1.1\r\nHost: embedded\r\n"
                            + "Forwarded: for=198.51.100.7;proto=https\r\n"
                            + "Connection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1)
                    );
                socket.getOutputStream().flush();
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                Assertions.assertTrue(response.startsWith("HTTP/1.1 200 OK"), response);
                Assertions.assertTrue(response.endsWith("198.51.100.7"), response);
            }
            Assertions.assertEquals("198.51.100.7", seen.get(), "回环代理请求必须支持 Forwarded for");
        } finally {
            server.stop();
        }
    }

    @Test
    void testLoopbackForwardedProtoMarksRequestSecure() throws Exception {
        TestServer server = newRouteServer(List.of(HttpRoute.get("/api/scheme", request -> {
            String scheme = request.secure() ? "https" : "http";
            return new HttpResponse.Bytes(HttpResponseStatus.OK, "text/plain", scheme.getBytes(StandardCharsets.UTF_8));
        })));
        try {
            server.start("127.0.0.1", 0);
            Assertions.assertEquals("https", rawSchemeRequest(server.boundPort(), "X-Forwarded-Proto: https\r\n"));
            Assertions.assertEquals(
                    "https",
                    rawSchemeRequest(server.boundPort(), "Forwarded: for=127.0.0.1;proto=https\r\n")
            );
            Assertions.assertEquals("http", rawSchemeRequest(server.boundPort(), ""));
            Assertions.assertEquals("http", rawSchemeRequest(server.boundPort(), "X-Forwarded-Proto: http\r\n"));
        } finally {
            server.stop();
        }
    }

    @Test
    void testSameOriginMustMatchSchemeBehindTrustedProxy() throws Exception {
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/probe", request -> new HttpResponse.Bytes(
                HttpResponseStatus.OK,
                "text/plain",
                new byte[] {'o', 'k'}
        ))));
        try {
            server.start("127.0.0.1", 0);
            Assertions.assertTrue(
                    rawOriginPost(server.boundPort(), "http://embedded", "X-Forwarded-Proto: https\r\n").startsWith(
                            "HTTP/1.1 403"
                    ),
                    "HTTPS 到达的请求不得接受 http:// Origin"
            );
            Assertions.assertTrue(
                    rawOriginPost(server.boundPort(), "https://embedded", "X-Forwarded-Proto: https\r\n").startsWith(
                            "HTTP/1.1 200"
                    ),
                    "HTTPS 到达的请求必须接受 https:// 同源 Origin"
            );
            Assertions.assertTrue(
                    rawOriginPost(server.boundPort(), "http://embedded", "").startsWith("HTTP/1.1 200"),
                    "明文直连请求必须接受 http:// 同源 Origin"
            );
        } finally {
            server.stop();
        }
    }

    private static String rawOriginPost(int port, String origin, String extraHeaders) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            socket
                .getOutputStream()
                .write(("POST /api/probe HTTP/1.1\r\nHost: embedded\r\nOrigin: "
                        + origin
                        + "\r\n"
                        + extraHeaders
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1)
                );
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static String rawSchemeRequest(int port, String extraHeaders) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            socket
                .getOutputStream()
                .write(("GET /api/scheme HTTP/1.1\r\nHost: embedded\r\n" + extraHeaders + "Connection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1)
                );
            socket.getOutputStream().flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            Assertions.assertTrue(response.startsWith("HTTP/1.1 200 OK"), response);
            return response.substring(response.indexOf("\r\n\r\n") + 4);
        }
    }

    @Test
    void testUnresolvableBindAddressFailsClosed() {
        TestServer server = newTestServer(new RecordingDelegate());
        Assertions.assertThrows(Exception.class, () -> server.start("no-such-host.invalid", 0), "无法解析的地址必须拒绝启动");
        Assertions.assertFalse(server.isRunning(), "绑定失败后不得处于运行态");
    }

    @Test
    void testLoopbackBindAddressIsHonored() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        try {
            server.start("127.0.0.1", 0);
            Assertions.assertTrue(server.boundPort() > 0, "监听端口必须可用");
            try (Socket socket = new Socket("127.0.0.1", server.boundPort())) {
                Assertions.assertTrue(socket.isConnected(), "回环地址必须可连");
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void testStopAcceptingReleasesPortButKeepsEngineRunning() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        try {
            server.start("127.0.0.1", 0);
            int port = server.boundPort();
            try (Socket socket = new Socket("127.0.0.1", port)) {
                Assertions.assertTrue(socket.isConnected(), "关入口前必须可连");
            }
            server.stopAccepting();
            // 幂等
            server.stopAccepting();
            Assertions.assertTrue(server.isRunning(), "关入口不得停引擎");
            Assertions.assertEquals(-1, server.boundPort(), "关入口必须释放监听端口");
            // 端口刚释放时内核仍可能替客户端完成 TCP 握手（随后 RST），
            // 契约是「不再被服务」而不是「connect 必然抛异常」
            Assertions.assertFalse(servedAfterShutdown(port), "关入口后不得再被服务");
        } finally {
            server.stop();
        }
    }

    /**
     * 绑定失败必须回收 boss / worker 线程组，不得随重启次数泄漏线程
     */
    @Test
    void testBindFailureReleasesNettyThreadGroups() throws Exception {
        EmbeddedHttpServer occupied = new EmbeddedHttpServer(() -> new ChannelHandler[0], () -> {});
        occupied.start("127.0.0.1", 0);
        int port = occupied.boundPort();
        try {
            int before = nettyThreadCount();
            for (int i = 0; i < 3; i++) {
                EmbeddedHttpServer failed = new EmbeddedHttpServer(() -> new ChannelHandler[0], () -> {});
                Assertions.assertThrows(Exception.class, () -> failed.start("127.0.0.1", port), "占用端口必须绑定失败");
                Assertions.assertFalse(failed.isRunning());
                Assertions.assertEquals(-1, failed.boundPort());
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            int after = nettyThreadCount();
            while (after > before && System.nanoTime() < deadline) {
                Thread.sleep(20);
                after = nettyThreadCount();
            }
            Assertions.assertEquals(before, after, "绑定失败不得泄漏 Netty 事件循环线程");
        } finally {
            occupied.stop();
        }
    }
}
