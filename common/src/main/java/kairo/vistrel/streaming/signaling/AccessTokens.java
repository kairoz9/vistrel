package kairo.vistrel.streaming.signaling;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 会话访问令牌登记表：WS 认证成功后签发，供 HTTP 受保护接口以 {@code Authorization: Bearer}
 * 携带；HTTP 侧只验证令牌，不重复校验密码。
 *
 * <p>与单活跃会话模型一致：同一时刻只保留一枚有效令牌，归属最近一次认证成功的连接。
 * 令牌为 256 位随机值（base64url 无填充），比对做常量时间比较；签发、吊销均在信号量监控下串行。
 * 生命周期由 {@link SignalingServer} 驱动：断开 / 抢占 / 改密 / 停机即失效。
 */
public final class AccessTokens {
    private static final String BEARER_PREFIX = "Bearer ";
    private static final int TOKEN_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private String token;
    private Object owner;

    /**
     * 为指定连接签发新令牌；此前存在的令牌立即失效
     *
     * @param owner 令牌归属的不透明身份（当前 WS 连接），不得为 {@code null}
     * @return 新令牌明文
     */
    public synchronized String issue(Object owner) {
        String next = ENCODER.encodeToString(randomBytes());
        this.token = next;
        this.owner = owner;
        return next;
    }

    /**
     * 吊销指定归属的令牌：仅在当前令牌属于该归属时清除，避免旧连接关闭时误清新生效的令牌
     *
     * @param owner 待吊销连接的归属身份
     */
    public synchronized void revokeOwner(Object owner) {
        if (this.owner == owner) {
            this.token = null;
            this.owner = null;
        }
    }

    /**
     * 清除当前全部令牌（改密、停机、会话清理）
     */
    public synchronized void clear() {
        this.token = null;
        this.owner = null;
    }

    /**
     * 校验候选令牌是否为当前有效令牌
     *
     * @param candidate 请求携带的令牌；{@code null} 或空串视为无效
     * @return 有效时为 {@code true}
     */
    public boolean isValid(String candidate) {
        String active;
        synchronized (this) {
            active = this.token;
        }
        if (active == null || candidate == null || candidate.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                active.getBytes(StandardCharsets.UTF_8),
                candidate.getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 校验 {@code Authorization} 头是否为当前有效的 Bearer 令牌
     *
     * @param header 请求头原值，前缀按大小写不敏感匹配
     * @return 有效时为 {@code true}
     */
    public boolean isValidBearer(String header) {
        return header != null
                && header.length() > BEARER_PREFIX.length()
                && header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
                && isValid(header.substring(BEARER_PREFIX.length()).trim());
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
