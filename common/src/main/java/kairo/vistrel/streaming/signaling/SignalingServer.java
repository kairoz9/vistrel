package kairo.vistrel.streaming.signaling;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.ProfileCoordinatorPort;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpWire;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.util.Addresses;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 基于 Minecraft 原生 Netty 构建的轻量嵌入式 HTTP 与 WebSocket 信令服务
 */
public final class SignalingServer {
    /**
     * 活跃信令会话生命周期监听端口
     *
     * <p>信令服务在活跃连接切换、断开与清理时回调，供会话作用域端口同步归属状态
     * （如一次性下载票据闸门）。回调在信令通道事件循环上执行，实现不得阻塞。
     */
    public interface SignalingSessionListener {
        /**
         * 新连接成为活跃会话（首次认证通过或同连接重协商）
         *
         * @param owner 不透明会话身份，与 {@link kairo.vistrel.streaming.DownloadTicketGate} 的 owner 口径一致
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
    // 单条输入文本的传输上限：与正向剪贴板转发的 8192 对称，容纳反向粘贴
    private static final int MAX_TEXT_INPUT_LENGTH = 8192;
    // 粗粒度资源闸：只限制单实例同时存在的 TCP 连接数
    private static final int MAX_CONNECTIONS = 64;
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
    private final AtomicReference<String> password = new AtomicReference<>(null);
    private final AtomicReference<Channel> activeChannel = new AtomicReference<>(null);
    // 装配期固化的路由表：精确优先于前缀，最后回落内置静态兜底
    private final HttpRouteTable routeTable;
    // 活跃会话生命周期监听器：构造期固定，回调在事件循环上按序执行
    private final List<SignalingSessionListener> sessionListeners;
    // 认证节流器
    private final AuthThrottle throttle = new AuthThrottle();
    // 会话访问令牌：受保护的 HTTP 接口只认这里签发的令牌，不重复校验密码
    private final AccessTokens accessTokens;
    private final AtomicInteger connectionCount = new AtomicInteger();
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private volatile boolean running = false;
    private volatile boolean accepting = false;

    /**
     * @param delegate         信令委托
     * @param profile          档位协调端口：offer 规划 / Answer 落账 / 偏好同步 / 关闭复位经它直达
     * @param textInput        浏览器文本输入出口，非 {@code null}
     * @param routes           HTTP 路由表（精确优先于前缀），与内置 /api/auth、静态兜底重复或前缀重叠在装配期抛出
     * @param sessionListeners 活跃会话生命周期监听器，非 {@code null} 列表
     * @param accessTokens     会话访问令牌登记表，与受保护 HTTP 接口共享同一实例
     * @throws IllegalArgumentException 路由重复、兜底重复或前缀重叠时抛出
     */
    public SignalingServer(
            SignalingDelegate delegate,
            ProfileCoordinatorPort profile,
            Consumer<String> textInput,
            List<HttpRoute> routes,
            List<SignalingSessionListener> sessionListeners,
            AccessTokens accessTokens
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.profile = Objects.requireNonNull(profile, "profile");
        this.textInput = Objects.requireNonNull(textInput, "textInput");
        this.sessionListeners = List.copyOf(Objects.requireNonNull(sessionListeners, "sessionListeners"));
        this.accessTokens = Objects.requireNonNull(accessTokens, "accessTokens");
        List<HttpRoute> allRoutes = new ArrayList<>();
        // 内置认证查询与静态兜底走同一路由分发管线，功能路由不可重复挂载或覆盖
        allRoutes.add(HttpRoute.get("/api/auth", this::handleAuthQuery));
        allRoutes.add(HttpRoute.fallback(this::handleStaticFile));
        for (HttpRoute route : Objects.requireNonNull(routes, "routes")) {
            allRoutes.add(Objects.requireNonNull(route, "routes 不能包含 null"));
        }
        this.routeTable = new HttpRouteTable(allRoutes);
        // 显示几何变化唤醒推给浏览器（Answer 已带初值，等值不重发）
        profile.addListener(this::onSessionStateChanged);
    }

