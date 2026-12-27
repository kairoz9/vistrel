package kairo.vistrel.streaming;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.natives.OpenH264Loader;
import kairo.vistrel.streaming.signaling.AccessTokens;

/**
 * OpenH264 软件编码库的管理 HTTP 端点：状态查询与文件导入安装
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
    /**
     * 库操作的串行执行器：哈希与落盘是阻塞 I/O，绝不占用信令事件循环；
     * 单线程让状态查询与安装互不交错，守护线程不阻止 JVM 退出
     */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "vistrel-openh264-http");
        thread.setDaemon(true);
        return thread;
    });
    private final AccessTokens tokens;
    private final Library library;
    private final Executor executor;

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
        }, WORKER);
    }

    OpenH264HttpEndpoint(AccessTokens tokens, Library library) {
        this(tokens, library, Runnable::run);
    }

    OpenH264HttpEndpoint(AccessTokens tokens, Library library, Executor executor) {
        this.tokens = Objects.requireNonNull(tokens, "tokens");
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
                HttpRoute.getAsync(STATUS_PATH, this::handleStatus),
                HttpRoute.postAsync(INSTALL_PATH, this::handleInstall)
        );
    }

    private CompletionStage<HttpResponse> handleStatus(HttpRequest request) {
        if (!authorized(request)) {
            return completed(unauthorized());
        }
        return CompletableFuture.supplyAsync(() -> statusResponse(library.status()), executor);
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
        return json(HttpResponseStatus.OK, body);
    }

    private CompletionStage<HttpResponse> handleInstall(HttpRequest request) {
        if (!authorized(request)) {
            return completed(unauthorized());
        }
        // 作用域内借用请求体：哈希与落盘是阻塞 I/O，整体挪到 worker 执行器
        return CompletableFuture.supplyAsync(() -> request.withBody(data -> {
            if (data.length == 0) {
                return error(HttpResponseStatus.BAD_REQUEST, "empty_body", "请求体为空");
            }
            return installResponse(library.install(data));
        }), executor);
    }

    private HttpResponse installResponse(OpenH264Loader.InstallResult result) {
        return switch (result.status()) {
            case INSTALLED -> {
                JsonObject body = new JsonObject();
                body.addProperty("ok", true);
                body.addProperty("message", result.message());
                body.addProperty("restartRequired", !library.status().loaded());
                yield json(HttpResponseStatus.OK, body);
            }
            case INVALID_FILE -> error(HttpResponseStatus.UNPROCESSABLE_ENTITY, "invalid_file", result.message());
            case UNSUPPORTED_PLATFORM -> error(
                    HttpResponseStatus.UNPROCESSABLE_ENTITY,
                    "unsupported_platform",
                    result.message()
            );
            case IO_ERROR -> error(HttpResponseStatus.INTERNAL_SERVER_ERROR, "io_error", result.message());
        };
    }

    private static CompletionStage<HttpResponse> completed(HttpResponse response) {
        return CompletableFuture.completedFuture(response);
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
        return error(HttpResponseStatus.UNAUTHORIZED, "unauthorized", "认证失效，请重新连接");
    }

    private static HttpResponse error(HttpResponseStatus status, String code, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("ok", false);
        body.addProperty("code", code);
        body.addProperty("message", message);
        return json(status, body);
    }

    private static HttpResponse json(HttpResponseStatus status, JsonObject body) {
        return new HttpResponse.Bytes(
                status,
                "application/json; charset=utf-8",
                GSON.toJson(body).getBytes(StandardCharsets.UTF_8)
        );
    }
}
