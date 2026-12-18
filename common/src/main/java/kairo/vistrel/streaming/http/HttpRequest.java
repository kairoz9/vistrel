package kairo.vistrel.streaming.http;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * HTTP 路由请求视图：方法、路径、请求头、请求体与活跃会话身份
 *
 * <p>{@code method} 为大写方法名；{@code path} 为去掉查询串的请求路径；
 * {@code headers} 的键为小写头名；{@code body} 仅在 POST 等有正文的方法上非空，
 * 构造期复制以防路由处理器改写调用方缓冲。{@code activeSession} 语义与旧双参构造一致。
 *
 * @param method        HTTP 方法（大写）
 * @param path          去掉查询串后的请求路径
 * @param headers       小写头名到值的不可变映射
 * @param body          请求体字节（构造期复制）
 * @param activeSession 当次请求命中的活跃信令会话不透明身份；无活跃会话或会话已不活跃时为 {@code null}。
 *                      仅供功能端口做会话归属比对，不得持有或跨请求缓存
 */
public record HttpRequest(String method, String path, Map<String, String> headers, byte[] body, Object activeSession) {
    public HttpRequest {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
        body = Objects.requireNonNull(body, "body").clone();
    }

    /**
     * GET 请求视图（无头无体）：供既有 GET 路由与测试沿用
     *
     * @param path          去掉查询串后的请求路径
     * @param activeSession 活跃会话不透明身份
     */
    public HttpRequest(String path, Object activeSession) {
        this("GET", path, Map.of(), new byte[0], activeSession);
    }

    /**
     * 按头名取请求头（大小写不敏感）
     *
     * @param name 头名
     * @return 头值；不存在时为 {@code null}
     */
    public String header(String name) {
        if (name == null) {
            return null;
        }
        return headers.get(name.toLowerCase(Locale.ROOT));
    }
}
