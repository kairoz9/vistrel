package kairo.vistrel.streaming.http;

import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.List;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteHandler;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 不可变路由表的装配校验与匹配优先级
 */
class HttpRouteTableTest {
    private static final HttpRouteHandler NOOP = request -> new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);

    private static HttpRoute tagged(String tag) {
        return HttpRoute.getPrefix("/" + tag + "/", NOOP);
    }

    @Test
    void testMatchPrefersExactThenPrefixThenFallbackRegardlessOfRegistrationOrder() {
        HttpRoute fallback = HttpRoute.fallback(request -> new HttpResponse.Error(HttpResponseStatus.NOT_FOUND));
        HttpRoute prefix = HttpRoute.getPrefix("/api/", NOOP);
        HttpRoute exact = HttpRoute.get("/api/ping", NOOP);
        HttpRouteTable table = new HttpRouteTable(List.of(fallback, prefix, exact));

        Assertions.assertSame(exact, table.match("GET", "/api/ping"), "精确路由必须优先于前缀");
        Assertions.assertSame(prefix, table.match("GET", "/api/other"), "前缀路由命中时不得落入兜底");
        Assertions.assertSame(fallback, table.match("GET", "/"), "未命中时必须返回兜底路由");
        Assertions.assertSame(fallback, table.match("GET", "/assets/app.js"), "任意静态路径必须命中兜底路由");
    }

    @Test
    void testMatchIsMethodAware() {
        HttpRoute getRoute = HttpRoute.get("/api/thing", NOOP);
        HttpRoute postRoute = HttpRoute.post("/api/thing", NOOP);
        HttpRouteTable table = new HttpRouteTable(List.of(getRoute, postRoute));

        Assertions.assertSame(getRoute, table.match("GET", "/api/thing"), "GET 只命中 GET 路由");
        Assertions.assertSame(postRoute, table.match("POST", "/api/thing"), "POST 只命中 POST 路由");
        Assertions.assertSame(postRoute, table.match("post", "/api/thing"), "方法名大小写不敏感");
        Assertions.assertNull(table.match("POST", "/api/other"), "POST 不参与前缀/兜底匹配");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpRouteTable(List.of(HttpRoute.post("/api/a", NOOP), HttpRoute.post("/api/a", NOOP))),
                "同方法重复精确路由必须拒绝"
        );
    }

    @Test
    void testMatchWithoutFallbackReturnsNull() {
        HttpRouteTable table = new HttpRouteTable(List.of(HttpRoute.get("/api/ping", NOOP)));
        Assertions.assertNotNull(table.match("GET", "/api/ping"));
        Assertions.assertNull(table.match("GET", "/missing"), "无兜底且未命中时必须返回 null");
    }

    @Test
    void testConstructionRejectsDuplicateOverlappingAndNull() {
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpRouteTable(List.of(HttpRoute.get("/api/a", NOOP), HttpRoute.get("/api/a", NOOP))),
                "重复精确路径必须拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpRouteTable(List.of(
                        HttpRoute.getPrefix("/api/a/", NOOP),
                        HttpRoute.getPrefix("/api/a/b/", NOOP)
                )),
                "重叠前缀必须拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpRouteTable(List.of(HttpRoute.fallback(NOOP), HttpRoute.fallback(NOOP))),
                "重复兜底路由必须拒绝"
        );
        Assertions.assertThrows(
                NullPointerException.class,
                () -> new HttpRouteTable(java.util.Arrays.asList(tagged("api"), null)),
                "路由元素不得为空"
        );
        Assertions.assertThrows(NullPointerException.class, () -> new HttpRouteTable(null), "路由列表不得为空");
    }
}
