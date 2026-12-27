package kairo.vistrel.streaming.http;

import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import java.nio.file.Path;
import java.util.Objects;

/**
 * HTTP 路由响应：功能路由的返回值，只暴露有限的安全响应形态
 *
 * <p>响应头由服务端统一拼装并强制关闭连接；功能侧不能自定义任意头。
 * 所有文本字段在构造期校验，含控制字符直接拒绝，防止响应头注入。
 */
public sealed interface HttpResponse permits HttpResponse.Bytes, HttpResponse.File, HttpResponse.Error {
    /**
     * 内存响应：状态行 + Content-Type + 给定字节体
     *
     * @param status      状态码与原因短语（100–599，短语无控制字符）
     * @param contentType Content-Type（非空、无控制字符）
     * @param body        响应体字节，不得为 {@code null}
     * @throws IllegalArgumentException 状态码越界或头字段为空/含控制字符时抛出
     * @throws NullPointerException     status 或 body 为 {@code null} 时抛出
     */
    record Bytes(HttpResponseStatus status, String contentType, byte[] body) implements HttpResponse {
        public Bytes {
            Objects.requireNonNull(status, "status");
            if (status.code() < 100 || status.code() > 599) {
                throw new IllegalArgumentException("HTTP 状态码非法: " + status.code());
            }
            requireHeaderValue(status.reasonPhrase(), "reasonPhrase");
            requireHeaderValue(contentType, "contentType");
            Objects.requireNonNull(body, "body");
            body = body.clone();
        }
    }

    /**
     * 文件响应：以 200 OK 零拷贝流式返回本地文件附件
     *
     * <p>文件不存在或不可读时由服务端统一回 404；下载名由服务端过滤控制字符与引号。
     *
     * @param file         已落盘文件
     * @param downloadName 附件下载文件名
     * @param contentType  Content-Type（非空、无控制字符）
     * @throws IllegalArgumentException Content-Type 为空或含控制字符时抛出
     * @throws NullPointerException     file 或 downloadName 为 {@code null} 时抛出
     */
    record File(Path file, String downloadName, String contentType) implements HttpResponse {
        public File {
            Objects.requireNonNull(file, "file");
            Objects.requireNonNull(downloadName, "downloadName");
            requireHeaderValue(contentType, "contentType");
        }
    }

    /**
     * 错误响应：由服务端按状态生成纯文本 body
     *
     * @param status 4xx / 5xx 状态
     * @throws IllegalArgumentException 状态不是 4xx / 5xx 时抛出
     * @throws NullPointerException     status 为 {@code null} 时抛出
     */
    record Error(HttpResponseStatus status) implements HttpResponse {
        public Error {
            Objects.requireNonNull(status, "status");
            HttpStatusClass kind = status.codeClass();
            if (kind != HttpStatusClass.CLIENT_ERROR && kind != HttpStatusClass.SERVER_ERROR) {
                throw new IllegalArgumentException("错误响应必须为 4xx / 5xx: " + status.code());
            }
        }
    }

    private static void requireHeaderValue(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException(name + " 含非法控制字符");
            }
        }
    }
}
