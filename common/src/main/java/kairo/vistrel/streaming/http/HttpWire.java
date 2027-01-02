package kairo.vistrel.streaming.http;

import com.google.common.base.CharMatcher;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * HTTP 辅助：JSON 响应构造、静态资源 Content-Type 与附件文件名过滤
 */
public final class HttpWire {
    static final CharMatcher CONTROL_CHARS = CharMatcher.inRange('\0', '\u001F').or(CharMatcher.is('\u007F'));
    private static final CharMatcher UNSAFE_FILENAME_CHARS = CONTROL_CHARS.or(CharMatcher.anyOf("\"\\"));
    private static final Gson GSON = new Gson();

    private HttpWire() {
    }

    /**
     * 按资源扩展名推导静态文件 Content-Type
     *
     * @param path 资源路径
     * @return 扩展名对应的 Content-Type；未知扩展名回落 {@code application/octet-stream}
     */
    public static String contentTypeForPath(String path) {
        Objects.requireNonNull(path, "path");
        int dot = path.lastIndexOf('.');
        if (dot < 0) {
            return "application/octet-stream";
        }
        String ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
        return switch (ext) {
            case "html", "htm" -> "text/html";
            case "js", "mjs" -> "text/javascript";
            case "css" -> "text/css";
            case "json" -> "application/json";
            case "svg" -> "image/svg+xml";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "wasm" -> "application/wasm";
            default -> "application/octet-stream";
        };
    }

    /**
     * 生成附件 Content-Disposition 值并过滤文件名中的控制字符、引号与反斜杠
     *
     * @param rawDownloadName 原始下载文件名
     * @return {@code attachment; filename="..."} 头值；过滤后为空时回落默认文件名
     */
    public static String attachmentDisposition(String rawDownloadName) {
        Objects.requireNonNull(rawDownloadName, "rawDownloadName");
        String clean = UNSAFE_FILENAME_CHARS.removeFrom(rawDownloadName);
        if (clean.isEmpty()) {
            clean = "vistrel-download.png";
        }
        return "attachment; filename=\"" + clean + "\"";
    }

    /**
     * 以 JSON 对象构造 200 或错误状态响应
     *
     * @param status 响应状态码与原因短语
     * @param body   JSON 对象体
     * @return 响应
     */
    public static HttpResponse json(HttpResponseStatus status, JsonObject body) {
        return json(status, body, Map.of());
    }

    /**
     * 以 JSON 对象构造 200 或错误状态响应并附加响应头
     *
     * @param status  响应状态码与原因短语
     * @param body    JSON 对象体
     * @param headers 附加响应头
     * @return 响应
     */
    public static HttpResponse json(HttpResponseStatus status, JsonObject body, Map<String, String> headers) {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(body, "body");
        return new HttpResponse.Bytes(
                status,
                "application/json",
                GSON.toJson(body).getBytes(StandardCharsets.UTF_8),
                headers
        );
    }

    /**
     * 构造统一形状的 JSON 错误响应（{@code ok:false}、{@code code}、{@code message}）
     *
     * @param status  错误状态码与原因短语
     * @param code    错误码
     * @param message 错误文案
     * @return 错误响应
     */
    public static HttpResponse error(HttpResponseStatus status, String code, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("ok", false);
        body.addProperty("code", code);
        body.addProperty("message", message);
        return json(status, body);
    }
}
