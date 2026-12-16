package kairo.vistrel.streaming.signaling;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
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
    private final SignalingServer server;
    private boolean isWebSocket = false;
    private boolean authenticated = false;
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
            // 在累计缓冲区中查找 HTTP 头部结束符 \r\n\r\n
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
                // HTTP Header 尚未收全，保留缓冲区等待后续 TCP 包拼接
                return;
            }

            int headerLen = headerEnd - readerIndex;
            byte[] headerBytes = new byte[headerLen];
            in.readBytes(headerBytes);
            // 跳过 \r\n\r\n
            in.skipBytes(4);

            String headerText = new String(headerBytes, StandardCharsets.ISO_8859_1);
            handleHttp(ctx, headerText);

            if (!isWebSocket) {
                // 普通静态资源请求响应后直接关闭连接
                return;
            }
        }
        // 升级为 WebSocket 协议后，流式解码 WebSocket 帧 (支持 TCP 跨包重组)
        dispatchFrames(ctx, in);
    }

    private void handleHttp(ChannelHandlerContext ctx, String headerText) {
        String[] lines = headerText.split("\r\n");
        if (lines.length == 0) {
            ctx.close();
            return;
        }

        String[] reqParts = lines[0].split(" ");
        if (reqParts.length < 2) {
            ctx.close();
            return;
        }
        String method = reqParts[0];
        String uri = reqParts[1];

        boolean isUpgrade = false;
        String wsKey = null;
        String hostHeader = null;
        String originHeader = null;

        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                if ("upgrade".equals(name) && "websocket".equalsIgnoreCase(val)) {
                    isUpgrade = true;
                } else if ("sec-websocket-key".equals(name)) {
                    wsKey = val;
                } else if ("host".equals(name)) {
                    hostHeader = val;
                } else if ("origin".equals(name)) {
                    originHeader = val;
                }
            }
        }

        if (isUpgrade && wsKey != null && uri.startsWith("/ws")) {
            // 跨站页面能对本地端口发起 WS 连接，Origin 与 Host 不一致即拒绝
            if (!isSameOrigin(originHeader, hostHeader)) {
                Constants.LOG.warn("拒绝跨站 WebSocket 连接: Origin={} Host={}", originHeader, hostHeader);
                HttpResponseWriter.sendError(ctx, HttpError.FORBIDDEN);
                return;
            }
            authAttempt = server.beginAuthAttempt(ctx.channel());
            if (authAttempt == null) {
                HttpResponseWriter.sendError(ctx, HttpError.TOO_MANY_REQUESTS);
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
        } else if ("GET".equalsIgnoreCase(method)) {
            String cleanUri = uri.indexOf('?') >= 0 ? uri.substring(0, uri.indexOf('?')) : uri;
            if (cleanUri.contains("..") || cleanUri.contains("\\")) {
                HttpResponseWriter.sendError(ctx, HttpError.FORBIDDEN);
                return;
            }
            HttpRoute route = server.routeTable().match(cleanUri);
            if (route == null) {
                HttpResponseWriter.sendError(ctx, HttpError.NOT_FOUND);
                return;
            }
            handleRoute(ctx, route, cleanUri);
        } else {
            HttpResponseWriter.sendError(ctx, HttpError.METHOD_NOT_ALLOWED);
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
     * 执行命中的功能路由：处理器异常与空响应统一收口为 500，响应写出保持服务端统一格式
     */
    private void handleRoute(ChannelHandlerContext ctx, HttpRoute route, String cleanUri) {
        HttpResponse response;
        try {
            response = route.handle(new HttpRequest(cleanUri, server.activeSession()));
        } catch (Throwable t) {
            Constants.LOG.error("HTTP 路由处理异常: {}", cleanUri, t);
            HttpResponseWriter.sendError(ctx, HttpError.INTERNAL_ERROR);
            return;
        }
        if (response == null) {
            Constants.LOG.error("HTTP 路由返回空响应: {}", cleanUri);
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
        }
        // 抢占旧会话并通知会话作用域端口清理其状态
        server.activateSession(ctx.channel());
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
        releaseAuthSlot();
        server.deactivateSession(ctx.channel());
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
        ctx.close();
        super.exceptionCaught(ctx, cause);
    }
}
