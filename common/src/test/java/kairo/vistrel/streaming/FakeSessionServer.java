package kairo.vistrel.streaming;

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

        @Override
        public String applyProfile(int width, int height, int fps, double bpp) {
            // 测试替身直接接受请求档位（真实 Native 会回实际生效档位）；
            // 应答只含档位字段——codec 与后端身份是会话常量，不随档位应答走
            return "{\"width\":"
                    + width
                    + ",\"height\":"
                    + height
                    + ",\"fps\":"
                    + fps
                    + ",\"bpp\":"
                    + bpp
                    + ",\"bitrate\":4000000}";
        }
    }

    /**
     * 测试工厂：按生产同构方式为每次启动创建独立替身，并保留创建历史供断言
     */
    public static final class Factory implements SessionServerFactory {
        private final List<FakeSessionServer> created = new CopyOnWriteArrayList<>();

        @Override
        public FakeSessionServer create(ProfileCoordinatorPort profile, Consumer<String> textInput) {
            FakeSessionServer server = new FakeSessionServer(profile, textInput);
            created.add(server);
            return server;
        }

        /**
         * 最近一次创建的替身
         *
         * @return 最近的替身实例
         * @throws IllegalStateException 尚未创建任何实例时抛出
         */
        public FakeSessionServer latest() {
            if (created.isEmpty()) {
                throw new IllegalStateException("尚未创建 FakeSessionServer");
            }
            return created.get(created.size() - 1);
        }

        /**
         * 已创建的替身数量
         *
         * @return 创建次数
         */
        public int createdCount() {
            return created.size();
        }
    }

    private final List<ClientEvent> events = new CopyOnWriteArrayList<>();
    private final ProfileCoordinatorPort profile;
    private final Consumer<String> textInput;
    private volatile boolean running = false;
    private volatile boolean accepting = false;
    private volatile String password = "";
    private volatile int audioBitrate = 0;

    /**
     * @param profile   档位协调端口
     * @param textInput 浏览器文本输入出口
     */
    public FakeSessionServer(ProfileCoordinatorPort profile, Consumer<String> textInput) {
        this.profile = Objects.requireNonNull(profile, "profile 不能为空");
        this.textInput = Objects.requireNonNull(textInput, "textInput 不能为空");
    }

    /**
     * start 调用计数：重启用例用它证明自愈真的拆装过（而非冷却期空转）
     */
    public final java.util.concurrent.atomic.AtomicInteger startCount = new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public synchronized void start(String address, int port) {
        this.running = true;
        this.accepting = true;
        startCount.incrementAndGet();
    }

    @Override
    public synchronized void stop() {
        this.running = false;
        this.accepting = false;
    }

    @Override
    public synchronized void stopAccepting() {
        this.accepting = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void setPassword(String password) {
        this.password = password;
    }

    public String getPassword() {
        return password;
    }

    @Override
    public void setAudioBitrate(int bitrateKbps) {
        this.audioBitrate = bitrateKbps;
    }

    @Override
    public void pushEvent(ClientEvent event) {
        events.add(event);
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
        if (!accepting) {
            return false;
        }
        textInput.accept(text);
        return true;
    }

    public int getAudioBitrate() {
        return audioBitrate;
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
        profile.noteOfferAnswer(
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
        profile.onSessionClosed();
    }
}
