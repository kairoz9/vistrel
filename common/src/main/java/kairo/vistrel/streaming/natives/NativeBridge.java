package kairo.vistrel.streaming.natives;

import com.google.common.hash.HashCode;
import com.google.common.hash.Hashing;
import com.google.common.hash.HashingOutputStream;
import com.google.common.io.ByteStreams;
import com.google.common.io.MoreFiles;
import kairo.vistrel.Constants;
import kairo.vistrel.platform.Services;
import kairo.vistrel.streaming.OpenH264Loader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class NativeBridge {
    private static volatile boolean loaded = false;

    /**
     * 引擎库加载唯一入口：显式指定 {@code -Dvistrel.nativeLib} 时直接加载该路径，
     * 否则从 jar 内解压平台原生库到加载器配置目录下的 {@code vistrel/natives/<平台>/}
     *
     * <p>
     * 幂等：已加载时直接返回。缺库或加载失败时抛 {@link RuntimeException} 阻断启动
     * （fail-fast：严禁带着缺失的引擎继续运行）。
     */
    @SuppressWarnings("restricted")
    public static synchronized void load() {
        if (loaded) {
            return;
        }
        try {
            String libName = (Constants.IS_WINDOWS ? "" : "lib")
                    + Constants.MOD_ID
                    + (Constants.IS_WINDOWS ? ".dll" : (Constants.IS_LINUX ? ".so" : ".dylib"));
            Path mainLib = Constants.NATIVE_LIB != null ? Path.of(Constants.NATIVE_LIB) : ensureNativeLib(libName);
            System.load(mainLib.toAbsolutePath().toString());
            OpenH264Loader.setLibraryValidator(NativeBridge::validateOpenH264File);
            loaded = true;
        } catch (Throwable t) {
            Constants.LOG.error("Failed to load Vistrel native library: {}", t.getMessage());
            throw new RuntimeException("Vistrel 原生核心库加载失败，阻断启动", t);
        }
    }

    /**
     * 把 jar 内嵌原生库落到实例目录。已有文件与内嵌资源 SHA-256 一致时跳过写入；
     *
     * @param libName 平台原生库文件名
     * @return 可交给 {@link System#load(String)} 的库文件路径
     * @throws Exception 内嵌资源缺失、目录不可写或替换失败
     */
    private static Path ensureNativeLib(String libName) throws Exception {
        Path dir = Services.PLATFORM
            .getConfigDir()
            .resolve(Constants.MOD_ID)
            .resolve("natives")
            .resolve(Constants.IS_WINDOWS ? "windows" : (Constants.IS_LINUX ? "linux" : "macos"));
        Files.createDirectories(dir);
        Path target = dir.resolve(libName);
        if (Files.isRegularFile(target) && hasSameContent(target, libName)) {
            return target;
        }
        try (InputStream in = openEmbedded(libName)) {
            Path tempFile = Files.createTempFile(dir, "." + libName + "-", ".tmp");
            try {
                Files.copy(in, tempFile, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    // 并发启动时另一实例可能刚把同内容落位并加载（Windows 会锁住目标文件），命中即复用
                    if (Files.isRegularFile(target) && hasSameContent(target, libName)) {
                        return target;
                    }
                    throw e;
                }
            } finally {
                Files.deleteIfExists(tempFile);
            }
        }
        return target;
    }

    private static boolean hasSameContent(Path file, String libName) throws Exception {
        HashCode expected;
        try (InputStream embedded = openEmbedded(libName)) {
            HashingOutputStream hasher = new HashingOutputStream(Hashing.sha256(), ByteStreams.nullOutputStream());
            ByteStreams.copy(embedded, hasher);
            expected = hasher.hash();
        }
        return expected.equals(MoreFiles.asByteSource(file).hash(Hashing.sha256()));
    }

    private static InputStream openEmbedded(String libName) {
        InputStream in = NativeBridge.class.getResourceAsStream("/natives/" + libName);
        if (in == null) {
            throw new IllegalStateException("嵌入式原生库缺失: /natives/" + libName);
        }
        return in;
    }

    /**
     * 引擎库是否已成功加载；{@link #load()} 失败抛出后本方法恒为 {@code false}
     */
    public static boolean isLoaded() {
        return loaded;
    }

    // 纯分发器：会话启停由 Java 信令层自持（offer 成功 / WS 关闭），native 不回调状态
    // 服务端 ICE 候选上抛通道，由 NativeSessionServer 在启动时接入信令推送
    private static volatile java.util.function.Consumer<String> localIceCandidateSink = null;

    /**
     * 接入服务端 ICE 候选的推送通道（通常指向 SignalingServer::sendToActiveClient）
     */
    public static void setLocalIceCandidateSink(java.util.function.Consumer<String> sink) {
        localIceCandidateSink = sink;
    }

    /**
     * 由 Rust Native Core 跨线程推送本端 ICE 候选
     *
     * 入参是 {@code RTCIceCandidateInit} 的 JSON，这里按信令协议包成 candidate 帧
     */
    public static void onLocalIceCandidate(String candidateJson) {
        java.util.function.Consumer<String> sink = localIceCandidateSink;
        if (sink != null) {
            sink.accept("{\"type\":\"candidate\",\"candidate\":" + candidateJson + "}");
        }
    }

    /**
     * 由 Rust Native Core 日志桥逐条推送的 native 日志，转写进 log4j（latest.log 可见）
     *
     * 入参级别序数与 log 门面判别式一致：1=error 2=warn 3=info 4=debug 5=trace
     */
    public static void nativeLog(int level, String message) {
        switch (level) {
            case 1 -> Constants.LOG.error("{}", message);
            case 2 -> Constants.LOG.warn("{}", message);
            case 3 -> Constants.LOG.info("{}", message);
            case 4 -> Constants.LOG.debug("{}", message);
            default -> Constants.LOG.trace("{}", message);
        }
    }

    /**
     * 校验候选 OpenH264 库文件是否被 Rust 侧当前 {@code openh264-sys2} 白名单接受
     *
     * @param path 候选库文件的本地路径（安装时为同目录临时文件，状态查询时为已落盘的库文件）
     * @return 统一信封；成功表示校验通过，失败 {@code message} 为具体原因
     */
    public static native String validateOpenH264(String path);

    private static String validateOpenH264File(Path file) {
        NativeResult result = NativeResult.parse(validateOpenH264(file.toAbsolutePath().toString()));
        if (result.ok()) {
            return "";
        }
        String message = result.message();
        return message == null || message.isBlank() ? "OpenH264 库校验失败" : message;
    }

    /**
     * 初始化 Rust Native 多媒体编解码与 WebRTC 核心引擎
     *
     * @param libDir                软件编码外部库目录（{@code vistrel/natives/}）：Native 按 codec
     *                              注册表自行解析解压后的库文件，Java 只负责安装与展示
     * @param udpBindAddress        媒体面 UDP 绑定地址（`ip:port`）：复用信令的监听地址与端口号；
     *                              缺失或空白抛 {@link IllegalArgumentException}
     * @param softwareEncoderEnabled 配置项 {@code softwareEncoder}：false 时能力清单与协商候选
     *                               不包含软件编码后端，也不加载任何软编库
     * @return 本次成功注入的软件编码 codec 令牌 JSON 数组（如 {@code ["H264"]}）；禁用或全部缺失时
     *         为空数组
     */
    public static native String startEngine(String libDir, String udpBindAddress, boolean softwareEncoderEnabled);

    /**
     * 平滑停止 Rust Native 引擎
     */
    public static native void stopEngine();

    /**
     * 处理 WebRTC Offer SDP 并按目标档位协商
     *
     * @param offerSdpJson WebRTC Offer SDP JSON
     * @param width        目标宽度（内容驱动，非客户端选择）
     * @param height       目标高度
     * @param fps          目标帧率
     * @param bpp          客户端画质档位
     * @param codec        客户端 Codec 偏好（线上令牌 {@code h264}/{@code h265}/{@code av1}；
     *                     {@code null} 表示无偏好，无法识别时协商被拒绝）
     * @param backend      客户端编码后端偏好（线上词汇 {@code nvenc}/{@code vulkan_video}/{@code software}；
     *                     {@code null} 表示无偏好，无法识别或不在本机探测清单内时协商被拒绝）
     * @return 统一信封；成功时 {@code data} 是 Answer（含实际生效的档位、能力清单与
     *         Answer SDP），协商被拒时按 {@code retry} / {@code fatal} 返回原因
     */
    public static native String negotiateOffer(
            String offerSdpJson,
            int width,
            int height,
            int fps,
            float bpp,
            String codec,
            String backend
    );

    /**
     * 阻塞应用新的画质档位
     *
     * <p>这是档位的唯一运行期写路径，成功时 {@code data} 是**实际生效**的档位
     * ({@code width/height/fps/bpp/bitrate})；请求被拒绝按 {@code fatal}、无活跃会话
     * 按 {@code retry} 返回，调用方保持自己上次的生效基线。
     *
     * <p>0 几何 / 0 帧率 Native 按拒绝处理。
     *
     * @param width  目标宽度（内容驱动，非客户端选择）
     * @param height 目标高度
     * @param fps    目标帧率
     * @param bpp    客户端画质档位 (BPP)
     * @return 统一信封；成功时 {@code data} 是实际生效档位
     */
    public static native String applyProfile(int width, int height, int fps, float bpp);

    /**
     * 注入客户端 ICE Candidate
     */
    public static native void addIceCandidate(String candidateJson);

    /**
     * 主动关闭当前处于活跃状态的 WebRTC 会话
     */
    public static native void closeSession();

    /**
     * 从活跃会话的输入环批量提取事件（渲染线程单消费者，每帧头部经 {@code pollAndDispatch} 调用一次）
     *
     * <p>
     * 线格式为若干条 opcode 打头的变长事件连续排列，多字节字段一律大端：
     * {@code 0x01 MouseMove [dx:i16, dy:i16]}、{@code 0x02 MouseButton [btn:u8, action:u8]}、
     * {@code 0x03 Key [code:i32, action:u8]}、{@code 0x04 MouseScroll [sy:i8]}、
     * {@code 0x05 AbsoluteMouseMove [x:u16, y:u16]}。与
     * {@link kairo.vistrel.input.InputEventDecoder} 是同一约定的两端。
     *
     * <p>
     * Native 在本次调用内写完即返回：缓冲区只需在调用期间有效，返回后内容即本批事件
     * （调用方须先 {@code clear()}，事件从缓冲区起点写入）。缓冲容量不足或达到
     * {@code maxEvents} 时按事件边界截断，半条事件不入缓冲。引擎未运行、无活跃会话
     * 或缓冲非 Direct 时返回 0，不视为错误。
     *
     * @param buffer    接收事件字节的堆外 DirectBuffer；Native 只按起始地址写入，
     *                  不读取也不推进 Java 侧 position/limit
     * @param maxEvents 本批最多提取的事件数
     * @return 实际提取的事件数（0 = 无事件或引擎未就绪）
     */
    public static native int pollInputEvents(java.nio.ByteBuffer buffer, int maxEvents);

    /**
     * 查询本机编码能力快照
     *
     * <p>
     * 返回全部可用后端及其 codec 与显卡名，由
     * {@link kairo.vistrel.streaming.EncoderCaps#parse} 解析后缓存。
     *
     * <p>
     * 会话实际在跑什么不在这里，那是协商建成的结果，落账在
     * {@link kairo.vistrel.streaming.SessionServer.EncoderGeneration#backend()}。
     *
     * @return 统一信封；成功时 {@code data} 是
     *         {@code {"state":"capabilities"|"noHardware"|"notProbed",
     *         "backends":[{"kind":"nvenc","codecs":["H264","H265"],"gpu":"显卡名"}]}}。
     *         {@code state} 区分未探测与探测过无硬件，二者诊断意义相反，不得合并
     */
    public static native String queryEncoderCaps();

    /**
     * 批量注册全部显存槽位与同步原语 (JNI 原语层)。
     *
     * <p>协议与结果码（8 元组字段序、{@link ControlStatus}）
     * 只在 {@link NativeWireContract} 定义一次，与 Native 侧
     * {@code encode::hardware::slots::FLAT_STRIDE} 是同一条约定的两端。
     *
     * @param slots 扁平 long[]：逐槽位依序排列的 8 元组，字段序见
     *              {@link NativeWireContract}
     * @return 统一信封；成功时 {@code data} 是
     *         {@code {"code":0,"handle":<绑定句柄>}}；失败时 {@code code} 为非零结果码
     */
    public static native String importVramSlots(long[] slots);

    /**
     * 安全注销并释放 Native 引擎内部缓存的所有外部显存槽位与同步原语
     *
     * @param handle 导入时取得的绑定句柄；旧句柄的注销按空操作成功（导入已随实例销毁）
     * @return 统一信封；成功时 {@code data} 是 {@link ControlStatus}
     *         判别值，仅 0 表示原生侧已确认注销完毕；未确认时调用方不得销毁导出资源——
     *         后果与处置在 {@link kairo.vistrel.streaming.VramBinding#close()} 与
     *         {@link kairo.vistrel.streaming.VramBinding.ReleaseStatus} 定义一次
     */
    public static native String clearVramSlots(long handle);

    /**
     * 向 Native 引擎直通投递显存槽位（单向投递，不等待编码结果）
     *
     * <p>
     * 旧绑定的帧在入口直接丢弃；槽位未取用、重复投递或线程不符返回协议错误。
     *
     * @param handle    导入时取得的绑定句柄
     * @param slot      渲染线程从 {@link #vramSlotState(long)} 快照里选中的空闲槽位
     * @param syncValue 时间线信号量信号值 (Vulkan) 或 0L (OpenGL / 其它无时间线信号量后端)
     * @return {@code 状态码 + 1}；0 是 JNI 异常的默认值，表示未知/故障
     */
    public static native int pushVramSlot(long handle, int slot, long syncValue);

    /**
     * 拉取槽位状态快照：在途掩码 + 编码线程心跳，每采集 tick 一次
     *
     * @param handle 导入时取得的绑定句柄
     * @return packed 回复；位布局见 {@link NativeWireContract}
     */
    public static native long vramSlotState(long handle);

    /**
     * 编码线程最后进入的阶段名（停滞日志用，冷路径）
     *
     * @param handle 导入时取得的绑定句柄
     * @return 阶段中文名；句柄失效或引擎未运行时为 {@code 引擎未运行}
     */
    public static native String stallDiagnostics(long handle);

    /**
     * 向 Native 引擎投递系统内存帧 (PBO 读回 / 软编回退通道)
     *
     * <p>
     * 缓冲区须为 RGBA（byte0=R）DirectBuffer；
     * Native 在本次调用内就拷贝完，返回后缓冲区可立即复用。
     *
     * @param buffer RGBA（byte0=R）像素的堆外 DirectBuffer
     * @param width  可见区宽度（像素）
     * @param height 可见区高度（像素）
     */
    public static native void pushSystemFrame(java.nio.ByteBuffer buffer, int width, int height);

    /**
     * 向 Native 引擎投递一帧音频 PCM 数据 (48kHz Stereo 16-bit PCM)
     *
     * @param buffer            包含 16-bit PCM 的堆外 DirectBuffer (单帧通常为 3840 字节)
     * @param samplesPerChannel 单声道采样点数 (通常为 960，对应 20ms)
     */
    public static native void pushAudioPcm(java.nio.ByteBuffer buffer, int samplesPerChannel);
}