    /**
     * 内置认证查询：只暴露是否启用，不涉及密码本体
     */
    private HttpResponse handleAuthQuery(HttpRequest request) {
        String expected = password.get();
        boolean required = expected != null && !expected.isEmpty();
        JsonObject authInfo = new JsonObject();
        authInfo.addProperty("passwordRequired", required);
        return new HttpResponse.Bytes(
                HttpResponseStatus.OK,
                "application/json; charset=utf-8",
                GSON.toJson(authInfo).getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 内置静态资源兜底：类路径 /web/ 下的文件，路径穿越与不存在统一拒绝
     */
    private HttpResponse handleStaticFile(HttpRequest request) {
        String path = request.path().replaceAll("^/+", "");
        if (path.isEmpty()) {
            path = "index.html";
        }
        if (path.contains("..") || path.contains("\\")) {
            return new HttpResponse.Error(HttpResponseStatus.FORBIDDEN);
        }
        String resourcePath = "/web/" + path;
        try (InputStream in = getClass().getResourceAsStream(resourcePath)) {
            if (in == null) {
                return new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
            }
            byte[] data = in.readAllBytes();
            return new HttpResponse.Bytes(HttpResponseStatus.OK, HttpWire.contentTypeForPath(path), data);
        } catch (Exception e) {
            Constants.LOG.error("读取静态资源异常: {}", resourcePath, e);
            return new HttpResponse.Error(HttpResponseStatus.INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * 启动信令与静态页面服务（幂等：已运行时直接返回）
     *
     * @param bindAddress     绑定地址（主机名或 IP 字面量）；解析不出或归属不为本机时
     *                        直接报错，不静默回退
     * @param port            监听端口
     * @param initialPassword 访问口令（空串 = 免认证）
     * @throws java.io.IOException bindAddress 无法解析时抛出；端口绑定等其余启动异常在
     *                            实现内部记日志吞掉，调用方须以 {@link #isRunning()} 判定成败
     */
    public synchronized void start(String bindAddress, int port, String initialPassword) throws Exception {
        if (running) {
            return;
        }
        textInputOpen = true;
        setPassword(initialPassword);
        // 主机名走本机 DNS 解析：解析不出或解析出的地址不归属本机时由 bind 直接报错，不静默回退
        InetAddress bindTo;
        try {
            bindTo = InetAddress.getByName(bindAddress);
        } catch (UnknownHostException e) {
            throw new IOException("配置项 bindAddress 无法解析: " + bindAddress, e);
        }
        bossGroup = new NioEventLoopGroup(1);
        // 同步 SDP 协商占住一个 worker，留出余量处理其它连接
        workerGroup = new NioEventLoopGroup(4);
        ServerBootstrap b = new ServerBootstrap();
        b
            .group(bossGroup, workerGroup)
            .channel(NioServerSocketChannel.class)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childOption(ChannelOption.SO_KEEPALIVE, true)
            .childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel ch) {
                    ch.pipeline().addLast(SignalingServer.this.newChannelHandler());
                }
            });

        serverChannel = b.bind(new InetSocketAddress(bindTo, port)).sync().channel();
        running = true;
        accepting = true;
    }

    /**
     * 实际监听端口：传入 0 时由系统分配空闲端口，调用方靠此取回真实端口
     *
     * @return 实际监听端口；服务未启动（无监听通道）时返回 {@code -1}
     */
    public int boundPort() {
        Channel channel = serverChannel;
        return channel != null ? ((InetSocketAddress) channel.localAddress()).getPort() : -1;
    }

    /**
     * 停止接客：关监听端口与当前连接并清空会话访问令牌，引擎与 Netty 线程组保持存活供
     * {@link #stop()} 收尾；幂等
     */
    public synchronized void stopAccepting() {
        textInputOpen = false;
        accessTokens.clear();
        if (!accepting) {
            return;
        }
        accepting = false;
        notifySessionsCleared();

        Channel cur = activeChannel.getAndSet(null);
        if (cur != null && cur.isActive()) {
            cur.writeAndFlush(new CloseWebSocketFrame(1001, "Server shutting down")).addListener(
                    ChannelFutureListener.CLOSE
            );
        }

        if (serverChannel != null) {
            // 有界等待端口释放：紧随的重启才能确定性 bind 成功
            serverChannel.close().awaitUninterruptibly(1, TimeUnit.SECONDS);
            serverChannel = null;
        }
    }

    /**
     * 完整停机：先按 {@link #stopAccepting()} 关闭监听端口与活跃连接，
     * 再依序关闭 boss / worker 线程组（各自有界等待退出）；未运行时直接返回，幂等
     */
    public synchronized void stop() {
        if (!running) {
            return;
        }
        stopAccepting();
        running = false;

        if (bossGroup != null) {
            // quietPeriod=0：无在途任务即完成，不引入默认 2s 安静期；await 兜底防悬挂
            bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
            workerGroup = null;
        }
    }

    /**
     * 设置访问密码；null 或空串表示禁用密码认证，任何连接免密直连。
     * 改密即吊销既有会话访问令牌：令牌只在 WS 认证成功时一次性下发，旧连接必须重新连接并认证
     * 才能再次获得，不能在同一连接上补发
     *
     * @param newPassword 新访问口令（先 trim 后生效）
     */
    public void setPassword(String newPassword) {
        if (newPassword == null || newPassword.trim().isEmpty()) {
            password.set(null);
        } else {
            password.set(newPassword.trim());
        }
        accessTokens.clear();
    }

    public boolean isRunning() {
        return running;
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
     * 通知活跃会话切换：逐个隔离异常，单个监听器失败不得中断信令会话建立
     */
    private void notifySessionActivated(Object owner) {
        for (SignalingSessionListener listener : sessionListeners) {
            try {
                listener.onSessionActivated(owner);
            } catch (Throwable t) {
                Constants.LOG.warn("会话监听器 onSessionActivated 异常", t);
            }
        }
    }

    private void notifySessionClosed(Object owner) {
        for (SignalingSessionListener listener : sessionListeners) {
            try {
                listener.onSessionClosed(owner);
            } catch (Throwable t) {
                Constants.LOG.warn("会话监听器 onSessionClosed 异常", t);
            }
        }
    }

    private void notifySessionsCleared() {
        for (SignalingSessionListener listener : sessionListeners) {
            try {
                listener.onSessionsCleared();
            } catch (Throwable t) {
                Constants.LOG.warn("会话监听器 onSessionsCleared 异常", t);
            }
        }
    }

    /**
     * 取对端 IP；嵌入式通道没有 InetSocketAddress，统一归入同一桶
     */
    private static String clientIp(Channel channel) {
        SocketAddress address = channel.remoteAddress();
        if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
            return Addresses.host(inet.getAddress());
        }
        return "unknown";
    }

    /**
     * 密码未启用时放行所有连接（免认证模式）；启用后常量时间比对 trim 后的候选值，
     * 短路比较会泄露前缀匹配进度
     */
    boolean verifyPassword(String candidate) {
        String expected = password.get();
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        if (candidate == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                candidate.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 构造单连接 pipeline（测试经 EmbeddedChannel 直驱时同用此入口）
     */
    ChannelHandler[] newChannelHandler() {
        return SignalingChannelHandler.pipeline(this);
    }

    /**
     * 连接并发闸：超过上限时返回 {@code false}；关闭回调始终配对归还计数
     */
    boolean openConnection() {
        if (connectionCount.incrementAndGet() > MAX_CONNECTIONS) {
            Constants.LOG.warn("并发连接数已达上限 {}，拒绝新连接", MAX_CONNECTIONS);
            return false;
        }
        return true;
    }

    void closeConnection() {
        connectionCount.decrementAndGet();
    }

    /**
     * 申请未认证连接槽位；被节流拒绝时返回 {@code null}
     */
    AuthThrottle.Attempt beginAuthAttempt(Channel channel) {
        String ip = clientIp(channel);
        AuthThrottle.Attempt attempt = throttle.tryBegin(ip);
        if (attempt == null) {
            Constants.LOG.warn("认证请求被节流拒绝: {}", ip);
        }
        return attempt;
    }

    void onAuthFailure(Channel channel) {
        throttle.onFailure(clientIp(channel));
    }

    void onAuthSuccess(Channel channel) {
        throttle.onSuccess(clientIp(channel));
    }

    HttpRouteTable routeTable() {
        return routeTable;
    }

    /**
     * 当次 HTTP 请求可用的活跃会话不透明身份；无活跃连接或连接已不活跃时为 {@code null}
     */
    Object activeSession() {
        Channel active = activeChannel.get();
        return active != null && active.isActive() ? active : null;
    }

    /**
     * 新连接成为活跃会话：抢占旧连接、通知会话监听器并关闭旧连接
     */
    void activateSession(Channel channel) {
        Channel prev = activeChannel.getAndSet(channel);
        if (prev != null && prev != channel) {
            accessTokens.revokeOwner(prev);
            notifySessionClosed(prev);
        }
        notifySessionActivated(channel);
        if (prev != null && prev != channel && prev.isActive()) {
            prev.writeAndFlush(new CloseWebSocketFrame(4001, "Preempted by new session")).addListener(
                    ChannelFutureListener.CLOSE
            );
        }
    }

    /**
     * 活跃连接断开：仅当前活跃会话触发清理与关闭通知
     */
    void deactivateSession(Channel channel) {
        if (activeChannel.compareAndSet(channel, null)) {
            accessTokens.revokeOwner(channel);
            notifySessionClosed(channel);
            delegate.onSessionClosed();
            // 会话状态只有一个生产者：关闭事件由观察者（本层）直接投给协调器
            profile.onSessionClosed();
        }
    }

    /**
     * 为已认证且成为活跃会话的连接签发会话令牌
     *
     * @param channel 当前活跃连接
     * @return 令牌明文，仅下发到该连接
     */
    String issueAccessToken(Channel channel) {
        return accessTokens.issue(channel);
    }

    /**
     * 连接关闭时吊销其令牌（仅归属匹配时生效）
     *
     * @param channel 已关闭的连接
     */
    void revokeAccessToken(Channel channel) {
        accessTokens.revokeOwner(channel);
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
