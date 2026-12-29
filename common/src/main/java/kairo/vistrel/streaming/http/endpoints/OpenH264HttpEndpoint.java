package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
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
 * 状态查询与安装按端点实例串行；上传文件只经 {@link OpenH264Loader} 的 SHA-256 白名单校验后原子落盘，
 * 端点不发起任何网络请求。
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

    private final Library library;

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

    private synchronized HttpResponse handleStatus(HttpRequest request) {
        return statusResponse(library.status());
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

    private synchronized HttpResponse handleInstall(HttpRequest request) {
        return request.withBody(data -> {
            if (data.length == 0) {
                return HttpWire.error(HttpResponseStatus.BAD_REQUEST, "empty_body", "请求体为空");
            }
            return installResponse(library.install(data));
        });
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
