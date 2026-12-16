package kairo.vistrel.streaming.http;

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
                () -> new HttpResponse.Bytes(99, "OK", "text/plain", body),
                "下界外状态码必须拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(600, "OK", "text/plain", body),
                "上界外状态码必须拒绝"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(200, "OK\r\nX: 1", "text/plain", body),
                "原因短语不得注入响应头"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(200, "OK", "text/plain\r\nX: 1", body),
                "Content-Type 不得注入响应头"
        );
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new HttpResponse.Bytes(200, "OK", "", body),
                "Content-Type 不得为空"
        );
        Assertions.assertThrows(
                NullPointerException.class,
                () -> new HttpResponse.Bytes(200, "OK", "text/plain", null),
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
        Assertions.assertThrows(IllegalArgumentException.class, () -> new HttpResponse.Error(200), "错误响应不得是 2xx");
        Assertions.assertThrows(IllegalArgumentException.class, () -> new HttpResponse.Error(302), "错误响应不得是 3xx");
        Assertions.assertDoesNotThrow(() -> new HttpResponse.Error(404));
        Assertions.assertDoesNotThrow(() -> new HttpResponse.Error(500));
    }
}
