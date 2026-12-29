package kairo.vistrel.streaming.http.endpoints;

import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;

/**
 * 会话访问令牌编解码器与单活跃会话凭证归属：签发携带会话 ID 的签名令牌并验签。
 *
 * <p>令牌由会话 ID 与 HMAC-SHA256 签名组成；签发原子替换当前活跃会话 ID。
 */
public final class AccessTokens {
    private static final int SESSION_ID_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final AtomicReference<byte[]> KEY = new AtomicReference<>(randomBytes(KEY_BYTES));
    private static final AtomicReference<String> ACTIVE_SESSION = new AtomicReference<>();

    private AccessTokens() {
    }

    /**
     * 签发携带会话 ID 的签名令牌，并原子替换当前活跃会话（此前令牌随即失效）
     *
     * @param sessionId 会话身份，不得为 {@code null} 或包含 {@code .}
     * @return 令牌明文
     */
    public static String issue(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (sessionId.indexOf('.') >= 0) {
            throw new IllegalArgumentException("sessionId 不得包含 '.'");
        }
        ACTIVE_SESSION.set(sessionId);
        return sessionId + "." + ENCODER.encodeToString(sign(sessionId, KEY.get()));
    }

    /**
     * 验签并提取当前活跃会话 ID
     *
     * @param token 令牌明文
     * @return 会话 ID；签名无效、格式非法或不属于当前活跃会话时为 {@code null}
     */
    public static String verify(String token) {
        if (token == null) {
            return null;
        }
        int dot = token.lastIndexOf('.');
        if (dot <= 0 || dot == token.length() - 1) {
            return null;
        }
        String sessionId = token.substring(0, dot);
        byte[] actual;
        try {
            actual = DECODER.decode(token.substring(dot + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
        String active = ACTIVE_SESSION.get();
        return active != null
                && active.equals(sessionId)
                && MessageDigest.isEqual(sign(sessionId, KEY.get()), actual)
                ? sessionId
                : null;
    }

    /**
     * 条件吊销会话令牌：仅当该会话仍是当前活跃会话时清空归属，旧连接收尾不影响新会话
     *
     * @param sessionId 待吊销的会话 ID
     */
    public static void revoke(String sessionId) {
        ACTIVE_SESSION.updateAndGet(current -> Objects.equals(current, sessionId) ? null : current);
    }

    /**
     * 轮换签名密钥并清空活跃会话，立即使所有已签发令牌失效（改密、停机等全局吊销）
     */
    public static void rotateKey() {
        ACTIVE_SESSION.set(null);
        KEY.set(randomBytes(KEY_BYTES));
    }

    /**
     * 生成随机会话身份（base64url 无填充，不含 {@code .}）
     *
     * @return 会话 ID
     */
    public static String newSessionId() {
        return ENCODER.encodeToString(randomBytes(SESSION_ID_BYTES));
    }

    private static byte[] sign(String sessionId, byte[] key) {
        return Hashing
            .hmacSha256(new SecretKeySpec(key, "HmacSHA256"))
            .hashString(sessionId, StandardCharsets.UTF_8)
            .asBytes();
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
