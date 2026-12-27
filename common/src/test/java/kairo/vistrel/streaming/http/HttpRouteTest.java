package kairo.vistrel.streaming.http;

import io.netty.handler.codec.http.HttpResponseStatus;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteHandler;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * HTTP 路由定义的构造校验与匹配语义
 */
class HttpRouteTest {
    private static final HttpRouteHandler NOOP = request -> new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);

    @Test
    void testExactRouteMatchesOnlyExactPath() {
        HttpRoute route = HttpRoute.get("/api/ping", NOOP);
        Assertions.assertEquals(HttpRoute.Kind.EXACT, route.kind());
        Assertions.assertEquals("/api/ping", route.path());
        Assertions.assertTrue(route.matches("GET", "/api/ping"), "精确路径必须命中");
        Assertions.assertFalse(route.matches("GET", "/api/ping/"), "尾斜杠不等价");
        Assertions.assertFalse(route.matches("GET", "/api/ping/sub"), "精确路由不得前缀命中");
    }

    @Test
    void testPrefixRouteMatchesSuffixes() {
        HttpRoute route = HttpRoute.getPrefix("/api/download/", NOOP);
        Assertions.assertEquals(HttpRoute.Kind.PREFIX, route.kind());
        Assertions.assertTrue(route.matches("GET", "/api/download/token"), "前缀路由必须命中带后缀路径");
        Assertions.assertTrue(route.matches("GET", "/api/download/"), "前缀路由必须命中空前缀余部");
        Assertions.assertFalse(route.matches("GET", "/api/download"), "缺少分隔斜杠不得命中");
        Assertions.assertFalse(route.matches("GET", "/api/downloadx/a"), "同名前缀不得误命中");
    }

    @Test
    void testFallbackRouteMatchesAnyPath() {
        HttpRoute route = HttpRoute.fallback(NOOP);
        Assertions.assertEquals(HttpRoute.Kind.FALLBACK, route.kind());
        Assertions.assertEquals("", route.path());
        Assertions.assertTrue(route.matches("GET", "/"), "兜底路由必须命中根路径");
        Assertions.assertTrue(route.matches("GET", "/assets/app.js"), "兜底路由必须命中任意静态路径");
    }

    @Test
    void testRoutePathValidationFailsClosed() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> HttpRoute.get("api/ping", NOOP), "缺少前导 / 必须拒绝");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> HttpRoute.get("/api/ping?x=1", NOOP),
                "路由路径不得携带查询串"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> HttpRoute.get("/api/ping#frag", NOOP),
                "路由路径不得携带片段"
        );
        Assertions.assertThrows(IllegalArgumentException.class, () -> HttpRoute.get("/api/pi ng", NOOP), "路由路径不得含空白");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> HttpRoute.get("/api/ping\r\nX: 1", NOOP),
                "路由路径不得含控制字符"
        );
        Assertions.assertThrows(NullPointerException.class, () -> HttpRoute.get("/api/ping", null), "处理器不得为空");
        Assertions.assertThrows(NullPointerException.class, () -> HttpRoute.fallback(null), "兜底处理器不得为空");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> HttpRoute.getPrefix("/api/download", NOOP),
                "前缀路由必须以 / 结尾"
        );
    }
}
