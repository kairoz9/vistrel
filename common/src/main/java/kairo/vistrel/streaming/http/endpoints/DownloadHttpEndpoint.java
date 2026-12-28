package kairo.vistrel.streaming.http.endpoints;

import io.netty.handler.codec.http.HttpResponseStatus;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.http.HttpWire;
import kairo.vistrel.streaming.signaling.AccessTokens;

/**
 * 受会话访问令牌保护的通用下载端点：按文件名在一组受控根目录内定位并返回
 *
 * <p>路径形如 {@code /api/downloads/<URL 编码的文件名>}；客户端只能给出文件名，
 * 目录由注册期固定，配合文件名白名单与目录归属校验防止任意文件读取。
 * 鉴权与 {@link OpenH264HttpEndpoint} 共用 {@link AccessTokens}。
 */
public final class DownloadHttpEndpoint {
    /**
     * 下载路由前缀
     */
    public static final String PATH_PREFIX = "/api/downloads/";
    private final AccessTokens tokens;
    private final List<Supplier<Path>> directories;

    /**
     * @param tokens      与信令服务共享的会话访问令牌登记表，不得为 {@code null}
     * @param directories 受控根目录供应者列表，不得为空；无可用目录时供应者返回 {@code null}
     * @throws IllegalArgumentException 目录列表为空时抛出
     */
    public DownloadHttpEndpoint(AccessTokens tokens, List<Supplier<Path>> directories) {
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        Objects.requireNonNull(directories, "directories");
        if (directories.isEmpty()) {
            throw new IllegalArgumentException("下载根目录列表不能为空");
        }
        this.directories = List.copyOf(directories);
    }

    /**
     * 下载路由定义：Bearer 鉴权的 GET 前缀路由
     *
     * @return 路由定义
     */
    public HttpRoute route() {
        return HttpRoute.getPrefix(PATH_PREFIX, this::handle);
    }

    private HttpResponse handle(HttpRequest request) {
        if (!tokens.isValidBearer(request.header("authorization"))) {
            return new HttpResponse.Error(HttpResponseStatus.UNAUTHORIZED);
        }
        String name;
        try {
            name = URLDecoder.decode(request.path().substring(PATH_PREFIX.length()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
        }
        if (!isSafeFileName(name)) {
            return new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
        }
        Path file = resolve(name);
        if (file == null) {
            return new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
        }
        return new HttpResponse.File(file, name, HttpWire.contentTypeForPath(name));
    }

    private Path resolve(String name) {
        for (Supplier<Path> supplier : directories) {
            Path dir = supplier.get();
            if (dir == null) {
                continue;
            }
            Path root = dir.toAbsolutePath().normalize();
            Path file = root.resolve(name).toAbsolutePath().normalize();
            if (Objects.equals(root, file.getParent()) && Files.isRegularFile(file)) {
                return file;
            }
        }
        return null;
    }

    private static boolean isSafeFileName(String name) {
        if (name.isEmpty() || name.length() > 255 || name.contains("..")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '"' || c == '\\' || c == '/') {
                return false;
            }
        }
        return true;
    }
}
