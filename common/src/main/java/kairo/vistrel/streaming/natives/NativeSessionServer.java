package kairo.vistrel.streaming.natives;

import kairo.vistrel.Constants;
import kairo.vistrel.config.VistrelConfig;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.ProfileCoordinatorPort;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.signaling.AccessTokens;
import kairo.vistrel.streaming.signaling.SignalingDelegate;
import kairo.vistrel.streaming.signaling.SignalingServer;
import kairo.vistrel.util.Addresses;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 基于底层 JNI NativeBridge 的 WebRTC 网络与信令服务实现
 */
public final class NativeSessionServer implements SessionServer {
    private final SignalingServer signalingServer;
    private volatile String currentPassword = null;
    private volatile boolean running = false;

    /**
     * @param profile          档位协调端口
     * @param textInput        浏览器文本输入出口
     * @param routeTable       HTTP 路由表
     * @param sessionListeners 活跃会话生命周期监听器
     * @param accessTokens     会话访问令牌登记表，与受保护 HTTP 接口共享同一实例
     * @param password         与 HTTP 端点共享的访问口令引用
     */
    public NativeSessionServer(
            ProfileCoordinatorPort profile,
            Consumer<String> textInput,
            HttpRouteTable routeTable,
            List<SignalingServer.SignalingSessionListener> sessionListeners,
            AccessTokens accessTokens,
            AtomicReference<String> password
    ) {
        Objects.requireNonNull(profile, "profile 不能为空");
        Objects.requireNonNull(textInput, "textInput 不能为空");
        Objects.requireNonNull(routeTable, "routeTable 不能为空");
        Objects.requireNonNull(sessionListeners, "sessionListeners 不能为空");
        Objects.requireNonNull(accessTokens, "accessTokens 不能为空");
        Objects.requireNonNull(password, "password 不能为空");
        this.signalingServer = new SignalingServer(
                new SignalingDelegate() {
                    @Override
                    public NativeResult onOffer(
                            String offerSdpJson,
                            int width,
                            int height,
                            int fps,
                            double bpp,
                            String codec,
                            String backend
                    ) {
                        return NativeResult.parse(NativeBridge.negotiateOffer(
                                offerSdpJson,
                                width,
                                height,
                                fps,
                                (float) bpp,
                                codec,
                                backend
                        ));
                    }

                    @Override
                    public void onIceCandidate(String candidateJson) {
                        NativeBridge.addIceCandidate(candidateJson);
                    }

                    @Override
                    public void onSessionClosed() {
                        NativeBridge.closeSession();
                    }
                },
                profile,
                textInput,
                routeTable,
                sessionListeners,
                accessTokens,
                password
        );
    }

    @Override
    public synchronized void start(String address, int port) {
        if (running) {
            return;
        }

        NativeBridge.load();
        String loadedCodecs = "";
        try {
            // 服务端 trickle 的候选经信令层推给当前活跃连接
            NativeBridge.setLocalIceCandidateSink(signalingServer::sendToActiveClient);
            // 软编库由 Native 在 natives 目录内按 codec 注册表解析（文件经网页设置导入），
            // 不发起网络下载
            // 媒体面与信令共用监听地址与端口号：固定端口，防火墙一条 TCP+UDP 规则就能放行
            loadedCodecs = NativeBridge.startEngine(
                    OpenH264Loader.nativesDirectory(),
                    mediaBindAddress(address, port),
                    VistrelConfig.current().softwareEncoder()
            );
            signalingServer.start(address, port, currentPassword);
            running = true;
        } catch (Throwable t) {
            Constants.LOG.error("启动 NativeSessionServer 失败: {}", t.getMessage(), t);
            NativeBridge.stopEngine();
        } finally {
            // 以 Native 回执为准：解压/二次校验失败时状态接口必须如实报告未加载；
            // 启动失败的引擎已被拆除，不能沿用回执
            OpenH264Loader.confirmLoaded(running ? loadedCodecs : "");
        }
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        try {
            signalingServer.stop();
            NativeBridge.stopEngine();
        } catch (Throwable t) {
            Constants.LOG.warn("停止 NativeSessionServer 时发生异常: {}", t.getMessage());
        } finally {
            running = false;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * 关入口：停止接客与关闭复位广播，Native 引擎保持存活，供采集等写者先退出
     */
    @Override
    public void stopAccepting() {
        if (running) {
            signalingServer.stopAccepting();
        }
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
    public void setPassword(String password) {
        this.currentPassword = password;
        signalingServer.setPassword(password);
    }

    @Override
    public void setAudioBitrate(int bitrateKbps) {
        NativeBridge.load();
        NativeBridge.setAudioBitrate(bitrateKbps);
    }

    @Override
    public void pushEvent(ClientEvent event) {
        signalingServer.pushEvent(event);
    }
}
