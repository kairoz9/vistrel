package kairo.vistrel.streaming.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultFileRegion;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import kairo.vistrel.Constants;

/**
 * HTTP 响应写出：把受限 {@link HttpResponse} 形态与 {@link HttpError} 序列化到 Netty 连接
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
            sendResponse(ctx, bytes.status(), bytes.phrase(), bytes.contentType(), bytes.body());
        } else if (response instanceof HttpResponse.Error error) {
            sendError(ctx, HttpError.of(error.status()));
        } else if (response instanceof HttpResponse.File file) {
            sendFile(ctx, file);
        } else {
            Constants.LOG.error("HTTP 路由返回未知响应形态: {}", response.getClass().getName());
            sendError(ctx, HttpError.INTERNAL_ERROR);
        }
    }

    /**
     * 写出纯文本错误应答：body 由状态码与原因短语自动拼装
     *
     * @param ctx   连接上下文
     * @param error 错误应答常量
     */
    public static void sendError(ChannelHandlerContext ctx, HttpError error) {
        sendResponse(
                ctx,
                error.code(),
                error.phrase(),
                "text/plain; charset=utf-8",
                (error.code() + " " + error.phrase()).getBytes(StandardCharsets.UTF_8)
        );
    }

    private static void sendResponse(
            ChannelHandlerContext ctx,
            int code,
            String phrase,
            String contentType,
            byte[] body
    ) {
        String headers = HttpWire.statusLine(code, phrase)
                + HttpWire.header("Content-Type", contentType)
                + HttpWire.header("Content-Length", Integer.toString(body.length))
                + HttpWire.header("Connection", "close")
                // 空行终结头部区
        + "\r\n";
        ByteBuf out = Unpooled.buffer(headers.length() + body.length);
        out.writeBytes(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(body);
        ctx.writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * 文件附件：打开文件并零拷贝流式返回；文件不可读统一 404
     */
    private static void sendFile(ChannelHandlerContext ctx, HttpResponse.File response) {
        Path file = response.file();
        if (!Files.isRegularFile(file)) {
            sendError(ctx, HttpError.NOT_FOUND);
            return;
        }
        FileChannel fileChannel;
        try {
            fileChannel = FileChannel.open(file, StandardOpenOption.READ);
        } catch (IOException e) {
            sendError(ctx, HttpError.NOT_FOUND);
            return;
        }
        long size;
        try {
            size = fileChannel.size();
        } catch (IOException e) {
            closeQuietly(fileChannel);
            sendError(ctx, HttpError.NOT_FOUND);
            return;
        }

        String headers = HttpWire.statusLine(200, "OK")
                + HttpWire.header("Content-Type", response.contentType())
                + HttpWire.header("Content-Length", Long.toString(size))
                + HttpWire.header("Content-Disposition", HttpWire.attachmentDisposition(response.downloadName()))
                + HttpWire.header("Cache-Control", "no-store")
                + HttpWire.header("X-Content-Type-Options", "nosniff")
                + HttpWire.header("Connection", "close")
                // 空行终结头部区
        + "\r\n";
        ByteBuf headerBuf = Unpooled.wrappedBuffer(headers.getBytes(StandardCharsets.ISO_8859_1));
        DefaultFileRegion region = new DefaultFileRegion(fileChannel, 0, size);
        try {
            ctx.write(headerBuf);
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
