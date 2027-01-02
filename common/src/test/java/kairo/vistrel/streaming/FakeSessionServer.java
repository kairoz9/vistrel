package kairo.vistrel.streaming;

import kairo.vistrel.VistrelService;
import kairo.vistrel.input.InputEventSource;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 纯 Java 内存测试替身 (Test Double)：0 JNI、0 端口占用、秒级模拟推流会话与输入事件
 */
public class FakeSessionServer implements SessionServer {
    /**
     * 测试用档位 ask 出口：直接接受请求档位；应答只含档位字段（codec 与后端身份是会话常量）
     */
    public static final ProfileCoordinator.Applier FAKE_PROFILE_APPLIER =
            (width, height, fps, bpp) -> "{\"width\":"
            + width
            + ",\"height\":"
            + height
            + ",\"fps\":"
            + fps
            + ",\"bpp\":"
            + bpp
            + ",\"bitrate\":4000000}";

    public static class FakeEncoderChannel implements EncoderChannel, InputEventSource {
        public int systemFramesPushed = 0;
        public int audioFramesPushed = 0;
        public boolean vramDirectSupported = false;
        /**
         * 覆盖 caps() 的应答：null 表示按 {@link #vramDirectSupported} 推导，
         * 非 null 时由用例直接给定能力快照
         */
        public EncoderCaps capsOverride = null;

        @Override
        public void pushSystemFrame(ByteBuffer buffer, int width, int height) {
            systemFramesPushed++;
        }

        @Override
        public void pushAudioPcm(ByteBuffer buffer, int samplesPerChannel) {
            audioFramesPushed++;
        }

        @Override
        public EncoderCaps caps() {
            if (capsOverride != null) {
                return capsOverride;
            }
            if (vramDirectSupported) {
                return new EncoderCaps(
                        EncoderCaps.State.CAPABILITIES,
                        List.of(new EncoderCaps.Backend("nvenc", List.of("H264", "H265"), "NVIDIA GeForce RTX 5060"))
                );
            }
            return new EncoderCaps(EncoderCaps.State.NO_HARDWARE, List.of());
        }
    }

    private final List<ClientEvent> events = new CopyOnWriteArrayList<>();
    private final SessionCollaborators collaborators = VistrelService.sessionCollaborators();
    private volatile ProfileCoordinatorPort profile;
    private volatile Consumer<String> textInput;
    private volatile boolean running = false;
    /**
     * start 调用计数：重启用例用它证明自愈真的拆装过（而非冷却期空转）
     */
    public final java.util.concurrent.atomic.AtomicInteger startCount = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger closeCount = new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public synchronized boolean start(String address, int port) {
        SessionCollaborators.Snapshot snapshot = collaborators.current();
        this.profile = snapshot.profile();
        this.textInput = snapshot.textInput();
        this.running = true;
        startCount.incrementAndGet();
        return true;
    }

    @Override
    public synchronized void stop() {
        this.running = false;
    }

    @Override
    public void closeActiveSession(SessionServer.CloseReason reason) {
        closeCount.incrementAndGet();
    }

    /**
     * 测试辅助：控制面替身当前是否处于运行态
     */
    public boolean isRunning() {
        return running;
    }

    @Override
    public void pushEvent(ClientEvent event) {
        events.add(event);
    }

    @Override
    public void onSessionStateChanged() {
        // 测试替身无活跃下行连接：状态刷新为空操作
    }

    /**
     * 测试辅助：检索已推送的下行控制事件（record 等值比较可直接断言）
     */
    public List<ClientEvent> getEvents() {
        return List.copyOf(events);
    }

    /**
     * 测试辅助：模拟浏览器输入文本经已接线的 sink 送达，返回是否仍处于接客窗口
     */
    public boolean emitTextInput(String text) {
        Consumer<String> sink = textInput;
        if (!running || sink == null) {
            return false;
        }
        sink.accept(text);
        return true;
    }

    /**
     * 模拟 offer 协商成功：与生产同链路——Answer JSON 交档位协调器落账
     * （基线种入 + listener 广播初始档位），不经会话状态管道
     */
    public void simulateClientConnected(int width, int height, int fps) {
        simulateClientConnected(width, height, fps, "nvenc");
    }

    /**
     * 模拟 offer 协商成功并指定落账的后端身份
     *
     * @param backend 协商应答的线上后端词汇（nvenc / vulkan_video / software）
     */
    public void simulateClientConnected(int width, int height, int fps, String backend) {
        ProfileCoordinatorPort current = Objects.requireNonNull(profile, "服务未启动");
        current.noteOfferAnswer(
                "{\"width\":"
                + width
                + ",\"height\":"
                + height
                + ",\"fps\":"
                + fps
                + ",\"bpp\":0.1,\"bitrate\":4000000,\"codec\":\"H264\",\"backend\":\""
                + backend
                + "\"}",
                0.1
        );
    }

    public void simulateClientDisconnected() {
        // 与生产同链路：信令层把关闭事件直接投给协调器
        Objects.requireNonNull(profile, "服务未启动").onSessionClosed();
    }
}
