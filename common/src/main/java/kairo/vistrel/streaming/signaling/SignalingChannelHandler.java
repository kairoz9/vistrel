package kairo.vistrel.streaming.signaling;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.HttpError;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpResponseWriter;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.signaling.SignalingMessages.Candidate;
import kairo.vistrel.streaming.signaling.SignalingMessages.Inbound;
import kairo.vistrel.streaming.signaling.SignalingMessages.Offer;
import kairo.vistrel.streaming.signaling.SignalingMessages.Settings;
import kairo.vistrel.streaming.signaling.SignalingMessages.TextInput;
import kairo.vistrel.streaming.signaling.SignalingMessages.Viewport;

/**
 * 单连接生命周期处理 Handler：HTTP 请求解码分派、WebSocket 帧收发与信令消息处理
 *
 * <p>继承 ByteToMessageDecoder 复用 Netty 自动 Cumulation 缓冲，处理 TCP 跨包拆包与大帧粘包的解析错位。
 * package-private 以便同包测试经 EmbeddedChannel 直驱（无需端口与真实网络）。
 */
final class SignalingChannelHandler extends io.netty.handler.codec.ByteToMessageDecoder {
    // HTTP 头部上限：防止缓慢或巨量头部占满连接内存
    private static final int MAX_HTTP_HEADER_BYTES = 16 * 1024;
    // HTTP 请求体上限：OpenH264 官方归档与解压后库均不足 3MB，留足余量
    private static final int MAX_HTTP_BODY_BYTES = 8 * 1024 * 1024;
    // 请求体等待超时：头部已到但正文长期不来时主动断开，避免占住连接槽
    private static final long HTTP_BODY_TIMEOUT_SECONDS = 15;
    private final SignalingServer server;
    private boolean isWebSocket = false;
    private boolean authenticated = false;
    /**
     * 已解析 HTTP 请求头、等待正文时保留；null 表示尚未解析头部
     */
    private HttpHead pendingHead = null;
    /**
     * 等待请求体超时的关闭任务；收到正文或连接断开时取消
     */
    private ScheduledFuture<?> bodyTimeout = null;
    /**
     * 普通 HTTP 响应已写出：连接随之关闭，后续缓冲不得再次触发解析
     */
    private boolean httpResponseSent = false;
    /**
     * 已占用的未认证槽位句柄，null 表示未占用
     */
    private AuthThrottle.Attempt authAttempt = null;
    private final WebSocketFrameCodec frameCodec = new WebSocketFrameCodec();

    SignalingChannelHandler(SignalingServer server) {
        this.server = server;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        super.channelActive(ctx);
        ctx
            .channel()
            .closeFuture()
            .addListener(ignored -> server.closeConnection());
        if (!server.openConnection()) {
            ctx.close();
        }
    }

    /**
     * 释放未认证槽位；成功、失败与断连三条路径共用，句柄自身幂等
     */
    private void releaseAuthSlot() {
        AuthThrottle.Attempt attempt = authAttempt;
        authAttempt = null;
        if (attempt != null) {
            attempt.close();
        }
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, java.util.List<Object> out) {
        if (!isWebSocket) {
            if (httpResponseSent) {
                in.skipBytes(in.readableBytes());
                return;
            }
            if (pendingHead == null) {
                if (!readHttpHead(ctx, in)) {
                    return;
                }
            }
            HttpHead head = pendingHead;
            if (head.bodyLength() > 0 && in.readableBytes() < head.bodyLength()) {
                // 请求体尚未收全，保留缓冲区等待后续 TCP 包拼接
                return;
            }
            pendingHead = null;
            cancelBodyTimeout();
            byte[] body = new byte[head.bodyLength()];
            if (head.bodyLength() > 0) {
                in.readBytes(body);
            }
            dispatchHttp(ctx, head, body);
            if (!isWebSocket) {
                // 普通 HTTP 请求响应后直接关闭连接
                return;
            }
        }
        // 升级为 WebSocket 协议后，流式解码 WebSocket 帧 (支持 TCP 跨包重组)
        dispatchFrames(ctx, in);
    }

