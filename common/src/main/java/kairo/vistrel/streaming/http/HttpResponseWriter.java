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
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * HTTP 响应写出：把受限 {@link HttpResponse} 形态与 {@link HttpResponseStatus} 序列化到 Netty 连接
 */
public final class HttpResponseWriter {
    private HttpResponseWriter() {
    }

    /**
     * 写出路由响应并按类型收尾连接：字节响应/错误响应写完关闭，文件响应零拷贝流式传输后关闭
     *
     * @param ctx      连接上下文
     * @param response 路由处理器返回的非空响应
     */
    public static void send(ChannelHandlerContext ctx, HttpResponse response) {
        if (response instanceof HttpResponse.Bytes bytes) {
            sendResponse(ctx, bytes.status(), bytes.contentType(), bytes.body());
        } else if (response instanceof HttpResponse.Error error) {
            sendError(ctx, error.status());
        } else if (response instanceof HttpResponse.File file) {
            sendFile(ctx, file);
        }
    }

    /**
     * 写出纯文本错误应答：body 由状态码与原因短语自动拼装
     *
     * @param ctx    连接上下文
     * @param status 错误状态
     */
    public static void sendError(ChannelHandlerContext ctx, HttpResponseStatus status) {
        sendResponse(
                ctx,
                status,
                "text/plain; charset=utf-8",
                (status.code() + " " + status.reasonPhrase()).getBytes(StandardCharsets.UTF_8)
        );
    }

    private static void sendResponse(
            ChannelHandlerContext ctx,
            HttpResponseStatus status,
            String contentType,
            byte[] body
    ) {
        ByteBuf content = Unpooled.wrappedBuffer(body);
        FullHttpResponse out = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content);
        out.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        out.headers().set(HttpHeaderNames.CONTENT_LENGTH, Integer.toString(content.readableBytes()));
        out.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        ctx.writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * 文件附件：以 {@link DefaultFileRegion} 零拷贝流式返回；文件不可读统一 404，
     * 传输完成后由 Netty 释放 region 并关闭底层文件通道
     */
    private static void sendFile(ChannelHandlerContext ctx, HttpResponse.File response) {
        Path file = response.file();
        if (!Files.isRegularFile(file)) {
            sendError(ctx, HttpResponseStatus.NOT_FOUND);
            return;
        }
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            sendError(ctx, HttpResponseStatus.NOT_FOUND);
            return;
        }
        DefaultFileRegion region = new DefaultFileRegion(file.toFile(), 0, size);
        io.netty.handler.codec.http.HttpResponse out =
                new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        out.headers().set(HttpHeaderNames.CONTENT_TYPE, response.contentType());
        out.headers().set(HttpHeaderNames.CONTENT_LENGTH, Long.toString(size));
        out.headers().set(HttpHeaderNames.CONTENT_DISPOSITION, HttpWire.attachmentDisposition(response.downloadName()));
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
