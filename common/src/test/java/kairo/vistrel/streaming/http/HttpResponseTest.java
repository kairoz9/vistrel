package kairo.vistrel.streaming.http;

import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * HTTP 响应形态的构造校验：头字段注入与非法状态码在构造期 fail-closed
 */
class HttpResponseTest {
    @Test
    void testBytesRejectsHeaderInjectionAndInvalidStatus() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(new HttpResponseStatus(99, "OK"), "text/plain", body),
                "下界外状态码必须拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(new HttpResponseStatus(600, "OK"), "text/plain", body),
                "上界外状态码必须拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(new HttpResponseStatus(200, "OK\0"), "text/plain", body),
                "原因短语不得含控制字符"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(HttpResponseStatus.OK, "text/plain\r\nX: 1", body),
                "Content-Type 不得注入响应头"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(HttpResponseStatus.OK, "", body),
                "Content-Type 不得为空"
        );
        Assertions.assertThrows(
                NullPointerException.class,
                () -> new HttpResponse.Bytes(HttpResponseStatus.OK, "text/plain", null),
                "响应体不得为空引用"
        );
    }

    @Test
    void testFileRejectsHeaderInjection() {
        Path file = Path.of("/tmp/vistrel-test.bin");
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.File(file, "a.bin", "application/octet-stream\r\nX: 1"),
                "文件响应 Content-Type 不得注入响应头"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.File(file, "a.bin", null),
                "Content-Type 必填"
        );
    }

    @Test
    void testErrorOnlyAllowsClientAndServerErrorStatus() {
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Error(HttpResponseStatus.OK),
                "错误响应不得是 2xx"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Error(HttpResponseStatus.FOUND),
                "错误响应不得是 3xx"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Error(new HttpResponseStatus(400, "Bad\r\nX-Injected: 1")),
                "错误响应原因短语不得注入响应头"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Error(new HttpResponseStatus(500, "Boom\0")),
                "错误响应原因短语不得含控制字符"
        );
        Assertions.assertDoesNotThrow(() -> new HttpResponse.Error(HttpResponseStatus.NOT_FOUND));
        Assertions.assertDoesNotThrow(() -> new HttpResponse.Error(HttpResponseStatus.INTERNAL_SERVER_ERROR));
    }
}
