package kairo.vistrel.streaming.signaling;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.signaling.SignalingMessages.Candidate;
import kairo.vistrel.streaming.signaling.SignalingMessages.Inbound;
import kairo.vistrel.streaming.signaling.SignalingMessages.Offer;
import kairo.vistrel.streaming.signaling.SignalingMessages.Settings;
import kairo.vistrel.streaming.signaling.SignalingMessages.TextInput;
import kairo.vistrel.streaming.signaling.SignalingMessages.Viewport;

/**
 * WebSocket 信令消息处理：解析入站文本、协商 Offer、转发 ICE 与文本输入，并在断连时释放活跃会话
 */
public final class WebSocketMessageHandler extends SimpleChannelInboundHandler<TextWebSocketFrame> {
    private final SignalingServer server;

    public WebSocketMessageHandler(SignalingServer server) {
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

    private static Viewport validViewport(Viewport viewport) {
        return viewport != null && viewport.valid() ? viewport : null;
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
