package kairo.vistrel.streaming.http;

import java.util.Locale;
import java.util.Objects;

/**
 * HTTP 辅助：静态资源 Content-Type 与附件文件名过滤
 */
public final class HttpWire {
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
            case "html", "htm" -> "text/html; charset=utf-8";
            case "js", "mjs" -> "application/javascript; charset=utf-8";
            case "css" -> "text/css; charset=utf-8";
            case "json" -> "application/json; charset=utf-8";
            case "svg" -> "image/svg+xml";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "ico" -> "image/x-icon";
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
        StringBuilder clean = new StringBuilder(rawDownloadName.length());
        for (int i = 0; i < rawDownloadName.length(); i++) {
            char c = rawDownloadName.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '"' || c == '\\') {
                continue;
            }
            clean.append(c);
        }
        if (clean.length() == 0) {
            clean.append("vistrel-download.png");
        }
        return "attachment; filename=\"" + clean + "\"";
    }
}
