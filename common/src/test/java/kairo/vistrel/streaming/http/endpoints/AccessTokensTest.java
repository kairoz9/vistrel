package kairo.vistrel.streaming.http.endpoints;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 会话访问令牌编解码器的签发、验签与密钥轮换语义
 */
class AccessTokensTest {
    @Test
    void testIssueThenVerify() {
        String sessionId = AccessTokens.newSessionId();
        String token = AccessTokens.issue(sessionId);

        Assertions.assertNotNull(token);
        Assertions.assertEquals(sessionId, AccessTokens.verify(token));
        Assertions.assertNull(AccessTokens.verify(null));
        Assertions.assertNull(AccessTokens.verify(""));
        Assertions.assertNull(AccessTokens.verify("no-signature"));
        Assertions.assertNull(AccessTokens.verify(sessionId + ".not-base64!"));
        Assertions.assertNull(AccessTokens.verify(token + "x"));
        Assertions.assertNull(AccessTokens.verify(token.substring(0, token.lastIndexOf('.')) + ".AAAA"));
    }

    @Test
    void testIssueReplacesPreviousToken() {
        String first = AccessTokens.issue(AccessTokens.newSessionId());
        String second = AccessTokens.issue(AccessTokens.newSessionId());

        Assertions.assertNotEquals(first, second);
        Assertions.assertNull(AccessTokens.verify(first), "旧令牌必须立即失效");
        Assertions.assertNotNull(AccessTokens.verify(second));
    }

    @Test
    void testRotateKeyRevokesToken() {
        String token = AccessTokens.issue(AccessTokens.newSessionId());
        AccessTokens.rotateKey();
        Assertions.assertNull(AccessTokens.verify(token));
    }
}
