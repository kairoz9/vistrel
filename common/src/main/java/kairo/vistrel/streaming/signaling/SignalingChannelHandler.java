package kairo.vistrel.streaming.signaling;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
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
 * 单连接 pipeline 装配：Netty HTTP/WS 编解码 + 认证节流、同源校验与信令消息处理
 */
final class SignalingChannelHandler {
    private static final int MAX_HTTP_HEADER_BYTES = 16 * 1024;
    private static final int MAX_HTTP_BODY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_WS_FRAME_PAYLOAD = 10 * 1024 * 1024;
    private static final long HTTP_BODY_TIMEOUT_SECONDS = 15;
    private static final AttributeKey<AuthThrottle.Attempt> AUTH_ATTEMPT =
            AttributeKey.valueOf(SignalingChannelHandler.class, "authAttempt");

    private SignalingChannelHandler() {
    }

    static ChannelHandler[] pipeline(SignalingServer server) {
        return new ChannelHandler[] {
                new ConnectionGuard(server),
                new HttpServerCodec(4096, MAX_HTTP_HEADER_BYTES, 8192),
                new HttpRequestGuard(),
                new HttpObjectAggregator(MAX_HTTP_BODY_BYTES) {
            @Override
            protected void handleOversizedMessage(ChannelHandlerContext ctx, HttpMessage oversized) {
                HttpResponseWriter.sendError(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
            }
        },
                new UpgradeGuard(server),
                new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig
            .newBuilder()
            .websocketPath("/ws")
            .checkStartsWith(false)
            .dropPongFrames(true)
            .maxFramePayloadLength(MAX_WS_FRAME_PAYLOAD)
            // 普通 HTTP 响应关闭连接时不得附带 WebSocket Close 帧
            .sendCloseFrame(null)
            .build()
        ),
                new WebSocketMessageHandler(server),
                new HttpRequestHandler(server)
        };
    }

    private static String cleanUri(String uri) {
        int query = uri.indexOf('?');
        return query >= 0 ? uri.substring(0, query) : uri;
    }

    private static Viewport validViewport(Viewport viewport) {
        return viewport != null && viewport.valid() ? viewport : null;
    }

    private static void reject(FullHttpRequest req, ChannelHandlerContext ctx, HttpResponseStatus status) {
        req.release();
        HttpResponseWriter.sendError(ctx, status);
    }

    /**
     * 校验 Origin：浏览器一定携带 Origin，跨站连接必须拒绝；非浏览器客户端不带 Origin 时放行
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

    private static final class ConnectionGuard extends ChannelInboundHandlerAdapter {
        private final SignalingServer server;

        ConnectionGuard(SignalingServer server) {
            this.server = server;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            ctx
                .channel()
                .closeFuture()
                .addListener(ignored -> server.closeConnection());
            if (!server.openConnection()) {
                ctx.close();
            } else {
                ctx.fireChannelActive();
            }
        }
    }

    /**
     * 请求头非法（重复 Content-Length、Transfer-Encoding、解码失败）拦截与正文等待超时：
     * 头部已到但正文长期不来时主动断开，避免占住连接槽；收到末段或断连即取消
     */
    private static final class HttpRequestGuard extends ChannelInboundHandlerAdapter {
        private ScheduledFuture<?> timer;
        private boolean rejected;

        private void cancel() {
            ScheduledFuture<?> current = timer;
            timer = null;
            if (current != null) {
                current.cancel(false);
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (rejected) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (msg instanceof io.netty.handler.codec.http.HttpRequest req) {
                if (req.decoderResult().isFailure()
                        || req.headers().getAll(HttpHeaderNames.CONTENT_LENGTH).size() > 1
                        || req.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)) {
                    rejected = true;
                    cancel();
                    HttpResponseWriter.sendError(ctx, HttpResponseStatus.BAD_REQUEST);
                    return;
                }
                cancel();
                if (HttpUtil.getContentLength(req, -1) != 0) {
                    timer = ctx
                        .executor()
                        .schedule((Runnable) ctx::close, HTTP_BODY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
            }
            if (msg instanceof LastHttpContent) {
                cancel();
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancel();
            super.channelInactive(ctx);
        }
    }

    /**
     * WS 升级与路径穿越前置闸门：先于 {@link WebSocketServerProtocolHandler} 决定 403/429，
     * 放行时把认证槽位挂到 Channel 属性，由 WebSocket 消息处理器按认证结果释放
     */
    private static final class UpgradeGuard extends ChannelInboundHandlerAdapter {
        private final SignalingServer server;

        UpgradeGuard(SignalingServer server) {
            this.server = server;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof FullHttpRequest req)) {
                ctx.fireChannelRead(msg);
                return;
            }
            String path = cleanUri(req.uri());
            if (path.contains("..") || path.contains("\\")) {
                reject(req, ctx, HttpResponseStatus.FORBIDDEN);
                return;
            }
            if ("/ws".equals(path)
                    && HttpHeaderValues.WEBSOCKET.contentEqualsIgnoreCase(req.headers().get(HttpHeaderNames.UPGRADE))
                    && req.headers().contains(HttpHeaderNames.SEC_WEBSOCKET_KEY)) {
                String origin = req.headers().get(HttpHeaderNames.ORIGIN);
                String host = req.headers().get(HttpHeaderNames.HOST);
                if (!isSameOrigin(origin, host)) {
                    Constants.LOG.warn("拒绝跨站 WebSocket 连接: Origin={} Host={}", origin, host);
                    reject(req, ctx, HttpResponseStatus.FORBIDDEN);
                    return;
                }
                AuthThrottle.Attempt attempt = server.beginAuthAttempt(ctx.channel());
                if (attempt == null) {
                    reject(req, ctx, HttpResponseStatus.TOO_MANY_REQUESTS);
                    return;
                }
                ctx.channel().attr(AUTH_ATTEMPT).set(attempt);
            }
            ctx.fireChannelRead(req);
        }
    }

