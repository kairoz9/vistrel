package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import kairo.vistrel.Constants;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpWire;
import kairo.vistrel.streaming.signaling.AccessTokens;

/**
 * HTTP 端点统一装配：内置认证查询与静态资源兜底，以及受会话访问令牌保护的功能端点
 */
public final class HttpEndpoints {
    private static final Gson GSON = new Gson();

    private HttpEndpoints() {
    }

    /**
     * 装配完整路由表：内置路由 + 受保护下载 + OpenH264 管理
     *
     * @param password            与信令服务共享的访问口令引用，null 表示免认证
     * @param tokens              与信令服务共享的会话访问令牌登记表
     * @param downloadDirectories 受控下载根目录供应者列表，不得为空
     * @return 装配期校验完成的不可变路由表
     */
    public static HttpRouteTable assemble(
            AtomicReference<String> password,
            AccessTokens tokens,
            List<Supplier<Path>> downloadDirectories
    ) {
        List<HttpRoute> routes = new ArrayList<>(builtinRoutes(password));
        routes.add(new DownloadHttpEndpoint(tokens, downloadDirectories).route());
        routes.addAll(new OpenH264HttpEndpoint(tokens).routes());
        return new HttpRouteTable(routes);
    }

    /**
     * 内置路由：认证查询与类路径 /web/ 静态资源兜底
     *
     * @param password 与信令服务共享的访问口令引用
     * @return 内置路由列表
     */
    public static List<HttpRoute> builtinRoutes(AtomicReference<String> password) {
        Objects.requireNonNull(password, "password");
        return List.of(
                HttpRoute.get("/api/auth", request -> authQuery(password)),
                HttpRoute.fallback(HttpEndpoints::staticFile)
        );
    }

    private static HttpResponse authQuery(AtomicReference<String> password) {
        String expected = password.get();
        JsonObject authInfo = new JsonObject();
        authInfo.addProperty("passwordRequired", expected != null && !expected.isEmpty());
        return new HttpResponse.Bytes(
                HttpResponseStatus.OK,
                "application/json; charset=utf-8",
                GSON.toJson(authInfo).getBytes(StandardCharsets.UTF_8)
        );
    }

    private static HttpResponse staticFile(HttpRequest request) {
        String path = request.path().replaceAll("^/+", "");
        if (path.isEmpty()) {
            path = "index.html";
        }
        if (path.contains("..") || path.contains("\\")) {
            return new HttpResponse.Error(HttpResponseStatus.FORBIDDEN);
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