    /**
     * 解析完整 HTTP 请求头并校验正文长度上限；头部未收全时返回 {@code false} 等待后续数据
     *
     * @return 头部已解析并写入 {@link #pendingHead} 时为 {@code true}；未收全或已写出错误响应时为 {@code false}
     */
    private boolean readHttpHead(ChannelHandlerContext ctx, ByteBuf in) {
        int readerIndex = in.readerIndex();
        int readableBytes = in.readableBytes();
        int headerEnd = -1;
        for (int i = readerIndex; i <= readerIndex + readableBytes - 4; i++) {
            if (in.getByte(i) == '\r'
                    && in.getByte(i + 1) == '\n'
                    && in.getByte(i + 2) == '\r'
                    && in.getByte(i + 3) == '\n') {
                headerEnd = i;
                break;
            }
        }
        if (headerEnd < 0) {
            if (readableBytes > MAX_HTTP_HEADER_BYTES) {
                failHttp(ctx, HttpError.BAD_REQUEST);
            }
            return false;
        }
        int headerLen = headerEnd - readerIndex;
        if (headerLen > MAX_HTTP_HEADER_BYTES) {
            failHttp(ctx, HttpError.BAD_REQUEST);
            return false;
        }
        byte[] headerBytes = new byte[headerLen];
        in.readBytes(headerBytes);
        // 跳过 \r\n\r\n
        in.skipBytes(4);
        String headerText = new String(headerBytes, StandardCharsets.ISO_8859_1);
        String[] lines = headerText.split("\r\n");
        if (lines.length == 0) {
            failHttp(ctx, HttpError.BAD_REQUEST);
            return false;
        }
        String[] reqParts = lines[0].split(" ");
        if (reqParts.length < 2) {
            failHttp(ctx, HttpError.BAD_REQUEST);
            return false;
        }
        String method = reqParts[0].toUpperCase(Locale.ROOT);
        String uri = reqParts[1];
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("content-length".equals(name) && headers.containsKey(name)) {
                // 重复的 Content-Length 是请求走私的常见手法，直接拒绝
                failHttp(ctx, HttpError.BAD_REQUEST);
                return false;
            }
            headers.put(name, value);
        }
        int contentLength = 0;
        if ("POST".equals(method)) {
            if (headers.containsKey("transfer-encoding")) {
                failHttp(ctx, HttpError.BAD_REQUEST);
                return false;
            }
            String lengthHeader = headers.get("content-length");
            if (lengthHeader != null) {
                try {
                    contentLength = Integer.parseInt(lengthHeader);
                } catch (NumberFormatException e) {
                    failHttp(ctx, HttpError.BAD_REQUEST);
                    return false;
                }
                if (contentLength < 0) {
                    failHttp(ctx, HttpError.BAD_REQUEST);
                    return false;
                }
                if (contentLength > MAX_HTTP_BODY_BYTES) {
                    failHttp(ctx, HttpError.PAYLOAD_TOO_LARGE);
                    return false;
                }
            }
        }
        pendingHead = new HttpHead(method, uri, headers, contentLength);
        if (contentLength > 0) {
            bodyTimeout = ctx
                .executor()
                .schedule(() -> ctx.close(), HTTP_BODY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        return true;
    }

    /**
     * 已解析请求头的 HTTP 请求分派：WebSocket 升级、方法路由、同源校验与错误应答
     */
    private void dispatchHttp(ChannelHandlerContext ctx, HttpHead head, byte[] body) {
        String method = head.method();
        String uri = head.uri();
        Map<String, String> headers = head.headers();
        String wsKey = headers.get("sec-websocket-key");
        String hostHeader = headers.get("host");
        String originHeader = headers.get("origin");

        if ("websocket".equalsIgnoreCase(headers.get("upgrade")) && wsKey != null && uri.startsWith("/ws")) {
            // 跨站页面能对本地端口发起 WS 连接，Origin 与 Host 不一致即拒绝
            if (!isSameOrigin(originHeader, hostHeader)) {
                Constants.LOG.warn("拒绝跨站 WebSocket 连接: Origin={} Host={}", originHeader, hostHeader);
                failHttp(ctx, HttpError.FORBIDDEN);
                return;
            }
            authAttempt = server.beginAuthAttempt(ctx.channel());
            if (authAttempt == null) {
                failHttp(ctx, HttpError.TOO_MANY_REQUESTS);
                return;
            }
            // 执行 WebSocket 101 Switching Protocols 握手
            try {
                ctx.writeAndFlush(Unpooled.wrappedBuffer(WebSocketFrameCodec
                    .handshakeResponse(wsKey)
                    .getBytes(StandardCharsets.ISO_8859_1)
                ));
                isWebSocket = true;
            } catch (Exception e) {
                Constants.LOG.error("WebSocket 握手异常", e);
                ctx.close();
            }
            return;
        }

        String cleanUri = uri.indexOf('?') >= 0 ? uri.substring(0, uri.indexOf('?')) : uri;
        if (cleanUri.contains("..") || cleanUri.contains("\\")) {
            failHttp(ctx, HttpError.FORBIDDEN);
            return;
        }
        HttpRoute route = server.routeTable().match(method, cleanUri);
        if (route == null) {
            // 非 GET 未命中对应方法的精确路由时统一 405；GET 无兜底时为 404
            failHttp(ctx, "GET".equals(method) ? HttpError.NOT_FOUND : HttpError.METHOD_NOT_ALLOWED);
            return;
        }
        // 状态变更方法必须同源：Bearer 令牌本身不会被浏览器自动携带，此处再加一道 Origin 校验
        if (!"GET".equals(method) && !isSameOrigin(originHeader, hostHeader)) {
            failHttp(ctx, HttpError.FORBIDDEN);
            return;
        }
        httpResponseSent = true;
        handleRoute(ctx, route, new HttpRequest(method, cleanUri, headers, body, server.activeSession()));
    }

    /**
     * 写出错误应答并标记连接已收尾：后续到达的缓冲不再解析
     */
    private void failHttp(ChannelHandlerContext ctx, HttpError error) {
        if (httpResponseSent) {
            return;
        }
        httpResponseSent = true;
        pendingHead = null;
        cancelBodyTimeout();
        HttpResponseWriter.sendError(ctx, error);
    }

    private void cancelBodyTimeout() {
        ScheduledFuture<?> timeout = bodyTimeout;
        bodyTimeout = null;
        if (timeout != null) {
            timeout.cancel(false);
        }
    }

    /**
     * 校验 WS 升级的 Origin：浏览器一定携带 Origin，跨站连接必须拒绝；
     * 非浏览器客户端不带 Origin 时放行
     */
    private static boolean isSameOrigin(String origin, String host) {
        if (origin == null || origin.isEmpty()) {
            return true;
        }
        if (host == null || host.isEmpty() || "null".equals(origin)) {
            return false;
        }
        String authority = origin;
        int schemeEnd = authority.indexOf("://");
        if (schemeEnd >= 0) {
            authority = authority.substring(schemeEnd + 3);
        }
        return authority.equalsIgnoreCase(host);
    }

    /**
     * 执行命中的功能路由：处理器异常与空响应统一收口为 500，响应写出保持服务端统一格式。
     *
     * <p>异步处理器的 future 在自有执行器线程完成，写回一律调度回本连接事件循环：
     * 慢操作不占用事件循环，响应写出仍与信令帧串行。
     */
    private void handleRoute(ChannelHandlerContext ctx, HttpRoute route, HttpRequest request) {
        CompletionStage<HttpResponse> stage;
        try {
            stage = route.handle(request);
        } catch (Throwable t) {
            Constants.LOG.error("HTTP 路由处理异常: {}", request.path(), t);
            HttpResponseWriter.sendError(ctx, HttpError.INTERNAL_ERROR);
            return;
        }
        stage.whenComplete((response, error) -> {
            if (ctx.executor().inEventLoop()) {
                finishRoute(ctx, request, response, error);
            } else {
                ctx
                    .executor()
                    .execute(() -> finishRoute(ctx, request, response, error));
            }
        });
    }

    private void finishRoute(ChannelHandlerContext ctx, HttpRequest request, HttpResponse response, Throwable error) {
        if (error != null) {
            Constants.LOG.error("HTTP 路由处理异常: {}", request.path(), error);
            HttpResponseWriter.sendError(ctx, HttpError.INTERNAL_ERROR);
            return;
        }
        if (response == null) {
            Constants.LOG.error("HTTP 路由返回空响应: {}", request.path());
            HttpResponseWriter.sendError(ctx, HttpError.INTERNAL_ERROR);
            return;
        }
        HttpResponseWriter.send(ctx, response);
    }

    /**
     * 帧派发：纯字节协议知识住在 {@link WebSocketFrameCodec}，这里只按入站单元类型
     * 执行对应行为（文本入信令路由、Close 回帧断连、Ping 回 Pong）。
     * 协议违规异常沿 ByteToMessageDecoder 上抛，由 exceptionCaught 统一断连。
     */
    private void dispatchFrames(ChannelHandlerContext ctx, ByteBuf in) {
        WebSocketFrameCodec.Inbound inbound;
        while ((inbound = frameCodec.decode(in)) != null) {
            switch (inbound.kind()) {
                case TEXT -> onWsMessage(ctx, new String(inbound.payload(), StandardCharsets.UTF_8));
                case CLOSE -> {
                    ctx.writeAndFlush(WebSocketFrameCodec.closeFrame(1000, "Normal Closure"));
                    ctx.close();
                    return;
                }
                case PING -> ctx.writeAndFlush(WebSocketFrameCodec.pongFrame(inbound.payload()));
                case PONG -> {
                }
            }
        }
    }

    private void onWsMessage(ChannelHandlerContext ctx, String text) {
        try {
            Inbound msg = SignalingMessages.parse(text);
            if (msg == null) {
                Constants.LOG.warn("收到非法或无 type 的信令消息，忽略: {}", text);
                return;
            }
            if (msg instanceof Offer offer) {
                handleOffer(ctx, offer);
            } else if (msg instanceof Candidate candidate) {
                if (authenticated && candidate.candidate() != null) {
                    server.onIceCandidate(candidate.candidate().toString());
                }
            } else if (msg instanceof TextInput textInput) {
                handleTextInput(textInput);
            } else if (msg instanceof Settings settings) {
                handleSettings(settings);
            }
        } catch (Throwable t) {
            Constants.LOG.error("处理 WebSocket 信令消息异常: {}", text, t);
        }
    }

    /**
     * 处理浏览器输入文本：仅已认证会话，超长按传输上限截断后交注册的接收器
     */
    private void handleTextInput(TextInput msg) {
        if (!authenticated) {
            return;
        }
        server.acceptTextInput(msg.text());
    }

    /**
     * 处理已认证协商的 offer 消息：认证、抢占旧会话，并按内容驱动档位委托 SDP 协商
     */
    private void handleOffer(ChannelHandlerContext ctx, Offer msg) {
        String candidatePassword = msg.password() != null ? msg.password() : "";
        boolean newlyAuthenticated = false;
        if (!authenticated) {
            if (!server.verifyPassword(candidatePassword)) {
                server.onAuthFailure(ctx.channel());
                releaseAuthSlot();
                ctx.writeAndFlush(WebSocketFrameCodec.textFrame(SignalingMessages.authFailedText("密码错误，请重新输入")));
                // 防爆破回退：auth_failed 立即回帧，断连延迟 200ms 拖慢重试节奏
                ctx.executor().schedule((Runnable) ctx::close, 200, TimeUnit.MILLISECONDS);
                return;
            }
            server.onAuthSuccess(ctx.channel());
            releaseAuthSlot();
            authenticated = true;
            newlyAuthenticated = true;
        }
        // 抢占旧会话并通知会话作用域端口清理其状态
        server.activateSession(ctx.channel());
        if (newlyAuthenticated) {
            // 会话令牌与 WS 认证同源：只在该连接上一次性下发，HTTP 受保护接口认它不认密码
            String token = server.issueAccessToken(ctx.channel());
            ctx.writeAndFlush(WebSocketFrameCodec.textFrame(SignalingMessages.authOkText(token)));
        }
        Viewport viewportMsg = msg.viewport();
        int viewportWidth = 0;
        int viewportHeight = 0;
        if (viewportMsg != null && viewportMsg.valid()) {
            // offer 携带的视口优先：入档后立即用于本次规划（bpp 不经此入口，走 Answer 落账）
            viewportWidth = viewportMsg.width();
            viewportHeight = viewportMsg.height();
            server.onClientSettings(viewportWidth, viewportHeight, null);
        } else {
            // 未携带则沿用 settings 已同步的上限
            viewportWidth = server.viewportWidth();
            viewportHeight = server.viewportHeight();
        }
        // BPP 与编码偏好均为原始请求值透传：缺省与判定都在协调器 / Native 内完成，信令不加工
        double bpp = msg.bpp() != null ? msg.bpp() : ProfileCoordinator.MIN_BPP;
        String sdpJson = msg.sdp() != null ? msg.sdp().toString() : "{}";
        // 快照与内部状态同源：worker 内部持有渲染线程喂入的最新快照
        SessionServer.Tier target = server.plan(viewportWidth, viewportHeight, bpp);
        NativeResult result = server.negotiateOffer(
                sdpJson,
                target.width(),
                target.height(),
                target.fps(),
                bpp,
                msg.codec(),
                msg.backend()
        );
        if (result == null) {
            result = NativeResult.error(true, "Signaling delegate negotiate offer failed");
        }
        if (!result.ok() || result.data() == null) {
            // 拒绝按 Native 的 retry / fatal 语义下发，Web 据此决定是否重连
            if (server.isActiveSession(ctx.channel()) && ctx.channel().isActive()) {
                String message = result.message() != null ? result.message() : "协商被拒绝";
                ctx.writeAndFlush(WebSocketFrameCodec.textFrame(SignalingMessages.errorText(message, result.retryable())
                ));
            }
            return;
        }
        // 已被新连接抢占：旧会话迟到的 Answer 不得落账
        if (!server.isActiveSession(ctx.channel()) || !ctx.channel().isActive()) {
            return;
        }
        String answerJson = result.data().toString();
        // Answer 落账并广播初始档位；其实际档位即显示几何初值，记账后等值唤醒不再推送
        server.settleOfferAnswer(answerJson, bpp);
        ctx.writeAndFlush(WebSocketFrameCodec.textFrame(answerJson));
    }

    /**
     * 处理客户端串流偏好同步：幂等状态快照，每次携带完整 bpp + viewport 物理像素，
     * 整体交协调器落位（视口非法值与未协商 BPP 的门控都在协调器内）。
     */
    private void handleSettings(Settings msg) {
        if (!authenticated) {
            return;
        }
        Viewport viewportMsg = msg.viewport();
        Integer width = null;
        Integer height = null;
        if (viewportMsg != null && viewportMsg.valid()) {
            width = viewportMsg.width();
            height = viewportMsg.height();
        }
        server.onClientSettings(width, height, msg.bpp());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        super.channelInactive(ctx);
        cancelBodyTimeout();
        pendingHead = null;
        releaseAuthSlot();
        server.revokeAccessToken(ctx.channel());
        server.deactivateSession(ctx.channel());
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
        ctx.close();
        super.exceptionCaught(ctx, cause);
    }

    /**
     * 已解析 HTTP 请求头：方法、原始 URI、小写头名映射与待读正文长度
     */
    private record HttpHead(String method, String uri, Map<String, String> headers, int bodyLength) {}
}
