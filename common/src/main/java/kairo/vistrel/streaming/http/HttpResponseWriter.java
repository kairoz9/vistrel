package kairo.vistrel.streaming.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultFileRegion;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import kairo.vistrel.Constants;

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
        } else {
            Constants.LOG.error("HTTP 路由返回未知响应形态: {}", response.getClass().getName());
            sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR);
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
        out.headers().set("Content-Type", contentType);
        out.headers().set("Content-Length", Integer.toString(content.readableBytes()));
        out.headers().set("Connection", "close");
        ctx.writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * 文件附件：打开文件并零拷贝流式返回；文件不可读统一 404
     */
    private static void sendFile(ChannelHandlerContext ctx, HttpResponse.File response) {
        Path file = response.file();
        if (!Files.isRegularFile(file)) {
            sendError(ctx, HttpResponseStatus.NOT_FOUND);
            return;
        }
        FileChannel fileChannel;
        try {
            fileChannel = FileChannel.open(file, StandardOpenOption.READ);
        } catch (IOException e) {
            sendError(ctx, HttpResponseStatus.NOT_FOUND);
            return;
        }
        long size;
        try {
            size = fileChannel.size();
        } catch (IOException e) {
            closeQuietly(fileChannel);
            sendError(ctx, HttpResponseStatus.NOT_FOUND);
            return;
        }

        io.netty.handler.codec.http.HttpResponse out =
                new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        out.headers().set("Content-Type", response.contentType());
        out.headers().set("Content-Length", Long.toString(size));
        out.headers().set("Content-Disposition", HttpWire.attachmentDisposition(response.downloadName()));
        out.headers().set("Cache-Control", "no-store");
        out.headers().set("X-Content-Type-Options", "nosniff");
        out.headers().set("Connection", "close");
        DefaultFileRegion region = new DefaultFileRegion(fileChannel, 0, size);
        try {
            ctx.write(out);
            ctx.writeAndFlush(region).addListener(future -> {
                closeQuietly(fileChannel);
                ctx.close();
            });
        } catch (Throwable t) {
            closeQuietly(fileChannel);
            ctx.close();
        }
    }

    private static void closeQuietly(FileChannel fileChannel) {
        try {
            fileChannel.close();
        } catch (IOException ignored) {
            // 连接收尾：关闭失败不影响释放
        }
    }
}
