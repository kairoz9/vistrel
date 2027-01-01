package kairo.vistrel;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import kairo.vistrel.capture.VideoCaptureScheduler;
import kairo.vistrel.command.VistrelCommands;
import kairo.vistrel.input.InputInjector;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.ProfileCoordinator;
import kairo.vistrel.streaming.ProfileCoordinator.ContentSnapshot;
import kairo.vistrel.streaming.SessionServer;
import kairo.vistrel.streaming.http.endpoints.DownloadHttpEndpoint;
import net.minecraft.client.Minecraft;

/**
 * 游戏侧入站回调门面：承接 Mixin 与加载器事件，转发到当前活跃的推流服务
 */
public final class VistrelClientHooks {
    /**
     * 本 tick 是否已取得采集时机（渲染线程独占）
     *
     * <p>帧限频器前采集与 runTick 尾部兜底同属一个 tick：限频器被调用时前者先到，
     * 长睡眠后尾部再跑一次会把同一帧采集两遍，故以此标志二选一
     */
    private static boolean captureTakenThisTick = false;
    /**
     * 是否已发过接入提示：不承担会话状态
     */
    private static volatile boolean joinNoticeSent = false;

    private VistrelClientHooks() {
    }

    /**
     * 主渲染循环头部回调（由 MixinMinecraft 触发）
     */
    public static void onRenderFrameHead() {
        captureTakenThisTick = false;
        InputInjector injector = VistrelService.getInputInjector();
        if (injector != null) {
            injector.pollAndDispatch();
        }
    }

    /**
     * 客户端 tick 回调（由各加载器的客户端 tick 事件触发，20Hz）
     */
    public static void onClientTick() {
        ProfileCoordinator profileCoordinator = VistrelService.getProfileCoordinator();
        if (profileCoordinator == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getWindow() == null) {
            return;
        }
        int width = mc.getWindow().getWidth();
        int height = mc.getWindow().getHeight();
        int configFps = mc.options.framerateLimit().get();
        boolean vsync = mc.options.enableVsync().get();
        //? if >=26.3 {
        com.mojang.blaze3d.platform.VideoMode videoMode = mc.getWindow().getActiveVideoMode();
        int refreshHz = videoMode != null ? Math.round(videoMode.getRefreshRate()) : 0;
        //? } else {
        /*int refreshHz = mc.getWindow().getRefreshRate();*/
        //? }
        ContentSnapshot snapshot = new ContentSnapshot(width, height, configFps, vsync, refreshHz);
        if (VistrelService.isStreaming()) {
            profileCoordinator.onContentSnapshot(snapshot, System.nanoTime());
        } else {
            // 无会话只种子快照：纯 Java 读取，不碰采集/输入/JNI，让 offer 按真实内容规划
            profileCoordinator.seedContentSnapshot(snapshot);
        }
    }

    /**
     * 帧限频器入睡前回调（由 FramerateLimiter / RenderSystem Mixin 触发）
     *
     * 限频器在 present 之后调用：此处提交采集，编码与限频睡眠并行，省掉睡眠造成的整段延迟；
     * framerateLimit >= 260 时限频器不被调用，由 {@link #onRenderFrameTail()} 兜底
     */
    public static void onBeforeFrameLimitSleep() {
        captureTakenThisTick = true;
        VideoCaptureScheduler scheduler = VistrelService.getVideoCaptureScheduler();
        if (scheduler != null) {
            scheduler.capture();
        }
    }

    /**
     * 主渲染循环尾部回调（由 MixinMinecraft 触发）
     *
     * 仅作限频器未被调用时的兜底；本 tick 已在限频器前采集过则不重复采集
     */
    public static void onRenderFrameTail() {
        if (captureTakenThisTick) {
            return;
        }
        captureTakenThisTick = true;
        VideoCaptureScheduler scheduler = VistrelService.getVideoCaptureScheduler();
        if (scheduler != null) {
            scheduler.capture();
        }
    }

    /**
     * InputInjector 光标的统一下行事件出口：读当前活跃服务推送，无服务时静默丢弃
     */
    static void onCursorState(boolean visible, int x, int y) {
        SessionServer server = VistrelService.getServer();
        if (server != null) {
            server.pushEvent(ClientEvent.CursorState.of(visible, x, y));
        }
    }

    /**
     * 串流中把游戏内打开网址动作传到远程浏览器
     *
     * @param uri 待打开的网址
     * @return true 表示已接管并推送远程浏览器，调用方必须取消本地打开；false 表示
     *         未接管（未推流、非 http/https 或 uri 为 {@code null}），本地照常打开
     */
    public static boolean onOpenUrl(URI uri) {
        if (!VistrelService.isStreaming() || uri == null) {
            return false;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
        }
        SessionServer server = VistrelService.getServer();
        if (server == null) {
            return false;
        }
        server.pushEvent(ClientEvent.OpenUrl.of(uri.toString()));
        return true;
    }

    /**
     * 旁听 vanilla 剪贴板写入：串流中同步转发远程浏览器
     *
     * <p>空串与超长文本静默丢弃。
     *
     * @param text 剪贴板文本；超上限整体静默丢弃
     */
    public static void onClipboardWritten(String text) {
        if (!VistrelService.isStreaming()
                || text == null
                || text.isEmpty()
                || text.length() > InputInjector.MAX_TEXT_LENGTH) {
            return;
        }
        SessionServer server = VistrelService.getServer();
        if (server == null) {
            return;
        }
        server.pushEvent(ClientEvent.ClipboardWrite.of(text));
    }

    /**
     * 截图写入完成回调（MixinNativeImage 判定 screenshots 路径与下载名后调用）
     *
     * <p>仅串流中发布截图事件；空闲期静默。运行于截图写入工作线程。
     *
     * @param file         已归一化的截图文件路径
     * @param downloadName 带 {@code vistrel-} 前缀的安全下载文件名
     */
    public static void onScreenshotWritten(Path file, String downloadName) {
        if (file == null || downloadName == null || !VistrelService.isStreaming()) {
            return;
        }
        SessionServer server = VistrelService.getServer();
        if (server == null) {
            return;
        }
        Path fileName = file.getFileName();
        if (fileName == null) {
            return;
        }
        String url = DownloadHttpEndpoint.PATH_PREFIX
                + URLEncoder.encode(fileName.toString(), StandardCharsets.UTF_8);
        server.pushEvent(ClientEvent.Screenshot.of(downloadName, url));
    }

    static Path screenshotsDirectory() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameDirectory == null) {
            return null;
        }
        return minecraft.gameDirectory.toPath().toAbsolutePath().normalize().resolve("screenshots");
    }

    /**
     * 会话状态变更唤醒：只做接入提示的边沿检测
     */
    static void applySessionState() {
        ProfileCoordinator coordinator = VistrelService.getProfileCoordinator();
        boolean live = coordinator != null && coordinator.current() != null;
        if (!live) {
            joinNoticeSent = false;
        } else if (!joinNoticeSent) {
            joinNoticeSent = true;
            // 一次会话只提示一次
            VistrelCommands.feedback("§e远程会话已接入");
        }
    }

    /**
     * 复位接入提示边沿（服务启动与停机时调用）
     */
    static void resetJoinNotice() {
        joinNoticeSent = false;
    }
}
