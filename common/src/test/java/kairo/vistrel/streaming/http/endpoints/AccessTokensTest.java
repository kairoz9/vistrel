package kairo.vistrel.streaming.http.endpoints;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 会话访问令牌编解码器的签发、验签与密钥轮换语义
 */
class AccessTokensTest {
    @BeforeEach
    @AfterEach
    void resetStaticState() {
        AccessTokens.rotateKey();
    }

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
    void testIssueSupersedesPreviousSession() {
        String first = AccessTokens.issue(AccessTokens.newSessionId());
        String second = AccessTokens.issue(AccessTokens.newSessionId());

        Assertions.assertNotEquals(first, second);
        Assertions.assertNull(AccessTokens.verify(first), "新会话签发即取代旧会话");
        Assertions.assertNotNull(AccessTokens.verify(second));
    }

    @Test
    void testRevokeOnlyClearsActiveSession() {
        String first = AccessTokens.issue(AccessTokens.newSessionId());
        String second = AccessTokens.issue(AccessTokens.newSessionId());

        AccessTokens.revoke(AccessTokens.verify(first));
        Assertions.assertNull(AccessTokens.verify(first));
        Assertions.assertNotNull(AccessTokens.verify(second), "旧会话吊销不得影响新令牌");

        AccessTokens.revoke(AccessTokens.verify(second));
        Assertions.assertNull(AccessTokens.verify(second));
    }

    @Test
    void testRotateKeyRevokesToken() {
        String token = AccessTokens.issue(AccessTokens.newSessionId());
        AccessTokens.rotateKey();
        Assertions.assertNull(AccessTokens.verify(token));
    }
}
