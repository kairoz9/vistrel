package kairo.vistrel.streaming.signaling;

import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.endpoints.AuthHttpEndpoint;
import kairo.vistrel.streaming.http.endpoints.HttpEndpoints;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 嵌入式信令服务行为测试：协商、消息分发、会话抢占与生命周期
 */
class SignalingServerTest extends SignalingTestSupport {
    @Test
    void testSecondAuthenticatedOfferPreemptsFirstSessionWith4001() {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");

        EmbeddedChannel first = openWebSocket(server);
        sendOffer(first);
        ByteBuf answer = first.readOutbound();
        Assertions.assertNotNull(answer, "首会话合法 offer 应收到 answer");
        answer.release();

        EmbeddedChannel second = openWebSocket(server);
        sendOffer(second);
        ByteBuf secondAnswer = second.readOutbound();
        Assertions.assertNotNull(secondAnswer, "第二会话同样应协商成功");
        secondAnswer.release();

        ByteBuf preempted = first.readOutbound();
        Assertions.assertNotNull(preempted, "旧会话应收到抢占关闭帧");
        Assertions.assertEquals(0x88, preempted.readUnsignedByte(), "应为 FIN+Close opcode");
        // 长度字节
        preempted.readUnsignedByte();
        Assertions.assertEquals(4001, preempted.readUnsignedShort(), "抢占关闭状态码必须是 4001");
        preempted.release();
        Assertions.assertFalse(first.isActive(), "被抢占的旧会话应已断连");
    }

    @Test
    void testTextInputForwardsToRegisteredSinkWhenAuthenticated() {
        List<String> received = new CopyOnWriteArrayList<>();
        TestServer server = newTestServer(new RecordingDelegate(), received::add);
        setPassword("pass123");

        EmbeddedChannel ch = authenticatedWebSocket(server);
        String payload = "{\"type\":\"text_input\",\"text\":\"你好\"}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(payload)));
        Assertions.assertEquals(List.of("你好"), received, "已认证会话的输入文本必须送达注册的接收器");
        ch.finishAndReleaseAll();
    }

    /**
     * 换档推送：Answer 携带显示几何初值，只有几何实际变化的唤醒才下发
     */
    @Test
    void testTierChangePushesDisplayGeometry() throws Exception {
        java.util.concurrent.CountDownLatch askLatch = new java.util.concurrent.CountDownLatch(1);
        ProfileCoordinator worker = newWorker(new ProfileCoordinator.ContentSnapshot(3840, 2160, 60, false, 0), new RecordingWorkerListener(), (
                                                                                                                                                       width,
                                                                                                                                                       height,
                                                                                                                                                       fps,
                                                                                                                                                       bpp
                                                                                                                                               ) -> {
            askLatch.countDown();
            return "{\"width\":1280,\"height\":720,\"fps\":60,\"bpp\":0.1,\"bitrate\":2000000}";
        });
        worker.start();
        TestServer server = newTestServer(new RecordingDelegate(), worker, text -> {});
        setPassword("pass123");

        EmbeddedChannel ch = openWebSocket(server);
        sendOffer(ch);
        ByteBuf answer = ch.readOutbound();
        Assertions.assertNotNull(answer, "合法 offer 应收到 answer");
        answer.release();
        // 初值随 Answer 下发：会话建立的唤醒与初值等值，不得重复推送
        ch.runPendingTasks();
        Assertions.assertNull(ch.readOutbound(), "Answer 已携带初值，会话建立不得重复推送");

        String settings = "{\"type\":\"settings\",\"viewport\":{\"width\":1280,\"height\":720}}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(settings)));
        Assertions.assertTrue(askLatch.await(2, TimeUnit.SECONDS), "视口变更必须触达后台 ask");

        String json = awaitDisplayGeometryPush(ch);
        Assertions.assertNotNull(json, "换档落账后必须主动推送显示几何");
        Assertions.assertTrue(
                json.contains("\"width\":1280") && json.contains("\"height\":720"),
                "推送必须携带新显示几何，实际 " + json
        );
        ch.finishAndReleaseAll();
        worker.shutdown();
    }

