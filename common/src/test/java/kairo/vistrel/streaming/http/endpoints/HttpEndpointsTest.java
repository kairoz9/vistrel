package kairo.vistrel.streaming.http.endpoints;

import kairo.vistrel.streaming.signaling.SignalingTestSupport;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * HTTP 端点装配测试：静态资源兜底与目录穿越防护
 */
class HttpEndpointsTest extends SignalingTestSupport {
    @Test
    void testStaticFilesServedThroughBuiltInFallbackRoute() {
        TestServer server = newRouteServer(List.of());
        String served = httpGet(server, "/probe.json?cache=1");
        Assertions.assertTrue(served.startsWith("HTTP/1.1 200 OK"), "静态资源应经内置兜底路由返回 200: " + served);
        Assertions.assertTrue(
                hasHeader(served, "Content-Type: application/json"),
                "静态资源 Content-Type 必须按扩展名推导: " + served
        );
        Assertions.assertTrue(served.endsWith("{\"probe\":true}\n"), "静态资源响应体必须原样返回: " + served);

        String missing = httpGet(server, "/definitely-missing.json");
        Assertions.assertTrue(missing.startsWith("HTTP/1.1 404"), "不存在的静态资源必须 404: " + missing);

        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> newRouteServer(List.of(HttpRoute.fallback(request -> new HttpResponse.Error(
                        HttpResponseStatus.NOT_FOUND
                )))),
                "内置静态兜底路由已占用，功能兜底路由必须在装配期拒绝"
        );
    }

    @Test
    void testStaticFileDirectoryTraversalBlocked() {
        TestServer server = newTestServer(new RecordingDelegate());
        EmbeddedChannel ch = new EmbeddedChannel(server.newChannelHandler());
        ch.writeInbound(Unpooled.wrappedBuffer("GET /../secret.txt HTTP/1.1\r\nHost: embedded\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1)
        ));
        ByteBuf resp = awaitResponse(ch);
        Assertions.assertNotNull(resp);
        Assertions.assertTrue(
                resp.toString(StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 403"),
                "目录穿越请求必须 403 Forbidden"
        );
        resp.release();
    }
}
