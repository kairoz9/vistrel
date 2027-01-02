package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpWire;
import kairo.vistrel.streaming.OpenH264Loader;

/**
 * OpenH264 软件编码库的管理 HTTP 端点：状态查询与文件导入安装
 *
 * <p>
 * 状态查询与安装按端点实例串行；上传文件经校验器校验通过后原子落盘，端点不发起任何网络请求。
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
        OpenH264Loader.InstallStatus status();

        OpenH264Loader.InstallResult install(byte[] data);
    }

    // 运行中 + 排队中的安装上限：超出的请求立即 429，避免长队列长期占住连接
    private static final int MAX_PENDING_INSTALLS = 2;
    private final Library library;
    private final Object installLock = new Object();
    private final AtomicInteger pendingInstalls = new AtomicInteger();

    /**
     * 以系统 OpenH264 安装器构造端点
     */
    public OpenH264HttpEndpoint() {
        this(new Library() {
            @Override
            public OpenH264Loader.InstallStatus status() {
                return OpenH264Loader.status();
            }

            @Override
            public OpenH264Loader.InstallResult install(byte[] data) {
                return OpenH264Loader.install(data);
            }
        });
    }

    OpenH264HttpEndpoint(Library library) {
        this.library = Objects.requireNonNull(library, "library");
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
        return statusResponse(library.status());
    }

    private static HttpResponse statusResponse(OpenH264Loader.InstallStatus status) {
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("status", status.name());
        body.addProperty("downloadUrl", OpenH264Loader.downloadUrl());
        body.addProperty("licenseUrl", OpenH264Loader.LICENSE_URL);
        return HttpWire.json(HttpResponseStatus.OK, body);
    }

    private HttpResponse handleInstall(HttpRequest request) {
        return request.withBody(data -> {
            if (data.length == 0) {
                return HttpWire.error(HttpResponseStatus.BAD_REQUEST, "empty_body", "请求体为空");
            }
            if (pendingInstalls.incrementAndGet() > MAX_PENDING_INSTALLS) {
                pendingInstalls.decrementAndGet();
                return HttpWire.error(
                        HttpResponseStatus.TOO_MANY_REQUESTS,
                        "too_many_requests",
                        "OpenH264 安装任务繁忙，请稍后重试"
                );
            }
            try {
                synchronized (installLock) {
                    return installResponse(library.install(data));
                }
            } finally {
                pendingInstalls.decrementAndGet();
            }
        });
    }

    private HttpResponse installResponse(OpenH264Loader.InstallResult result) {
        return switch (result.status()) {
            case INSTALLED -> {
                JsonObject body = new JsonObject();
                body.addProperty("ok", true);
                body.addProperty("message", result.message());
                yield HttpWire.json(HttpResponseStatus.OK, body);
            }
            case DISABLED -> HttpWire.error(HttpResponseStatus.UNPROCESSABLE_ENTITY, "disabled", result.message());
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
            case NOT_INSTALLED -> HttpWire.error(
                    HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "not_installed",
                    result.message()
            );
        };
    }
}
