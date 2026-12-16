package kairo.vistrel.streaming;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话内一次性下载注册表：token → (owner, path, downloadName, contentType)
 *
 * <p>同时实现 {@link DownloadTicketIssuer} 与 {@link DownloadTicketGate}，由组合根创建并共享。
 * owner 为不透明会话身份；token 为 {@link SecureRandom} 生成的 128 位 base64url 字符串。
 * 注册、消费与会话切换均在短临界区内完成，不持锁做文件 IO。
 */
public final class DownloadRegistry implements DownloadTicketIssuer, DownloadTicketGate {
    private static final int TOKEN_BYTES = 16;
    // 16 字节无填充 base64url 的固定长度
    private static final int TOKEN_LENGTH = 22;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Object sessionLock = new Object();
    private Object activeOwner = null;

    @Override
    public void activateSession(Object owner) {
        Objects.requireNonNull(owner, "owner");
        synchronized (sessionLock) {
            if (activeOwner != null && activeOwner != owner) {
                purgeOwnerLocked(activeOwner);
            }
            activeOwner = owner;
        }
    }

    @Override
    public void closeSession(Object owner) {
        if (owner == null) {
            return;
        }
        synchronized (sessionLock) {
            purgeOwnerLocked(owner);
            if (activeOwner == owner) {
                activeOwner = null;
            }
        }
    }

    @Override
    public void clear() {
        synchronized (sessionLock) {
            activeOwner = null;
            entries.clear();
        }
    }

    @Override
    public Ticket issue(Path file, String downloadName, String contentType) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(downloadName, "downloadName");
        validateContentType(contentType);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        synchronized (sessionLock) {
            Object owner = activeOwner;
            if (owner == null) {
                return null;
            }
            String token = newToken();
            entries.put(token, new Entry(owner, file, downloadName, contentType));
            return new Ticket(token, PATH_PREFIX + token);
        }
    }

    @Override
    public Entry claim(String token, Object activeOwner) {
        if (!isValidToken(token) || activeOwner == null) {
            return null;
        }
        synchronized (sessionLock) {
            Entry entry = entries.remove(token);
            if (entry == null || entry.owner() != activeOwner) {
                return null;
            }
            return entry;
        }
    }

    private void purgeOwnerLocked(Object owner) {
        entries
            .entrySet()
            .removeIf(entry -> entry.getValue().owner() == owner);
    }

    private static void validateContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            throw new IllegalArgumentException("下载 Content-Type 不能为空");
        }
        boolean hasSlash = false;
        for (int i = 0; i < contentType.length(); i++) {
            char c = contentType.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("下载 Content-Type 含非法控制字符");
            }
            if (c == '/') {
                hasSlash = true;
            }
        }
        if (!hasSlash) {
            throw new IllegalArgumentException("下载 Content-Type 必须为 type/subtype 形式");
        }
    }

    private String newToken() {
        String token;
        do {
            byte[] bytes = new byte[TOKEN_BYTES];
            random.nextBytes(bytes);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } while (entries.containsKey(token));
        return token;
    }

    private static boolean isValidToken(String token) {
        if (token == null || token.length() != TOKEN_LENGTH) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean allowed =
                    (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }
}
