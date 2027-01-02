package kairo.vistrel.streaming.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultFileRegion;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * HTTP 路由响应：功能路由的返回值，只暴露有限的安全响应形态，并负责写出到 Netty 连接
 *
 * <p>响应头由服务端统一拼装并强制关闭连接；功能侧不能自定义任意头。
 * 所有文本字段在构造期校验，含控制字符直接拒绝，防止响应头注入。
 */
public sealed interface HttpResponse permits HttpResponse.Bytes, HttpResponse.File, HttpResponse.Error {
    /**
     * 写出路由响应并按类型收尾连接
     *
     * @param ctx      连接上下文
     * @param response 路由处理器返回的非空响应
     */
    static void send(ChannelHandlerContext ctx, HttpResponse response) {
        response.writeTo(ctx);
    }

    /**
     * 写出纯文本错误应答：body 由状态码与原因短语自动拼装
     *
     * @param ctx    连接上下文
     * @param status 错误状态
     */
    static void sendError(ChannelHandlerContext ctx, HttpResponseStatus status) {
        send(ctx, new Error(status));
    }

    /**
     * 将本响应序列化到连接并关闭
     *
     * @param ctx 连接上下文
     */
    void writeTo(ChannelHandlerContext ctx);

    /**
     * 内存响应：状态行 + Content-Type + 给定字节体
     *
     * @param status      状态码与原因短语（100–599，短语无控制字符）
     * @param contentType Content-Type（非空、无控制字符）
     * @param body        响应体字节，不得为 {@code null}
     * @param headers     附加响应头（名与值均须合法且非空）
     * @throws IllegalArgumentException 状态码越界或头字段为空/含控制字符时抛出
     * @throws NullPointerException     status 或 body 为 {@code null} 时抛出
     */
    record Bytes(HttpResponseStatus status, String contentType, byte[] body, Map<String, String> headers)
            implements HttpResponse
    {
        /**
         * 无附加响应头的内存响应
         *
         * @param status      状态码与原因短语
         * @param contentType Content-Type
         * @param body        响应体字节
         */
        public Bytes(HttpResponseStatus status, String contentType, byte[] body) {
            this(status, contentType, body, Map.of());
        }

        public Bytes {
            Objects.requireNonNull(status, "status");
            if (status.code() < 100 || status.code() > 599) {
                throw new IllegalArgumentException("HTTP 状态码非法: " + status.code());
            }
            requireHeaderValue(status.reasonPhrase(), "reasonPhrase");
            requireHeaderValue(contentType, "contentType");
            Objects.requireNonNull(body, "body");
            body = body.clone();
            headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                requireHeaderName(entry.getKey());
                requireHeaderValue(entry.getValue(), "header " + entry.getKey());
            }
        }

        @Override
        public void writeTo(ChannelHandlerContext ctx) {
            sendResponse(ctx, status, contentType, body, headers);
        }
    }

    /**
     * 文件响应：以 200 OK 零拷贝流式返回本地文件附件
     *
     * <p>文件不存在或不可读时统一回 404；下载名由服务端过滤控制字符与引号。
     *
     * @param file         已落盘文件
     * @param downloadName 附件下载文件名
     * @param contentType  Content-Type（非空、无控制字符）
     * @throws IllegalArgumentException Content-Type 为空或含控制字符时抛出
     * @throws NullPointerException     file 或 downloadName 为 {@code null} 时抛出
     */
    record File(Path file, String downloadName, String contentType) implements HttpResponse {
        public File {
            Objects.requireNonNull(file, "file");
            Objects.requireNonNull(downloadName, "downloadName");
            requireHeaderValue(contentType, "contentType");
        }

        @Override
        public void writeTo(ChannelHandlerContext ctx) {
            if (!Files.isRegularFile(file)) {
                HttpResponse.sendError(ctx, HttpResponseStatus.NOT_FOUND);
                return;
            }
            long size;
            try {
                size = Files.size(file);
            } catch (IOException e) {
                HttpResponse.sendError(ctx, HttpResponseStatus.NOT_FOUND);
                return;
            }
            DefaultFileRegion region = new DefaultFileRegion(file.toFile(), 0, size);
            io.netty.handler.codec.http.HttpResponse out =
                    new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            out.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
            out.headers().set(HttpHeaderNames.CONTENT_LENGTH, Long.toString(size));
            out.headers().set(HttpHeaderNames.CONTENT_DISPOSITION, HttpWire.attachmentDisposition(downloadName));
            out.headers().set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE);
            out.headers().set("X-Content-Type-Options", "nosniff");
            out.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            try {
                ctx.write(out);
                ctx
                    .writeAndFlush(region)
                    .addListener(future -> ctx.close());
            } catch (Throwable t) {
                region.release();
                ctx.close();
            }
        }
    }

    /**
     * 错误响应：由服务端按状态生成纯文本 body
     *
     * @param status 4xx / 5xx 状态
     * @throws IllegalArgumentException 状态不是 4xx / 5xx 或原因短语含控制字符时抛出
     * @throws NullPointerException     status 为 {@code null} 时抛出
     */
    record Error(HttpResponseStatus status) implements HttpResponse {
        public Error {
            Objects.requireNonNull(status, "status");
            HttpStatusClass kind = status.codeClass();
            if (kind != HttpStatusClass.CLIENT_ERROR && kind != HttpStatusClass.SERVER_ERROR) {
                throw new IllegalArgumentException("错误响应必须为 4xx / 5xx: " + status.code());
            }
            requireHeaderValue(status.reasonPhrase(), "reasonPhrase");
        }

        @Override
        public void writeTo(ChannelHandlerContext ctx) {
            sendResponse(
                    ctx,
                    status,
                    "text/plain",
                    (status.code() + " " + status.reasonPhrase()).getBytes(StandardCharsets.UTF_8),
                    Map.of()
            );
        }
    }

    private static void sendResponse(
            ChannelHandlerContext ctx,
            HttpResponseStatus status,
            String contentType,
            byte[] body,
            Map<String, String> headers
    ) {
        ByteBuf content = Unpooled.wrappedBuffer(body);
        FullHttpResponse out = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content);
        out.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        out.headers().set(HttpHeaderNames.CONTENT_LENGTH, Integer.toString(content.readableBytes()));
        out.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            out.headers().add(entry.getKey(), entry.getValue());
        }
        ctx.writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
    }

    private static void requireHeaderName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("响应头名不能为空");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isLetterOrDigit(c) || "!#$%&'*+-.^_`|~".indexOf(c) >= 0) {
                continue;
            }
            throw new IllegalArgumentException("响应头名含非法字符: " + name);
        }
    }

    private static void requireHeaderValue(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        if (HttpWire.CONTROL_CHARS.matchesAnyOf(value)) {
            throw new IllegalArgumentException(name + " 含非法控制字符");
        }
    }
}
