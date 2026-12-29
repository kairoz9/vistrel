package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ImmediateEventExecutor;
import java.util.List;
import java.util.Objects;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpWire;
import kairo.vistrel.streaming.natives.OpenH264Loader;

/**
 * OpenH264 软件编码库的管理 HTTP 端点：状态查询与文件导入安装
 *
 * <p>
 * 上传文件只经 {@link OpenH264Loader} 的 SHA-256 白名单校验后原子落盘，端点不发起任何网络请求。
 */
public final class OpenH264HttpEndpoint {
    /**
     * 状态查询路径（GET）
     */
    public static final String STATUS_PATH = "/api/openh264/status";
    /**
     * 文件导入路径（POST）
     */
    public static final String INSTALL_PATH = "/api/openh264/install";

    /**
     * 库操作后端：生产实现直连 {@link OpenH264Loader} 静态入口，测试可注入替身
     */
    interface Library {
        OpenH264Loader.Status status();

        OpenH264Loader.InstallResult install(byte[] data);
    }

    /**
     * 库操作的串行执行器：哈希与落盘是阻塞 I/O，绝不占用信令事件循环；
     * 单线程让状态查询与安装互不交错，守护线程不阻止 JVM 退出
     */
    private static final DefaultEventExecutorGroup WORKER = new DefaultEventExecutorGroup(1, runnable -> {
        Thread thread = new Thread(runnable, "vistrel-openh264-http");
        thread.setDaemon(true);
        return thread;
    });
    private final Library library;
    private final EventExecutor executor;

    /**
     * 以系统 OpenH264 安装器构造端点
     */
    public OpenH264HttpEndpoint() {
        this(new Library() {
            @Override
            public OpenH264Loader.Status status() {
                return OpenH264Loader.status();
            }

            @Override
            public OpenH264Loader.InstallResult install(byte[] data) {
                return OpenH264Loader.install(data);
            }
        }, WORKER.next());
    }

    OpenH264HttpEndpoint(Library library) {
        this(library, ImmediateEventExecutor.INSTANCE);
    }

    OpenH264HttpEndpoint(Library library, EventExecutor executor) {
        this.library = Objects.requireNonNull(library, "library");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * 端点路由定义：GET 状态查询 + POST 文件导入
     *
     * @return 路由列表，供信令服务装配期登记
     */
    public List<HttpRoute> routes() {
        return List.of(
                HttpRoute.get(STATUS_PATH, this::handleStatus),
                HttpRoute.post(INSTALL_PATH, this::handleInstall)
        );
    }

    private HttpResponse handleStatus(HttpRequest request) {
        return executor
            .submit(() -> statusResponse(library.status()))
            .awaitUninterruptibly()
            .getNow();
    }

    private static HttpResponse statusResponse(OpenH264Loader.Status status) {
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("installed", status.installed());
        body.addProperty("loaded", status.loaded());
        body.addProperty("enabled", status.enabled());
        body.addProperty("platform", status.platform());
        body.addProperty("archiveName", status.archiveName());
        body.addProperty("downloadUrl", status.downloadUrl());
        body.addProperty("licenseUrl", OpenH264Loader.LICENSE_URL);
        return HttpWire.json(HttpResponseStatus.OK, body);
    }

    private HttpResponse handleInstall(HttpRequest request) {
        // 作用域内借用请求体：哈希与落盘是阻塞 I/O，整体挪到 worker 执行器
        return executor
            .submit(() -> request.withBody(data -> {
                if (data.length == 0) {
                    return HttpWire.error(HttpResponseStatus.BAD_REQUEST, "empty_body", "请求体为空");
                }
                return installResponse(library.install(data));
            }))
            .awaitUninterruptibly()
            .getNow();
    }

    private HttpResponse installResponse(OpenH264Loader.InstallResult result) {
        return switch (result.status()) {
            case INSTALLED -> {
                JsonObject body = new JsonObject();
                body.addProperty("ok", true);
                body.addProperty("message", result.message());
                body.addProperty("restartRequired", !library.status().loaded());
                yield HttpWire.json(HttpResponseStatus.OK, body);
            }
            case INVALID_FILE -> HttpWire.error(
                    HttpResponseStatus.UNPROCESSABLE_ENTITY,
                    "invalid_file",
                    result.message()
            );
            case UNSUPPORTED_PLATFORM -> HttpWire.error(
                    HttpResponseStatus.UNPROCESSABLE_ENTITY,
                    "unsupported_platform",
                    result.message()
            );
            case IO_ERROR -> HttpWire.error(HttpResponseStatus.INTERNAL_SERVER_ERROR, "io_error", result.message());
        };
    }
}
