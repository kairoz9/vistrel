package kairo.vistrel.streaming.http;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * HTTP 路由请求视图：方法、路径、请求头、请求体、活跃会话身份与对端地址
 *
 * <p>{@code method} 为大写方法名；{@code path} 为去掉查询串的请求路径；
 * {@code headers} 的键为小写头名；{@code body} 仅在 POST 等有正文的方法上非空，
 * 构造与读取都复制，路由处理器拿到的永远是独立副本。
 *
 * @param method        HTTP 方法（大写）
 * @param path          去掉查询串后的请求路径
 * @param headers       小写头名到值的不可变映射
 * @param body          请求体字节（构造期复制）
 * @param activeSession 当次请求命中的活跃信令会话不透明身份；无活跃会话或会话已不活跃时为 {@code null}。
 *                      仅供功能端口做会话归属比对，不得持有或跨请求缓存
 * @param clientIp      对端 IP，用于准入节流；无对端地址时为 {@code null}
 */
public record HttpRequest(
        String method,
        String path,
        Map<String, String> headers,
        byte[] body,
        Object activeSession,
        String clientIp
) {
    public HttpRequest {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
        body = Objects.requireNonNull(body, "body").clone();
    }

    /**
     * 不含对端地址的构造入口，供不依赖 IP 的调用方使用
     *
     * @param method        HTTP 方法（大写）
     * @param path          去掉查询串后的请求路径
     * @param headers       小写头名到值的不可变映射
     * @param body          请求体字节
     * @param activeSession 活跃信令会话不透明身份
     */
    public HttpRequest(String method, String path, Map<String, String> headers, byte[] body, Object activeSession) {
        this(method, path, headers, body, activeSession, null);
    }

    /**
     * 请求体字节的独立副本：记录内部数组不外泄
     *
     * @return 本次请求体的副本
     */
    @Override
    public byte[] body() {
        return body.clone();
    }

    /**
     * 在作用域内借用请求体读取操作：数组不逃逸出回调，省去一次整块复制。
     *
     * <p>回调只应同步读取；不得保留数组引用，也不得修改其内容。
     *
     * @param action 接收请求体的操作
     * @param <T>    操作返回值类型
     * @return 操作返回值
     * @throws NullPointerException action 为 {@code null} 时抛出
     */
    public <T> T withBody(Function<byte[], T> action) {
        return Objects.requireNonNull(action, "action").apply(body);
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
