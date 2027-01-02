package kairo.vistrel.streaming.http.endpoints;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteHandler;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteMiddleware;
import kairo.vistrel.streaming.http.HttpWire;
import kairo.vistrel.streaming.http.SessionCookies;

/**
 * HTTP 端点统一装配：认证端点、静态资源兜底，以及受会话 Cookie 保护的功能端点
 */
public final class HttpEndpoints {
    private static final HttpRouteMiddleware PATH_GUARD =
            (request, next) -> {
        String path = request.path();
        return path.contains("..") || path.contains("\\")
                ? new HttpResponse.Error(HttpResponseStatus.FORBIDDEN)
                : next.handle(request);
    };
    private static final HttpRouteMiddleware COOKIE_GUARD = new AuthMiddleware();

    private HttpEndpoints() {
    }

    /**
     * 装配完整路由表：认证路由 + 静态兜底 + 受保护下载 + OpenH264 管理 + 功能路由
     *
     * @param auth          认证端点，提供 {@code GET/POST /api/auth} 路由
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
        Objects.requireNonNull(auth, "auth");
        routes.addAll(auth.routes());
        routes.add(HttpRoute.fallback(HttpEndpoints::staticFile));
        routes.add(Objects.requireNonNull(download, "download").route().with(COOKIE_GUARD));
        for (HttpRoute route : new OpenH264HttpEndpoint().routes()) {
            routes.add(route.with(COOKIE_GUARD));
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
     * HTTP 路由准入中间件：核验会话认证 Cookie
     */
    public static final class AuthMiddleware implements HttpRouteMiddleware {
        @Override
        public HttpResponse handle(HttpRequest request, HttpRouteHandler next) {
            if (!SessionCookies.verifyRequestCookie(request.header(HttpHeaderNames.COOKIE))) {
                return HttpWire.error(HttpResponseStatus.UNAUTHORIZED, "unauthorized", "认证失效，请重新输入密码");
            }
            return next.handle(request);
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
