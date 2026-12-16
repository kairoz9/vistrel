package kairo.vistrel.streaming.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 不可变 HTTP GET 路由表：装配期登记与校验，请求按精确 → 前缀 → 兜底顺序匹配
 *
 * <p>路由列表在构造期复制；重复精确路径、重叠前缀与重复兜底路由直接抛出
 * {@link IllegalArgumentException}，构造后不存在可变注册入口。
 */
public final class HttpRouteTable {
    /**
     * HTTP 路由处理器：把已匹配的 GET 请求映射为响应
     *
     * <p>在信令通道事件循环上同步调用，实现不得阻塞；返回值不得为 {@code null}。
     * 抛出异常由服务端统一记录并回 500。
     */
    @FunctionalInterface
    public interface HttpRouteHandler {
        /**
         * 处理一次路由命中
         *
         * @param request 已规范化的请求视图
         * @return 非 {@code null} 响应
         */
        HttpResponse handle(HttpRequest request);
    }

    /**
     * HTTP GET 路由定义：精确路径、前缀匹配或兜底路由
     *
     * <p>路径为去掉查询串后的请求路径；前缀路由必须以 {@code /} 结尾，避免误匹配同名前缀。
     * 同时存在精确路由、前缀路由与兜底路由时优先级依次为精确 → 前缀 → 兜底；重复与重叠在服务装配期拒绝。
     */
    public static final class HttpRoute {
        /**
         * 路由匹配方式
         */
        public enum Kind {
            /**
             * 请求路径与定义路径完全相等
             */
            EXACT,
            /**
             * 请求路径以定义路径前缀开头
             */
            PREFIX,
            /**
             * 精确与前缀均未命中时匹配任意请求路径
             */
            FALLBACK
        }

        private final Kind kind;
        private final String path;
        private final HttpRouteHandler handler;

        private HttpRoute(Kind kind, String path, HttpRouteHandler handler) {
            this.kind = Objects.requireNonNull(kind, "kind");
            this.handler = Objects.requireNonNull(handler, "handler");
            if (kind == Kind.FALLBACK) {
                this.path = "";
                return;
            }
            Objects.requireNonNull(path, "path");
            if (!path.startsWith("/")) {
                throw new IllegalArgumentException("路由路径必须以 / 开头: " + path);
            }
            for (int i = 0; i < path.length(); i++) {
                char c = path.charAt(i);
                if (c <= 0x20 || c == 0x7f || c == '?' || c == '#') {
                    throw new IllegalArgumentException("路由路径含非法字符: " + path);
                }
            }
            if (kind == Kind.PREFIX && !path.endsWith("/")) {
                throw new IllegalArgumentException("前缀路由必须以 / 结尾: " + path);
            }
            this.path = path;
        }

        /**
         * 精确路径 GET 路由
         *
         * @param path    精确请求路径，以 {@code /} 开头且不含查询串
         * @param handler 路由处理器，不得为 {@code null}
         * @return 路由定义
         * @throws IllegalArgumentException 路径非法时抛出
         */
        public static HttpRoute get(String path, HttpRouteHandler handler) {
            return new HttpRoute(Kind.EXACT, path, handler);
        }

        /**
         * 前缀匹配 GET 路由
         *
         * @param pathPrefix 请求路径前缀，以 {@code /} 开头且以 {@code /} 结尾
         * @param handler    路由处理器，不得为 {@code null}
         * @return 路由定义
         * @throws IllegalArgumentException 路径非法时抛出
         */
        public static HttpRoute getPrefix(String pathPrefix, HttpRouteHandler handler) {
            return new HttpRoute(Kind.PREFIX, pathPrefix, handler);
        }

        /**
         * 兜底 GET 路由：精确与前缀路由均未命中时匹配任意请求路径
         *
         * <p>同一路由表最多一条兜底路由；当前由信令服务内置静态资源路由占用。
         *
         * @param handler 路由处理器，不得为 {@code null}
         * @return 路由定义
         */
        public static HttpRoute fallback(HttpRouteHandler handler) {
            return new HttpRoute(Kind.FALLBACK, "", handler);
        }

        /**
         * 路由匹配方式
         *
         * @return 精确 / 前缀 / 兜底
         */
        public Kind kind() {
            return kind;
        }

        /**
         * 路由路径或路径前缀
         *
         * @return 定义时的路径；兜底路由返回空串
         */
        public String path() {
            return path;
        }

        /**
         * 判断请求路径是否命中本路由
         *
         * @param requestPath 去掉查询串后的请求路径
         * @return 命中时为 {@code true}
         */
        public boolean matches(String requestPath) {
            return switch (kind) {
                case EXACT -> requestPath.equals(path);
                case PREFIX -> requestPath.startsWith(path);
                case FALLBACK -> true;
            };
        }

        /**
         * 执行处理器
         *
         * @param request 已规范化的请求视图
         * @return 处理器返回的响应
         */
        public HttpResponse handle(HttpRequest request) {
            return handler.handle(request);
        }
    }

    private final List<HttpRoute> exactRoutes;
    private final List<HttpRoute> prefixRoutes;
    private final HttpRoute fallbackRoute;

    /**
     * 登记并校验路由表
     *
     * @param routes 路由定义列表，不得为 {@code null} 或包含 {@code null}
     * @throws IllegalArgumentException 精确路由重复、前缀重叠或兜底路由重复时抛出
     * @throws NullPointerException     routes 为 {@code null} 或含 {@code null} 元素时抛出
     */
    public HttpRouteTable(List<HttpRoute> routes) {
        List<HttpRoute> exact = new ArrayList<>();
        List<HttpRoute> prefix = new ArrayList<>();
        HttpRoute fallback = null;
        for (HttpRoute route : Objects.requireNonNull(routes, "routes")) {
            Objects.requireNonNull(route, "routes 不能包含 null");
            switch (route.kind()) {
                case FALLBACK -> {
                    if (fallback != null) {
                        throw new IllegalArgumentException("HTTP 兜底路由重复");
                    }
                    fallback = route;
                }
                case PREFIX -> {
                    for (HttpRoute existing : prefix) {
                        if (route.path().startsWith(existing.path()) || existing.path().startsWith(route.path())) {
                            throw new IllegalArgumentException("HTTP 路由前缀重叠: "
                                    + existing.path()
                                    + " 与 "
                                    + route.path());
                        }
                    }
                    prefix.add(route);
                }
                case EXACT -> {
                    for (HttpRoute existing : exact) {
                        if (existing.path().equals(route.path())) {
                            throw new IllegalArgumentException("HTTP 路由重复: " + route.path());
                        }
                    }
                    exact.add(route);
                }
            }
        }
        this.exactRoutes = List.copyOf(exact);
        this.prefixRoutes = List.copyOf(prefix);
        this.fallbackRoute = fallback;
    }

    /**
     * 匹配请求路径
     *
     * @param path 去掉查询串后的请求路径
     * @return 命中的路由；无兜底路由且精确/前缀均未命中时为 {@code null}
     */
    public HttpRoute match(String path) {
        for (HttpRoute route : exactRoutes) {
            if (route.matches(path)) {
                return route;
            }
        }
        for (HttpRoute route : prefixRoutes) {
            if (route.matches(path)) {
                return route;
            }
        }
        return fallbackRoute;
    }
}
