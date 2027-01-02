package kairo.vistrel.streaming.http.endpoints;

import kairo.vistrel.streaming.signaling.SignalingTestSupport;
import com.google.gson.JsonObject;
import kairo.vistrel.streaming.http.SessionCookies;
import kairo.vistrel.streaming.http.endpoints.DownloadHttpEndpoint;
import kairo.vistrel.streaming.http.HttpResponse;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 受保护下载端点测试：会话 Cookie 准入、文件名白名单、软链逃逸与文件流释放
 */
class DownloadHttpEndpointTest extends SignalingTestSupport {
    @Test
    void testDownloadEventPushesRelativeUrlAndStreamsFileWithCookie() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        server.start("127.0.0.1", 0);
        EmbeddedChannel ws = null;
        try {
            AuthSession session = authenticatedSession(server);
            ws = session.channel();
            String cookie = session.cookie();
            Path file = tempDir.resolve("2026-12-16_12.34.56.png");
            byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 1, 2, 3, (byte) 0xff};
            Files.write(file, png);

            JsonObject event = publishAndReadDownloadEvent(server, ws, file);
            Assertions.assertEquals("screenshot", event.get("type").getAsString());
            Assertions.assertEquals("vistrel-2026-12-16_12.34.56.png", event.get("name").getAsString());
            String url = event.get("url").getAsString();
            String expectedPrefix = DownloadHttpEndpoint.PATH_PREFIX;
            Assertions.assertTrue(
                    url.startsWith(expectedPrefix) && url.length() > expectedPrefix.length(),
                    "URL 必须是同源相对截图路径: " + url
            );

            byte[] raw = rawHttpGet(server.boundPort(), url, cookie);
            int end = headerEnd(raw);
            Assertions.assertTrue(end > 0, "响应必须包含完整 HTTP 头部");
            String head = new String(raw, 0, end, StandardCharsets.ISO_8859_1);
            Assertions.assertTrue(head.startsWith("HTTP/1.1 200 OK"), "下载必须 200: " + head);
            Assertions.assertTrue(hasHeader(head, "Content-Type: image/png"), "PNG 类型头缺失: " + head);
            Assertions.assertTrue(hasHeader(head, "Content-Length: " + png.length), "长度头缺失: " + head);
            Assertions.assertTrue(
                    hasHeader(head, "Content-Disposition: attachment; filename=\"2026-12-16_12.34.56.png\""),
                    "附件名必须来自文件名: " + head
            );
            Assertions.assertTrue(hasHeader(head, "Cache-Control: no-store"), "禁止缓存头缺失: " + head);
            Assertions.assertTrue(hasHeader(head, "X-Content-Type-Options: nosniff"), "nosniff 头缺失: " + head);
            Assertions.assertTrue(hasHeader(head, "Connection: close"), "关闭连接头缺失: " + head);
            byte[] body = Arrays.copyOfRange(raw, end + 4, raw.length);
            Assertions.assertArrayEquals(png, body, "响应体必须与文件字节一致");

