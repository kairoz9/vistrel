package kairo.vistrel.streaming;

import java.nio.file.Path;

/**
 * 一次性下载票据签发端口：业务层为当前活跃会话签发同源下载链接
 *
 * <p>实现负责 token 生成、会话归属与一次性消费；文件过滤、下载名与 Content-Type 留在调用方。
 * 无活跃会话或文件不可用时返回 {@code null}。
 */
public interface DownloadTicketIssuer {
    /**
     * 一次性下载票据：token 与同源相对 URL
     */
    record Ticket(String token, String url) {}

    /**
     * 为当前活跃会话签发一次性下载链接
     *
     * @param file         已落盘文件
     * @param downloadName 附件下载文件名
     * @param contentType  响应 Content-Type
     * @return 下载票据；无活跃会话或文件不可用时为 {@code null}
     * @throws IllegalArgumentException Content-Type 为空或含控制字符时抛出
     */
    Ticket issue(Path file, String downloadName, String contentType);
}
