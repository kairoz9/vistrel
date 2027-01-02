package kairo.vistrel.streaming.http;

import com.google.common.net.InetAddresses;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.Future;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.signaling.SignalingMessages;
import kairo.vistrel.streaming.signaling.SignalingServer;
import kairo.vistrel.util.Addresses;

/**
 * 每条连接的 Netty handler 链工厂：装配 HTTP/WS 编解码、同源与准入校验、HTTP 路由分发，并挂载信令消息处理器
 *
 * <p>实例按信令服务一份创建，持有所有连接共享的路由表与连接并发闸；{@link #pipeline} 每接纳一条连接调用一次。
 */
public final class ChannelPipelineFactory {
    // 粗粒度资源闸：只限制单实例同时存在的 TCP 连接数
    private static final int MAX_CONNECTIONS = 64;
    private static final int MAX_HTTP_HEADER_BYTES = 16 * 1024;
    private static final int MAX_HTTP_BODY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_WS_FRAME_PAYLOAD = 10 * 1024 * 1024;
    private static final long HTTP_BODY_TIMEOUT_SECONDS = 15;
    private static final long WS_HEARTBEAT_INTERVAL_SECONDS = 30;
    private final HttpRouteTable routeTable;
    // 连接并发闸的共享计数：所有连接各自新建的 ConnectionGuard 共用此实例
    private final ConnectionLimiter limiter = new ConnectionLimiter();
    // HTTP 路由执行器：全部 HTTP 请求在事件循环外处理，WS 信令仍留在事件循环
    private final DefaultEventExecutorGroup ioGroup = new DefaultEventExecutorGroup(4, runnable -> {
        Thread thread = new Thread(runnable, "Vistrel-HttpIo");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * @param routeTable HTTP 路由表，由各连接的 HTTP 请求 handler 共用
     */
    public ChannelPipelineFactory(HttpRouteTable routeTable) {
        this.routeTable = Objects.requireNonNull(routeTable, "routeTable");
    }

    /**
     * 关闭 HTTP 阻塞工作执行器；应在服务停止接客、连接关闭后调用，幂等
     */
    public void shutdown() {
        ioGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
    }

    /**
     * 为一条连接新建整条 handler 链
     *
     * @param server 信令服务
     * @return 按序排列的 handler 数组，仅属于当前连接
     */
    public ChannelHandler[] pipeline(SignalingServer server) {
        return new ChannelHandler[] {
                new ConnectionGuard(limiter),
                new HttpResponseEncoder(),
                new StrictHttpRequestDecoder(),
                new HttpRequestGuard(),
                new HttpObjectAggregator(MAX_HTTP_BODY_BYTES) {
            @Override
            protected void handleOversizedMessage(ChannelHandlerContext ctx, HttpMessage oversized) {
                HttpResponse.sendError(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
            }
        },
                new HttpRequestHandler(routeTable, ioGroup),
                new UpgradeAuthGuard(),
                new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig
            .newBuilder()
            .websocketPath(SignalingMessages.WEBSOCKET_PATH)
            .checkStartsWith(false)
            .dropPongFrames(false)
            .maxFramePayloadLength(MAX_WS_FRAME_PAYLOAD)
            // 普通 HTTP 响应关闭连接时不得附带 WebSocket Close 帧
            .sendCloseFrame(null)
            .build()
        ),
                new SessionActivationHandler(server),
                new WebSocketHeartbeatHandler(),
                server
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

    /**
     * RFC 7239 {@code Forwarded} 头解析辅助：按引号感知拆分元素与参数，提取指定参数值
     */
    private static final class ForwardedHeader {
        static final String NAME = "forwarded";

        private ForwardedHeader() {
        }

        static List<String> elements(String header) {
            return splitOutsideQuotes(header, ',');
        }

        static String param(String element, String name) {
            for (String param : splitOutsideQuotes(element, ';')) {
                int eq = param.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                if (name.equalsIgnoreCase(param.substring(0, eq).trim())) {
                    return unquote(param.substring(eq + 1).trim());
                }
            }
            return null;
        }

        static List<String> splitOutsideQuotes(String value, char separator) {
            List<String> parts = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean quoted = false;
            boolean escaped = false;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (escaped) {
                    current.append(c);
                    escaped = false;
                } else if (quoted && c == '\\') {
                    current.append(c);
                    escaped = true;
                } else if (c == '"') {
                    quoted = !quoted;
                    current.append(c);
                } else if (!quoted && c == separator) {
                    parts.add(current.toString());
                    current.setLength(0);
                } else {
                    current.append(c);
                }
            }
            parts.add(current.toString());
            return parts;
        }

        private static String unquote(String value) {
            if (value.length() < 2 || value.charAt(0) != '"' || value.charAt(value.length() - 1) != '"') {
                return value;
            }
            String inner = value.substring(1, value.length() - 1);
            StringBuilder result = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    result.append(inner.charAt(++i));
                } else {
                    result.append(c);
                }
            }
            return result.toString();
        }
    }

    /**
     * 限流用客户端地址解析：仅当 TCP 对端是回环代理时信任 {@code Forwarded}（RFC 7239）与
     * {@code X-Forwarded-For}。{@code Forwarded} 存在 {@code for} 参数时优先，从右向左跳过回环
     * 节点取第一个合法非回环 IP；未声明 {@code for} 时退回 {@code X-Forwarded-For} 的同类规则。
     * 非回环对端、空值或非法条目均回退为 TCP 对端地址
     */
    static final class ClientIpResolver {
        static final String FORWARDED_FOR_HEADER = "x-forwarded-for";

        private ClientIpResolver() {
        }

        static String resolve(SocketAddress remoteAddress, String forwarded, String forwardedFor) {
            InetAddress peer = peerAddress(remoteAddress);
            if (peer == null) {
                return "unknown";
            }
            if (!peer.isLoopbackAddress()) {
                return Addresses.host(peer);
            }
            String resolved = resolveForwarded(forwarded, peer);
            if (resolved != null) {
                return resolved;
            }
            return resolveForwardedFor(forwardedFor, peer);
        }

        private static String resolveForwarded(String forwarded, InetAddress peer) {
            if (forwarded == null || forwarded.isBlank()) {
                return null;
            }
            List<String> elements = ForwardedHeader.elements(forwarded);
            boolean sawFor = false;
            for (int i = elements.size() - 1; i >= 0; i--) {
                String element = elements.get(i).trim();
                if (element.isEmpty()) {
                    continue;
                }
                String node = ForwardedHeader.param(element, "for");
                if (node == null) {
                    continue;
                }
                sawFor = true;
                InetAddress address = parseNode(node);
                if (address == null) {
                    return Addresses.host(peer);
                }
                if (address.isLoopbackAddress()) {
                    continue;
                }
                return Addresses.host(address);
            }
            return sawFor ? Addresses.host(peer) : null;
        }

        private static String resolveForwardedFor(String forwardedFor, InetAddress peer) {
            if (forwardedFor == null || forwardedFor.isBlank()) {
                return Addresses.host(peer);
            }
            String[] entries = forwardedFor.split(",", -1);
            for (int i = entries.length - 1; i >= 0; i--) {
                String token = entries[i].trim();
                if (token.isEmpty()) {
                    continue;
                }
                InetAddress address = parseIpLiteral(token);
                if (address == null) {
                    return Addresses.host(peer);
                }
                if (address.isLoopbackAddress()) {
                    continue;
                }
                return Addresses.host(address);
            }
            return Addresses.host(peer);
        }

        static boolean isLoopbackPeer(SocketAddress remoteAddress) {
            InetAddress peer = peerAddress(remoteAddress);
            return peer != null && peer.isLoopbackAddress();
        }

        private static InetAddress peerAddress(SocketAddress address) {
            if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
                return inet.getAddress();
            }
            return null;
        }

        private static InetAddress parseNode(String node) {
            String value = node.trim();
            if (value.isEmpty()) {
                return null;
            }
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0) {
                    return null;
                }
                String suffix = value.substring(close + 1).trim();
                if (!suffix.isEmpty() && !suffix.startsWith(":")) {
                    return null;
                }
                if (suffix.startsWith(":") && !isValidPort(suffix.substring(1).trim())) {
                    return null;
                }
                return parseIpLiteral(value.substring(1, close));
            }
            InetAddress direct = parseIpLiteral(value);
            if (direct != null) {
                return direct;
            }
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                if (!isValidPort(value.substring(colon + 1).trim())) {
                    return null;
                }
                return parseIpLiteral(value.substring(0, colon).trim());
            }
            return null;
        }

        private static boolean isValidPort(String port) {
            if (port.isEmpty() || port.length() > 5) {
                return false;
            }
            for (int i = 0; i < port.length(); i++) {
                if (!Character.isDigit(port.charAt(i))) {
                    return false;
                }
            }
            return Integer.parseInt(port) <= 65535;
        }

        private static InetAddress parseIpLiteral(String token) {
            try {
                return InetAddresses.forString(token);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    /**
     * 请求协议解析：仅当 TCP 对端是回环代理时信任 {@code Forwarded}（RFC 7239）与
     * {@code X-Forwarded-Proto}。优先取最靠服务端的 {@code Forwarded} 元素中的 {@code proto} 参数；
     * 未声明时退回 {@code X-Forwarded-Proto} 最靠服务端的非空值。非回环对端、空值与非法条目均按明文处理
     */
    static final class RequestSchemeResolver {
        static final String FORWARDED_HEADER = ForwardedHeader.NAME;
        static final String FORWARDED_PROTO_HEADER = "x-forwarded-proto";

        private RequestSchemeResolver() {
        }

        static boolean isSecure(SocketAddress remoteAddress, String forwarded, String forwardedProto) {
            if (!ClientIpResolver.isLoopbackPeer(remoteAddress)) {
                return false;
            }
            String proto = forwardedProtoParam(forwarded);
            if (proto == null) {
                proto = lastNonEmptyToken(forwardedProto);
            }
            return "https".equalsIgnoreCase(proto);
        }

        private static String forwardedProtoParam(String forwarded) {
            if (forwarded == null || forwarded.isEmpty()) {
                return null;
            }
            List<String> elements = ForwardedHeader.elements(forwarded);
            for (int i = elements.size() - 1; i >= 0; i--) {
                String element = elements.get(i).trim();
                if (element.isEmpty()) {
                    continue;
                }
                return ForwardedHeader.param(element, "proto");
            }
            return null;
        }

        private static String lastNonEmptyToken(String value) {
            if (value == null || value.isEmpty()) {
                return null;
            }
            String[] entries = value.split(",", -1);
            for (int i = entries.length - 1; i >= 0; i--) {
                String token = entries[i].trim();
                if (!token.isEmpty()) {
                    return token;
                }
            }
            return null;
        }
    }

    private static final class ConnectionLimiter {
        private final AtomicInteger active = new AtomicInteger();

        boolean open() {
            if (active.incrementAndGet() > MAX_CONNECTIONS) {
                Constants.LOG.warn("并发连接数已达上限 {}，拒绝新连接", MAX_CONNECTIONS);
                return false;
            }
            return true;
        }

        void close() {
            active.decrementAndGet();
        }
    }

    private static final class ConnectionGuard extends ChannelInboundHandlerAdapter {
        private final ConnectionLimiter limiter;

        ConnectionGuard(ConnectionLimiter limiter) {
            this.limiter = limiter;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            ctx
                .channel()
                .closeFuture()
                .addListener(ignored -> limiter.close());
            if (!limiter.open()) {
                ctx.close();
            } else {
                ctx.fireChannelActive();
            }
        }
    }

    /**
     * HTTP 请求解码器：在保留报文解析正常行为的同时，将 Transfer-Encoding 与 Content-Length 共存的请求
     * 标记为解码失败，交由 {@link HttpRequestGuard} 拒绝
     */
    private static final class StrictHttpRequestDecoder extends HttpRequestDecoder {
        StrictHttpRequestDecoder() {
            super(4096, MAX_HTTP_HEADER_BYTES, 8192);
        }

        @Override
        protected void handleTransferEncodingChunkedWithContentLength(HttpMessage message) {
            super.handleTransferEncodingChunkedWithContentLength(message);
            message.setDecoderResult(DecoderResult.failure(
                    new IllegalArgumentException("Transfer-Encoding 与 Content-Length 不能同时存在")
            ));
        }
    }

    /**
     * 请求头非法（重复 Content-Length、非单层 chunked 的 Transfer-Encoding、TE+CL、解码失败）
     * 拦截与正文等待超时：头部已到但正文长期不来时主动断开，避免占住连接槽；收到末段或断连即取消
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
                cancel();
                if (req.decoderResult().isFailure()
                        || req.headers().getAll(HttpHeaderNames.CONTENT_LENGTH).size() > 1
                        || hasUnsupportedTransferEncoding(req)) {
                    rejected = true;
                    HttpResponse.sendError(ctx, HttpResponseStatus.BAD_REQUEST);
                    return;
                }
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

        private static boolean hasUnsupportedTransferEncoding(io.netty.handler.codec.http.HttpRequest req) {
            List<String> encodings = req.headers().getAll(HttpHeaderNames.TRANSFER_ENCODING);
            if (encodings.isEmpty()) {
                return false;
            }
            return encodings.size() != 1
                    || !"chunked".equalsIgnoreCase(encodings.get(0).trim())
                    || req.headers().contains(HttpHeaderNames.CONTENT_LENGTH);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancel();
            super.channelInactive(ctx);
        }
    }

    /**
     * WebSocket 心跳：握手后周期性发送 Ping，未收到 Pong 即关闭连接，清理断连连接的定时任务
     */
    private static final class WebSocketHeartbeatHandler extends ChannelInboundHandlerAdapter {
        private ScheduledFuture<?> heartbeat;
        private boolean awaitingPong;

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                start(ctx);
            }
            super.userEventTriggered(ctx, evt);
        }

        private void start(ChannelHandlerContext ctx) {
            cancel();
            awaitingPong = false;
            heartbeat = ctx
                .executor()
                .scheduleAtFixedRate(
                        () -> tick(ctx),
                        WS_HEARTBEAT_INTERVAL_SECONDS,
                        WS_HEARTBEAT_INTERVAL_SECONDS,
                        TimeUnit.SECONDS
                );
        }

        private void tick(ChannelHandlerContext ctx) {
            if (!ctx.channel().isActive()) {
                cancel();
                return;
            }
            if (awaitingPong) {
                cancel();
                ctx.writeAndFlush(new CloseWebSocketFrame(1001, "Heartbeat timeout")).addListener(
                        ChannelFutureListener.CLOSE
                );
                return;
            }
            awaitingPong = true;
            ctx.writeAndFlush(new PingWebSocketFrame());
        }

        private void cancel() {
            ScheduledFuture<?> current = heartbeat;
            heartbeat = null;
            if (current != null) {
                current.cancel(false);
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof PongWebSocketFrame) {
                awaitingPong = false;
                ReferenceCountUtil.release(msg);
                return;
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancel();
            super.channelInactive(ctx);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
            cancel();
            super.handlerRemoved(ctx);
        }
    }

    /**
     * WS 升级准入闸门：仅接收分流后的 /ws 升级请求，核验同源与会话 Cookie
     */
    private static final class UpgradeAuthGuard extends ChannelInboundHandlerAdapter {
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
            if (!SessionCookies.verifyRequestCookie(req.headers().get(HttpHeaderNames.COOKIE))) {
                reject(req, ctx, HttpResponseStatus.UNAUTHORIZED);
                return;
            }
            ctx.fireChannelRead(req);
        }

        private void reject(FullHttpRequest req, ChannelHandlerContext ctx, HttpResponseStatus status) {
            req.release();
            HttpResponse.sendError(ctx, status);
        }
    }

    /**
     * 握手成功后的活跃会话激活：仅在握手完成后抢占旧会话，握手失败的连接不触达会话层
     */
    private static final class SessionActivationHandler extends ChannelInboundHandlerAdapter {
        private final SignalingServer server;

        SessionActivationHandler(SignalingServer server) {
            this.server = server;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                server.activateSession(ctx.channel());
            }
            ctx.fireUserEventTriggered(evt);
        }
    }

    /**
     * HTTP/WS 分流：仅放行 WS 升级请求，其余直接按路由表分发
     */
    private static final class HttpRequestHandler extends ChannelInboundHandlerAdapter {
        private final HttpRouteTable routeTable;
        private final DefaultEventExecutorGroup ioGroup;
        private boolean responded = false;

        HttpRequestHandler(HttpRouteTable routeTable, DefaultEventExecutorGroup ioGroup) {
            this.routeTable = routeTable;
            this.ioGroup = ioGroup;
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
            handleRoute(
                    ctx,
                    route,
                    new HttpRequest(
                            method,
                            path,
                            headers,
                            body,
                            clientIp(req, ctx.channel()),
                            secure(req, ctx.channel())
                    )
            );
        }

        private static String clientIp(FullHttpRequest req, io.netty.channel.Channel channel) {
            String forwarded = String.join(",", req.headers().getAll(ForwardedHeader.NAME));
            String forwardedFor = String.join(",", req.headers().getAll(ClientIpResolver.FORWARDED_FOR_HEADER));
            return ClientIpResolver.resolve(channel.remoteAddress(), forwarded, forwardedFor);
        }

        private static boolean secure(FullHttpRequest req, io.netty.channel.Channel channel) {
            String forwarded = String.join(",", req.headers().getAll(RequestSchemeResolver.FORWARDED_HEADER));
            String forwardedProto = String.join(",", req
                .headers()
                .getAll(RequestSchemeResolver.FORWARDED_PROTO_HEADER));
            return RequestSchemeResolver.isSecure(channel.remoteAddress(), forwarded, forwardedProto);
        }

        private void handleRoute(ChannelHandlerContext ctx, HttpRoute route, HttpRequest request) {
            Future<HttpResponse> stage;
            try {
                stage = ioGroup.submit(() -> route.handle(request));
            } catch (Throwable t) {
                Constants.LOG.error("HTTP 路由处理异常: {}", request.path(), t);
                HttpResponse.sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            stage.addListener(ignored -> {
                Throwable error = stage.cause();
                HttpResponse response = error != null ? null : stage.getNow();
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
