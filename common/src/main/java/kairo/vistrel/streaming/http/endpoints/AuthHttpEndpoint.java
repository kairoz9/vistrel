package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRouteMiddleware;

/**
 * 认证端点：负责口令核验与口令换令牌
 *
 * <p>{@code POST /api/auth} 校验口令、节流并签发令牌；未启用口令时空口令直接通过。
 * 口令由外部供应者提供，改密即吊销既有令牌；令牌准入核验由 {@link HttpEndpoints.AuthMiddleware} 执行。
 */
public final class AuthHttpEndpoint {
    private static final Gson GSON = new Gson();
    private static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8";
    private final Supplier<String> password;
    private final AuthThrottle throttle = new AuthThrottle();

    /**
     * @param password 访问口令供应者；返回 null 或空串表示禁用密码认证
     */
    public AuthHttpEndpoint(Supplier<String> password) {
        this.password = Objects.requireNonNull(password, "password");
    }

    /**
     * 认证路由：口令换令牌
     *
     * @return 精确 POST 路由定义
     */
    public List<HttpRoute> routes() {
        return List.of(HttpRoute.post("/api/auth", this::exchangeToken).with(throttleExchange()));
    }

    /**
     * 签发会话令牌；此前令牌立即失效
     *
     * @return 令牌明文
     */
    public String issueToken() {
        return AccessTokens.issue(AccessTokens.newSessionId());
    }

    private HttpRouteMiddleware throttleExchange() {
        return (request, next) -> {
            String ip = request.clientIp() != null ? request.clientIp() : "unknown";
            AuthThrottle.Attempt attempt = throttle.tryBegin(ip);
            if (attempt == null) {
                return CompletableFuture.completedFuture(new HttpResponse.Error(HttpResponseStatus.TOO_MANY_REQUESTS));
            }
            CompletionStage<HttpResponse> stage;
            try {
                stage = next.handle(request);
            } catch (Throwable t) {
                attempt.close();
                return CompletableFuture.failedFuture(t);
            }
            return stage.whenComplete((response, error) -> {
                attempt.close();
                if (error == null && response != null && response.status().code() < 400) {
                    throttle.onSuccess(ip);
                } else {
                    throttle.onFailure(ip);
                }
            });
        };
    }

    private HttpResponse exchangeToken(HttpRequest request) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(new String(request.body(), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return error(HttpResponseStatus.BAD_REQUEST, "invalid_request", "请求体不是合法 JSON");
        }
        String candidate = "";
        if (parsed != null && parsed.isJsonObject()) {
            JsonElement field = parsed.getAsJsonObject().get("password");
            if (field != null && !field.isJsonNull()) {
                try {
                    candidate = field.getAsString();
                } catch (RuntimeException e) {
                    return error(HttpResponseStatus.BAD_REQUEST, "invalid_request", "password 字段必须为字符串");
                }
            }
        }
        if (!verifyPassword(candidate)) {
            return error(HttpResponseStatus.UNAUTHORIZED, "unauthorized", "密码错误，请重新输入");
        }
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("token", issueToken());
        return json(HttpResponseStatus.OK, body);
    }

    private boolean verifyPassword(String candidate) {
        String expected = password.get();
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        if (candidate == null) {
            return false;
        }
        // 常量时间比对，避免短路泄露前缀匹配进度
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                candidate.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    private static HttpResponse json(HttpResponseStatus status, JsonObject body) {
        return new HttpResponse.Bytes(status, JSON_CONTENT_TYPE, GSON.toJson(body).getBytes(StandardCharsets.UTF_8));
    }

    private static HttpResponse error(HttpResponseStatus status, String code, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("ok", false);
        body.addProperty("code", code);
        body.addProperty("message", message);
        return json(status, body);
    }

    /**
     * 认证节流：per-IP 失败冷却 + 全局并发与频率闸；全部方法同步，认证尝试频率低，不存在竞争压力
     */
    static final class AuthThrottle {
        static final int MAX_PENDING = 4;
        static final int MAX_ATTEMPTS_PER_MINUTE = 60;
        static final int FAILURES_BEFORE_BAN = 5;
        private static final long[] BAN_LADDER_MILLIS = {5 * 60_000L, 15 * 60_000L, 60 * 60_000L};
        /**
         * 追踪的 IP 上限，超过即清理过期记录，防止伪造源地址撑爆内存
         */
        private static final int MAX_TRACKED_IPS = 256;
        private static final long WINDOW_MILLIS = 60_000L;
        private final LongSupplier clock;
        private final Map<String, IpRecord> records = new HashMap<>();
        private int pending;
        private long windowStartMillis;
        private int windowAttempts;

        AuthThrottle() {
            this(System::currentTimeMillis);
        }

        AuthThrottle(LongSupplier clock) {
            this.clock = clock;
        }

        /**
         * 占用一个未认证槽位
         *
         * @return 槽位句柄；{@code null} 表示该 IP 正在冷却、并发已满或频率超限，调用方应返回 429。
         *     句柄必须 close()，且重复 close 安全（不会扣掉别的连接占的槽位）
         */
        synchronized Attempt tryBegin(String ip) {
            long now = clock.getAsLong();
            IpRecord record = records.get(ip);
            if (record != null && record.banUntilMillis > now) {
                return null;
            }
            if (pending >= MAX_PENDING) {
                return null;
            }
            refreshWindow(now);
            if (windowAttempts >= MAX_ATTEMPTS_PER_MINUTE) {
                return null;
            }
            windowAttempts++;
            pending++;
            return new Attempt(this);
        }

        synchronized void onFailure(String ip) {
            long now = clock.getAsLong();
            IpRecord record = records.computeIfAbsent(ip, key -> new IpRecord());
            record.failures++;
            if (record.failures >= FAILURES_BEFORE_BAN) {
                int step = Math.min(record.failures - FAILURES_BEFORE_BAN, BAN_LADDER_MILLIS.length - 1);
                record.banUntilMillis = now + BAN_LADDER_MILLIS[step];
            }
            if (records.size() > MAX_TRACKED_IPS) {
                // 先清过期冷却；仍超限说明正被大量伪造源地址冲击，此时整表清空优先于保内存
                records
                    .entrySet()
                    .removeIf(e -> e.getValue().banUntilMillis <= now);
                if (records.size() > MAX_TRACKED_IPS) {
                    records.clear();
                }
            }
        }

        synchronized void onSuccess(String ip) {
            records.remove(ip);
        }

        private void refreshWindow(long now) {
            if (now - windowStartMillis >= WINDOW_MILLIS) {
                windowStartMillis = now;
                windowAttempts = 0;
            }
        }

        static final class Attempt implements AutoCloseable {
            private final AuthThrottle throttle;
            // 只在 throttle 监视器下读写
            private boolean closed;

            private Attempt(AuthThrottle throttle) {
                this.throttle = throttle;
            }

            @Override
            public void close() {
                synchronized (throttle) {
                    if (closed) {
                        return;
                    }
                    closed = true;
                    if (throttle.pending > 0) {
                        throttle.pending--;
                    }
                }
            }
        }

        private static final class IpRecord {
            private int failures;
            private long banUntilMillis;
        }
    }
}
