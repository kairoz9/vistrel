package kairo.vistrel.streaming.signaling;

import io.netty.channel.ChannelHandler;
import io.netty.channel.Channel;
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
import io.netty.util.ReferenceCountUtil;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import kairo.vistrel.Constants;
import kairo.vistrel.util.Addresses;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.endpoints.AccessTokens;
import kairo.vistrel.streaming.signaling.SignalingMessages.Candidate;
import kairo.vistrel.streaming.signaling.SignalingMessages.Inbound;
import kairo.vistrel.streaming.signaling.SignalingMessages.Offer;
import kairo.vistrel.streaming.signaling.SignalingMessages.Settings;
import kairo.vistrel.streaming.signaling.SignalingMessages.TextInput;
import kairo.vistrel.streaming.signaling.SignalingMessages.Viewport;

/**
 * 单连接 pipeline 装配：Netty HTTP/WS 编解码、同源校验与信令消息处理
 */
public final class SignalingChannelHandler {
    private static final int MAX_HTTP_HEADER_BYTES = 16 * 1024;
    private static final int MAX_HTTP_BODY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_WS_FRAME_PAYLOAD = 10 * 1024 * 1024;
    private static final long HTTP_BODY_TIMEOUT_SECONDS = 15;

    private SignalingChannelHandler() {
    }

    /**
     * 构造单连接 pipeline
     *
     * @param server     信令服务
     * @param routeTable HTTP 路由表，由 HTTP 请求 handler 持有
     * @return 按序排列的 handler 数组
     */
    public static ChannelHandler[] pipeline(SignalingServer server, HttpRouteTable routeTable) {
        return new ChannelHandler[] {
                new ConnectionGuard(server),
                new HttpServerCodec(4096, MAX_HTTP_HEADER_BYTES, 8192),
                new HttpRequestGuard(),
                new HttpObjectAggregator(MAX_HTTP_BODY_BYTES) {
            @Override
            protected void handleOversizedMessage(ChannelHandlerContext ctx, HttpMessage oversized) {
                HttpResponse.sendError(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
            }
        },
                new HttpRequestHandler(routeTable),
                new UpgradeAuthGuard(server),
                new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig
            .newBuilder()
            .websocketPath(SignalingMessages.WEBSOCKET_PATH)
            .checkStartsWith(false)
            .subprotocols(SignalingMessages.SUBPROTOCOL)
            .dropPongFrames(true)
            .maxFramePayloadLength(MAX_WS_FRAME_PAYLOAD)
            // 普通 HTTP 响应关闭连接时不得附带 WebSocket Close 帧
            .sendCloseFrame(null)
            .build()
        ),
                new WebSocketMessageHandler(server)
        };
    }

    private static String cleanUri(String uri) {
        int query = uri.indexOf('?');
        return query >= 0 ? uri.substring(0, query) : uri;
    }

    private static boolean isWebSocketUpgrade(FullHttpRequest req) {
        return SignalingMessages.WEBSOCKET_PATH.equals(cleanUri(req.uri()))
                && HttpHeaderValues.WEBSOCKET.contentEqualsIgnoreCase(req.headers().get(HttpHeaderNames.UPGRADE))
                && req.headers().contains(HttpHeaderNames.SEC_WEBSOCKET_KEY);
    }

    private static Viewport validViewport(Viewport viewport) {
        return viewport != null && viewport.valid() ? viewport : null;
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
                    HttpResponse.sendError(ctx, HttpResponseStatus.BAD_REQUEST);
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
     * WS 升级准入闸门：仅接收分流后的 /ws 升级请求，核验同源与令牌
     */
    private static final class UpgradeAuthGuard extends ChannelInboundHandlerAdapter {
        private final SignalingServer server;

        UpgradeAuthGuard(SignalingServer server) {
            this.server = server;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof FullHttpRequest req)) {
                ctx.fireChannelRead(msg);
                return;
            }
            String origin = req.headers().get(HttpHeaderNames.ORIGIN);
            String host = req.headers().get(HttpHeaderNames.HOST);
            if (!isSameOrigin(origin, host)) {
                Constants.LOG.warn("拒绝跨站 WebSocket 连接: Origin={} Host={}", origin, host);
                reject(req, ctx, HttpResponseStatus.FORBIDDEN);
                return;
            }
            String sessionId = subprotocolSessionId(req.headers().get(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL));
            if (sessionId == null) {
                reject(req, ctx, HttpResponseStatus.UNAUTHORIZED);
                return;
            }
            server.activateSession(ctx.channel(), sessionId);
            ctx.fireChannelRead(req);
        }