    private static final class WebSocketMessageHandler extends SimpleChannelInboundHandler<TextWebSocketFrame> {
        private final SignalingServer server;
        private boolean authenticated = false;

        WebSocketMessageHandler(SignalingServer server) {
            this.server = server;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame frame) {
            onWsMessage(ctx, frame.text());
        }

        private void releaseAuthSlot(Channel channel) {
            AuthThrottle.Attempt attempt = channel.attr(AUTH_ATTEMPT).getAndSet(null);
            if (attempt != null) {
                attempt.close();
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
                    if (authenticated) {
                        server.acceptTextInput(textInput.text());
                    }
                } else if (msg instanceof Settings settings) {
                    handleSettings(settings);
                }
            } catch (Throwable t) {
                Constants.LOG.error("处理 WebSocket 信令消息异常: {}", text, t);
            }
        }

        private void handleOffer(ChannelHandlerContext ctx, Offer msg) {
            String candidatePassword = msg.password() != null ? msg.password() : "";
            boolean newlyAuthenticated = !authenticated;
            if (newlyAuthenticated) {
                if (!server.verifyPassword(candidatePassword)) {
                    server.onAuthFailure(ctx.channel());
                    releaseAuthSlot(ctx.channel());
                    ctx.writeAndFlush(new TextWebSocketFrame(SignalingMessages.authFailedText("密码错误，请重新输入")));
                    // 防爆破回退：auth_failed 立即回帧，断连延迟 200ms 拖慢重试节奏
                    ctx.executor().schedule((Runnable) ctx::close, 200, TimeUnit.MILLISECONDS);
                    return;
                }
                server.onAuthSuccess(ctx.channel());
                releaseAuthSlot(ctx.channel());
                authenticated = true;
            }
            server.activateSession(ctx.channel());
            if (newlyAuthenticated) {
                String token = server.issueAccessToken(ctx.channel());
                ctx.writeAndFlush(new TextWebSocketFrame(SignalingMessages.authOkText(token)));
            }
            Viewport viewportMsg = validViewport(msg.viewport());
            int viewportWidth = viewportMsg != null ? viewportMsg.width() : server.viewportWidth();
            int viewportHeight = viewportMsg != null ? viewportMsg.height() : server.viewportHeight();
            if (viewportMsg != null) {
                server.onClientSettings(viewportWidth, viewportHeight, null);
            }
            double bpp = msg.bpp() != null ? msg.bpp() : ProfileCoordinator.MIN_BPP;
            String sdpJson = msg.sdp() != null ? msg.sdp().toString() : "{}";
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
                if (server.isActiveSession(ctx.channel()) && ctx.channel().isActive()) {
                    String message = result.message() != null ? result.message() : "协商被拒绝";
                    ctx.writeAndFlush(new TextWebSocketFrame(SignalingMessages.errorText(message, result.retryable())));
                }
                return;
            }
            if (!server.isActiveSession(ctx.channel()) || !ctx.channel().isActive()) {
                return;
            }
            String answerJson = result.data().toString();
            server.settleOfferAnswer(answerJson, bpp);
            ctx.writeAndFlush(new TextWebSocketFrame(answerJson));
        }

        private void handleSettings(Settings msg) {
            if (!authenticated) {
                return;
            }
            Viewport viewportMsg = validViewport(msg.viewport());
            Integer width = viewportMsg != null ? viewportMsg.width() : null;
            Integer height = viewportMsg != null ? viewportMsg.height() : null;
            server.onClientSettings(width, height, msg.bpp());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            releaseAuthSlot(ctx.channel());
            server.revokeAccessToken(ctx.channel());
            server.deactivateSession(ctx.channel());
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
            ctx.close();
        }
    }

    private static final class HttpRequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
        private final SignalingServer server;
        private boolean responded = false;

        HttpRequestHandler(SignalingServer server) {
            this.server = server;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
            if (responded) {
                return;
            }
            if (req.decoderResult().isFailure()) {
                HttpResponseWriter.sendError(ctx, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            responded = true;
            String method = req.method().name();
            String path = cleanUri(req.uri());
            HttpRoute route = server.routeTable().match(method, path);
            if (route == null) {
                HttpResponseWriter.sendError(
                        ctx,
                        "GET".equals(method) ? HttpResponseStatus.NOT_FOUND : HttpResponseStatus.METHOD_NOT_ALLOWED
                );
                return;
            }
            String origin = req.headers().get(HttpHeaderNames.ORIGIN);
            String host = req.headers().get(HttpHeaderNames.HOST);
            if (!"GET".equals(method) && !isSameOrigin(origin, host)) {
                HttpResponseWriter.sendError(ctx, HttpResponseStatus.FORBIDDEN);
                return;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : req.headers()) {
                headers.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
            }
            byte[] body = new byte[req.content().readableBytes()];
            if (body.length > 0) {
                req.content().readBytes(body);
            }
            handleRoute(ctx, route, new HttpRequest(method, path, headers, body, server.activeSession()));
        }

        private void handleRoute(ChannelHandlerContext ctx, HttpRoute route, HttpRequest request) {
            CompletionStage<HttpResponse> stage;
            try {
                stage = route.handle(request);
            } catch (Throwable t) {
                Constants.LOG.error("HTTP 路由处理异常: {}", request.path(), t);
                HttpResponseWriter.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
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
                HttpResponseWriter.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            if (response == null) {
                Constants.LOG.error("HTTP 路由返回空响应: {}", request.path());
                HttpResponseWriter.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            HttpResponseWriter.send(ctx, response);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
            ctx.close();
        }
    }
}