            String noAuth = httpGet(server, url);
            Assertions.assertTrue(noAuth.startsWith("HTTP/1.1 401"), "缺少会话 Cookie 必须 401: " + noAuth);
            String wrongAuth =
                    httpRaw(server, "GET "
                    + url
                    + " HTTP/1.1\r\nHost: embedded\r\nCookie: vistrel_auth=wrong\r\n\r\n");
            Assertions.assertTrue(wrongAuth.startsWith("HTTP/1.1 401"), "错误会话 Cookie 必须 401: " + wrongAuth);
        } finally {
            if (ws != null) {
                ws.finishAndReleaseAll();
            }
            server.stop();
        }
    }

    @Test
    void testDownloadCookieSurvivesPreemptionAndCloseUntilKeyRotation() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession first = authenticatedSession(server);
        Path file = tempDir.resolve("preempt.png");
        Files.write(file, new byte[] {9, 8, 7});
        String url = publishAndReadDownloadEvent(server, first.channel(), file).get("url").getAsString();

        AuthSession second = authenticatedSession(server);
        try {
            String afterPreempt = cookieGet(server, url, first.cookie());
            Assertions.assertTrue(afterPreempt.startsWith("HTTP/1.1 200 OK"), "抢占不得吊销浏览器 Cookie: " + afterPreempt);
            Assertions.assertTrue(
                    cookieGet(server, url, second.cookie()).startsWith("HTTP/1.1 200 OK"),
                    "新会话 Cookie 应能下载"
            );
        } finally {
            first.channel().finishAndReleaseAll();
            second.channel().finishAndReleaseAll();
        }
        String afterClose = cookieGet(server, url, second.cookie());
        Assertions.assertTrue(afterClose.startsWith("HTTP/1.1 200 OK"), "连接关闭不得吊销 Cookie: " + afterClose);
        SessionCookies.rotateKey();
        String afterRotate = cookieGet(server, url, second.cookie());
        Assertions.assertTrue(afterRotate.startsWith("HTTP/1.1 401"), "签名密钥轮换后旧 Cookie 必须 401: " + afterRotate);
    }

    @Test
    void testDownloadRejectsMissingAndUnsafeNames() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession session = authenticatedSession(server);
        try {
            String cookie = session.cookie();
            String prefix = DownloadHttpEndpoint.PATH_PREFIX;
            Assertions.assertTrue(httpGet(server, prefix + "shot.png").startsWith("HTTP/1.1 401"), "缺少会话 Cookie 必须 401");
            Assertions.assertTrue(
                    cookieGet(server, prefix + "missing.png", cookie).startsWith("HTTP/1.1 404"),
                    "不存在的文件必须 404"
            );
            Assertions.assertTrue(
                    cookieGet(server, prefix + "%ZZ.png", cookie).startsWith("HTTP/1.1 404"),
                    "非法百分号编码必须 404"
            );
            Assertions.assertTrue(
                    cookieGet(server, prefix + "%2e%2e%2fsecret.png", cookie).startsWith("HTTP/1.1 404"),
                    "路径穿越必须 404"
            );
            Files.write(tempDir.resolve("archive.zip"), new byte[] {1, 2, 3});
            String zip = cookieGet(server, prefix + "archive.zip", cookie);
            Assertions.assertTrue(zip.startsWith("HTTP/1.1 200 OK"), "通用端点应支持其他文件类型: " + zip);
            Assertions.assertTrue(
                    hasHeader(zip, "Content-Type: application/octet-stream"),
                    "未知扩展名应回落 octet-stream: " + zip
            );
            String injected = cookieGet(server, prefix + "bad%22%0d%0aX-Injected%3a%201.png", cookie);
            Assertions.assertTrue(injected.startsWith("HTTP/1.1 404"), "含控制字符的文件名必须 404: " + injected);
            Assertions.assertFalse(injected.contains("X-Injected"), "响应头不得被文件名注入: " + injected);
        } finally {
            session.channel().finishAndReleaseAll();
        }
    }

    @Test
    void testDownloadRejectsSymlinkEscape() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession session = authenticatedSession(server);
        Path outsideDir = Files.createTempDirectory("vistrel-outside");
        try {
            String cookie = session.cookie();
            Path outside = outsideDir.resolve("secret.txt");
            Files.writeString(outside, "secret");
            Path escapingLink = tempDir.resolve("escaping.txt");
            Files.createSymbolicLink(escapingLink, outside);
            Assertions.assertTrue(
                    cookieGet(server, DownloadHttpEndpoint.PATH_PREFIX + "escaping.txt", cookie).startsWith(
                            "HTTP/1.1 404"
                    ),
                    "指向受控目录外的符号链接必须 404"
            );

            Path target = tempDir.resolve("real.txt");
            Files.writeString(target, "inside");
            Path internalLink = tempDir.resolve("internal.txt");
            Files.createSymbolicLink(internalLink, target);
            Assertions.assertTrue(
                    cookieGet(server, DownloadHttpEndpoint.PATH_PREFIX + "internal.txt", cookie).startsWith(
                            "HTTP/1.1 404"
                    ),
                    "目录内指向其它文件的符号链接必须 404"
            );
            Assertions.assertTrue(
                    cookieGet(server, DownloadHttpEndpoint.PATH_PREFIX + "real.txt", cookie).startsWith(
                            "HTTP/1.1 200 OK"
                    ),
                    "普通文件仍可下载"
            );
        } finally {
            session.channel().finishAndReleaseAll();
            Files.deleteIfExists(outsideDir.resolve("secret.txt"));
            Files.deleteIfExists(outsideDir);
        }
    }

    /**
     * T5：DefaultFileRegion 在写出失败时 refCnt 归零，连接关闭
     */
    @Test
    void testFileRegionReleasedOnWriteFailure() throws IOException {
        Path file = tempDir.resolve("region.bin");
        Files.write(file, "payload".getBytes(StandardCharsets.UTF_8));
        HttpResponse.File response = new HttpResponse.File(file, "region.bin", "application/octet-stream");

        AtomicReference<DefaultFileRegion> failedWrite = new AtomicReference<>();
        EmbeddedChannel asyncFailure = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                HttpResponse.send(ctx, response);
                ReferenceCountUtil.release(msg);
            }
        }) {
            @Override
            protected void doWrite(io.netty.channel.ChannelOutboundBuffer in) throws Exception {
                for (; ; ) {
                    Object current = in.current();
                    if (current == null) {
                        return;
                    }
                    if (current instanceof DefaultFileRegion region) {
                        failedWrite.set(region);
                        in.remove(new IOException("injected write failure"));
                        return;
                    }
                    in.remove();
                }
            }
        };
        asyncFailure.writeInbound(Unpooled.EMPTY_BUFFER);
        Assertions.assertNotNull(failedWrite.get(), "文件响应必须写出 DefaultFileRegion");
        Assertions.assertEquals(0, failedWrite.get().refCnt(), "写出失败时 region 必须释放并归零 refCnt");
        Assertions.assertFalse(asyncFailure.isActive(), "写出失败必须关闭连接");
        asyncFailure.finishAndReleaseAll();
    }
}
