package kairo.vistrel;

import kairo.vistrel.capture.AudioCaptureScheduler;
import kairo.vistrel.capture.VideoCaptureScheduler;
import kairo.vistrel.config.VistrelConfig;
import kairo.vistrel.streaming.ProfileCoordinator;
//? if >=26.3 {
import kairo.vistrel.input.Sdl3InputAdapter;
//? } else {
/*import kairo.vistrel.input.GlfwInputAdapter;*/
//? }
import kairo.vistrel.input.InputEventSource;
import kairo.vistrel.input.InputInjector;
import kairo.vistrel.platform.Services;
import kairo.vistrel.streaming.EncoderCaps;
import kairo.vistrel.streaming.EncoderChannel;
import kairo.vistrel.streaming.SessionCollaborators;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.SessionCookies;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.endpoints.AuthHttpEndpoint;
import kairo.vistrel.streaming.http.endpoints.DownloadHttpEndpoint;
import kairo.vistrel.streaming.http.endpoints.HttpEndpoints;
import kairo.vistrel.streaming.natives.NativeEncoderChannel;
import kairo.vistrel.streaming.natives.NativeProfileApplier;
import kairo.vistrel.streaming.natives.NativeSessionServer;
import kairo.vistrel.util.Addresses;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;

/**
 * Vistrel 统一应用服务总控
 *
 * <p>
 * 对外是 Mixin 与系统接入层使用的静态门面，内部编排推流服务 (SessionServer)、
 * 视频捕获 (VideoCaptureScheduler)、音频采集 (AudioCaptureScheduler) 与输入注入 (InputInjector)。
 */
public final class VistrelService {
    /**
     * 当前运行期快照：活跃组件整体不可变，一次原子发布、一次原子摘取（null = 未运行）
     */
    private static volatile StreamingRuntime runtime = null;
    /**
     * 浏览器访问地址缓存：启动期在启动线程解析一次（解析含 DNS 查询与网卡枚举）
     */
    private static volatile String accessUrl = null;
    /**
     * 两次自动重启的最小间隔：编码线程若反复停滞，避免重启风暴
     */
    private static final long STALL_RESTART_MIN_INTERVAL_NS = 30_000_000_000L;
    /**
     * 拆除落地等待上限：含写者清理（音频采集线程 join 500ms）与最长 5s 的显存注销确认
     */
    private static final long TEARDOWN_AWAIT_SECONDS = 10;
    /**
     * 控制面：手动启停与自愈重启共用的串行队列 + 自愈冷却闸；冷却只约束自愈，手动不受限
     */
    private static final RestartGate CONTROL = new RestartGate(STALL_RESTART_MIN_INTERVAL_NS, System::nanoTime);
    /**
     * 当轮协作对象链路：组合根每次启动前发布当轮协调端口与文本输入出口，
     * 控制面实例（含测试替身）构造时共享同一实例
     */
    private static final SessionCollaborators SESSION_COLLABORATORS = new SessionCollaborators();

    private VistrelService() {
    }

    /**
     * 组合根持有的协作对象链路：控制面实例构造时与其共享同一实例
     *
     * @return 单例链路，不为 {@code null}
     */
    public static SessionCollaborators sessionCollaborators() {
        return SESSION_COLLABORATORS;
    }

    /**
     * 显存直通只由硬编后端提供：NVENC 与 Vulkan Video 能直接消费显存槽位，软编只能编码主机帧
     *
     * @param caps 本机编码能力快照
     * @return 至少有一个硬件后端返回 {@code true}
     */
    private static boolean supportsVramDirect(EncoderCaps caps) {
        return caps.hasHardware();
    }

    /**
     * 能力快照的可读描述，启动日志用
     *
     * @param caps 本机编码能力快照
     */
    private static String describeCaps(EncoderCaps caps) {
        return switch (caps.state()) {
            case NOT_PROBED -> "未探测 (引擎尚未启动)";
            case NO_HARDWARE -> "无硬件编码器 (仅软件编码)";
            case CAPABILITIES -> caps
                .backends()
                .stream()
                .map(b -> b.kind() + b.codecs() + (b.gpu().isEmpty() ? "" : "@" + b.gpu()))
                .collect(java.util.stream.Collectors.joining(", "));
        };
    }