    @Test
    void testWebSocketFragmentationAndDefensiveJson() throws Exception {
        RecordingDelegate rec = new RecordingDelegate();
        TestServer server = newTestServer(rec, newWorker(null, null, SignalingServerTest::nullApplier), text -> {});
        // 用 0 让系统分配空闲端口：并行的测试任务（多版本）不会互相抢端口
        server.start("0.0.0.0", 0);
        int port = server.boundPort();

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            java.io.OutputStream out = socket.getOutputStream();
            java.io.InputStream in = socket.getInputStream();
            // 1. WebSocket 升级握手
            String handshake = "GET /ws HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:"
                    + port
                    + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Protocol: vistrel, "
                    + auth.issueToken()
                    + "\r\n\r\n";
            out.write(handshake.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            byte[] respBuf = new byte[1024];
            int read = in.read(respBuf);
            String respStr = new String(respBuf, 0, read, StandardCharsets.ISO_8859_1);
            Assertions.assertTrue(
                    respStr.startsWith("HTTP/1.1 101 Switching Protocols"),
                    "必须响应 101 Switching Protocols"
            );
            // 2. 构造 3KB+ 巨型 Offer 模拟真实 SDP 体量
            StringBuilder bigSdp = new StringBuilder("v=0\\r\\no=- 123456 2 IN IP4 127.0.0.1\\r\\n");
            for (int i = 0; i < 60; i++) {
                bigSdp
                    .append("a=candidate:")
                    .append(i)
                    .append(" 1 UDP 2130706431 192.168.1.")
                    .append(i)
                    .append(" 5000 typ host\\r\\n");
            }
            String offerPayload = "{\"type\":\"offer\",\"password\":\"pass123\",\"bpp\":0.2,"
                    + "\"sdp\":{\"type\":\"offer\",\"sdp\":\""
                    + bigSdp
                    + "\"}}";
            // 3. 模拟跨 TCP 包分片到达 (拆成 3 段依次写入)
            byte[] fullFrame = maskedTextFrame(offerPayload);
            out.write(fullFrame, 0, 500);
            out.flush();
            Thread.sleep(30);
            out.write(fullFrame, 500, 1200);
            out.flush();
            Thread.sleep(30);
            out.write(fullFrame, 1700, fullFrame.length - 1700);
            out.flush();

            Assertions.assertTrue(
                    rec.offerLatch.await(3, TimeUnit.SECONDS),
                    "服务端应通过 ByteToMessageDecoder 成功拼接跨 TCP 包的大帧 Offer"
            );
            Assertions.assertNotNull(rec.offerSdp.get());
            Assertions.assertTrue(rec.offerSdp.get().contains("candidate:59"), "重组后的 SDP 应完整无缺");
            // 4. 发送非 JSON 对象消息，连接应防御性存活
            out.write(maskedTextFrame("\"zf\""));
            out.flush();
            Thread.sleep(50);
            Assertions.assertTrue(socket.isConnected() && !socket.isClosed(), "非法非 JSON 消息应防御性忽略，连接保持存活");
        } finally {
            server.stop();
        }
    }

    /**
     * 协商拒绝必须保留 retryable 语义：不可重试的拒绝不得被当成可恢复错误，且不得落账档位
     */
    @Test
    void testOfferErrorIsForwardedVerbatim() {
        RecordingDelegate rec = new RecordingDelegate();
        RecordingWorkerListener listener = new RecordingWorkerListener();
        ProfileCoordinator.ContentSnapshot snapshot = new ProfileCoordinator.ContentSnapshot(1920, 1080, 60, true, 60);
        TestServer server =
                newTestServer(rec, newWorker(snapshot, listener, SignalingServerTest::nullApplier), text -> {});
        setPassword("pass123");
        rec.rejectNextOffer = true;

        EmbeddedChannel ch = openWebSocket(server);
        sendOffer(ch);
        ByteBuf frame = ch.readOutbound();
        Assertions.assertNotNull(frame, "拒绝必须回结构化错误帧");
        String json = frame.toString(StandardCharsets.UTF_8);
        frame.release();
        Assertions.assertTrue(json.contains("\"type\":\"error\""), "必须是 error 帧，实际 " + json);
        Assertions.assertTrue(json.contains("\"retryable\":false"), "可重试语义必须透传，实际 " + json);
        Assertions.assertTrue(listener.applied.isEmpty(), "拒绝不得落账档位");
        ch.finishAndReleaseAll();
    }

