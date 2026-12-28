package kairo.vistrel.streaming.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 不可变 HTTP 路由表：装配期登记与校验，请求按方法 + 精确 → 前缀 → 兜底顺序匹配
 *
 * <p>GET 支持精确、前缀与兜底路由；POST 只支持精确路由（状态变更入口不按前缀放行）。
 * 路由列表在构造期复制；重复精确路径、重叠前缀与重复兜底路由直接抛出
 * {@link IllegalArgumentException}，构造后不存在可变注册入口。
 */
public final class HttpRouteTable {
    /**
     * HTTP 路由处理器：把已匹配的请求映射为响应
     *
     * <p>在信令通道事件循环上同步调用，实现不得阻塞；返回值不得为 {@code null}。
     * 抛出异常由服务端统一记录并回 500。需要磁盘或计算等慢操作的处理器改用
     * {@link AsyncHttpRouteHandler}，把工作交给自有执行器，事件循环只负责写出结果。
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
     * 异步 HTTP 路由处理器：慢操作在自有执行器上完成，返回的 future 在任意线程完成
     *
     * <p>调用本身仍在信令通道事件循环上发生，实现不得在调用线程上阻塞；future 完成后
     * 由服务端回到事件循环写出响应。future 异常完成或给出 {@code null} 统一记录并回 500。
     */
    @FunctionalInterface
    public interface AsyncHttpRouteHandler {
        /**
         * 处理一次路由命中
         *
         * @param request 已规范化的请求视图
         * @return 非 {@code null}、最终给出非 {@code null} 响应的 future
         */
        CompletionStage<HttpResponse> handle(HttpRequest request);
    }

    /**
     * 路由中间件：在命中路由的处理器之前执行准入检查，可短路返回响应或把请求交给下游
     *
     * <p>在信令通道事件循环上同步调用；拒绝路径必须立即返回，不得阻塞。
     */
    @FunctionalInterface
    public interface HttpRouteMiddleware {
        /**
         * 对一次路由命中执行前置处理
         *
         * @param request 已规范化的请求视图
         * @param next    下游路由处理器
         * @return 非 {@code null}、最终给出非 {@code null} 响应的 future
         */
        CompletionStage<HttpResponse> handle(HttpRequest request, AsyncHttpRouteHandler next);
    }

    /**
     * HTTP 路由定义：方法 + 精确路径、GET 前缀或 GET 兜底
     *
     * <p>路径为去掉查询串后的请求路径；前缀路由必须以 {@code /} 结尾，避免误匹配同名前缀。
     * GET 路由优先级依次为精确 → 前缀 → 兜底；重复与重叠在服务装配期拒绝。
     * POST 只允许精确路由，不参与前缀与兜底匹配。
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

        private final String method;
        private final Kind kind;
        private final String path;
        private final AsyncHttpRouteHandler handler;

        private HttpRoute(String method, Kind kind, String path, AsyncHttpRouteHandler handler) {
            this.method = Objects.requireNonNull(method, "method").toUpperCase(Locale.ROOT);
            this.kind = Objects.requireNonNull(kind, "kind");
            this.handler = Objects.requireNonNull(handler, "handler");
            if (kind != Kind.EXACT && !"GET".equals(this.method)) {
                throw new IllegalArgumentException("只有 GET 支持前缀或兜底路由: " + this.method);
            }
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
            return new HttpRoute("GET", Kind.EXACT, path, completed(handler));
        }

        /**
         * 精确路径 GET 路由，处理器异步完成
         *
         * @param path    精确请求路径，以 {@code /} 开头且不含查询串
         * @param handler 异步路由处理器，不得为 {@code null}
         * @return 路由定义
         * @throws IllegalArgumentException 路径非法时抛出
         */
        public static HttpRoute getAsync(String path, AsyncHttpRouteHandler handler) {
            return new HttpRoute("GET", Kind.EXACT, path, handler);
        }

        /**
         * 精确路径 POST 路由
         *
         * @param path    精确请求路径，以 {@code /} 开头且不含查询串
         * @param handler 路由处理器，不得为 {@code null}
         * @return 路由定义
         * @throws IllegalArgumentException 路径非法时抛出
         */
        public static HttpRoute post(String path, HttpRouteHandler handler) {
            return new HttpRoute("POST", Kind.EXACT, path, completed(handler));
        }

        /**
         * 精确路径 POST 路由，处理器异步完成
         *
         * @param path    精确请求路径，以 {@code /} 开头且不含查询串
         * @param handler 异步路由处理器，不得为 {@code null}
         * @return 路由定义
         * @throws IllegalArgumentException 路径非法时抛出
         */
        public static HttpRoute postAsync(String path, AsyncHttpRouteHandler handler) {
            return new HttpRoute("POST", Kind.EXACT, path, handler);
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
            return new HttpRoute("GET", Kind.PREFIX, pathPrefix, completed(handler));
        }

        /**
         * 兜底 GET 路由：精确与前缀路由均未命中时匹配任意 GET 请求路径
         *
         * <p>同一路由表最多一条兜底路由；当前由信令服务内置静态资源路由占用。
         *
         * @param handler 路由处理器，不得为 {@code null}
         * @return 路由定义
         */
        public static HttpRoute fallback(HttpRouteHandler handler) {
            return new HttpRoute("GET", Kind.FALLBACK, "", completed(handler));
        }

        /**
         * 为当前路由套用中间件，返回保留匹配方式与方法路径的新路由
         *
         * @param middleware 路由中间件，不得为 {@code null}
         * @return 套用中间件后的路由定义
         */
        public HttpRoute with(HttpRouteMiddleware middleware) {
            Objects.requireNonNull(middleware, "middleware");
            return new HttpRoute(method, kind, path, request -> middleware.handle(request, handler));
        }

        private static AsyncHttpRouteHandler completed(HttpRouteHandler handler) {
            Objects.requireNonNull(handler, "handler");
            return request -> CompletableFuture.completedFuture(handler.handle(request));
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
         * 路由限定的 HTTP 方法
         *
         * @return 大写方法名
         */
        public String method() {
            return method;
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
         * 判断请求是否命中本路由：方法与路径必须同时满足
         *
         * @param requestMethod 请求方法（大小写不敏感）
         * @param requestPath   去掉查询串后的请求路径
         * @return 命中时为 {@code true}
         */
        public boolean matches(String requestMethod, String requestPath) {
            if (!method.equalsIgnoreCase(requestMethod)) {
                return false;
            }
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
         * @return 最终给出响应的 future；同步处理器在返回时已完成
         */
        public CompletionStage<HttpResponse> handle(HttpRequest request) {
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
     * @throws IllegalArgumentException 同方法精确路由重复、前缀重叠或兜底路由重复时抛出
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
                        if (existing.method().equals(route.method()) && existing.path().equals(route.path())) {
                            throw new IllegalArgumentException("HTTP 路由重复: " + route.method() + " " + route.path());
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
     * 按方法与路径匹配请求
     *
     * @param method 请求方法（大小写不敏感）
     * @param path   去掉查询串后的请求路径
     * @return 命中的路由；POST 只匹配精确路由，GET 依次匹配精确 → 前缀 → 兜底
     */
    public HttpRoute match(String method, String path) {
        for (HttpRoute route : exactRoutes) {
            if (route.matches(method, path)) {
                return route;
            }
        }
        if (!"GET".equalsIgnoreCase(method)) {
            return null;
        }
        for (HttpRoute route : prefixRoutes) {
            if (route.matches("GET", path)) {
                return route;
            }
        }
        return fallbackRoute;
    }
}
