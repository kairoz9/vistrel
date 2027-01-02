package kairo.vistrel.streaming.http;

import com.google.common.hash.Hashing;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import javax.crypto.spec.SecretKeySpec;

/**
 * 会话认证 Cookie 编解码器：签发带过期时间的 HMAC-SHA256 签名 Cookie 并验签
 *
 * <p>签名密钥为进程级静态状态且仅驻留内存；密钥轮换（停服/改密）即吊销全部既有 Cookie。
 */
public final class SessionCookies {
    /**
     * 认证 Cookie 名称
     */
    public static final String COOKIE_NAME = "vistrel_auth";
    /**
     * Cookie 有效期（秒）
     */
    public static final long MAX_AGE_SECONDS = 7L * 24 * 60 * 60;
    private static final int NONCE_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static volatile byte[] key = randomBytes(KEY_BYTES);

    private SessionCookies() {
    }

    /**
     * 签发新的 Cookie 值：格式为 {@code <过期秒>.<随机串>.<HMAC-SHA256>}
     *
     * @return 不含 Cookie 名的 Cookie 值
     */
    public static String issueValue() {
        return issueValueAt(nowSeconds());
    }

    static String issueValueAt(long nowSeconds) {
        byte[] currentKey = key;
        String payload = (nowSeconds + MAX_AGE_SECONDS) + "." + ENCODER.encodeToString(randomBytes(NONCE_BYTES));
        return payload + "." + ENCODER.encodeToString(sign(payload, currentKey));
    }

    /**
     * 生成 {@code Set-Cookie} 响应头值
     *
     * @param secure 请求经 HTTPS 到达时为 {@code true}，追加 {@code Secure} 属性
     * @return 带 {@code HttpOnly; SameSite=Strict; Path=/} 的完整 Set-Cookie 头值
     */
    public static String issueSetCookie(boolean secure) {
        return COOKIE_NAME
                + "="
                + issueValue()
                + "; Path=/; Max-Age="
                + MAX_AGE_SECONDS
                + "; HttpOnly; SameSite=Strict"
                + (secure ? "; Secure" : "");
    }

    /**
     * 校验请求 {@code Cookie} 头中是否携带有效认证 Cookie
     *
     * @param cookieHeader 请求 Cookie 头原值
     * @return 存在未过期且签名有效的认证 Cookie 时为 {@code true}
     */
    public static boolean verifyRequestCookie(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isEmpty()) {
            return false;
        }
        Set<Cookie> cookies;
        try {
            cookies = ServerCookieDecoder.STRICT.decode(cookieHeader);
        } catch (IllegalArgumentException e) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (COOKIE_NAME.equals(cookie.name()) && verifyValue(cookie.value())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验单个 Cookie 值
     *
     * @param value 不含 Cookie 名的值
     * @return 未过期且签名有效时为 {@code true}
     */
    public static boolean verifyValue(String value) {
        return verifyValueAt(value, nowSeconds());
    }

    static boolean verifyValueAt(String value, long nowSeconds) {
        if (value == null) {
            return false;
        }
        String[] parts = value.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            return false;
        }
        long expiresSeconds;
        try {
            expiresSeconds = Long.parseLong(parts[0]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (expiresSeconds <= nowSeconds) {
            return false;
        }
        byte[] actual;
        try {
            actual = DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String payload = parts[0] + "." + parts[1];
        return MessageDigest.isEqual(sign(payload, key), actual);
    }

    /**
     * 轮换签名密钥，立即使所有已签发 Cookie 失效
     */
    public static void rotateKey() {
        key = randomBytes(KEY_BYTES);
    }

    private static long nowSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    private static byte[] sign(String payload, byte[] key) {
        return Hashing
            .hmacSha256(new SecretKeySpec(key, "HmacSHA256"))
            .hashString(payload, StandardCharsets.UTF_8)
            .asBytes();
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
