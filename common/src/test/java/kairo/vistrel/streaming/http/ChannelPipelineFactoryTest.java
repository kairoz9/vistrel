package kairo.vistrel.streaming.http;

import com.google.common.net.InetAddresses;
import kairo.vistrel.streaming.signaling.SignalingTestSupport;
import kairo.vistrel.streaming.http.SessionCookies;
import kairo.vistrel.streaming.http.endpoints.DownloadHttpEndpoint;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteHandler;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Netty HTTP/WS 管线测试：分流、请求防护、路由分发与 WebSocket 线格式
 */
class ChannelPipelineFactoryTest extends SignalingTestSupport {
    private static HttpResponse.Bytes textResponse(String body) {
        return textResponse("text/plain; charset=utf-8", body);
    }

    private static HttpResponse.Bytes textResponse(String contentType, String body) {
        return new HttpResponse.Bytes(HttpResponseStatus.OK, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private TestServer newPostProbeServer(AtomicInteger invoked) {
        return newRouteServer(List.of(HttpRoute.post("/api/x", request -> {
            invoked.incrementAndGet();
            return textResponse("ok");
        })));
    }

    @Test
    void testCrossOriginWebSocketRejected() {
        TestServer server = newTestServer(new RecordingDelegate());
        String response = handshakeWith(server, "127.0.0.1:30808", "http://evil.example");
        Assertions.assertTrue(response.startsWith("HTTP/1.1 403"), "跨站页面发起的 WebSocket 必须被拒: " + response);
    }

    @Test
    void testSameOriginWebSocketAccepted() {
        TestServer server = newTestServer(new RecordingDelegate());
        String response = handshakeWith(server, "192.168.1.9:30808", "http://192.168.1.9:30808");
        Assertions.assertTrue(response.startsWith("HTTP/1.1 101"), "同源握手必须放行: " + response);
    }

    @Test
    void testInvalidCookieRejectedOnWebSocketUpgrade() {
        List<String> received = new CopyOnWriteArrayList<>();
        TestServer server = newTestServer(new RecordingDelegate(), received::add);
        setPassword("pass123");

        String response = httpRaw(server, wsHandshake("embedded", null, "wrong-cookie"));
        Assertions.assertTrue(response.startsWith("HTTP/1.1 401"), "无效 Cookie 的升级必须 401: " + response);
        Assertions.assertTrue(received.isEmpty(), "未认证会话的输入文本必须丢弃");
    }

    @Test
    void testConnectionCounterReleasedWhenChannelCloses() {
        TestServer server = newTestServer(new RecordingDelegate());
        // 逐个开关超过上限数量的连接：销账失效则第 65 个会被并发上限直接关掉
        for (int i = 0; i < 65; i++) {
            EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
            Assertions.assertTrue(ch.isActive(), "第 " + (i + 1) + " 个连接不应被并发上限拒绝，前序连接均已关闭");
            ch.finishAndReleaseAll();
        }
    }

    /**
     * 头部已到但正文长期不来：必须按等待上限主动断开，不能一直占住连接槽
     */
    @Test
    void testHttpBodyWaitTimesOutAndClosesConnection() {
        TestServer server = newRouteServer(List.of());
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/probe HTTP/1.1\r\nHost: embedded\r\nContent-Length: 10\r\n"
                + "\r\nabc")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertTrue(ch.isActive(), "正文未到齐时连接保持等待");
        ch.advanceTimeBy(15, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        Assertions.assertFalse(ch.isActive(), "等待正文超过上限必须断开");
        ch.finishAndReleaseAll();
    }

    @Test
    void testHttpRouteDispatchExactAndPrefixWithQueryStripped() {
        AtomicReference<String> exactSeen = new AtomicReference<>();
        AtomicReference<String> prefixSeen = new AtomicReference<>();
        TestServer server = newRouteServer(List.of(
                HttpRoute.get("/api/ping", request -> {
                    exactSeen.set(request.path());
                    return new HttpResponse.Bytes(
                            HttpResponseStatus.OK,
                            "application/json; charset=utf-8",
                            "{\"pong\":true}".getBytes(StandardCharsets.UTF_8)
                    );
                }),
                HttpRoute.getPrefix("/api/items/", request -> {
                    prefixSeen.set(request.path());
                    return textResponse(request.path());
                })
        ));

        String pong = httpGet(server, "/api/ping?probe=1");
        Assertions.assertTrue(pong.startsWith("HTTP/1.1 200 OK"), "精确路由应 200: " + pong);
        Assertions.assertTrue(
                hasHeader(pong, "Content-Type: application/json; charset=utf-8"),
                "响应 Content-Type 必须来自路由响应: " + pong
        );
        Assertions.assertTrue(pong.endsWith("{\"pong\":true}"), "响应体必须原样写出: " + pong);
        Assertions.assertEquals("/api/ping", exactSeen.get(), "查询串必须剥离后再交路由");

        String item = httpGet(server, "/api/items/42?q=1");
        Assertions.assertTrue(item.startsWith("HTTP/1.1 200 OK"), "前缀路由应 200: " + item);
        Assertions.assertEquals("/api/items/42", prefixSeen.get(), "前缀路由拿到去除查询串的完整路径");
        Assertions.assertTrue(item.endsWith("/api/items/42"), "前缀路由响应体应回显路径: " + item);

        String unmatched = httpGet(server, "/api/items");
        Assertions.assertTrue(unmatched.startsWith("HTTP/1.1 404"), "缺尾斜杠不得命中前缀路由，应落入静态兜底 404: " + unmatched);
    }

    @Test
    void testHttpExactRoutePrecedesPrefixAndBuiltInAuthStaysAuthoritative() {
        TestServer server = newRouteServer(List.of(
                HttpRoute.getPrefix("/api/download/", request -> textResponse("prefix")),
                HttpRoute.get("/api/download/special", request -> textResponse("exact"))
        ));

        Assertions.assertTrue(httpGet(server, "/api/download/special").endsWith("exact"), "精确路由必须优先于前缀路由");
        Assertions.assertTrue(httpGet(server, "/api/download/other").endsWith("prefix"), "未命中精确路由时回落到前缀路由");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> newRouteServer(List.of(HttpRoute.post("/api/auth", request -> textResponse("hijacked")))),
                "内置 /api/auth 路由已占用，功能路由注册必须在装配期拒绝"
        );
    }

    @Test
    void testHttpRouteConstructionRejectsDuplicateAndOverlapping() {
        HttpRouteHandler noop = request -> new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> newRouteServer(List.of(HttpRoute.get("/api/a", noop), HttpRoute.get("/api/a", noop))),
                "重复精确路由必须在装配期拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> newRouteServer(List.of(
                        HttpRoute.getPrefix("/api/a/", noop),
                        HttpRoute.getPrefix("/api/a/b/", noop)
                )),
                "重叠前缀必须在装配期拒绝"
        );
        Assertions.assertThrows(
                NullPointerException.class,
                () -> newRouteServer(Arrays.asList(HttpRoute.get("/api/a", noop), null)),
                "路由表不得含 null 元素"
        );
        Assertions.assertDoesNotThrow(
                () -> newRouteServer(List.of(
                        HttpRoute.getPrefix("/api/a/", noop),
                        HttpRoute.getPrefix("/api/ab/", noop)
                )),
                "不重叠的相邻前缀应允许共存"
        );
    }

    @Test
    void testHttpRouteFailuresFoldInto500AndOnlyGetIsServed() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newRouteServer(List.of(
                HttpRoute.get("/api/boom", request -> {
                    invoked.incrementAndGet();
                    throw new IllegalStateException("boom");
                }),
                HttpRoute.get("/api/null", request -> {
                    invoked.incrementAndGet();
                    return null;
                }),
                HttpRoute.get("/api/bad-header", request -> {
                    invoked.incrementAndGet();
                    return new HttpResponse.Bytes(
                            new HttpResponseStatus(200, "OK\r\nX-Injected: 1"),
                            "text/plain",
                            new byte[0]
                    );
                })
        ));

        String boom = httpGet(server, "/api/boom");
        Assertions.assertTrue(boom.startsWith("HTTP/1.1 500 Internal Server Error"), "处理器异常必须收敛为 500: " + boom);
        Assertions.assertTrue(boom.endsWith("500 Internal Server Error"), "错误 body 由服务端统一生成: " + boom);

        String nullResponse = httpGet(server, "/api/null");
        Assertions.assertTrue(nullResponse.startsWith("HTTP/1.1 500"), "空响应必须收敛为 500: " + nullResponse);

        String badHeader = httpGet(server, "/api/bad-header");
        Assertions.assertTrue(badHeader.startsWith("HTTP/1.1 500"), "非法响应头必须构造期拒绝并收敛为 500: " + badHeader);
        Assertions.assertFalse(badHeader.contains("X-Injected"), "非法头不得泄漏到响应: " + badHeader);

        String post = httpRequest(server, "POST", "/api/boom");
        Assertions.assertTrue(post.startsWith("HTTP/1.1 405 Method Not Allowed"), "非 GET 必须 405: " + post);
        Assertions.assertEquals(3, invoked.get(), "非 GET 不得触达路由处理器");
    }

    @Test
    void testHttpFileRouteStreamsAttachmentAndMissingIs404() throws Exception {
        Path present = tempDir.resolve("blob.bin");
        Files.write(present, new byte[] {1, 2, 3, 4});
        TestServer server = newRouteServer(List.of(
                HttpRoute.get("/api/file", request -> new HttpResponse.File(
                        present,
                        "blob.bin",
                        "application/octet-stream"
                )),
                HttpRoute.get("/api/missing", request -> new HttpResponse.File(
                        tempDir.resolve("absent.bin"),
                        "absent.bin",
                        "application/octet-stream"
                ))
        ));

        String ok = httpGet(server, "/api/file");
        Assertions.assertTrue(ok.startsWith("HTTP/1.1 200 OK"), "存在文件应 200: " + ok);
        Assertions.assertTrue(hasHeader(ok, "Content-Type: application/octet-stream"), "Content-Type 应原样下发: " + ok);
        Assertions.assertTrue(
                hasHeader(ok, "Content-Disposition: attachment; filename=\"blob.bin\""),
                "文件响应必须带附件语义: " + ok
        );
        Assertions.assertTrue(hasHeader(ok, "Content-Length: 4"), "长度必须来自文件大小: " + ok);
        Assertions.assertTrue(hasHeader(ok, "Cache-Control: no-store"), "文件响应禁止缓存: " + ok);
        Assertions.assertTrue(hasHeader(ok, "X-Content-Type-Options: nosniff"), "文件响应必须 nosniff: " + ok);

        String missing = httpGet(server, "/api/missing");
        Assertions.assertTrue(missing.startsWith("HTTP/1.1 404"), "不存在文件必须 404: " + missing);
    }

    /**
     * POST 路由：请求体跨 TCP 包累积完整后才派发，方法 / 请求头 / 正文原样到达处理器
     */
    @Test
    void testHttpPostCarriesBodyAndHeadersAcrossPackets() {
        AtomicReference<String> seen = new AtomicReference<>();
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/echo", request -> {
            seen.set(
                    request.method() + "|" + request.header("x-test") + "|" + new String(
                            request.body(),
                            StandardCharsets.UTF_8
                    )
            );
            return textResponse("echoed");
        })));
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/echo HTTP/1.1\r\nHost: embedded\r\nX-Test: hello\r\n"
                + "Content-Length: 5\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertNull(ch.readOutbound(), "正文未收全前不得派发路由");
        ch.writeInbound(Unpooled.wrappedBuffer("ab".getBytes(StandardCharsets.ISO_8859_1)));
        Assertions.assertNull(ch.readOutbound(), "正文跨包时同样不得提前派发");
        ch.writeInbound(Unpooled.wrappedBuffer("cde".getBytes(StandardCharsets.ISO_8859_1)));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "正文收全后必须派发并写出响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        Assertions.assertTrue(response.startsWith("HTTP/1.1 200 OK"), response);
        Assertions.assertTrue(response.endsWith("echoed"), response);
        Assertions.assertEquals("POST|hello|abcde", seen.get(), "方法、请求头与完整请求体必须原样到达路由");
        ch.finishAndReleaseAll();
    }

    /**
     * POST 防御：超限正文 413、重复 Content-Length 400、跨站 Origin 403，均不得触达路由
     */
    @Test
    void testHttpPostRejectsOversizeDuplicateLengthAndCrossOrigin() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newPostProbeServer(invoked);
        Assertions.assertTrue(
                httpRaw(server, "POST /api/x HTTP/1.1\r\nHost: embedded\r\nContent-Length: 999999999\r\n\r\n")
                    .startsWith("HTTP/1.1 413 Request Entity Too Large"),
                "超过上限的正文必须 413"
        );
        Assertions.assertTrue(
                httpRaw(
                        server,
                        "POST /api/x HTTP/1.1\r\nHost: embedded\r\nContent-Length: 0\r\nContent-Length: 0\r\n\r\n"
                )
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "重复 Content-Length 必须 400"
        );
        Assertions.assertTrue(
                httpRaw(
                        server,
                        "POST /api/x HTTP/1.1\r\nHost: embedded\r\nOrigin: http://evil.example\r\nContent-Length: 0\r\n\r\n"
                )
                    .startsWith("HTTP/1.1 403 Forbidden"),
                "跨站 POST 必须 403"
        );
        Assertions.assertEquals(0, invoked.get(), "被拒请求不得触达路由");
    }

    /**
     * B1：TE+CL、非单层 chunked、重复 Content-Length 与解码失败必须在正文到达前 400，且不触达路由
     */
    @Test
    void testHttpRejectsInvalidTransferEncodingAndDecoderFailuresBeforeBody() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newPostProbeServer(invoked);

        Assertions.assertTrue(
                httpRaw(
                        server,
                        "POST /api/x HTTP/1.1\r\nHost: embedded\r\nTransfer-Encoding: chunked\r\n" + "Content-Length: 0\r\n\r\n"
                )
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "TE+CL 请求走私必须 400"
        );
        Assertions.assertTrue(
                httpRaw(server, "POST /api/x HTTP/1.1\r\nHost: embedded\r\nTransfer-Encoding: gzip\r\n\r\n")
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "非 chunked Transfer-Encoding 必须 400"
        );
        Assertions.assertTrue(
                httpRaw(
                        server,
                        "POST /api/x HTTP/1.1\r\nHost: embedded\r\nTransfer-Encoding: chunked\r\n" + "Transfer-Encoding: chunked\r\n\r\n"
                )
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "重复 Transfer-Encoding 必须 400"
        );
        Assertions.assertTrue(
                httpRaw(
                        server,
                        "POST /api/x HTTP/1.1\r\nHost: embedded\r\nContent-Length: 0\r\nContent-Length: 0\r\n\r\n"
                )
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "重复 Content-Length 必须 400"
        );
        Assertions.assertTrue(
                httpRaw(server, "POST /api/x HTTP/1.1\r\nHost: embedded\r\nX-Bad: a\0b\r\nContent-Length: 0\r\n\r\n")
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "控制字符头导致 decoderResult 失败时必须 400"
        );
        Assertions.assertEquals(0, invoked.get(), "被拒请求不得触达路由");
    }

    /**
     * B1：合法单层 chunked 请求体跨包聚合后正常派发路由
     */
    @Test
    void testChunkedRequestAcceptedAndBodyAggregated() {
        AtomicReference<String> seen = new AtomicReference<>();
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/echo", request -> {
            seen.set(new String(request.body(), StandardCharsets.UTF_8));
            return textResponse("echoed");
        })));
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/echo HTTP/1.1\r\nHost: embedded\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertNull(ch.readOutbound(), "chunked 正文未收全前不得派发路由");
        ch.writeInbound(Unpooled.wrappedBuffer("6\r\n world\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "chunked 正文收全后必须派发并写出响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        Assertions.assertTrue(response.startsWith("HTTP/1.1 200 OK"), response);
        Assertions.assertTrue(response.endsWith("echoed"), response);
        Assertions.assertEquals("hello world", seen.get(), "chunked 请求体必须完整到达路由");
        ch.finishAndReleaseAll();
    }

    /**
     * B1：chunked 请求正文长期不收全时，15s 正文等待定时器必须断开连接且不触达路由
     */
    @Test
    void testChunkedRequestTimesOutWithoutTerminatingChunk() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newPostProbeServer(invoked);
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/x HTTP/1.1\r\nHost: embedded\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n5\r\nhe")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertTrue(ch.isActive(), "chunked 正文未到齐时连接保持等待");
        Assertions.assertTrue(ch.runScheduledPendingTasks() > 0, "chunked 正文未收全时必须挂载等待定时器");
        ch.advanceTimeBy(15, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        Assertions.assertFalse(ch.isActive(), "chunked 等待正文超过上限必须断开");
        Assertions.assertEquals(0, invoked.get(), "超时请求不得触达路由");
        ch.finishAndReleaseAll();
    }

    /**
     * B1：chunked 请求正文超过 8 MiB 上限时返回 413 且不触达路由
     */
    @Test
    void testChunkedRequestOversizeRejected() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newPostProbeServer(invoked);
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/x HTTP/1.1\r\nHost: embedded\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        byte[] chunkHead = "100000\r\n".getBytes(StandardCharsets.ISO_8859_1);
        byte[] chunkBody = new byte[1024 * 1024];
        byte[] chunkEnd = "\r\n".getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < 9; i++) {
            for (byte[] part : List.of(chunkHead, chunkBody, chunkEnd)) {
                if (!ch.isActive()) {
                    break;
                }
                ch.writeInbound(Unpooled.wrappedBuffer(part));
            }
        }
        String response = readHttpResponse(ch);
        Assertions.assertTrue(
                response.startsWith("HTTP/1.1 413 Request Entity Too Large"),
                "超限 chunked 正文必须 413: " + response
        );
        Assertions.assertEquals(0, invoked.get(), "超限 chunked 请求不得触达路由");
        ch.finishAndReleaseAll();
    }

    /**
     * B1：正文未收全时定时器生效，收全末段后取消；无正文 GET 不挂载定时器
     */
    @Test
    void testHttpBodyTimerCancelledAfterCompleteBody() {
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/probe", request -> new HttpResponse.Bytes(
                HttpResponseStatus.OK,
                "text/plain",
                "done".getBytes(StandardCharsets.UTF_8)
        ))));
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/probe HTTP/1.1\r\nHost: embedded\r\n"
                + "Content-Length: 5\r\n\r\nab")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertTrue(ch.runScheduledPendingTasks() > 0, "正文未到齐时必须挂载等待定时器");
        ch.advanceTimeBy(14, TimeUnit.SECONDS);
        Assertions.assertTrue(ch.isActive(), "未超时前连接必须保持等待");
        ch.writeInbound(Unpooled.wrappedBuffer("cde".getBytes(StandardCharsets.ISO_8859_1)));
        Assertions.assertTrue(readHttpResponse(ch).startsWith("HTTP/1.1 200 OK"), "正文收全后必须立即派发");
        Assertions.assertEquals(-1, ch.runScheduledPendingTasks(), "末段到达后必须取消正文等待定时器");
        ch.advanceTimeBy(20, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        ch.finishAndReleaseAll();

        EmbeddedChannel get = new EmbeddedChannel(server.newChannelHandler());
        get.writeInbound(Unpooled.wrappedBuffer("GET / HTTP/1.1\r\nHost: embedded\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        readHttpResponse(get);
        Assertions.assertEquals(-1, get.runScheduledPendingTasks(), "无正文 GET 不得挂载正文等待定时器");
        get.finishAndReleaseAll();
    }

    /**
     * T2：并发连接上限 64；第 65 个立即关闭，释放一个槽位后新连接放行
     */
    @Test
    void testConnectionGuardRejects65thConcurrentConnection() {
        TestServer server = newTestServer(new RecordingDelegate());
        List<EmbeddedChannel> open = new ArrayList<>();
        try {
            for (int i = 0; i < 64; i++) {
                EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
                Assertions.assertTrue(ch.isActive(), "第 " + (i + 1) + " 个连接必须在上限内放行");
                open.add(ch);
            }
            EmbeddedChannel excess = new EmbeddedChannel(server.newChannelHandler());
            Assertions.assertFalse(excess.isActive(), "第 65 个连接必须被 ConnectionGuard 关闭");
            excess.finishAndReleaseAll();

            open.remove(0).finishAndReleaseAll();
            EmbeddedChannel replacement = new EmbeddedChannel(server.newChannelHandler());
            Assertions.assertTrue(replacement.isActive(), "释放槽位后新连接必须放行");
            replacement.finishAndReleaseAll();
        } finally {
            for (EmbeddedChannel ch : open) {
                ch.finishAndReleaseAll();
            }
        }
    }

    /**
     * T3：Expect: 100-continue 先回 100，正文收全后再派发路由
     */
    @Test
    void testHttpExpect100ContinueThenBody() {
        AtomicReference<String> seen = new AtomicReference<>();
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/continue", request -> {
            seen.set(new String(request.body(), StandardCharsets.UTF_8));
            return textResponse("text/plain", "ok");
        })));
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/continue HTTP/1.1\r\nHost: embedded\r\n"
                + "Expect: 100-continue\r\nContent-Length: 5\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertTrue(
                readHttpResponse(ch).startsWith("HTTP/1.1 100 Continue"),
                "Expect: 100-continue 必须先回 100 Continue"
        );
        Assertions.assertNull(seen.get(), "收到 100 时不得派发路由");
        ch.writeInbound(Unpooled.wrappedBuffer("abcde".getBytes(StandardCharsets.ISO_8859_1)));
        Assertions.assertTrue(readHttpResponse(ch).startsWith("HTTP/1.1 200 OK"), "正文收全后必须 200");
        Assertions.assertEquals("abcde", seen.get());
        ch.finishAndReleaseAll();
    }

    /**
     * 畸形升级请求（缺 Cookie、不支持的版本、非法方法、缺密钥）不得抢占活跃会话或影响 Cookie
     */
    @Test
    void testMalformedWebSocketUpgradeDoesNotPreemptActiveSession() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession active = authenticatedSession(server);
        Path file = tempDir.resolve("active.png");
        Files.write(file, new byte[] {1, 2, 3});
        try {
            String cookie = active.cookie();
            String valid = wsHandshake("embedded", null, cookie);
            List<String> malformed = List.of(
                    valid.replace("Cookie: vistrel_auth=", "Cookie: other="),
                    valid.replace("Sec-WebSocket-Version: 13", "Sec-WebSocket-Version: 9"),
                    valid.replace("GET /ws", "POST /ws"),
                    valid.replace("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n", "")
            );
            for (String request : malformed) {
                String response = httpRaw(server, request);
                Assertions.assertFalse(response.startsWith("HTTP/1.1 101"), "畸形升级不得握手成功: " + response);
                Assertions.assertTrue(active.channel().isActive(), "畸形升级不得抢占活跃会话");
                Assertions.assertNull(active.channel().readOutbound(), "活跃会话不得收到抢占关闭帧");
                Assertions.assertTrue(
                        cookieGet(server, DownloadHttpEndpoint.PATH_PREFIX + "active.png", cookie).startsWith(
                                "HTTP/1.1 200 OK"
                        ),
                        "畸形升级不得影响已签发的认证 Cookie"
                );
            }
        } finally {
            active.channel().finishAndReleaseAll();
        }
    }

    /**
     * T4：畸形 WS 握手（不支持的版本）返回 426，不影响后续正常握手
     */
    @Test
    void testMalformedWebSocketHandshakeDoesNotBlockNextUpgrade() {
        TestServer server = newTestServer(new RecordingDelegate());
        String malformed = wsHandshake("embedded", null, SessionCookies.issueValue())
            .replace("Sec-WebSocket-Version: 13", "Sec-WebSocket-Version: 9");
        String response = httpRaw(server, malformed);
        Assertions.assertTrue(response.startsWith("HTTP/1.1 426 Upgrade Required"), "不支持的 WS 版本必须 426: " + response);
        Assertions.assertTrue(hasHeader(response, "sec-websocket-version: 13"), response);
        Assertions.assertTrue(handshakeWith(server, "embedded", null).startsWith("HTTP/1.1 101"), "畸形握手不得影响后续正常升级");
    }

    /**
     * L2：普通 HTTP 响应（含 403 拒绝）后不得附带 WebSocket Close 帧；服务端主动 WS 关闭帧不受影响
     */
    @Test
    void testPlainHttpResponseHasNoWebSocketCloseFrame() {
        TestServer server = newRouteServer(List.of(HttpRoute.get("/api/plain", request -> textResponse("ok"))));
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer("GET /api/plain HTTP/1.1\r\nHost: embedded\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        String response = readHttpResponse(ch);
        Assertions.assertTrue(response.startsWith("HTTP/1.1 200 OK"), response);
        Assertions.assertTrue(hasHeader(response, "connection: close"), response);
        Assertions.assertNull(ch.readOutbound(), "普通 HTTP 响应后不得附带 WebSocket Close 帧");
        ch.finishAndReleaseAll();

        EmbeddedChannel rejected = new EmbeddedChannel(server.newChannelHandler());
        rejected.writeInbound(Unpooled.wrappedBuffer(wsHandshake(
                "embedded",
                "http://evil.example",
                SessionCookies.issueValue()
        )
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        String forbidden = readHttpResponse(rejected);
        Assertions.assertTrue(forbidden.startsWith("HTTP/1.1 403 Forbidden"), forbidden);
        Assertions.assertNull(rejected.readOutbound(), "403 响应后不得附带 WebSocket Close 帧");
        rejected.finishAndReleaseAll();
    }

    /**
     * T6：101 握手 Sec-WebSocket-Accept 与 Ping/Pong、Close 控制帧
     */
    @Test
    void testWebSocketAcceptHeaderAndControlFrames() {
        TestServer server = newTestServer(new RecordingDelegate());
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(wsHandshake("embedded", null, SessionCookies.issueValue())
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        String accept = readHttpResponse(ch);
        Assertions.assertTrue(
                hasHeader(accept, "sec-websocket-accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="),
                "Sec-WebSocket-Accept 必须符合 RFC 6455: " + accept
        );

        ch.writeInbound(Unpooled.wrappedBuffer(maskedFrame(0x9, new byte[] {'h', 'i'})));
        ByteBuf pong = ch.readOutbound();
        Assertions.assertNotNull(pong, "Ping 必须回 Pong");
        byte[] pongBytes = new byte[pong.readableBytes()];
        pong.readBytes(pongBytes);
        pong.release();
        Assertions.assertEquals(0x8A, pongBytes[0] & 0xFF, "Pong 操作码必须为 0x8A");
        Assertions.assertEquals(0x02, pongBytes[1] & 0xFF, "Pong 必须无掩码且长度为 2");
        Assertions.assertEquals("hi", new String(pongBytes, 2, 2, StandardCharsets.US_ASCII));

        ch.writeInbound(Unpooled.wrappedBuffer(maskedFrame(0x8, new byte[] {0x03, (byte) 0xE8})));
        ByteBuf closeReply = ch.readOutbound();
        Assertions.assertNotNull(closeReply, "Close 必须回 Close 帧");
        Assertions.assertEquals(0x88, closeReply.readUnsignedByte(), "应答必须为 Close 操作码");
        closeReply.release();
        ch.finishAndReleaseAll();
    }

    /**
     * 心跳：服务端周期发 Ping，Pong 保持连接，连续无 Pong 主动发 Close 并关闭连接
     */
    @Test
    void testWebSocketHeartbeatPingPongAndTimeout() {
        TestServer server = newTestServer(new RecordingDelegate());
        EmbeddedChannel ch = openWebSocket(server);
        Assertions.assertNull(ch.readOutbound(), "握手后首个心跳周期前不得发送控制帧");

        ch.advanceTimeBy(30, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        ByteBuf ping = ch.readOutbound();
        Assertions.assertNotNull(ping, "心跳周期到达必须发送 Ping");
        Assertions.assertEquals(0x89, ping.readUnsignedByte() & 0xFF, "心跳帧必须为 Ping");
        ping.release();

        ch.writeInbound(Unpooled.wrappedBuffer(maskedFrame(0xA, new byte[0])));
        ch.advanceTimeBy(30, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        ByteBuf secondPing = ch.readOutbound();
        Assertions.assertNotNull(secondPing, "收到 Pong 后下一周期必须继续发送 Ping");
        secondPing.release();
        Assertions.assertTrue(ch.isActive(), "收到 Pong 的心跳连接必须保持活跃");

        ch.advanceTimeBy(30, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        Assertions.assertFalse(ch.isActive(), "连续未收到 Pong 必须关闭连接");
        ByteBuf close = ch.readOutbound();
        if (close != null) {
            Assertions.assertEquals(0x88, close.readUnsignedByte() & 0xFF, "超时关闭前必须发送 Close 帧");
            close.release();
        }
        ch.finishAndReleaseAll();
    }

    /**
     * 限流客户端地址解析：非回环对端忽略转发头，回环代理取最右非回环 IP，非法值回退对端地址
     */
    @Test
    void testClientIpResolutionRespectsLoopbackProxyBoundary() {
        Assertions.assertEquals(
                "203.0.113.5",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("203.0.113.5"), null, "198.51.100.7"),
                "非回环对端不得采信 X-Forwarded-For"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), null, "198.51.100.7, 203.0.113.9"),
                "必须取右侧最近代理写入的客户端地址，忽略左侧伪造值"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("::1"), null, "198.51.100.7, 203.0.113.9, ::1"),
                "多跳本机代理应跳过回环地址继续向左取真实客户端"
        );
        Assertions.assertEquals(
                "2001:db8::1",
                ProxyHeaderResolver.ClientIpResolver.resolve(
                        peer("127.0.0.1"),
                        null,
                        "203.0.113.9, 2001:db8:0:0:0:0:0:1"
                ),
                "IPv6 客户端地址必须按标准压缩格式返回"
        );
        Assertions.assertEquals(
                "127.0.0.1",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), null, null),
                "缺少转发头时回退为回环对端"
        );
        Assertions.assertEquals(
                "127.0.0.1",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), null, "   "),
                "空白转发头时回退为回环对端"
        );
        Assertions.assertEquals(
                "127.0.0.1",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), null, "203.0.113.9, proxy.example"),
                "主机名不是合法 IP 字面量，必须回退"
        );
        Assertions.assertEquals(
                "127.0.0.1",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), null, "127.0.0.1, ::1"),
                "全部为回环地址时回退为回环对端"
        );
        Assertions.assertEquals(
                "unknown",
                ProxyHeaderResolver.ClientIpResolver.resolve(null, null, "203.0.113.9"),
                "缺少对端地址时返回 unknown"
        );
    }

    /**
     * 请求协议解析：仅回环代理的 Forwarded 与 X-Forwarded-Proto 可信，取最靠服务端的非空值
     */
    @Test
    void testRequestSchemeResolutionRespectsLoopbackProxyBoundary() {
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("203.0.113.5"), null, "https"),
                "非回环对端不得采信 X-Forwarded-Proto"
        );
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("203.0.113.5"), "proto=https", null),
                "非回环对端不得采信 Forwarded"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), null, "https"),
                "回环代理声明 https 必须识别为安全请求"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("::1"), null, "http, HTTPS"),
                "取最靠服务端的非空值并忽略大小写"
        );
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), null, "https, http"),
                "最靠服务端的值为 http 时必须按明文处理"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), null, "https, "),
                "尾部空项应跳过并取左侧非空值"
        );
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), null, null),
                "缺少转发协议头时按明文处理"
        );
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), null, "  "),
                "空白转发协议头时按明文处理"
        );
        Assertions.assertFalse(ProxyHeaderResolver.RequestSchemeResolver.isSecure(null, null, "https"), "缺少对端地址时按明文处理");
    }

    @Test
    void testForwardedHeaderSchemeResolutionAndPrecedence() {
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(
                        peer("127.0.0.1"),
                        "for=192.0.2.60;proto=https;by=203.0.113.43",
                        null
                ),
                "RFC 7239 Forwarded proto=https 必须识别为安全请求"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("::1"), "Proto=\"HTTPS\"", null),
                "Forwarded 参数名与引号值大小写不敏感"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(
                        peer("127.0.0.1"),
                        "for=192.0.2.60;ext=\"a,b\", for=198.51.100.7;proto=https",
                        null
                ),
                "引号内逗号不得拆错元素，取最靠服务端元素"
        );
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(
                        peer("127.0.0.1"),
                        "for=192.0.2.60;proto=https, for=198.51.100.7;proto=http",
                        null
                ),
                "最靠服务端元素声明 http 时必须按明文处理"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), "proto=http", "https"),
                "X-Forwarded-Proto 必须优先于客户端可伪造的 Forwarded"
        );
        Assertions.assertFalse(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), "proto=https", "http"),
                "X-Forwarded-Proto 为 http 时必须按明文处理，不得采信 Forwarded proto=https"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(
                        peer("127.0.0.1"),
                        "for=192.0.2.60;by=203.0.113.43",
                        "https"
                ),
                "缺失 X-Forwarded-Proto 时退回 Forwarded proto"
        );
        Assertions.assertTrue(
                ProxyHeaderResolver.RequestSchemeResolver.isSecure(peer("127.0.0.1"), "proto=https", " "),
                "X-Forwarded-Proto 为空白时退回 Forwarded proto"
        );
    }

    @Test
    void testForwardedHeaderClientIpResolutionAndPrecedence() {
        Assertions.assertEquals(
                "203.0.113.5",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("203.0.113.5"), "for=198.51.100.7", null),
                "非回环对端不得采信 Forwarded"
        );
        Assertions.assertEquals(
                "198.51.100.7",
                ProxyHeaderResolver.ClientIpResolver.resolve(
                        peer("127.0.0.1"),
                        "for=198.51.100.7;proto=https;by=203.0.113.43",
                        null
                ),
                "回环代理的 Forwarded for 必须解析为客户端地址"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(
                        peer("127.0.0.1"),
                        "for=198.51.100.7, for=203.0.113.9",
                        null
                ),
                "多元素 Forwarded 取最靠服务端的 for"
        );
        Assertions.assertEquals(
                "2001:db8::17",
                ProxyHeaderResolver.ClientIpResolver.resolve(
                        peer("::1"),
                        "for=\"[2001:db8::17]:4711\";proto=https",
                        null
                ),
                "带端口与引号的 IPv6 for 节点必须正确解析"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=203.0.113.9:47011", null),
                "带端口的 IPv4 for 节点必须去掉端口"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=203.0.113.9;ext=\"a,b\"", null),
                "引号内逗号不得拆错元素"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=203.0.113.9, for=127.0.0.1", null),
                "右侧回环节点应跳过并继续向左取真实客户端"
        );
        Assertions.assertEquals(
                "198.51.100.7",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=203.0.113.9", "198.51.100.7"),
                "X-Forwarded-For 必须优先于客户端可伪造的 Forwarded for"
        );
        Assertions.assertEquals(
                "203.0.113.9",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=203.0.113.9", " "),
                "X-Forwarded-For 为空白时退回 Forwarded for"
        );
        Assertions.assertEquals(
                "198.51.100.7",
                ProxyHeaderResolver.ClientIpResolver.resolve(
                        peer("127.0.0.1"),
                        "proto=https;by=203.0.113.43",
                        "198.51.100.7"
                ),
                "Forwarded 未携带 for 时使用 X-Forwarded-For"
        );
        Assertions.assertEquals(
                "198.51.100.7",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=unknown", "198.51.100.7"),
                "X-Forwarded-For 合法时必须优先，不受非法 Forwarded 影响"
        );
        Assertions.assertEquals(
                "127.0.0.1",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=203.0.113.9", "proxy.example"),
                "非法的 X-Forwarded-For 必须 fail-closed 回退对端地址"
        );
        Assertions.assertEquals(
                "127.0.0.1",
                ProxyHeaderResolver.ClientIpResolver.resolve(peer("127.0.0.1"), "for=127.0.0.1, for=::1", null),
                "全部为回环节点时回退对端回环地址"
        );
    }

    private static SocketAddress peer(String ip) {
        return new InetSocketAddress(InetAddresses.forString(ip), 12345);
    }

    /**
     * T6：超 10MB 帧、64 位负长度、非法分片重置均由 WS 解码器协议错误关闭，不进入消息处理
     */
    @Test
    void testWebSocketWireFormatProtocolErrorsCloseChannel() {
        TestServer server = newTestServer(new RecordingDelegate());
        byte[][] malformed = {
                maskedFrame(0x1, 10L * 1024 * 1024 + 1),
                maskedFrame(0x1, -1L),
                new byte[] {
                (byte) 0x01,
                (byte) 0x80,
                MASK[0],
                MASK[1],
                MASK[2],
                MASK[3],
                (byte) 0x81,
                (byte) 0x80,
                MASK[0],
                MASK[1],
                MASK[2],
                MASK[3]
        }
        };
        for (byte[] frame : malformed) {
            EmbeddedChannel ch = openWebSocket(server);
            try {
                ch.writeInbound(Unpooled.wrappedBuffer(frame));
            } catch (io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException expected) {
                // 4.1.x 的 EmbeddedChannel 会把 pipeline 记录的协议异常在 writeInbound 末尾重抛
            }
            ch.runPendingTasks();
            Assertions.assertFalse(ch.isActive(), "畸形 WS wire-format 必须关闭连接, frame=" + Arrays.toString(frame));
            ByteBuf close = ch.readOutbound();
            if (close != null) {
                close.release();
            }
            ch.finishAndReleaseAll();
        }
    }
}
