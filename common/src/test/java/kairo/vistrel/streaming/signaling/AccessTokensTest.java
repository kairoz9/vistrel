package kairo.vistrel.streaming.signaling;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 会话访问令牌登记表的签发、校验与吊销语义
 */
class AccessTokensTest {
    @Test
    void testIssueThenValidate() {
        AccessTokens tokens = new AccessTokens();
        Object owner = new Object();
        String token = tokens.issue(owner);

        Assertions.assertNotNull(token);
        Assertions.assertFalse(token.isEmpty());
        Assertions.assertTrue(tokens.isValid(token), "刚签发的令牌必须有效");
        Assertions.assertFalse(tokens.isValid(null), "空令牌不得通过");
        Assertions.assertFalse(tokens.isValid(""), "空串不得通过");
        Assertions.assertFalse(tokens.isValid(token + "x"), "前缀/篡改令牌不得通过");
    }

    @Test
    void testIssueReplacesPreviousToken() {
        AccessTokens tokens = new AccessTokens();
        String first = tokens.issue(new Object());
        String second = tokens.issue(new Object());

        Assertions.assertNotEquals(first, second, "每次签发必须是新的随机令牌");
        Assertions.assertFalse(tokens.isValid(first), "旧令牌必须立即失效");
        Assertions.assertTrue(tokens.isValid(second));
    }

    @Test
    void testRevokeOwnerOnlyClearsMatchingOwner() {
        AccessTokens tokens = new AccessTokens();
        Object owner = new Object();
        String token = tokens.issue(owner);

        tokens.revokeOwner(new Object());
        Assertions.assertTrue(tokens.isValid(token), "非归属连接关闭不得误清当前令牌");

        tokens.revokeOwner(owner);
        Assertions.assertFalse(tokens.isValid(token), "归属连接关闭必须吊销令牌");
    }

    @Test
    void testClearRevokesToken() {
        AccessTokens tokens = new AccessTokens();
        String token = tokens.issue(new Object());
        tokens.clear();
        Assertions.assertFalse(tokens.isValid(token));
    }
}
