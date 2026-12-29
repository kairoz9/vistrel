package kairo.vistrel.streaming.signaling;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.endpoints.AccessTokens;
import kairo.vistrel.streaming.http.endpoints.AuthHttpEndpoint;
import kairo.vistrel.streaming.http.endpoints.DownloadHttpEndpoint;
import kairo.vistrel.streaming.http.endpoints.HttpEndpoints;
import kairo.vistrel.streaming.http.ChannelPipelineFactory;
import kairo.vistrel.streaming.http.EmbeddedHttpServer;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteHandler;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 嵌入式 HTTP/WS 与信令全栈行为测试：socket 级跨包重组 + EmbeddedChannel 直驱的
 * 鉴权失败 / 4001 抢占 / 403 静态防护路径（无需端口与 Native 库）
 */
class SignalingServerTest {
    private static final byte[] MASK = {0x12, 0x34, 0x56, 0x78};
    @TempDir
    Path tempDir;

    /**
     * 手搓带掩码的客户端 text 帧（对撞 oracle，协议知识不与被测代码共享）
     */
    private static byte[] maskedTextFrame(String payload) {
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81);
        if (payloadBytes.length <= 125) {
            frame.write(0x80 | payloadBytes.length);
        } else if (payloadBytes.length <= 65535) {
            frame.write(0x80 | 126);
            frame.write((payloadBytes.length >> 8) & 0xFF);
            frame.write(payloadBytes.length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                frame.write((payloadBytes.length >> (8 * i)) & 0xFF);
            }
        }
        frame.write(MASK[0]);
        frame.write(MASK[1]);
        frame.write(MASK[2]);
        frame.write(MASK[3]);
        for (int i = 0; i < payloadBytes.length; i++) {
            frame.write(payloadBytes[i] ^ MASK[i % 4]);
        }
        return frame.toByteArray();
    }

    /**
     * 记录型假委托：纯协议三方法——offer 的规划结果与 Answer JSON、连接关闭可断言。
     * 视口 / BPP / Answer 落账的效果经注入协调器观察
     */
    private static final class RecordingDelegate implements SignalingDelegate {
        final AtomicReference<String> offerSdp = new AtomicReference<>(null);
        final AtomicReference<int[]> offerTarget = new AtomicReference<>(null);
        final AtomicReference<Double> offerBpp = new AtomicReference<>(null);
        final AtomicReference<String> offerCodec = new AtomicReference<>(null);
        final AtomicReference<String> offerBackend = new AtomicReference<>(null);
        final List<int[]> offerTargets = new CopyOnWriteArrayList<>();
        final CountDownLatch offerLatch = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger closeCount = new java.util.concurrent.atomic.AtomicInteger();
        /**
         * 置位后下一次 onOffer 返回 null（协商失败但认证已通过）
         */
        volatile boolean failNextOffer;
        /**
         * 置位后下一次 onOffer 返回不可重试的结构化拒绝
         */
        volatile boolean rejectNextOffer;

        @Override
        public NativeResult onOffer(
                String offerSdpJson,
                int width,
                int height,
                int fps,
                double bpp,
                String codec,
                String backend
        ) {
            offerSdp.set(offerSdpJson);
            offerTarget.set(new int[] {width, height, fps});
            offerTargets.add(new int[] {width, height, fps});
            offerBpp.set(bpp);
            offerCodec.set(codec);
            offerBackend.set(backend);
            offerLatch.countDown();
            if (failNextOffer) {
                failNextOffer = false;
                return null;
            }
            if (rejectNextOffer) {
                rejectNextOffer = false;
                return NativeResult.error(false, "指定的 codec 不可行");
            }
            // 合法 JSON：信令层会把它交给协调器落账（预拆分拼接防格式化器拆坏转义）
            return NativeResult.ok(JsonParser.parseString(
                    "{\"width\":1920,\"height\":1080,\"fps\":60,\"bpp\":0.1,"
                    + "\"bitrate\":4000000,\"codec\":\"H264\",\"backend\":\"nvenc\"}"
            ));
        }

        @Override
        public void onIceCandidate(String candidateJson) {}

        @Override
        public void onSessionClosed() {
            closeCount.incrementAndGet();
        }
    }

    private final AtomicReference<String> password = new AtomicReference<>("");
    private final AuthHttpEndpoint auth = new AuthHttpEndpoint(password::get);

    @BeforeEach
    @AfterEach
    void resetStaticTokens() {
        AccessTokens.rotateKey();
    }

    private void setPassword(String newPassword) {
        password.set(newPassword.trim());
    }

    /**
     * 测试宿主：信令会话协调 + 嵌入式 Netty HTTP/WS 服务，共用同一套 pipeline 工厂
     */
    private static final class TestServer {
        private final SignalingServer signaling;
        private final EmbeddedHttpServer http;
        private final java.util.function.Supplier<ChannelHandler[]> handlerFactory;

        TestServer(
                SignalingDelegate delegate,
                ProfileCoordinator worker,
                java.util.function.Consumer<String> textInput,
                List<SignalingServer.SignalingSessionListener> listeners,
                HttpRouteTable routeTable
        ) {
            signaling = new SignalingServer(delegate, worker, textInput, listeners);
            ChannelPipelineFactory pipelineFactory = new ChannelPipelineFactory(routeTable);
            handlerFactory = () -> pipelineFactory.pipeline(signaling);
            http = new EmbeddedHttpServer(handlerFactory, signaling::closeActiveSession);
        }

        ChannelHandler[] newChannelHandler() {
            return handlerFactory.get();
        }

        void start(String bindAddress, int port) throws Exception {
            http.start(bindAddress, port);
        }

        int boundPort() {
            return http.boundPort();
        }

        boolean isRunning() {
            return http.isRunning();
        }

        void stopAccepting() {
            http.stopAccepting();
        }

        void stop() {
            http.stop();
        }

        void pushEvent(ClientEvent event) {
            signaling.pushEvent(event);
        }
    }

    /**
     * 测试用信令服务：空协调器（未喂内容快照时按回退档位规划）与空文本出口
     */
    private TestServer newTestServer(SignalingDelegate delegate) {
        return newTestServer(delegate, new ProfileCoordinator(null), text -> {});
    }

    private TestServer newTestServer(SignalingDelegate delegate, java.util.function.Consumer<String> textInput) {
        return newTestServer(delegate, new ProfileCoordinator(null), textInput);
    }

    private TestServer newTestServer(
            SignalingDelegate delegate,
            ProfileCoordinator worker,
            java.util.function.Consumer<String> textInput
    ) {
        return new TestServer(
                delegate,
                worker,
                textInput,
                List.of(),
                HttpEndpoints.assemble(auth, new DownloadHttpEndpoint(List.of(() -> tempDir)))
        );
    }

    /**
     * 唤醒时读当下状态（生效档位）
     */
    private static final class RecordingWorkerListener implements Runnable {
        final List<SessionServer.Tier> applied = new CopyOnWriteArrayList<>();
        private volatile ProfileCoordinator worker;

        void attach(ProfileCoordinator worker) {
            this.worker = worker;
        }

        @Override
        public void run() {
            SessionServer.SessionState state = worker.current();
            if (state != null && state.phase() == SessionServer.Phase.STREAMING) {
                applied.add(state.tier());
            }
        }
    }

    /**
     * 经 EmbeddedChannel 完成 WebSocket 升级握手，返回已就绪的通道
     */
    private EmbeddedChannel openWebSocket(TestServer server) {
        return openWebSocket(server, auth.issueToken());
    }

    private static EmbeddedChannel openWebSocket(TestServer server, String token) {
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        String handshake = "GET /ws HTTP/1.1\r\n"
                + "Host: embedded\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Protocol: vistrel, "
                + token
                + "\r\n\r\n";
        ch.writeInbound(Unpooled.wrappedBuffer(handshake.getBytes(StandardCharsets.ISO_8859_1)));
        ByteBuf resp = ch.readOutbound();
        Assertions.assertNotNull(resp, "握手必须产生 101 响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        Assertions.assertTrue(response.startsWith("HTTP/1.1 101 Switching Protocols"), response);
        Assertions.assertTrue(hasHeader(response, "sec-websocket-protocol: vistrel"), response);
        resp.release();
        return ch;
    }

    private static void sendOffer(EmbeddedChannel ch) {
        sendOffer(ch, null);
    }

    private static void sendOffer(EmbeddedChannel ch, String backend) {
        String offer = "{\"type\":\"offer\",\"bpp\":0.15,\"sdp\":{}"
                + (backend != null ? ",\"backend\":\"" + backend + "\"" : "")
                + "}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(offer)));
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

    /**
     * 以自定义 Host / Origin 头做一次握手，返回响应首行文本
     */
    private String handshakeWith(TestServer server, String hostHeader, String originHeader) {
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        String handshake = "GET /ws HTTP/1.1\r\n"
                + "Host: "
                + hostHeader
                + "\r\n"
                + (originHeader == null ? "" : "Origin: " + originHeader + "\r\n")
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Protocol: vistrel, "
                + auth.issueToken()
                + "\r\n\r\n";
        ch.writeInbound(Unpooled.wrappedBuffer(handshake.getBytes(StandardCharsets.ISO_8859_1)));
        ByteBuf resp = ch.readOutbound();
        Assertions.assertNotNull(resp, "握手必须产生响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        ch.finishAndReleaseAll();
        return response;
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

    /**
     * 等待异步 HTTP 路由把响应写回 EmbeddedChannel 的事件循环
     */
    private static ByteBuf awaitResponse(EmbeddedChannel ch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (; ; ) {
            ch.runPendingTasks();
            ByteBuf resp = ch.readOutbound();
            if (resp != null) {
                return resp;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            Thread.yield();
        }
    }

    /**
     * 以普通 GET 访问指定路径，返回完整响应文本
     */
    private static String httpGet(TestServer server, String uri) {
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("GET " + uri + " HTTP/1.1\r\nHost: embedded\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "GET 必须产生响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        ch.finishAndReleaseAll();
        return response;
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

    /**
     * 开好 WebSocket 并完成认证，返回已就绪的通道（Answer 已消费）
     */
    private record AuthSession(EmbeddedChannel channel, String token) {}

    private EmbeddedChannel authenticatedWebSocket(TestServer server) {
        return authenticatedSession(server).channel();
    }

    private AuthSession authenticatedSession(TestServer server) {
        String token = auth.issueToken();
        EmbeddedChannel ch = openWebSocket(server, token);
        sendOffer(ch);
        ByteBuf answer = ch.readOutbound();
        Assertions.assertNotNull(answer);
        answer.release();
        return new AuthSession(ch, token);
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

    @Test
    void testInvalidTokenRejectedOnWebSocketUpgrade() {
        List<String> received = new CopyOnWriteArrayList<>();
        TestServer server = newTestServer(new RecordingDelegate(), received::add);
        setPassword("pass123");

        String handshake =
                "GET /ws HTTP/1.1\r\n"
                + "Host: embedded\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Protocol: vistrel, wrong-token\r\n\r\n";
        String response = httpRaw(server, handshake);
        Assertions.assertTrue(response.startsWith("HTTP/1.1 401"), "无效令牌的升级必须 401: " + response);
        Assertions.assertTrue(received.isEmpty(), "未认证会话的输入文本必须丢弃");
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

    /**
     * 轮询泵送嵌入式事件循环直到收到 display_geometry 推送帧（上限 2 秒）
     */
    private static String awaitDisplayGeometryPush(EmbeddedChannel ch) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            ch.runPendingTasks();
            ByteBuf frame;
            while ((frame = ch.readOutbound()) != null) {
                String json = frame.toString(StandardCharsets.UTF_8);
                frame.release();
                if (json.contains("\"type\":\"display_geometry\"")) {
                    return json;
                }
            }
            Thread.sleep(10);
        }
        return null;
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
     * 探测该端口是否仍会被服务：连上就发一个 HTTP 请求，读不到任何字节（含被拒 / 立即断开）即视为已关
     *
     * @param port 目标端口
     * @return 收到任何响应字节时为 {@code true}
     */
    private static boolean servedAfterShutdown(int port) throws IOException {
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress("127.0.0.1", port), 200);
            probe.setSoTimeout(500);
            probe.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            probe.getOutputStream().flush();
            return probe.getInputStream().read() >= 0;
        } catch (IOException refusedOrReset) {
            return false;
        }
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

    @Test
    void testStaticFilesServedThroughBuiltInFallbackRoute() {
        TestServer server = newRouteServer(List.of());
        String served = httpGet(server, "/probe.json?cache=1");
        Assertions.assertTrue(served.startsWith("HTTP/1.1 200 OK"), "静态资源应经内置兜底路由返回 200: " + served);
        Assertions.assertTrue(
                hasHeader(served, "Content-Type: application/json"),
                "静态资源 Content-Type 必须按扩展名推导: " + served
        );
        Assertions.assertTrue(served.endsWith("{\"probe\":true}\n"), "静态资源响应体必须原样返回: " + served);

        String missing = httpGet(server, "/definitely-missing.json");
        Assertions.assertTrue(missing.startsWith("HTTP/1.1 404"), "不存在的静态资源必须 404: " + missing);

        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> newRouteServer(List.of(HttpRoute.fallback(request -> new HttpResponse.Error(
                        HttpResponseStatus.NOT_FOUND
                )))),
                "内置静态兜底路由已占用，功能兜底路由必须在装配期拒绝"
        );
    }

    @Test
    void testStaticFileDirectoryTraversalBlocked() {
        TestServer server = newTestServer(new RecordingDelegate());
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer("GET /../secret.txt HTTP/1.1\r\nHost: embedded\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp);
        Assertions.assertTrue(
                resp.toString(StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 403"),
                "目录穿越请求必须 403 Forbidden"
        );
        resp.release();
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
     * 构造已喂入内容快照的协调器：offer 规划与 settings 分发的观察点（不 start——
     * offer 落账在信令线程同步完成，BPP ask 场景自行 start）
     */
    private static ProfileCoordinator newWorker(
            ProfileCoordinator.ContentSnapshot snapshot,
            RecordingWorkerListener listener,
            ProfileCoordinator.Applier applier
    ) {
        ProfileCoordinator worker = new ProfileCoordinator(applier, listener);
        if (listener != null) {
            listener.attach(worker);
        }
        if (snapshot != null) {
            worker.onContentSnapshot(snapshot, 0L);
        }
        return worker;
    }

    /**
     * 恒返 null 的假 Applier：只观察规划与落账路径，不经真实编码 ask
     */
    private static String nullApplier(int width, int height, int fps, double bpp) {
        return null;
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

    /**
     * 按生产路径推送截图事件，读回 screenshot 事件 JSON
     */
    private static JsonObject publishAndReadDownloadEvent(TestServer server, EmbeddedChannel ws, Path file)
            throws Exception {
        String fileName = file.getFileName().toString();
        String downloadName = "vistrel-" + fileName;
        String url = DownloadHttpEndpoint.PATH_PREFIX + URLEncoder.encode(fileName, StandardCharsets.UTF_8);
        server.pushEvent(ClientEvent.Screenshot.of(downloadName, url));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        ByteBuf frame = null;
        while (frame == null && System.nanoTime() < deadline) {
            ws.runPendingTasks();
            frame = ws.readOutbound();
            if (frame == null) {
                Thread.sleep(10);
            }
        }
        Assertions.assertNotNull(frame, "下发截图通知后活跃会话必须收到 screenshot 事件");
        // 剥离服务端无掩码 WS 帧头
        int opcode = frame.readUnsignedByte() & 0x0F;
        Assertions.assertEquals(0x1, opcode, "screenshot 事件必须是 WebSocket 文本帧");
        int length = frame.readUnsignedByte() & 0x7F;
        if (length == 126) {
            length = frame.readUnsignedShort();
        } else if (length == 127) {
            length = (int) frame.readLong();
        }
        byte[] payload = new byte[length];
        frame.readBytes(payload);
        frame.release();
        return JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    /**
     * 原始 socket HTTP GET，读完整个响应
     */
    private static byte[] rawHttpGet(int port, String uri, String token) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            socket
                .getOutputStream()
                .write(("GET "
                        + uri
                        + " HTTP/1.1\r\nHost: 127.0.0.1:"
                        + port
                        + "\r\nAuthorization: Bearer "
                        + token
                        + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1)
                );
            socket.getOutputStream().flush();
            return socket.getInputStream().readAllBytes();
        }
    }

    private static int headerEnd(byte[] raw) {
        for (int i = 0; i <= raw.length - 4; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    @Test
    void testDownloadEventPushesRelativeUrlAndStreamsFileWithBearer() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        server.start("127.0.0.1", 0);
        EmbeddedChannel ws = null;
        try {
            AuthSession session = authenticatedSession(server);
            ws = session.channel();
            String token = session.token();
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

            byte[] raw = rawHttpGet(server.boundPort(), url, token);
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
            Assertions.assertTrue(noAuth.startsWith("HTTP/1.1 401"), "缺少 Bearer 令牌必须 401: " + noAuth);
            String wrongAuth =
                    httpRaw(server, "GET "
                    + url
                    + " HTTP/1.1\r\nHost: embedded\r\nAuthorization: Bearer wrong\r\n\r\n");
            Assertions.assertTrue(wrongAuth.startsWith("HTTP/1.1 401"), "错误 Bearer 令牌必须 401: " + wrongAuth);
        } finally {
            if (ws != null) {
                ws.finishAndReleaseAll();
            }
            server.stop();
        }
    }

    private static String bearerGet(TestServer server, String uri, String token) {
        return httpRaw(
                server,
                "GET " + uri + " HTTP/1.1\r\nHost: embedded\r\nAuthorization: Bearer " + token + "\r\n\r\n"
        );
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

    @Test
    void testDownloadRevokedOnCloseAndPreemption() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession first = authenticatedSession(server);
        Path file = tempDir.resolve("preempt.png");
        Files.write(file, new byte[] {9, 8, 7});
        String url = publishAndReadDownloadEvent(server, first.channel(), file).get("url").getAsString();

        AuthSession second = authenticatedSession(server);
        try {
            String afterPreempt = bearerGet(server, url, first.token());
            Assertions.assertTrue(afterPreempt.startsWith("HTTP/1.1 401"), "被新 offer 抢占后旧令牌必须 401: " + afterPreempt);
            Assertions.assertTrue(bearerGet(server, url, second.token()).startsWith("HTTP/1.1 200 OK"), "新会话令牌应能下载");
        } finally {
            first.channel().finishAndReleaseAll();
            second.channel().finishAndReleaseAll();
        }
        String afterClose = bearerGet(server, url, second.token());
        Assertions.assertTrue(afterClose.startsWith("HTTP/1.1 401"), "会话关闭后令牌必须 401: " + afterClose);
    }

    @Test
    void testDownloadRejectsMissingAndUnsafeNames() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession session = authenticatedSession(server);
        try {
            String token = session.token();
            String prefix = DownloadHttpEndpoint.PATH_PREFIX;
            Assertions.assertTrue(httpGet(server, prefix + "shot.png").startsWith("HTTP/1.1 401"), "缺少 Bearer 令牌必须 401");
            Assertions.assertTrue(
                    bearerGet(server, prefix + "missing.png", token).startsWith("HTTP/1.1 404"),
                    "不存在的文件必须 404"
            );
            Assertions.assertTrue(
                    bearerGet(server, prefix + "%ZZ.png", token).startsWith("HTTP/1.1 404"),
                    "非法百分号编码必须 404"
            );
            Assertions.assertTrue(
                    bearerGet(server, prefix + "%2e%2e%2fsecret.png", token).startsWith("HTTP/1.1 404"),
                    "路径穿越必须 404"
            );
            Files.write(tempDir.resolve("archive.zip"), new byte[] {1, 2, 3});
            String zip = bearerGet(server, prefix + "archive.zip", token);
            Assertions.assertTrue(zip.startsWith("HTTP/1.1 200 OK"), "通用端点应支持其他文件类型: " + zip);
            Assertions.assertTrue(
                    hasHeader(zip, "Content-Type: application/octet-stream"),
                    "未知扩展名应回落 octet-stream: " + zip
            );
            String injected = bearerGet(server, prefix + "bad%22%0d%0aX-Injected%3a%201.png", token);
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
            String token = session.token();
            Path outside = outsideDir.resolve("secret.txt");
            Files.writeString(outside, "secret");
            Path escapingLink = tempDir.resolve("escaping.txt");
            Files.createSymbolicLink(escapingLink, outside);
            Assertions.assertTrue(
                    bearerGet(server, DownloadHttpEndpoint.PATH_PREFIX + "escaping.txt", token).startsWith(
                            "HTTP/1.1 404"
                    ),
                    "指向受控目录外的符号链接必须 404"
            );

            Path target = tempDir.resolve("real.txt");
            Files.writeString(target, "inside");
            Path internalLink = tempDir.resolve("internal.txt");
            Files.createSymbolicLink(internalLink, target);
            Assertions.assertTrue(
                    bearerGet(server, DownloadHttpEndpoint.PATH_PREFIX + "internal.txt", token).startsWith(
                            "HTTP/1.1 404"
                    ),
                    "目录内指向其它文件的符号链接必须 404"
            );
            Assertions.assertTrue(
                    bearerGet(server, DownloadHttpEndpoint.PATH_PREFIX + "real.txt", token).startsWith(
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
     * 自定义路由服务：内置路由 + 被测路由，无会话监听器
     */
    private TestServer newRouteServer(List<HttpRoute> routes) {
        return newRouteServer(routes, auth, List.of());
    }

    private TestServer newRouteServer(
            List<HttpRoute> routes,
            AuthHttpEndpoint auth,
            List<SignalingServer.SignalingSessionListener> listeners
    ) {
        return new TestServer(
                new RecordingDelegate(),
                new ProfileCoordinator(null),
                    text -> {},
                listeners,
                HttpEndpoints.assemble(
                        auth,
                        new DownloadHttpEndpoint(List.of(() -> tempDir)),
                        routes.toArray(HttpRoute[]::new)
                )
        );
    }

    /**
     * 发送任意方法请求并读取完整响应文本（无文件体请求）
     */
    private static String httpRequest(TestServer server, String method, String uri) {
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer((method + " " + uri + " HTTP/1.1\r\nHost: embedded\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "请求必须产生响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        ch.finishAndReleaseAll();
        return response;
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
                    return new HttpResponse.Bytes(
                            HttpResponseStatus.OK,
                            "text/plain; charset=utf-8",
                            request.path().getBytes(StandardCharsets.UTF_8)
                    );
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
                HttpRoute.getPrefix("/api/download/", request -> new HttpResponse.Bytes(
                        HttpResponseStatus.OK,
                        "text/plain; charset=utf-8",
                        "prefix".getBytes(StandardCharsets.UTF_8)
                )),
                HttpRoute.get("/api/download/special", request -> new HttpResponse.Bytes(
                        HttpResponseStatus.OK,
                        "text/plain; charset=utf-8",
                        "exact".getBytes(StandardCharsets.UTF_8)
                ))
        ));

        Assertions.assertTrue(httpGet(server, "/api/download/special").endsWith("exact"), "精确路由必须优先于前缀路由");
        Assertions.assertTrue(httpGet(server, "/api/download/other").endsWith("prefix"), "未命中精确路由时回落到前缀路由");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> newRouteServer(List.of(HttpRoute.post("/api/auth", request -> new HttpResponse.Bytes(
                        HttpResponseStatus.OK,
                        "text/plain; charset=utf-8",
                        "hijacked".getBytes(StandardCharsets.UTF_8)
                )))),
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
                () -> newRouteServer(java.util.Arrays.asList(HttpRoute.get("/api/a", noop), null)),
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
            return new HttpResponse.Bytes(
                    HttpResponseStatus.OK,
                    "text/plain; charset=utf-8",
                    "echoed".getBytes(StandardCharsets.UTF_8)
            );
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
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/x", request -> {
            invoked.incrementAndGet();
            return new HttpResponse.Bytes(
                    HttpResponseStatus.OK,
                    "text/plain; charset=utf-8",
                    "ok".getBytes(StandardCharsets.UTF_8)
            );
        })));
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

    private static String httpGetWithToken(TestServer server, String token) {
        return httpRaw(
                server,
                "GET /api/token HTTP/1.1\r\nHost: embedded\r\nAuthorization: Bearer " + token + "\r\n\r\n"
        );
    }

    private static String authPost(String password) {
        String body = "{\"password\":\"" + password + "\"}";
        return "POST /api/auth HTTP/1.1\r\nHost: embedded\r\nOrigin: http://embedded\r\n"
                + "Content-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length
                + "\r\n\r\n"
                + body;
    }

    private static String httpRaw(TestServer server, String requestText) {
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(requestText.getBytes(StandardCharsets.ISO_8859_1)));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "请求必须产生响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        ch.finishAndReleaseAll();
        return response;
    }

    private static boolean hasHeader(String response, String expected) {
        int colon = expected.indexOf(':');
        String name = expected.substring(0, colon).toLowerCase(Locale.ROOT);
        String value = expected.substring(colon);
        for (String line : response.split("\r\n")) {
            int lineColon = line.indexOf(':');
            if (lineColon >= 0
                    && line.substring(0, lineColon).toLowerCase(Locale.ROOT).equals(name)
                    && line.substring(lineColon).equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static String readHttpResponse(EmbeddedChannel ch) {
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "必须产生 HTTP 响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        return response;
    }

    /**
     * 构造带掩码的任意 WS 帧头，可指定 64 位长度（含负值/超限值）以探测解码器边界
     */
    private static byte[] maskedFrame(int opcode, long payloadLength) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        if (payloadLength >= 0 && payloadLength <= 125) {
            frame.write(0x80 | (int) payloadLength);
        } else if (payloadLength >= 0 && payloadLength <= 65535) {
            frame.write(0x80 | 126);
            frame.write((int) (payloadLength >> 8) & 0xFF);
            frame.write((int) payloadLength & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                frame.write((int) (payloadLength >> (8 * i)) & 0xFF);
            }
        }
        frame.write(MASK[0]);
        frame.write(MASK[1]);
        frame.write(MASK[2]);
        frame.write(MASK[3]);
        return frame.toByteArray();
    }

    /**
     * B1：Transfer-Encoding、TE+CL、重复 Content-Length 与解码失败必须在正文到达前 400，且不触达路由
     */
    @Test
    void testHttpRejectsTransferEncodingAndDecoderFailuresBeforeBody() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/x", request -> {
            invoked.incrementAndGet();
            return new HttpResponse.Bytes(HttpResponseStatus.OK, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
        })));

        Assertions.assertTrue(
                httpRaw(server, "POST /api/x HTTP/1.1\r\nHost: embedded\r\nTransfer-Encoding: chunked\r\n\r\n")
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "Transfer-Encoding 必须 400"
        );
        Assertions.assertTrue(
                httpRaw(
                        server,
                        "POST /api/x HTTP/1.1\r\nHost: embedded\r\nTransfer-Encoding: chunked\r\n" + "Content-Length: 0\r\n\r\n"
                )
                    .startsWith("HTTP/1.1 400 Bad Request"),
                "TE+CL 请求走私必须 400"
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
     * B1：chunked 头部到达后拒绝，不进入 15s 正文等待，也不残留定时器
     */
    @Test
    void testChunkedRequestRejectedWithoutBodyWait() {
        AtomicInteger invoked = new AtomicInteger();
        TestServer server = newRouteServer(List.of(HttpRoute.post("/api/x", request -> {
            invoked.incrementAndGet();
            return new HttpResponse.Bytes(HttpResponseStatus.OK, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
        })));
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(("POST /api/x HTTP/1.1\r\nHost: embedded\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        Assertions.assertTrue(readHttpResponse(ch).startsWith("HTTP/1.1 400 Bad Request"), "chunked 请求必须被拒绝");
        Assertions.assertEquals(-1, ch.runScheduledPendingTasks(), "拒绝后不得残留正文等待定时器");
        ch.advanceTimeBy(20, TimeUnit.SECONDS);
        ch.runScheduledPendingTasks();
        Assertions.assertEquals(0, invoked.get(), "chunked 请求不得触达路由");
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
            return new HttpResponse.Bytes(HttpResponseStatus.OK, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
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
     * 畸形升级请求（缺 vistrel 子协议、不支持的版本、非法方法、缺密钥）不得抢占活跃会话或吊销令牌
     */
    @Test
    void testMalformedWebSocketUpgradeDoesNotPreemptActiveSession() throws Exception {
        TestServer server = newTestServer(new RecordingDelegate());
        setPassword("pass123");
        AuthSession active = authenticatedSession(server);
        Path file = tempDir.resolve("active.png");
        Files.write(file, new byte[] {1, 2, 3});
        try {
            String token = active.token();
            String common =
                    "Host: embedded\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";
            List<String> malformed = List.of(
                    "GET /ws HTTP/1.1\r\n" + common + "Sec-WebSocket-Version: 13\r\n" + "Sec-WebSocket-Protocol: " + token + "\r\n\r\n",
                    "GET /ws HTTP/1.1\r\n"
                    + common
                    + "Sec-WebSocket-Version: 9\r\n"
                    + "Sec-WebSocket-Protocol: vistrel, "
                    + token
                    + "\r\n\r\n",
                    "POST /ws HTTP/1.1\r\n"
                    + common
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Protocol: vistrel, "
                    + token
                    + "\r\n\r\n",
                    "GET /ws HTTP/1.1\r\nHost: embedded\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: vistrel, "
                    + token
                    + "\r\n\r\n"
            );
            for (String request : malformed) {
                String response = httpRaw(server, request);
                Assertions.assertFalse(response.startsWith("HTTP/1.1 101"), "畸形升级不得握手成功: " + response);
                Assertions.assertTrue(active.channel().isActive(), "畸形升级不得抢占活跃会话");
                Assertions.assertNull(active.channel().readOutbound(), "活跃会话不得收到抢占关闭帧");
                Assertions.assertTrue(
                        bearerGet(server, DownloadHttpEndpoint.PATH_PREFIX + "active.png", token).startsWith(
                                "HTTP/1.1 200 OK"
                        ),
                        "畸形升级不得吊销活跃令牌"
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
        String malformed = "GET /ws HTTP/1.1\r\n"
                + "Host: embedded\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 9\r\n"
                + "Sec-WebSocket-Protocol: vistrel, "
                + auth.issueToken()
                + "\r\n\r\n";
        String response = httpRaw(server, malformed);
        Assertions.assertTrue(response.startsWith("HTTP/1.1 426 Upgrade Required"), "不支持的 WS 版本必须 426: " + response);
        Assertions.assertTrue(hasHeader(response, "sec-websocket-version: 13"), response);
        Assertions.assertTrue(handshakeWith(server, "embedded", null).startsWith("HTTP/1.1 101"), "畸形握手不得影响后续正常升级");
    }

    /**
     * T5：DefaultFileRegion 在写出失败（异步失败与同步抛出）时 refCnt 归零，连接关闭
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

    /**
     * L2：普通 HTTP 响应（含 403 拒绝）后不得附带 WebSocket Close 帧；服务端主动 WS 关闭帧不受影响
     */
    @Test
    void testPlainHttpResponseHasNoWebSocketCloseFrame() {
        TestServer server = newRouteServer(List.of(HttpRoute.get("/api/plain", request -> new HttpResponse.Bytes(
                HttpResponseStatus.OK,
                "text/plain; charset=utf-8",
                "ok".getBytes(StandardCharsets.UTF_8)
        ))));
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
        rejected.writeInbound(Unpooled.wrappedBuffer((
                "GET /ws HTTP/1.1\r\nHost: embedded\r\nOrigin: http://evil.example\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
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
        ch.writeInbound(Unpooled.wrappedBuffer(("GET /ws HTTP/1.1\r\nHost: embedded\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Protocol: vistrel, "
                + auth.issueToken()
                + "\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        String accept = readHttpResponse(ch);
        Assertions.assertTrue(
                hasHeader(accept, "sec-websocket-accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="),
                "Sec-WebSocket-Accept 必须符合 RFC 6455: " + accept
        );

        byte[] ping = new byte[] {
                (byte) 0x89,
                (byte) 0x82,
                MASK[0],
                MASK[1],
                MASK[2],
                MASK[3],
                (byte) ('h' ^ MASK[0]),
                (byte) ('i' ^ MASK[1])
        };
        ch.writeInbound(Unpooled.wrappedBuffer(ping));
        ByteBuf pong = ch.readOutbound();
        Assertions.assertNotNull(pong, "Ping 必须回 Pong");
        byte[] pongBytes = new byte[pong.readableBytes()];
        pong.readBytes(pongBytes);
        pong.release();
        Assertions.assertEquals(0x8A, pongBytes[0] & 0xFF, "Pong 操作码必须为 0x8A");
        Assertions.assertEquals(0x02, pongBytes[1] & 0xFF, "Pong 必须无掩码且长度为 2");
        Assertions.assertEquals("hi", new String(pongBytes, 2, 2, StandardCharsets.US_ASCII));

        byte[] close = new byte[] {
                (byte) 0x88,
                (byte) 0x82,
                MASK[0],
                MASK[1],
                MASK[2],
                MASK[3],
                (byte) (0x03 ^ MASK[0]),
                (byte) (0xE8 ^ MASK[1])
        };
        ch.writeInbound(Unpooled.wrappedBuffer(close));
        ByteBuf closeReply = ch.readOutbound();
        Assertions.assertNotNull(closeReply, "Close 必须回 Close 帧");
        Assertions.assertEquals(0x88, closeReply.readUnsignedByte(), "应答必须为 Close 操作码");
        closeReply.release();
        ch.finishAndReleaseAll();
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

    private static int nettyThreadCount() {
        return (int) Thread
            .getAllStackTraces()
            .keySet()
            .stream()
            .filter(t -> t.getName().startsWith("nioEventLoopGroup-"))
            .count();
    }
}
