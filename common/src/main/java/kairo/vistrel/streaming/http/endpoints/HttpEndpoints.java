package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.AsyncHttpRouteHandler;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteMiddleware;
import kairo.vistrel.streaming.http.HttpWire;

/**
 * HTTP 端点统一装配：认证端点、静态资源兜底，以及受会话访问令牌保护的功能端点
 */
public final class HttpEndpoints {
    private static final HttpRouteMiddleware PATH_GUARD =
            (request, next) -> {
        String path = request.path();
        return path.contains("..") || path.contains("\\")
                ? CompletableFuture.completedFuture(new HttpResponse.Error(HttpResponseStatus.FORBIDDEN))
                : next.handle(request);
    };
    private static final HttpRouteMiddleware BEARER_GUARD = new AuthMiddleware();

    private HttpEndpoints() {
    }

    /**
     * 装配完整路由表：认证路由 + 静态兜底 + 受保护下载 + OpenH264 管理 + 功能路由
     *
     * @param auth          认证端点，与信令服务共享同一实例
     * @param download      受保护下载端点
     * @param featureRoutes 额外功能路由，由调用方自行决定是否包鉴权中间件
     * @return 装配期校验完成的不可变路由表
     */
    public static HttpRouteTable assemble(
            AuthHttpEndpoint auth,
            DownloadHttpEndpoint download,
            HttpRoute... featureRoutes
    ) {
        List<HttpRoute> routes = new ArrayList<>();
        routes.addAll(Objects.requireNonNull(auth, "auth").routes());
        routes.add(HttpRoute.fallback(HttpEndpoints::staticFile));
        routes.add(Objects.requireNonNull(download, "download").route().with(BEARER_GUARD));
        for (HttpRoute route : new OpenH264HttpEndpoint().routes()) {
            routes.add(route.with(BEARER_GUARD));
        }
        routes.addAll(List.of(featureRoutes));
        return new HttpRouteTable(pathGuarded(routes));
    }

    private static List<HttpRoute> pathGuarded(List<HttpRoute> routes) {
        List<HttpRoute> guarded = new ArrayList<>(routes.size());
        for (HttpRoute route : routes) {
            guarded.add(route.with(PATH_GUARD));
        }
        return guarded;
    }

    /**
     * HTTP 路由准入中间件：核验 Bearer 会话访问令牌
     */
    public static final class AuthMiddleware implements HttpRouteMiddleware {
        private static final String BEARER_PREFIX = "Bearer ";
        private static final Gson GSON = new Gson();

        @Override
        public CompletionStage<HttpResponse> handle(HttpRequest request, AsyncHttpRouteHandler next) {
            return validBearer(request.header("authorization"))
                    ? next.handle(request)
                    : CompletableFuture.completedFuture(unauthorized());
        }

        /**
         * 校验 {@code Authorization} 头中的 Bearer 会话访问令牌
         *
         * @param header 请求头原值，前缀按大小写不敏感匹配
         * @return 令牌有效时为 {@code true}
         */
        private boolean validBearer(String header) {
            if (header == null
                    || header.length() <= BEARER_PREFIX.length()
                    || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                return false;
            }
            return AccessTokens.verify(header.substring(BEARER_PREFIX.length()).trim()) != null;
        }

        private HttpResponse unauthorized() {
            JsonObject body = new JsonObject();
            body.addProperty("ok", false);
            body.addProperty("code", "unauthorized");
            body.addProperty("message", "认证失效，请重新连接");
            return new HttpResponse.Bytes(
                    HttpResponseStatus.UNAUTHORIZED,
                    "application/json; charset=utf-8",
                    GSON.toJson(body).getBytes(StandardCharsets.UTF_8)
            );
        }
    }

    private static HttpResponse staticFile(HttpRequest request) {
        String path = request.path().replaceAll("^/+", "");
        if (path.isEmpty()) {
            path = "index.html";
        }
        String resourcePath = "/web/" + path;
        try (InputStream in = HttpEndpoints.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
            }
            return new HttpResponse.Bytes(HttpResponseStatus.OK, HttpWire.contentTypeForPath(path), in.readAllBytes());
        } catch (Exception e) {
            Constants.LOG.error("读取静态资源异常: {}", resourcePath, e);
            return new HttpResponse.Error(HttpResponseStatus.INTERNAL_SERVER_ERROR);
        }
    }
}
