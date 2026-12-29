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
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 嵌入式 HTTP/WS 与信令测试共享脚手架：测试宿主、握手与 HTTP 请求构造、假委托与断言辅助
 */
public abstract class SignalingTestSupport {
    protected static final byte[] MASK = {0x12, 0x34, 0x56, 0x78};
    @TempDir
    protected Path tempDir;

    /**
     * 手搓带掩码的客户端 text 帧（对撞 oracle，协议知识不与被测代码共享）
     */
    protected static byte[] maskedTextFrame(String payload) {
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
    public static final class RecordingDelegate implements SignalingDelegate {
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

    protected final AtomicReference<String> password = new AtomicReference<>("");
    protected final AuthHttpEndpoint auth = new AuthHttpEndpoint(password::get);

    @BeforeEach
    @AfterEach
    protected void resetStaticTokens() {
        AccessTokens.rotateKey();
    }

    protected void setPassword(String newPassword) {
        password.set(newPassword.trim());
    }

    /**
     * 测试宿主：信令会话协调 + 嵌入式 Netty HTTP/WS 服务，共用同一套 pipeline 工厂
     */
    public static final class TestServer {
        private final SignalingServer signaling;
        private final EmbeddedHttpServer http;
        private final java.util.function.Supplier<ChannelHandler[]> handlerFactory;

        public TestServer(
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

        public ChannelHandler[] newChannelHandler() {
            return handlerFactory.get();
        }

        public void start(String bindAddress, int port) throws Exception {
            http.start(bindAddress, port);
        }

        public int boundPort() {
            return http.boundPort();
        }

        public boolean isRunning() {
            return http.isRunning();
        }

        public void stopAccepting() {
            http.stopAccepting();
        }

        public void stop() {
            http.stop();
        }

        public void pushEvent(ClientEvent event) {
            signaling.pushEvent(event);
        }
    }

    /**
     * 测试用信令服务：空协调器（未喂内容快照时按回退档位规划）与空文本出口
     */
    protected TestServer newTestServer(SignalingDelegate delegate) {
        return newTestServer(delegate, new ProfileCoordinator(null), text -> {});
    }

    protected TestServer newTestServer(SignalingDelegate delegate, java.util.function.Consumer<String> textInput) {
        return newTestServer(delegate, new ProfileCoordinator(null), textInput);
    }

    protected TestServer newTestServer(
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
    public static final class RecordingWorkerListener implements Runnable {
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
    protected EmbeddedChannel openWebSocket(TestServer server) {
        return openWebSocket(server, auth.issueToken());
    }

    protected static EmbeddedChannel openWebSocket(TestServer server, String token) {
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

    protected static void sendOffer(EmbeddedChannel ch) {
        sendOffer(ch, null);
    }

    protected static void sendOffer(EmbeddedChannel ch, String backend) {
        String offer = "{\"type\":\"offer\",\"bpp\":0.15,\"sdp\":{}"
                + (backend != null ? ",\"backend\":\"" + backend + "\"" : "")
                + "}";
        ch.writeInbound(Unpooled.wrappedBuffer(maskedTextFrame(offer)));
    }

    /**
     * 以自定义 Host / Origin 头做一次握手，返回响应首行文本
     */
    protected String handshakeWith(TestServer server, String hostHeader, String originHeader) {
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

    /**
     * 等待异步 HTTP 路由把响应写回 EmbeddedChannel 的事件循环
     */
    protected static ByteBuf awaitResponse(EmbeddedChannel ch) {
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
    protected static String httpGet(TestServer server, String uri) {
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

    /**
     * 开好 WebSocket 并完成认证，返回已就绪的通道（Answer 已消费）
     */
    public record AuthSession(EmbeddedChannel channel, String token) {}

    protected EmbeddedChannel authenticatedWebSocket(TestServer server) {
        return authenticatedSession(server).channel();
    }

    protected AuthSession authenticatedSession(TestServer server) {
        String token = auth.issueToken();
        EmbeddedChannel ch = openWebSocket(server, token);
        sendOffer(ch);
        ByteBuf answer = ch.readOutbound();
        Assertions.assertNotNull(answer);
        answer.release();
        return new AuthSession(ch, token);
    }

    /**
     * 轮询泵送嵌入式事件循环直到收到 display_geometry 推送帧（上限 2 秒）
     */
    protected static String awaitDisplayGeometryPush(EmbeddedChannel ch) throws Exception {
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

    /**
     * 探测该端口是否仍会被服务：连上就发一个 HTTP 请求，读不到任何字节（含被拒 / 立即断开）即视为已关
     *
     * @param port 目标端口
     * @return 收到任何响应字节时为 {@code true}
     */
    protected static boolean servedAfterShutdown(int port) throws IOException {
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

    /**
     * 构造已喂入内容快照的协调器：offer 规划与 settings 分发的观察点（不 start——
     * offer 落账在信令线程同步完成，BPP ask 场景自行 start）
     */
    protected static ProfileCoordinator newWorker(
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
    protected static String nullApplier(int width, int height, int fps, double bpp) {
        return null;
    }

    /**
     * 按生产路径推送截图事件，读回 screenshot 事件 JSON
     */
    protected static JsonObject publishAndReadDownloadEvent(TestServer server, EmbeddedChannel ws, Path file)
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
    protected static byte[] rawHttpGet(int port, String uri, String token) throws IOException {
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

    protected static int headerEnd(byte[] raw) {
        for (int i = 0; i <= raw.length - 4; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    protected static String bearerGet(TestServer server, String uri, String token) {
        return httpRaw(
                server,
                "GET " + uri + " HTTP/1.1\r\nHost: embedded\r\nAuthorization: Bearer " + token + "\r\n\r\n"
        );
    }

    /**
     * 自定义路由服务：内置路由 + 被测路由，无会话监听器
     */
    protected TestServer newRouteServer(List<HttpRoute> routes) {
        return newRouteServer(routes, auth, List.of());
    }

    protected TestServer newRouteServer(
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
    protected static String httpRequest(TestServer server, String method, String uri) {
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

    protected static String httpGetWithToken(TestServer server, String token) {
        return httpRaw(
                server,
                "GET /api/token HTTP/1.1\r\nHost: embedded\r\nAuthorization: Bearer " + token + "\r\n\r\n"
        );
    }

    protected static String authPost(String password) {
        String body = "{\"password\":\"" + password + "\"}";
        return "POST /api/auth HTTP/1.1\r\nHost: embedded\r\nOrigin: http://embedded\r\n"
                + "Content-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length
                + "\r\n\r\n"
                + body;
    }

    protected static String httpRaw(TestServer server, String requestText) {
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer(requestText.getBytes(StandardCharsets.ISO_8859_1)));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "请求必须产生响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        ch.finishAndReleaseAll();
        return response;
    }

    protected static boolean hasHeader(String response, String expected) {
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

    protected static String readHttpResponse(EmbeddedChannel ch) {
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp, "必须产生 HTTP 响应");
        String response = resp.toString(StandardCharsets.ISO_8859_1);
        resp.release();
        return response;
    }

    /**
     * 构造带掩码的任意 WS 帧头，可指定 64 位长度（含负值/超限值）以探测解码器边界
     */
    protected static byte[] maskedFrame(int opcode, long payloadLength) {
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

    protected static int nettyThreadCount() {
        return (int) Thread
            .getAllStackTraces()
            .keySet()
            .stream()
            .filter(t -> t.getName().startsWith("nioEventLoopGroup-"))
            .count();
    }
}
