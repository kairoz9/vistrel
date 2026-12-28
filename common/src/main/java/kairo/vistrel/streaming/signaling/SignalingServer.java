package kairo.vistrel.streaming.signaling;

import com.google.gson.Gson;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.ProfileCoordinatorPort;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.signaling.SignalingMessages.Candidate;
import kairo.vistrel.streaming.signaling.SignalingMessages.Inbound;
import kairo.vistrel.streaming.signaling.SignalingMessages.Offer;
import kairo.vistrel.streaming.signaling.SignalingMessages.Settings;
import kairo.vistrel.streaming.signaling.SignalingMessages.TextInput;
import kairo.vistrel.streaming.signaling.SignalingMessages.Viewport;

/**
 * 信令会话协调与 WebSocket 入站消息处理：活跃会话抢占、生命周期监听、显示几何推送与 offer 协商
 *
 * <p>{@code @Sharable}：实例按服务一份、挂载到每条连接的 handler 链；所有字段均为服务级共享状态，
 * 连接身份一律由 {@link ChannelHandlerContext#channel()} 提供，不持有逐连接可变状态。
 */
@Sharable
public final class SignalingServer extends SimpleChannelInboundHandler<TextWebSocketFrame> {
    /**
     * 活跃信令会话生命周期监听端口
     *
     * <p>信令服务在活跃连接切换与断开时回调，供会话作用域端口同步归属状态。
     * 回调在信令通道事件循环上执行，实现不得阻塞。
     */
    public interface SignalingSessionListener {
        /**
         * 新连接认证通过并成为活跃会话
         *
         * @param owner 不透明会话身份（活跃连接的字符串 ID）
         */
        void onSessionActivated(String owner);

        /**
         * 指定会话结束（断开或被新会话抢占）
         *
         * @param owner 不透明会话身份（活跃连接的字符串 ID）
         */
        void onSessionClosed(String owner);
    }

    private static final Gson GSON = new Gson();
    // 显示几何推送去重键的未下发值
    private static final long GEOMETRY_UNSENT = -1L;
    // 信令委托
    private final SignalingDelegate delegate;
    // 档位协调端口：规划、落账、关闭复位与显示几何推送都由它驱动
    private final ProfileCoordinatorPort profile;
    // 浏览器文本输入分发出口；截断与推流闸门由 InputInjector 负责
    private final Consumer<String> textInput;
    // 最近一次已下发（Answer 或推送）的显示几何；等值唤醒不重发
    private final AtomicLong sentGeometry = new AtomicLong(GEOMETRY_UNSENT);
    private final AtomicReference<Channel> activeChannel = new AtomicReference<>(null);
    // 活跃会话生命周期监听器：构造期固定，回调在事件循环上按序执行
    private final List<SignalingSessionListener> sessionListeners;

