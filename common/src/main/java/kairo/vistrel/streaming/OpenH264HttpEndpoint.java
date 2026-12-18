package kairo.vistrel.streaming;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.natives.OpenH264Loader;
import kairo.vistrel.streaming.signaling.AccessTokens;

/**
 * OpenH264 软件编码库的管理 HTTP 端点：状态查询与用户导入安装
 *
 * <p>
 * 与 WS 认证共用一套鉴权：两个端点都要求 {@code Authorization: Bearer <token>}，
 * 令牌来自同源 WS 认证成功后的 {@code auth_ok} 帧；校验失败统一 401。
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

    private static final Gson GSON = new Gson();
    private static final String BEARER_PREFIX = "Bearer ";
    private final AccessTokens tokens;
    private final Library library;

    /**
     * 以系统 OpenH264 安装器构造端点
     *
     * @param tokens 与信令服务共享的会话访问令牌登记表，不得为 {@code null}
     */
    public OpenH264HttpEndpoint(AccessTokens tokens) {
        this(tokens, new Library() {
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

    OpenH264HttpEndpoint(AccessTokens tokens, Library library) {
        this.tokens = Objects.requireNonNull(tokens, "tokens");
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
        if (!authorized(request)) {
            return unauthorized();
        }
        OpenH264Loader.Status status = library.status();
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("installed", status.installed());
        body.addProperty("loaded", status.loaded());
        body.addProperty("enabled", status.enabled());
        body.addProperty("platform", status.platform());
        body.addProperty("archiveName", status.archiveName());
        body.addProperty("downloadUrl", status.downloadUrl());
        body.addProperty("licenseUrl", OpenH264Loader.LICENSE_URL);
        return json(200, "OK", body);
    }

    private HttpResponse handleInstall(HttpRequest request) {
        if (!authorized(request)) {
            return unauthorized();
        }
        byte[] data = request.body();
        if (data.length == 0) {
            return error(400, "Bad Request", "empty_body", "请求体为空");
        }
        OpenH264Loader.InstallResult result = library.install(data);
        return switch (result.status()) {
            case INSTALLED -> {
                JsonObject body = new JsonObject();
                body.addProperty("ok", true);
                body.addProperty("message", result.message());
                body.addProperty("restartRequired", !library.status().loaded());
                yield json(200, "OK", body);
            }
            case INVALID_FILE -> error(422, "Unprocessable Entity", "invalid_file", result.message());
            case UNSUPPORTED_PLATFORM -> error(422, "Unprocessable Entity", "unsupported_platform", result.message());
            case IO_ERROR -> error(500, "Internal Server Error", "io_error", result.message());
        };
    }

    private boolean authorized(HttpRequest request) {
        String header = request.header("authorization");
        if (header == null
                || header.length() <= BEARER_PREFIX.length()
                || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return false;
        }
        return tokens.isValid(header.substring(BEARER_PREFIX.length()).trim());
    }

    private static HttpResponse unauthorized() {
        return error(401, "Unauthorized", "unauthorized", "认证失效，请重新连接");
    }

    private static HttpResponse error(int status, String phrase, String code, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("ok", false);
        body.addProperty("code", code);
        body.addProperty("message", message);
        return json(status, phrase, body);
    }

    private static HttpResponse json(int status, String phrase, JsonObject body) {
        return new HttpResponse.Bytes(
                status,
                phrase,
                "application/json; charset=utf-8",
                GSON.toJson(body).getBytes(StandardCharsets.UTF_8)
        );
    }
}