    /**
     * 标准启动入口：以全局配置视图 ({@code VistrelConfig::current}) 与默认 Native 实例启动
     */
    public static synchronized void start() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> VistrelConfig.current().password());
        HttpRouteTable routeTable =
                HttpEndpoints.assemble(
                        auth,
                        new DownloadHttpEndpoint(List.of(VistrelClientHooks::screenshotsDirectory))
        );
        NativeEncoderChannel dataPlane = new NativeEncoderChannel();
        SessionServer server = new NativeSessionServer(routeTable, SESSION_COLLABORATORS);
        start(VistrelConfig::current, server, dataPlane, dataPlane, new NativeProfileApplier());
    }

    /**
     * 依赖注入启动入口：允许测试与高级场景注入自定义配置视图、控制面服务、数据面通道与档位 ask 出口。
     *
     * @param config      配置视图
     * @param server      控制面服务实例；可跨启停复用，每次启动按当轮协作对象装配
     * @param encoder     数据面编码通道实现
     * @param inputEvents 输入事件源实现
     * @param applier     阻塞式档位 ask 出口；只在后台工作线程调用
     */
    public static synchronized void start(
            Supplier<VistrelConfig> config,
            SessionServer server,
            EncoderChannel encoder,
            InputEventSource inputEvents,
            ProfileCoordinator.Applier applier
    ) {
        if (runtime != null) {
            Constants.LOG.warn("VistrelService 已处于运行状态，忽略重复启动请求");
            return;
        }
        Objects.requireNonNull(config, "配置视图不能为空");
        Objects.requireNonNull(server, "SessionServer 不能为空");
        Objects.requireNonNull(encoder, "EncoderChannel 不能为空");
        Objects.requireNonNull(inputEvents, "InputEventSource 不能为空");
        Objects.requireNonNull(applier, "档位 ask 出口不能为空");

        VistrelClientHooks.resetJoinNotice();

        try {
            VistrelConfig cfg = Objects.requireNonNull(config.get(), "配置视图求值结果不能为空");
            // 1. 内容档位协调器：会话状态的唯一生产者（三路输入的阻塞 ask 汇聚点，ask 只在工作线程）
            ProfileCoordinator profileCoordinator = new ProfileCoordinator(applier);
            // 2. 组装采集调度器：显存直通能力在此求值一次（本机是否有硬件编码能力），
            //    会话是否真的跑在硬编上由 applyState 里的 state.hardware() 二次判定——
            //    两者同时成立才启用显存直通
            VideoCaptureScheduler videoScheduler = new VideoCaptureScheduler(
                    encoder,
                    () -> cfg.vramDirect() && supportsVramDirect(encoder.caps()),
                    profileCoordinator::current
            );
            // 编码线程停滞时由显存管线心跳超时触发，整套推流服务自动重启自愈
            videoScheduler.setEncoderStallListener(() -> autoRestartEngine(videoScheduler));
            // 3. 唤醒音频环回会话
            AudioCaptureScheduler audioScheduler = new AudioCaptureScheduler(encoder, profileCoordinator::current);
            // 4. 构造输入注入器（平台适配器的版本差异在此单点选择）；光标内缝在此转统一事件
            //? if >=26.3 {
            InputInjector injector = new InputInjector(
                    inputEvents,
                    new Sdl3InputAdapter(),
                    VistrelService::isStreaming,
                    VistrelClientHooks::onCursorState
            );
            //? } else {
            /*InputInjector injector = new InputInjector(
                    inputEvents, new GlfwInputAdapter(), VistrelService::isStreaming, VistrelClientHooks::onCursorState);*/
            //? }
            // 5. 监听装配（唤醒不带状态）
            profileCoordinator.addListener(videoScheduler::applySessionState);
            profileCoordinator.addListener(audioScheduler::applySessionState);
            profileCoordinator.addListener(server::onSessionStateChanged);
            profileCoordinator.addListener(VistrelClientHooks::applySessionState);
            // 整体发布运行期快照与当轮协作对象绑定：协调器先于 server.start 启动，
            // 启动窗口内监听器即可见活跃组件，控制面 start 时读得到当轮协作对象
            runtime = new StreamingRuntime(
                    config,
                    server,
                    encoder,
                    inputEvents,
                    profileCoordinator,
                    videoScheduler,
                    audioScheduler,
                    injector
            );
            SESSION_COLLABORATORS.bind(profileCoordinator, injector::enqueueText);
            profileCoordinator.start();
            if (!server.start(cfg.bindAddress(), cfg.port())) {
                throw new IllegalStateException("网络服务未能启动");
            }
            // 解析只在启动线程做一次，status 展示只读缓存
            accessUrl = Addresses.accessUrl(cfg.bindAddress(), cfg.port());
            if (Services.PLATFORM.isDevelopmentEnvironment()) {
                Constants.LOG.info("================================================================================");
                Constants.LOG.info("  Vistrel 服务已启动");
                Constants.LOG.info("  访问地址: {}", accessUrl);
                Constants.LOG.info("  访问密码: {}", cfg.password().isEmpty() ? "未启用（免认证）" : "[" + cfg.password() + "]");
                Constants.LOG.info("  本机硬件加速能力: {}", describeCaps(encoder.caps()));
                Constants.LOG.info("================================================================================");
            }
        } catch (Throwable t) {
            Constants.LOG.error("VistrelService 启动失败: {}", t.getMessage(), t);
            stop();
        }
    }

    /**
     * 统一停机入口：先停网络控制面与底层引擎，再按视频采集 → 音频采集的顺序拆除写者
     *
     * <p>
     * 拆除动作会释放 {@code capture()} 正在使用的 GPU 资源，两者必须同处渲染线程才不会交错，
     * 因此在非渲染线程调用时投递到渲染线程执行。本方法等待拆除落地才返回：
     * 端口、native 引擎与 GPU 资源在返回时已彻底释放，紧随的启动不会与本次拆除相撞。
     * 渲染线程调用或无实例时就地拆除，等待即刻完成。
     */
    public static void stop() {
        CountDownLatch tornDown = stopInternal();
        if (tornDown != null && !awaitTeardown(tornDown)) {
            Constants.LOG.warn("停机拆除 {}s 内未完成，端口与引擎可能尚未释放", TEARDOWN_AWAIT_SECONDS);
        }
    }

    /**
     * 口令变更后轮换 Cookie 签名密钥并踢掉当前活跃串流
     */
    public static void onPasswordChanged() {
        StreamingRuntime rt = runtime;
        if (rt == null) {
            return;
        }
        SessionCookies.rotateKey();
        rt.server().closeActiveSession(SessionServer.CloseReason.AUTH_REVOKED);
    }

    /**
     * 投递控制面操作（/vistrel 命令层经此派发，与启停、自愈同一条串行队列）
     *
     * @param action 控制面动作，在控制面单线程串行执行
     * @throws NullPointerException action 为 {@code null} 时抛出
     */
    public static void submitControl(Runnable action) {
        Objects.requireNonNull(action, "控制面动作不能为空");
        CONTROL.submit(action);
    }

    /**
     * 停机并返回拆除完成信号
     *
     * @return 拆除落地后归零的闩锁；服务本就未运行时返回 null，无需等待
     */
    private static synchronized CountDownLatch stopInternal() {
        StreamingRuntime rt = runtime;
        if (rt == null) {
            return null;
        }
        // 摘取先于拆解：停机当刻起 isRunning / isStreaming / getters 即刻失效
        runtime = null;
        SESSION_COLLABORATORS.clear();
        accessUrl = null;
        VistrelClientHooks.resetJoinNotice();
        // 先停服务：同步关闭监听入口、活跃会话与底层引擎，避免拆除窗口内建出半死活会话
        try {
            rt.server().stop();
        } catch (Throwable t) {
            Constants.LOG.warn("停止 SessionServer 异常: {}", t.getMessage());
        }
        rt.coordinator().shutdown();

        CountDownLatch teardownDone = new CountDownLatch(1);
        Runnable teardownTask =
                () -> {
            try {
                teardown(rt, true);
            } finally {
                teardownDone.countDown();
            }
        };
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.isSameThread()) {
            // 无 Minecraft 实例或已在渲染线程则就地执行
            teardownTask.run();
            return teardownDone;
        }
        try {
            mc.execute(teardownTask);
        } catch (Throwable t) {
            // 投递失败说明渲染循环已不可靠：就地只跑与渲染线程无关的部分。
            // GPU 拆除跳过——撞上仍活着的渲染循环就是并发拆 GL/Vulkan 资源，
            // 宁可留资源随引擎关停回收，也不赌一帧中段的并发拆除
            Constants.LOG.warn("停机任务投递渲染线程失败，GPU 拆除跳过: {}", t.getMessage());
            try {
                teardown(rt, false);
            } finally {
                teardownDone.countDown();
            }
        }
        return teardownDone;
    }

    /**
     * 等待拆除落地：超时或中断都返回 false（拆除可能仍在进行）
     */
    private static boolean awaitTeardown(CountDownLatch latch) {
        try {
            return latch.await(TEARDOWN_AWAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 执行实际拆除：入参是 stop() 当场捕获的实例，与并发的 start() 互不干扰。
     * {@code includeGpu} 为 false 时跳过视频调度器（GL/Vulkan 资源只能渲染线程拆，
     * 投递渲染线程失败的兜底路径就地带音频、输入与网络收尾）
     */
    private static void teardown(StreamingRuntime rt, boolean includeGpu) {
        try {
            // 0. 先释放远端按住的按键：运行期已摘除，帧头的 STREAMING_EXIT 不会再触发
            rt.injector().releaseAll();
        } catch (Throwable t) {
            Constants.LOG.warn("释放输入状态异常: {}", t.getMessage());
        }
        try {
            // 1. 关闭视频捕获调度器（GL/Vulkan 资源，必须渲染线程）
            if (includeGpu) {
                rt.video().cleanup();
            }
        } catch (Throwable t) {
            Constants.LOG.warn("停止 VideoCaptureScheduler 异常: {}", t.getMessage());
        }

        try {
            // 2. 关闭音频环回会话 (内部会 join 等待采集线程退出)
            rt.audio().cleanup();
        } catch (Throwable t) {
            Constants.LOG.warn("停止 AudioCaptureScheduler 异常: {}", t.getMessage());
        }

        Constants.LOG.info("Vistrel 服务已停止");
    }

    /**
     * 渲染线程调用：编码停滞触发入口，移交控制面队列；闭包携带来源实例供过期识别
     */
    private static void autoRestartEngine(VideoCaptureScheduler origin) {
        CONTROL.submit(() -> restartEngine(origin));
    }

    /**
     * 仅测试使用：清空自愈冷却账目
     */
    static void resetRestartCooldownForTest() {
        CONTROL.resetRestartCooldownForTest();
    }

    /**
     * 编码停滞自愈：卡死线程弃置重建整套服务（换新编码线程、CUDA 上下文与槽位），带冷却防风暴；
     * origin 已换代即信号过期跳过。按启动时选定的配置视图、服务工厂与同一套数据面注入件重建，
     * 生产视图跟随全局 current，运行期改密在重启时自然生效
     */
    static void restartEngine(VideoCaptureScheduler origin) {
        StreamingRuntime current = runtime;
        if (current == null || current.video() != origin) {
            Constants.LOG.info("编码停滞信号已过期（实例已换代），跳过自愈重启");
            return;
        }
        if (!CONTROL.tryRestart()) {
            Constants.LOG.warn("编码停滞自愈冷却中，跳过本次自动重启");
            return;
        }
        Constants.LOG.error("编码线程停滞，自动重启推流引擎以重建编码管线");
        // 停机摘除运行期快照，current 不可变且仍持有启动参数
        CountDownLatch tornDown = stopInternal();
        if (tornDown == null) {
            // 服务已不在运行：无需自愈
            return;
        }
        // 拆除在渲染线程落地（含 1s 会话关闭与最长 5s 的编码注销确认）；等它结束后再重启，
        // 否则新旧服务会在端口与 GPU 资源上相撞
        if (!awaitTeardown(tornDown)) {
            Constants.LOG.error("引擎拆除未在期限内完成，放弃自动重启");
            return;
        }
        start(
                current.config(),
                current.server(),
                current.encoder(),
                current.inputEvents(),
                current.coordinator().applier()
        );
    }

    /**
     * 获取当前活跃的视频调度器实例
     *
     * @return 当前活跃实例；服务未启动、启动失败或已停机时返回 {@code null}。
     *         实例随时可能被 start/stop 置空：先存到局部变量再判空使用
     */
    public static VideoCaptureScheduler getVideoCaptureScheduler() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.video();
    }

    /**
     * 是否存在已建立的远程推流玩家会话 (纯内存原子读取，Mixin 优先查询)
     *
     * @return true 表示服务运行中且远程会话已接入；false 表示两者任一不成立
     */
    public static boolean isStreaming() {
        StreamingRuntime rt = runtime;
        return rt != null && rt.coordinator().current() != null;
    }

    /**
     * 当前音频采集调度器；服务未启动、启动失败或已停机时返回 {@code null}
     *
     * <p>实例随时可能被 start/stop 置空：先存到局部变量再判空使用。
     * Mixin 回调与 start/stop 在不同线程并发，字段只能读一次。
     * 设备句柄与 context 就绪位的正本在 {@link AudioCaptureScheduler.LoopbackBinding}，
     * Mixin 钩子直达；本方法仅供 init 尾部钩子取调度器唤醒采集线程。
     */
    public static AudioCaptureScheduler getAudioScheduler() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.audio();
    }

    /**
     * 服务集群是否正在运行
     *
     * @return true 表示服务处于运行状态；不代表存在远程会话（会话活跃见 {@link #isStreaming()}）
     */
    public static boolean isRunning() {
        return runtime != null;
    }

    /**
     * 获取当前活跃的控制面服务实例
     *
     * @return 当前活跃实例；服务未启动或已停机时返回 {@code null}，引用随时可能被
     *         start/stop 置空，先存局部变量再判空使用
     */
    public static SessionServer getServer() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.server();
    }

    /**
     * 获取当前活跃的数据面推流通道
     *
     * @return 当前活跃通道；服务未启动或已停机时返回 {@code null}，引用随时可能被
     *         start/stop 置空，先存局部变量再判空使用
     */
    public static EncoderChannel getChannel() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.encoder();
    }

    /**
     * 当前会话状态快照：后端身份、内容相位与生效档位
     *
     * <p>
     * 后端身份是会话实际建成的后端，由协商应答落账。
     *
     * @return 当前会话状态；服务未启动、已停机或尚无活跃会话时返回 {@code null}
     */
    public static SessionServer.SessionState getSessionState() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.coordinator().current();
    }

    /**
     * 当前活跃的档位协调器
     */
    static ProfileCoordinator getProfileCoordinator() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.coordinator();
    }

    /**
     * 当前活跃的输入注入器
     */
    static InputInjector getInputInjector() {
        StreamingRuntime rt = runtime;
        return rt == null ? null : rt.injector();
    }

    /**
     * 浏览器访问地址：读启动期缓存，缓存未就绪（未启动/已停机）时回落回环地址。
     *
     * @return 形如 {@code http://<host>:<port>} 的完整访问地址，永不返回 {@code null}
     */
    public static String getAccessUrl() {
        String cached = accessUrl;
        if (cached != null) {
            return cached;
        }
        return "http://127.0.0.1:" + VistrelConfig.current().port();
    }

    /**
     * 一次启停周期的运行期快照：活跃组件与重建所需启动参数整体不可变，
     * 只经原子发布与摘取迁移
     */
    private record StreamingRuntime(
            Supplier<VistrelConfig> config,
            SessionServer server,
            EncoderChannel encoder,
            InputEventSource inputEvents,
            ProfileCoordinator coordinator,
            VideoCaptureScheduler video,
            AudioCaptureScheduler audio,
            InputInjector injector
    ) {}

    /**
     * 控制面内件：串行队列 + 自愈冷却闸（{@code 0 = 从未放行}）
     */
    static final class RestartGate {
        private final long restartCooldownNanos;
        private final LongSupplier clockNanos;
        private final AtomicLong lastRestartNanos = new AtomicLong(0L);
        private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "Vistrel-Control");
            thread.setDaemon(true);
            return thread;
        });

        RestartGate(long restartCooldownNanos, LongSupplier clockNanos) {
            this.restartCooldownNanos = restartCooldownNanos;
            this.clockNanos = clockNanos;
        }

        void submit(Runnable action) {
            executor.execute(action);
        }

        /**
         * 自愈冷却检查：距上次放行不足冷却期返回 false；放行并记账返回 true
         */
        boolean tryRestart() {
            long now = clockNanos.getAsLong();
            long last = lastRestartNanos.get();
            if (last != 0L && now - last < restartCooldownNanos) {
                return false;
            }
            return lastRestartNanos.compareAndSet(last, now);
        }

        /**
         * 仅测试使用：清空自愈冷却账目
         */
        void resetRestartCooldownForTest() {
            lastRestartNanos.set(0L);
        }
    }
}
