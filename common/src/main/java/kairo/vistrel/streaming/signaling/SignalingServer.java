package kairo.vistrel.streaming.signaling;

import com.google.gson.Gson;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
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
import kairo.vistrel.streaming.http.endpoints.AccessTokens;

/**
 * 信令会话协调：活跃会话抢占、生命周期监听与显示几何推送
 */
public final class SignalingServer {
    /**
     * 活跃信令会话生命周期监听端口
     *
     * <p>信令服务在活跃连接切换、断开与清理时回调，供会话作用域端口同步归属状态。
     * 回调在信令通道事件循环上执行，实现不得阻塞。
     */
    public interface SignalingSessionListener {
        /**
         * 新连接认证通过并成为活跃会话
         *
         * @param owner 不透明会话身份（活跃连接）
         */
        void onSessionActivated(Object owner);

        /**
         * 指定会话结束（断开或被新会话抢占）
         *
         * @param owner 不透明会话身份
         */
        void onSessionClosed(Object owner);

        /**
         * 接客窗口关闭或服务停止：清理全部会话态
         */
        void onSessionsCleared();
    }

    private static final Gson GSON = new Gson();
    private static final AttributeKey<String> SESSION_ID = AttributeKey.valueOf(SignalingServer.class, "sessionId");
    // 单条输入文本的传输上限：与正向剪贴板转发的 8192 对称，容纳反向粘贴
    private static final int MAX_TEXT_INPUT_LENGTH = 8192;
    // 显示几何推送去重键的未下发值
    private static final long GEOMETRY_UNSENT = -1L;
    // 信令委托
    private final SignalingDelegate delegate;
    // 档位协调端口：规划、落账、关闭复位与显示几何推送都由它驱动
    private final ProfileCoordinatorPort profile;
    // 最近一次已下发（Answer 或推送）的显示几何；等值唤醒不重发
    private final AtomicLong sentGeometry = new AtomicLong(GEOMETRY_UNSENT);
    // 浏览器文本输入出口：认证通过的文本帧直达，关入口后静默丢弃
    private final Consumer<String> textInput;
    // 文本输入通道是否开放：关入口即关闭，不放行僵尸连接的迟到文本
    private volatile boolean textInputOpen = true;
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

    /**
     * 关闭接客窗口：停止文本输入并通知监听器清理会话态；幂等
     */
    public synchronized void stopAccepting() {
        textInputOpen = false;
        notifyListeners("onSessionsCleared", SignalingSessionListener::onSessionsCleared);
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
     * 新连接成为活跃会话：绑定会话 ID、抢占旧连接、通知会话监听器并关闭旧连接
     *
     * @param channel   新活跃连接
     * @param sessionId 令牌携带的会话 ID
     */
    public void activateSession(Channel channel, String sessionId) {
        channel.attr(SESSION_ID).set(Objects.requireNonNull(sessionId, "sessionId"));
        Channel prev = activeChannel.getAndSet(channel);
        if (prev != null && prev != channel) {
            notifyListeners("onSessionClosed", listener -> listener.onSessionClosed(prev));
        }
        notifyListeners("onSessionActivated", listener -> listener.onSessionActivated(channel));
        if (prev != null && prev != channel && prev.isActive()) {
            prev.writeAndFlush(new CloseWebSocketFrame(4001, "Preempted by new session")).addListener(
                    ChannelFutureListener.CLOSE
            );
        }
    }

    /**
     * 活跃连接断开：仅当前活跃会话触发清理与关闭通知
     */
    public void deactivateSession(Channel channel) {
        if (activeChannel.compareAndSet(channel, null)) {
            AccessTokens.rotateKey();
            notifyListeners("onSessionClosed", listener -> listener.onSessionClosed(channel));
            delegate.onSessionClosed();
            // 会话状态只有一个生产者：关闭事件由观察者（本层）直接投给协调器
            profile.onSessionClosed();
        }
    }

    boolean isActiveSession(Channel channel) {
        return activeChannel.get() == channel;
    }

    void onClientSettings(Integer width, Integer height, Double bpp) {
        profile.onClientSettings(width, height, bpp);
    }

    int viewportWidth() {
        return profile.viewportWidth();
    }

    int viewportHeight() {
        return profile.viewportHeight();
    }

    SessionServer.Tier plan(int width, int height, double bpp) {
        return profile.plan(width, height, bpp);
    }

    NativeResult negotiateOffer(
            String sdpJson,
            int width,
            int height,
            int fps,
            double bpp,
            String codec,
            String backend
    ) {
        return delegate.onOffer(sdpJson, width, height, fps, bpp, codec, backend);
    }

    /**
     * Answer 落账并记录初始显示几何，避免随后等值唤醒重复推送
     */
    void settleOfferAnswer(String answerJson, double bpp) {
        SessionServer.Tier settled = profile.noteOfferAnswer(answerJson, bpp);
        if (settled != null) {
            sentGeometry.set(geometryKey(settled.width(), settled.height()));
        }
    }

    void onIceCandidate(String candidateJson) {
        delegate.onIceCandidate(candidateJson);
    }

    /**
     * 已认证连接提交输入文本：关入口/空文本丢弃，超长按传输上限截断
     */
    void acceptTextInput(String text) {
        if (!textInputOpen || text == null || text.isEmpty()) {
            return;
        }
        String accepted = text.length() > MAX_TEXT_INPUT_LENGTH ? text.substring(0, MAX_TEXT_INPUT_LENGTH) : text;
        textInput.accept(accepted);
    }
}
