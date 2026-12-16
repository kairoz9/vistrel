package kairo.vistrel.streaming;

import java.nio.file.Path;

/**
 * 一次性下载票据闸门端口：信令层按会话生命周期清理条目并消费 token
 *
 * <p>只暴露消费与清理，不暴露签发；与 {@link DownloadTicketIssuer} 共享同一实现实例。
 */
public interface DownloadTicketGate {
    /**
     * 下载 HTTP 路由前缀
     */
    String PATH_PREFIX = "/api/download/";

    /**
     * 已注册下载条目；owner 为不透明会话身份（生产为活跃 Channel）
     */
    record Entry(Object owner, Path path, String downloadName, String contentType) {}

    /**
     * 激活当前会话 owner：释放旧 owner 的未使用条目
     *
     * @param owner 当前活跃会话身份
     */
    void activateSession(Object owner);

    /**
     * 结束指定会话 owner：释放其全部未使用条目
     *
     * @param owner 关闭的会话身份
     */
    void closeSession(Object owner);

    /**
     * 释放全部条目并回到无会话状态
     */
    void clear();

    /**
     * 原子消费 token：owner 必须等于当前活跃会话身份
     *
     * @param token       下载 token
     * @param activeOwner 当前活跃会话身份，可为 {@code null}
     * @return 有效条目；格式非法、不存在或 owner 不匹配时为 {@code null}
     */
    Entry claim(String token, Object activeOwner);
}
