package kairo.vistrel.streaming.http;

import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 请求体防御性复制与作用域借用契约
 */
class HttpRequestTest {
    private static HttpRequest post(byte[] body) {
        return new HttpRequest("POST", "/api/x", Map.of("x-test", "v"), body, null);
    }

    @Test
    void testBodyIsCopiedOnConstructionAndRead() {
        byte[] source = {1, 2, 3};
        HttpRequest request = post(source);

        source[0] = 9;
        Assertions.assertArrayEquals(new byte[] {1, 2, 3}, request.body(), "构造后修改来源不得影响请求体");

        byte[] firstRead = request.body();
        firstRead[0] = 9;
        Assertions.assertArrayEquals(new byte[] {1, 2, 3}, request.body(), "修改读取副本不得影响请求体");
    }

    @Test
    void testWithBodyBorrowsContentAndReturnsActionResult() {
        HttpRequest request = post(new byte[] {4, 5, 6});

        int sum = request.withBody(data -> {
            Assertions.assertArrayEquals(new byte[] {4, 5, 6}, data);
            return data[0] + data[1] + data[2];
        });

        Assertions.assertEquals(15, sum);
        Assertions.assertThrows(NullPointerException.class, () -> request.withBody(null));
    }

    @Test
    void testHeaderLookupIsCaseInsensitive() {
        HttpRequest request = post(new byte[0]);
        Assertions.assertEquals("v", request.header("X-Test"));
        Assertions.assertNull(request.header("missing"));
        Assertions.assertNull(request.header(null));
    }
}
