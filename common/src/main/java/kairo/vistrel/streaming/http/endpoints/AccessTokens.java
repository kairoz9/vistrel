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
 * 会话访问令牌编解码器：签发携带会话 ID 的签名令牌并验签，不保存令牌或会话状态。
 *
 * <p>令牌由会话 ID 与 HMAC-SHA256 签名组成；签发时轮换签名密钥，此前令牌立即失效。
 */
public final class AccessTokens {
    private static final int SESSION_ID_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final AtomicReference<byte[]> KEY = new AtomicReference<>(randomBytes(KEY_BYTES));

    private AccessTokens() {
    }

    /**
     * 签发携带会话 ID 的新令牌；此前签发的令牌立即失效
     *
     * @param sessionId 会话身份，不得为 {@code null} 或包含 {@code .}
     * @return 令牌明文
     */
    public static String issue(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (sessionId.indexOf('.') >= 0) {
            throw new IllegalArgumentException("sessionId 不得包含 '.'");
        }
        byte[] key = randomBytes(KEY_BYTES);
        KEY.set(key);
        return sessionId + "." + ENCODER.encodeToString(sign(sessionId, key));
    }

    /**
     * 验签并提取会话 ID
     *
     * @param token 令牌明文
     * @return 会话 ID；签名无效或格式非法时为 {@code null}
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
        return MessageDigest.isEqual(sign(sessionId, KEY.get()), actual) ? sessionId : null;
    }

    /**
     * 轮换签名密钥，立即使所有已签发令牌失效（改密、停机）
     */
    public static void rotateKey() {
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
