package kairo.vistrel.streaming.http;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 会话认证 Cookie 编解码器的签发、验签、过期与密钥轮换语义
 */
class SessionCookiesTest {
    @Test
    void testIssueThenVerifyFromCookieHeader() {
        String value = SessionCookies.issueValue();

        Assertions.assertTrue(SessionCookies.verifyValue(value));
        Assertions.assertTrue(
                SessionCookies.verifyRequestCookie(SessionCookies.COOKIE_NAME + "=" + value),
                "应从多 Cookie 头中取出认证 Cookie"
        );
        Assertions.assertFalse(SessionCookies.verifyRequestCookie(null));
        Assertions.assertFalse(SessionCookies.verifyRequestCookie(""));
        Assertions.assertFalse(SessionCookies.verifyRequestCookie("theme=dark"));
        Assertions.assertFalse(SessionCookies.verifyRequestCookie(SessionCookies.COOKIE_NAME + "="));
        Assertions.assertFalse(SessionCookies.verifyValue(null));
        Assertions.assertFalse(SessionCookies.verifyValue(""));
        Assertions.assertFalse(SessionCookies.verifyValue("no-signature"));
        Assertions.assertFalse(SessionCookies.verifyValue("a.b.not-base64!"));
        Assertions.assertFalse(SessionCookies.verifyValue(value + "x"));
        Assertions.assertFalse(SessionCookies.verifyValue(value.substring(0, value.lastIndexOf('.')) + ".AAAA"));
    }

    @Test
    void testSetCookieAttributesAndMaxAge() {
        for (boolean secure : new boolean[] {false, true}) {
            String header = SessionCookies.issueSetCookie(secure);
            Assertions.assertTrue(header.startsWith(SessionCookies.COOKIE_NAME + "="), header);
            Assertions.assertTrue(header.contains("; Path=/"), header);
            Assertions.assertTrue(header.contains("; Max-Age=" + SessionCookies.MAX_AGE_SECONDS), header);
            Assertions.assertTrue(header.contains("; HttpOnly"), header);
            Assertions.assertTrue(header.contains("; SameSite=Strict"), header);
            Assertions.assertEquals(secure, header.contains("; Secure"), header);
            String value = header.substring(header.indexOf('=') + 1, header.indexOf(';'));
            Assertions.assertTrue(SessionCookies.verifyValue(value));
        }
    }

    @Test
    void testExpiredCookieRejected() {
        long issuedAt = 1_000_000L;
        String value = SessionCookies.issueValueAt(issuedAt);
        Assertions.assertTrue(SessionCookies.verifyValueAt(value, issuedAt));
        Assertions.assertTrue(
                SessionCookies.verifyValueAt(value, issuedAt + SessionCookies.MAX_AGE_SECONDS - 1),
                "到期前仍有效"
        );
        Assertions.assertFalse(
                SessionCookies.verifyValueAt(value, issuedAt + SessionCookies.MAX_AGE_SECONDS),
                "到达过期时间必须拒绝"
        );
    }

    @Test
    void testRotateKeyInvalidatesIssuedCookies() {
        String before = SessionCookies.issueValue();
        SessionCookies.rotateKey();
        Assertions.assertFalse(SessionCookies.verifyValue(before));
        String after = SessionCookies.issueValue();
        Assertions.assertTrue(SessionCookies.verifyValue(after));
    }
}
