package kairo.vistrel.streaming.http;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * HTTP 线格式辅助与错误应答常量表
 */
class HttpWireTest {
    @Test
    void testStatusLineAndHeaderSerialization() {
        Assertions.assertEquals("HTTP/1.1 200 OK\r\n", HttpWire.statusLine(200, "OK"));
        Assertions.assertEquals("HTTP/1.1 404 Not Found\r\n", HttpWire.statusLine(404, "Not Found"));
        Assertions.assertEquals("Content-Type: text/plain\r\n", HttpWire.header("Content-Type", "text/plain"));
        Assertions.assertEquals("Content-Length: 4\r\n", HttpWire.header("Content-Length", "4"));
    }

    @Test
    void testContentTypeForPath() {
        Assertions.assertEquals("text/html; charset=utf-8", HttpWire.contentTypeForPath("index.html"));
        Assertions.assertEquals("text/html; charset=utf-8", HttpWire.contentTypeForPath("/nested/INDEX.HTM"));
        Assertions.assertEquals("application/javascript; charset=utf-8", HttpWire.contentTypeForPath("assets/app.js"));
        Assertions.assertEquals("text/css; charset=utf-8", HttpWire.contentTypeForPath("style.css"));
        Assertions.assertEquals("application/json; charset=utf-8", HttpWire.contentTypeForPath("probe.json"));
        Assertions.assertEquals("image/svg+xml", HttpWire.contentTypeForPath("icon.svg"));
        Assertions.assertEquals("image/png", HttpWire.contentTypeForPath("shot.png"));
        Assertions.assertEquals("image/jpeg", HttpWire.contentTypeForPath("photo.JPEG"));
        Assertions.assertEquals("image/x-icon", HttpWire.contentTypeForPath("favicon.ico"));
        Assertions.assertEquals("application/wasm", HttpWire.contentTypeForPath("module.wasm"));
        Assertions.assertEquals("application/octet-stream", HttpWire.contentTypeForPath("readme.txt"));
        Assertions.assertEquals("application/octet-stream", HttpWire.contentTypeForPath("no-extension"));
    }

    @Test
    void testAttachmentDispositionFiltersHeaderInjection() {
        Assertions.assertEquals(
                "attachment; filename=\"vistrel-shot.png\"",
                HttpWire.attachmentDisposition("vistrel-shot.png")
        );
        Assertions.assertEquals(
                "attachment; filename=\"badX-Injected: 1.png\"",
                HttpWire.attachmentDisposition("bad\"\r\nX-Injected: 1.png"),
                "引号、控制字符与换行必须过滤，防止响应头注入"
        );
        Assertions.assertEquals(
                "attachment; filename=\"ab.png\"",
                HttpWire.attachmentDisposition("a\\b.png"),
                "反斜杠必须过滤"
        );
        Assertions.assertEquals(
                "attachment; filename=\"vistrel-download.png\"",
                HttpWire.attachmentDisposition("\r\n\""),
                "过滤后为空必须回落默认文件名"
        );
    }

    @Test
    void testHttpErrorStatusMapping() {
        Assertions.assertSame(HttpError.BAD_REQUEST, HttpError.of(400));
        Assertions.assertSame(HttpError.FORBIDDEN, HttpError.of(403));
        Assertions.assertSame(HttpError.NOT_FOUND, HttpError.of(404));
        Assertions.assertSame(HttpError.METHOD_NOT_ALLOWED, HttpError.of(405));
        Assertions.assertSame(HttpError.TOO_MANY_REQUESTS, HttpError.of(429));
        Assertions.assertSame(HttpError.INTERNAL_ERROR, HttpError.of(500));
        HttpError unknown = HttpError.of(418);
        Assertions.assertEquals(418, unknown.code());
        Assertions.assertEquals("Error", unknown.phrase());
    }
}