    /**
     * @param delegate         信令委托
     * @param profile          档位协调端口：offer 规划 / Answer 落账 / 偏好同步 / 关闭复位经它直达
     * @param textInput        浏览器文本输入出口，非 {@code null}
     * @param sessionListeners 活跃会话生命周期监听器，非 {@code null} 列表
     */
    public SignalingServer(
            SignalingDelegate delegate,
            ProfileCoordinatorPort profile,
            Consumer<String> textInput,
            List<SignalingSessionListener> sessionListeners
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.profile = Objects.requireNonNull(profile, "profile");
        this.textInput = Objects.requireNonNull(textInput, "textInput");
        this.sessionListeners = List.copyOf(Objects.requireNonNull(sessionListeners, "sessionListeners"));
        // 显示几何变化唤醒推给浏览器（Answer 已带初值，等值不重发）
        profile.addListener(this::onSessionStateChanged);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame frame) {
        String text = frame.text();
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
                    delegate.onIceCandidate(candidate.candidate().toString());
                }
            } else if (msg instanceof TextInput input) {
                textInput.accept(input.text());
            } else if (msg instanceof Settings settings) {
                Viewport viewport = settings.viewport();
                boolean valid = viewport != null && viewport.valid();
                profile.onClientSettings(
                        valid ? viewport.width() : null,
                        valid ? viewport.height() : null,
                        settings.bpp()
                );
            }
        } catch (Throwable t) {
            Constants.LOG.error("处理 WebSocket 信令消息异常: {}", text, t);
        }
    }

    private void handleOffer(ChannelHandlerContext ctx, Offer msg) {
        Viewport viewport = msg.viewport();
        boolean valid = viewport != null && viewport.valid();
        int viewportWidth = valid ? viewport.width() : profile.viewportWidth();
        int viewportHeight = valid ? viewport.height() : profile.viewportHeight();
        if (valid) {
            profile.onClientSettings(viewportWidth, viewportHeight, null);
        }
        double bpp = msg.bpp() != null ? msg.bpp() : ProfileCoordinator.MIN_BPP;
        String sdpJson = msg.sdp() != null ? msg.sdp().toString() : "{}";
        SessionServer.Tier target = profile.plan(viewportWidth, viewportHeight, bpp);
        NativeResult result =
                delegate.onOffer(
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
        boolean active = activeChannel.get() == ctx.channel() && ctx.channel().isActive();
        if (!result.ok() || result.data() == null) {
            if (active) {
                String message = result.message() != null ? result.message() : "协商被拒绝";
                ctx.writeAndFlush(new TextWebSocketFrame(SignalingMessages.errorText(message, result.retryable())));
            }
            return;
        }
        if (!active) {
            return;
        }
        String answerJson = result.data().toString();
        SessionServer.Tier settled = profile.noteOfferAnswer(answerJson, bpp);
        if (settled != null) {
            sentGeometry.set(geometryKey(settled.width(), settled.height()));
        }
        ctx.writeAndFlush(new TextWebSocketFrame(answerJson));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (activeChannel.compareAndSet(ctx.channel(), null)) {
            notifyListeners("onSessionClosed", listener -> listener.onSessionClosed(ctx.channel().id().asLongText()));
            delegate.onSessionClosed();
            // 会话状态只有一个生产者：关闭事件由观察者（本层）直接投给协调器
            profile.onSessionClosed();
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        Constants.LOG.debug("Channel 异常: {}", cause.getMessage());
        ctx.close();
    }

    /**
     * 向活跃 WebSocket 发送优雅关闭帧并释放活跃会话引用；由传输宿主在断连前调用
     */
    public void closeActiveSession() {
        Channel cur = activeChannel.getAndSet(null);
        if (cur != null && cur.isActive()) {
            cur.writeAndFlush(new CloseWebSocketFrame(1001, "Server shutting down")).addListener(
                    ChannelFutureListener.CLOSE
            );
        }
    }

    /**
     * 向当前活跃连接推送一条信令 JSON（服务端 ICE 候选 trickle 用）
     *
     * 由 Rust Native 线程调用，Netty 的 writeAndFlush 本身线程安全；无活跃连接时静默丢弃。
     *
     * @param json 信令 JSON 文本，原样下发不加工
     */
    public void sendToActiveClient(String json) {
        Channel cur = activeChannel.get();
        if (cur != null && cur.isActive()) {
            cur.writeAndFlush(new TextWebSocketFrame(json));
        }
    }

    /**
     * 推送下行控制事件统一入口：Gson 按事件 record 组件名序列化，线格式与网页端对齐
     *
     * 渲染线程经服务层调用，writeAndFlush 异步入队；无活跃连接时静默丢弃。
     *
     * @param event 下行控制事件 record
     */
    public void pushEvent(ClientEvent event) {
        sendToActiveClient(GSON.toJson(event));
    }

    /**
     * 档位协调器唤醒：把显示几何同步排到通道事件循环上。
     *
     * <p>唤醒可能来自渲染线程、后台 ask 线程或信令线程；收敛到事件循环后与信令帧写入串行，
     * 也不必在唤醒方线程上序列化信令帧。
     */
    private void onSessionStateChanged() {
        Channel channel = activeChannel.get();
        if (channel == null) {
            return;
        }
        channel.eventLoop().execute(this::pushDisplayGeometry);
    }

    /**
     * 下发当前显示几何：状态在推送时现读；等值唤醒（Answer 初值、相位翻转、纯码率重配）不重发，
     * 迟到的唤醒由现值幂等吸收——浏览器只镜像服务端状态，不参与时序判断。
     */
    private void pushDisplayGeometry() {
        SessionServer.SessionState state = profile.current();
        if (state == null) {
            return;
        }
        Channel channel = activeChannel.get();
        if (channel == null || !channel.isActive()) {
            return;
        }
        SessionServer.Tier tier = state.tier();
        long geometry = geometryKey(tier.width(), tier.height());
        if (sentGeometry.getAndSet(geometry) == geometry) {
            return;
        }
        sendToActiveClient(GSON.toJson(ClientEvent.DisplayGeometry.of(tier.width(), tier.height())));
    }

    /**
     * 显示几何去重键：宽高各占 32 位
     */
    private static long geometryKey(int width, int height) {
        return ((long) width << 32) | (height & 0xFFFFFFFFL);
    }

    /**
     * 逐个隔离异常：单个监听器失败不得中断信令会话建立
     */
    private void notifyListeners(String event, Consumer<SignalingSessionListener> action) {
        for (SignalingSessionListener listener : sessionListeners) {
            try {
                action.accept(listener);
            } catch (Throwable t) {
                Constants.LOG.warn("会话监听器 {} 异常", event, t);
            }
        }
    }

    /**
     * 新连接成为活跃会话：抢占旧连接、通知会话监听器并关闭旧连接
     *
     * @param channel 新活跃连接
     */
    public void activateSession(Channel channel) {
        Channel prev = activeChannel.getAndSet(channel);
        if (prev != null && prev != channel) {
            notifyListeners("onSessionClosed", listener -> listener.onSessionClosed(prev.id().asLongText()));
        }
        notifyListeners("onSessionActivated", listener -> listener.onSessionActivated(channel.id().asLongText()));
        if (prev != null && prev != channel && prev.isActive()) {
            prev.writeAndFlush(new CloseWebSocketFrame(4001, "Preempted by new session")).addListener(
                    ChannelFutureListener.CLOSE
            );
        }
    }
}
