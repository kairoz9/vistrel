package kairo.vistrel.streaming.http.endpoints;

import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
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

    private HttpEndpoints() {
    }

    /**
     * 装配完整路由表：认证路由 + 静态兜底 + 受保护下载 + OpenH264 管理
     *
     * @param auth                认证端点，与信令服务共享同一实例
     * @param downloadDirectories 受控下载根目录供应者列表，不得为空
     * @return 装配期校验完成的不可变路由表
     */
    public static HttpRouteTable assemble(AuthHttpEndpoint auth, List<Supplier<Path>> downloadDirectories) {
        List<HttpRoute> routes = new ArrayList<>(builtinRoutes(auth));
        HttpRouteMiddleware bearer = new AuthMiddleware();
        routes.add(new DownloadHttpEndpoint(downloadDirectories).route().with(bearer));
        for (HttpRoute route : new OpenH264HttpEndpoint().routes()) {
            routes.add(route.with(bearer));
        }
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
     * 内置路由：认证端点与类路径 /web/ 静态资源兜底
     *
     * @param auth 认证端点
     * @return 内置路由列表
     */
    public static List<HttpRoute> builtinRoutes(AuthHttpEndpoint auth) {
        List<HttpRoute> routes = new ArrayList<>(Objects.requireNonNull(auth, "auth").routes());
        routes.add(HttpRoute.fallback(HttpEndpoints::staticFile));
        return routes;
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