        private String subprotocolSessionId(String header) {
            if (header == null) {
                return null;
            }
            String sessionId = null;
            for (String part : header.split(",")) {
                String value = part.trim();
                if (value.isEmpty() || SignalingMessages.SUBPROTOCOL.equals(value)) {
                    continue;
                }
                if (sessionId != null) {
                    return null;
                }
                sessionId = AccessTokens.verify(value);
                if (sessionId == null) {
                    return null;
                }
            }
            return sessionId;
        }

        private void reject(FullHttpRequest req, ChannelHandlerContext ctx, HttpResponseStatus status) {
            req.release();
            HttpResponse.sendError(ctx, status);
        }
    }

    private static final class WebSocketMessageHandler extends SimpleChannelInboundHandler<TextWebSocketFrame> {
        private final SignalingServer server;

        WebSocketMessageHandler(SignalingServer server) {
            this.server = server;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame frame) {
            onWsMessage(ctx, frame.text());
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
                    if (candidate.candidate() != null) {
                        server.onIceCandidate(candidate.candidate().toString());
                    }
                } else if (msg instanceof TextInput textInput) {
                    server.acceptTextInput(textInput.text());
                } else if (msg instanceof Settings settings) {
                    handleSettings(settings);
                }
            } catch (Throwable t) {
                Constants.LOG.error("处理 WebSocket 信令消息异常: {}", text, t);
            }
        }

        private void handleOffer(ChannelHandlerContext ctx, Offer msg) {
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
            Viewport viewportMsg = validViewport(msg.viewport());
            Integer width = viewportMsg != null ? viewportMsg.width() : null;
            Integer height = viewportMsg != null ? viewportMsg.height() : null;
            server.onClientSettings(width, height, msg.bpp());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            server.deactivateSession(ctx.channel());
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
            ctx.close();
        }
    }

    /**
     * HTTP/WS 分流：仅放行 WS 升级请求，其余直接按路由表分发
     */
    private static final class HttpRequestHandler extends ChannelInboundHandlerAdapter {
        private final HttpRouteTable routeTable;
        private boolean responded = false;

        HttpRequestHandler(HttpRouteTable routeTable) {
            this.routeTable = routeTable;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof FullHttpRequest req)) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (isWebSocketUpgrade(req)) {
                ctx.fireChannelRead(req);
                return;
            }
            try {
                handleHttpRequest(ctx, req);
            } finally {
                req.release();
            }
        }

        private void handleHttpRequest(ChannelHandlerContext ctx, FullHttpRequest req) {
            if (responded) {
                return;
            }
            if (req.decoderResult().isFailure()) {
                HttpResponse.sendError(ctx, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            responded = true;
            String method = req.method().name();
            String path = cleanUri(req.uri());
            HttpRoute route = routeTable.match(method, path);
            if (route == null) {
                HttpResponse.sendError(
                        ctx,
                        "GET".equals(method) ? HttpResponseStatus.NOT_FOUND : HttpResponseStatus.METHOD_NOT_ALLOWED
                );
                return;
            }
            String origin = req.headers().get(HttpHeaderNames.ORIGIN);
            String host = req.headers().get(HttpHeaderNames.HOST);
            if (!"GET".equals(method) && !isSameOrigin(origin, host)) {
                HttpResponse.sendError(ctx, HttpResponseStatus.FORBIDDEN);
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
            handleRoute(ctx, route, new HttpRequest(method, path, headers, body, clientIp(ctx.channel())));
        }

        private static String clientIp(Channel channel) {
            SocketAddress address = channel.remoteAddress();
            if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
                return Addresses.host(inet.getAddress());
            }
            return "unknown";
        }

        private void handleRoute(ChannelHandlerContext ctx, HttpRoute route, HttpRequest request) {
            CompletionStage<HttpResponse> stage;
            try {
                stage = route.handle(request);
            } catch (Throwable t) {
                Constants.LOG.error("HTTP 路由处理异常: {}", request.path(), t);
                HttpResponse.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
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
                HttpResponse.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            if (response == null) {
                Constants.LOG.error("HTTP 路由返回空响应: {}", request.path());
                HttpResponse.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            HttpResponse.send(ctx, response);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
            ctx.close();
        }
    }
}