    /**
     * 内容驱动的 offer 规划：客户端不发几何——目标 = 内容快照 × 视口上限 × 配置帧率（VSync 夹低）；
     * Answer 由协调器落账（基线种入 + 初始档位广播）
     */
    @Test
    void testOfferWithoutGeometryPlansFromContentSnapshot() {
        RecordingDelegate rec = new RecordingDelegate();
        RecordingWorkerListener listener = new RecordingWorkerListener();
        ProfileCoordinator.ContentSnapshot snapshot = new ProfileCoordinator.ContentSnapshot(2560, 1440, 260, true, 165);
        TestServer server =
                newTestServer(rec, newWorker(snapshot, listener, SignalingServerTest::nullApplier), text -> {});
        setPassword("pass123");

        EmbeddedChannel ch = openWebSocket(server);
        String offer =
                "{\"type\":\"offer\",\"password\":\"pass123\",\"bpp\":0.15,"
                + "\"viewport\":{\"width\":2560,\"height\":1440},\"codec\":\"av1\",\"backend\":\"vulkan_video\",\"sdp\":{}}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(offer)));
        ByteBuf answer = ch.readOutbound();
        Assertions.assertNotNull(answer, "合法 offer 应收到 answer");
        answer.release();

        Assertions.assertNotNull(rec.offerTarget.get(), "委托必须收到服务端规划的目标档位");
        int[] target = rec.offerTarget.get();
        // 快照 Unlimited(260)→240 再被 VSync 夹到 165；视口物理像素 2560×1440 与内容一致不缩放
        Assertions.assertArrayEquals(new int[] {2560, 1440, 165}, target, "几何与帧率必须来自内容侧而非客户端");
        Assertions.assertEquals(0.15, rec.offerBpp.get(), 1e-9, "bpp 原样进入协商");
        Assertions.assertEquals("av1", rec.offerCodec.get(), "codec 偏好原样进入协商");
        Assertions.assertEquals("vulkan_video", rec.offerBackend.get(), "后端偏好原样进入协商");
        // Answer 落账：委托返回的 fake answer（1920×1080@60，nvenc）成为生效基线并广播
        Assertions.assertEquals(
                new SessionServer.Tier(1920, 1080, 60, 0.1),
                listener.applied.get(0),
                "Answer 必须经协调器落账广播初始档位（含后端身份透传）"
        );
        ch.finishAndReleaseAll();
    }

    /**
     * settings 状态同步：视口字段入协调器作自动上限输入，不产生任何回执帧；
     * 上限效果以随后的 offer 规划结果观察
     */
    @Test
    void testSettingsViewportForwardsWithoutReply() {
        RecordingDelegate rec = new RecordingDelegate();
        ProfileCoordinator.ContentSnapshot snapshot = new ProfileCoordinator.ContentSnapshot(3840, 2160, 60, false, 0);
        TestServer server = newTestServer(rec, newWorker(
                snapshot,
                new RecordingWorkerListener(),
                SignalingServerTest::nullApplier
        ), text -> {});
        setPassword("pass123");

        EmbeddedChannel ch = authenticatedWebSocket(server);
        // 预拆分拼接：长字符串携带转义引号时格式化器再拆分会破坏转义，故手动拆成两段字面量
        String payload = "{\"type\":\"settings\",\"bpp\":0.1,\"viewport\":{\"width\":1440," + "\"height\":810}}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(payload)));
        Assertions.assertNull(ch.readOutbound(), "视口同步不得产生回执帧");
        // 首个 offer 未带视口：4K 全量；settings 同步视口后：重规划被夹到 1440×810
        String secondOffer = "{\"type\":\"offer\",\"password\":\"pass123\",\"bpp\":0.1,\"sdp\":{}}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(secondOffer)));
        ByteBuf answer = ch.readOutbound();
        Assertions.assertNotNull(answer, "重协商应收到 answer");
        answer.release();
        Assertions.assertEquals(2, rec.offerTargets.size(), "两次 offer 都应到达委托方");
        Assertions.assertArrayEquals(new int[] {3840, 2160, 60}, rec.offerTargets.get(0), "视口未上报时按内容全量");
        Assertions.assertArrayEquals(new int[] {1440, 810, 60}, rec.offerTargets.get(1), "视口上限必须参与重规划");
        ch.finishAndReleaseAll();
    }

