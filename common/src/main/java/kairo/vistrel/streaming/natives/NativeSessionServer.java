package kairo.vistrel.streaming.natives;

import java.util.List;
import java.util.Objects;
import kairo.vistrel.Constants;
import kairo.vistrel.config.VistrelConfig;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.OpenH264Loader;
import kairo.vistrel.streaming.SessionCollaborators;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.EmbeddedHttpServer;
import kairo.vistrel.streaming.http.ChannelPipelineFactory;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.SessionCookies;
import kairo.vistrel.streaming.signaling.OfferResult;
import kairo.vistrel.streaming.signaling.SignalingDelegate;
import kairo.vistrel.streaming.signaling.SignalingServer;
import kairo.vistrel.util.Addresses;

/**
 * 基于底层 JNI NativeBridge 的 WebRTC 网络与信令服务实现
 *
 * <p>实例可重复启停：每次 {@link #start} 按当轮协调端口与文本输入出口重建信令层与
 * HTTP/WS 宿主，{@link #stop} 释放它们并把实例留在可再次启动的状态。
 */
public final class NativeSessionServer implements SessionServer {
    private final HttpRouteTable routeTable;
    private final SessionCollaborators collaborators;
    private volatile SignalingServer signalingServer;
    private volatile ChannelPipelineFactory pipelineFactory;
    private volatile EmbeddedHttpServer httpServer;
    private volatile boolean running = false;

    /**
     * @param routeTable      HTTP 路由表
     * @param collaborators   当轮协作对象；组合根每次启动前发布，本实例在 start 时读取
     */
    public NativeSessionServer(HttpRouteTable routeTable, SessionCollaborators collaborators) {
        this.routeTable = Objects.requireNonNull(routeTable, "routeTable 不能为空");
        this.collaborators = Objects.requireNonNull(collaborators, "collaborators 不能为空");
    }

    @Override
    public void onSessionStateChanged() {
        SignalingServer signaling = signalingServer;
        if (signaling != null) {
            signaling.onSessionStateChanged();
        }
    }

    @Override
    public synchronized boolean start(String address, int port) {
        if (running) {
            return true;
        }
        try {
            NativeBridge.load();
        } catch (RuntimeException e) {
            Constants.LOG.error("启动 NativeSessionServer 失败: {}", e.getMessage());
            return false;
        }
        try {
            SessionCollaborators.Snapshot snapshot = collaborators.current();
            SignalingServer signaling =
                    new SignalingServer(signalingDelegate(), snapshot.profile(), snapshot.textInput(), List.of());
            ChannelPipelineFactory pipeline = new ChannelPipelineFactory(routeTable);
            Runnable closeOnShutdown = () -> signaling.closeActiveSession(SessionServer.CloseReason.SHUTDOWN);
            EmbeddedHttpServer http = new EmbeddedHttpServer(() -> pipeline.pipeline(signaling), closeOnShutdown);
            signalingServer = signaling;
            pipelineFactory = pipeline;
            httpServer = http;
            // 服务端 trickle 的候选经信令层推给当前活跃连接
            NativeBridge.setLocalIceCandidateSink(signaling::sendToActiveClient);
            // 软编库由 Native 在 natives 目录内按 codec 注册表解析（文件经网页设置导入），
            // 不发起网络下载
            // 媒体面与信令共用监听地址与端口号：固定端口，防火墙一条 TCP+UDP 规则就能放行
            NativeBridge.startEngine(
                    OpenH264Loader.libDir(),
                    mediaBindAddress(address, port),
                    VistrelConfig.current().softwareEncoder()
            );
            http.start(address, port);
            running = true;
            return true;
        } catch (Throwable t) {
            Constants.LOG.error("启动 NativeSessionServer 失败: {}", t.getMessage(), t);
            shutdownComponents();
            NativeBridge.stopEngine();
            return false;
        }
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        try {
            SessionCookies.rotateKey();
            shutdownComponents();
            NativeBridge.stopEngine();
        } catch (Throwable t) {
            Constants.LOG.warn("停止 NativeSessionServer 时发生异常: {}", t.getMessage());
        } finally {
            running = false;
        }
    }

    @Override
    public void closeActiveSession(SessionServer.CloseReason reason) {
        SignalingServer signaling = signalingServer;
        if (signaling != null) {
            signaling.closeActiveSession(reason);
        }
    }

    /**
     * 关闭本轮信令层与 HTTP/WS 宿主并清空引用；可重复调用
     */
    private void shutdownComponents() {
        EmbeddedHttpServer http = httpServer;
        ChannelPipelineFactory pipeline = pipelineFactory;
        httpServer = null;
        pipelineFactory = null;
        signalingServer = null;
        if (http != null) {
            try {
                http.stop();
            } catch (Throwable t) {
                Constants.LOG.warn("停止 HTTP/WS 宿主异常: {}", t.getMessage());
            }
        }
        if (pipeline != null) {
            try {
                pipeline.shutdown();
            } catch (Throwable t) {
                Constants.LOG.warn("停止 HTTP 管道执行器异常: {}", t.getMessage());
            }
        }
    }

    private static SignalingDelegate signalingDelegate() {
        return new SignalingDelegate() {
            @Override
            public OfferResult onOffer(
                    String offerSdpJson,
                    int width,
                    int height,
                    int fps,
                    double bpp,
                    String codec,
                    String backend
            ) {
                NativeResult result = NativeResult.parse(NativeBridge.negotiateOffer(
                        offerSdpJson,
                        width,
                        height,
                        fps,
                        (float) bpp,
                        codec,
                        backend
                ));
                if (!result.ok() || result.data() == null) {
                    return OfferResult.rejected(result.message(), result.retryable());
                }
                return OfferResult.accepted(result.data().toString());
            }

            @Override
            public void onIceCandidate(String candidateJson) {
                NativeBridge.addIceCandidate(candidateJson);
            }

            @Override
            public void onSessionClosed() {
                NativeBridge.closeSession();
            }
        };
    }

    /**
     * 媒体面 UDP 绑定地址：复用信令的监听地址与端口号；IPv6 字面量按 SocketAddr 语法加方括号
     * （格式化交给 {@link Addresses#socketAddress}）
     *
     * <p>解析失败直接抛出：信令面随后无论如何都会因同一地址失败，不先启动引擎可让
     * 失败路径停在 Java 侧，不必跨 JNI 再回滚
     */
    private static String mediaBindAddress(String address, int port) {
        java.net.InetAddress resolved;
        try {
            resolved = java.net.InetAddress.getByName(address);
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("媒体面绑定地址无法解析: " + address, e);
        }
        return Addresses.socketAddress(resolved, port);
    }

    @Override
    public void pushEvent(ClientEvent event) {
        SignalingServer signaling = signalingServer;
        if (signaling != null) {
            signaling.pushEvent(event);
        }
    }
}
