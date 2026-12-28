package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.AsyncHttpRouteHandler;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteMiddleware;

/**
 * HTTP 路由准入中间件：核验 Bearer 会话访问令牌与当前活跃会话 ID
 */
public final class AuthMiddleware implements HttpRouteMiddleware {
    private static final String BEARER_PREFIX = "Bearer ";
    private static final Gson GSON = new Gson();

    public AuthMiddleware() {
    }

    @Override
    public CompletionStage<HttpResponse> handle(HttpRequest request, AsyncHttpRouteHandler next) {
        String sessionId = bearerSessionId(request.header("authorization"));
        return sessionId != null && sessionId.equals(request.activeSession())
                ? next.handle(request)
                : CompletableFuture.completedFuture(unauthorized());
    }

    /**
     * 从 {@code Authorization} 头提取并验签 Bearer 令牌的会话 ID
     *
     * @param header 请求头原值，前缀按大小写不敏感匹配
     * @return 会话 ID；无效时为 {@code null}
     */
    private String bearerSessionId(String header) {
        if (header == null
                || header.length() <= BEARER_PREFIX.length()
                || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        return AccessTokens.verify(header.substring(BEARER_PREFIX.length()).trim());
    }

    private HttpResponse unauthorized() {
        JsonObject body = new JsonObject();
        body.addProperty("ok", false);
        body.addProperty("code", "unauthorized");
        body.addProperty("message", "认证失效，请重新连接");
        return new HttpResponse.Bytes(
                HttpResponseStatus.UNAUTHORIZED,
                "application/json; charset=utf-8",
                GSON.toJson(body).getBytes(StandardCharsets.UTF_8)
        );
    }
}