    /**
     * settings 的 BPP 字段在已协商会话上直达协调器做后台阻塞 ask；信令不直接回帧
     */
    @Test
    void testSettingsBppForwardsWithoutInlineReply() throws Exception {
        RecordingDelegate rec = new RecordingDelegate();
        java.util.concurrent.CountDownLatch askLatch = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<String> seenRequest = new AtomicReference<>();
        ProfileCoordinator worker = newWorker(null, new RecordingWorkerListener(), (w, h, f, b) -> {
            seenRequest.set(w + "x" + h + "@" + f + " bpp=" + b);
            askLatch.countDown();
            return "{\"width\":1920,\"height\":1080,\"fps\":60,\"bpp\":0.25,\"bitrate\":4000000}";
        });
        worker.start();
        TestServer server = newTestServer(rec, worker, text -> {});
        setPassword("pass123");

        EmbeddedChannel ch = authenticatedWebSocket(server);
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame("{\"type\":\"settings\",\"bpp\":0.25}")));
        Assertions.assertNull(ch.readOutbound(), "BPP 变更不产生内联回帧");
        Assertions.assertTrue(askLatch.await(2, TimeUnit.SECONDS), "BPP 变更必须触达协调器的阻塞 ask");
        Assertions.assertEquals("1920x1080@60 bpp=0.25", seenRequest.get(), "BPP 直达协调器");
        ch.finishAndReleaseAll();
        worker.shutdown();
    }

    /**
     * 未协商时 settings 只同步视口，BPP 字段忽略不转发——offer 自带 bpp，
     * 会话建立即生效；既不拒绝也不产生回执
     */
    @Test
    void testSettingsBppIgnoredBeforeNegotiation() {
        RecordingDelegate rec = new RecordingDelegate();
        rec.failNextOffer = true;
        AtomicReference<String> seenRequest = new AtomicReference<>();
        ProfileCoordinator worker = newWorker(null, new RecordingWorkerListener(), (w, h, f, b) -> {
            seenRequest.set(w + "x" + h + "@" + f + " bpp=" + b);
            return null;
        });
        TestServer server = newTestServer(rec, worker, text -> {});
        setPassword("pass123");

        EmbeddedChannel ch = openWebSocket(server);
        // 认证随 offer 完成：先发一次注定失败的 offer（认证已过、协商未成）
        ch.writeInbound(Unpooled.wrappedBuffer(
                maskedTextFrame("{\"type\":\"offer\",\"password\":\"pass123\",\"sdp\":{}}")
        ));
        ByteBuf failed = ch.readOutbound();
        Assertions.assertNotNull(failed, "协商失败应回错误帧");
        failed.release();

        String payload = "{\"type\":\"settings\",\"bpp\":0.25,\"viewport\":{\"width\":1280," + "\"height\":720}}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(payload)));
        Assertions.assertNull(ch.readOutbound(), "忽略不产生回执帧");
        // 视口仍已入档：随后的 offer 规划被夹到 1280×720（无快照回退 1080p60 为底）
        String secondOffer = "{\"type\":\"offer\",\"password\":\"pass123\",\"bpp\":0.1,\"sdp\":{}}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(secondOffer)));
        ByteBuf answer = ch.readOutbound();
        Assertions.assertNotNull(answer, "重协商应收到 answer");
        answer.release();
        Assertions.assertArrayEquals(new int[] {1280, 720, 60}, rec.offerTarget.get(), "未协商时视口仍须同步");
        Assertions.assertNull(seenRequest.get(), "未协商时 BPP 不得触达 ask");
        ch.finishAndReleaseAll();
    }

    /**
     * 会话启停由信令层驱动：WS 关闭必须通知委托方（Java 侧据此停采集/音频/输入）
     */
    @Test
    void testChannelCloseNotifiesDelegateOnce() {
        RecordingDelegate rec = new RecordingDelegate();
        TestServer server = newTestServer(rec);
        setPassword("pass123");

        EmbeddedChannel ch = authenticatedWebSocket(server);
        ch.finishAndReleaseAll();
        Assertions.assertEquals(1, rec.closeCount.get(), "WS 关闭必须恰好通知一次会话终结");
    }

    @Test
    void testSessionListenersObserveLifecycleWithExceptionIsolation() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        SignalingServer.SignalingSessionListener failing = new SignalingServer.SignalingSessionListener() {
            @Override
            public void onSessionActivated(String owner) {
                throw new IllegalStateException("listener boom");
            }

            @Override
            public void onSessionClosed(String owner) {
                throw new IllegalStateException("listener boom");
            }
        };
        SignalingServer.SignalingSessionListener recording = new SignalingServer.SignalingSessionListener() {
            @Override
            public void onSessionActivated(String owner) {
                events.add("activated");
            }

            @Override
            public void onSessionClosed(String owner) {
                events.add("closed");
            }
        };
        TestServer server = newRouteServer(List.of(), auth, List.of(failing, recording));
        server.start("127.0.0.1", 0);
        try {
            EmbeddedChannel first = authenticatedWebSocket(server);
            Assertions.assertEquals(List.of("activated"), events, "认证成功应通知活跃会话激活，前序监听器异常不得中断后续");
            EmbeddedChannel second = authenticatedWebSocket(server);
            Assertions.assertEquals(
                    List.of("activated", "closed", "activated"),
                    events,
                    "抢占必须先关闭旧会话再激活新会话，且关闭事件不得因连接收尾重复"
            );
            first.finishAndReleaseAll();
            second.finishAndReleaseAll();
            Assertions.assertEquals(List.of("activated", "closed", "activated", "closed"), events, "活跃连接收尾必须报告关闭");
        } finally {
            server.stop();
        }
    }

    /**
     * 会话访问令牌：口令换令牌后由 WS 与 HTTP 携带；抢占与断开即时吊销
     */
    @Test
    void testSessionTokenIssuedOnAuthAndRevokedOnPreemptAndClose() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        TestServer server = newRouteServer(
                List.of(HttpRoute
                    .get("/api/token", request -> new HttpResponse.Bytes(
                            HttpResponseStatus.OK,
                            "text/plain; charset=utf-8",
                            "valid".getBytes(StandardCharsets.UTF_8)
                    ))
                    .with(new HttpEndpoints.AuthMiddleware())
                ),
                auth,
                List.of()
        );
        setPassword("pass123");

        String firstToken = auth.issueToken();
        EmbeddedChannel first = openWebSocket(server, firstToken);
        sendOffer(first);
        ByteBuf firstAnswer = first.readOutbound();
        firstAnswer.release();
        Assertions.assertTrue(httpGetWithToken(server, firstToken).endsWith("valid"), "认证成功后的令牌应可调用受保护接口");
        Assertions.assertTrue(httpGetWithToken(server, "wrong").startsWith("HTTP/1.1 401"), "错误令牌不得通过");

        String secondToken = auth.issueToken();
        EmbeddedChannel second = openWebSocket(server, secondToken);
        sendOffer(second);
        ByteBuf secondAnswer = second.readOutbound();
        secondAnswer.release();
        Assertions.assertNotEquals(firstToken, secondToken, "每次认证应签发新令牌");
        Assertions.assertTrue(httpGetWithToken(server, firstToken).startsWith("HTTP/1.1 401"), "抢占后旧会话令牌必须失效");
        Assertions.assertTrue(httpGetWithToken(server, secondToken).endsWith("valid"));

        first.finishAndReleaseAll();
        first.runPendingTasks();
        Assertions.assertTrue(httpGetWithToken(server, secondToken).endsWith("valid"), "被抢占连接收尾不得吊销新会话令牌");

        second.close();
        second.runPendingTasks();
        Assertions.assertTrue(httpGetWithToken(server, secondToken).startsWith("HTTP/1.1 401"), "连接断开后令牌必须失效");
        second.finishAndReleaseAll();
    }
}
