package kairo.vistrel.streaming;

import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.Objects;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.signaling.SignalingServer;

/**
 * 一次性下载票据闸门的 HTTP 路由与会话生命周期绑定
 *
 * <p>路由实体只做 token 消费与响应构造，文件存在性、零拷贝写出与响应头过滤由信令服务承担；
 * 会话生命周期回调把活跃连接身份同步给闸门，使 token 只在当前活跃会话内可消费。
 */
public final class DownloadHttpEndpoint implements SignalingServer.SignalingSessionListener {
    private final DownloadTicketGate gate;

    /**
     * @param gate 一次性下载票据闸门，不得为 {@code null}
     */
    public DownloadHttpEndpoint(DownloadTicketGate gate) {
        this.gate = Objects.requireNonNull(gate, "gate");
    }

    /**
     * 一次性下载 GET 路由：前缀为 {@link DownloadTicketGate#PATH_PREFIX}
     *
     * @return 路由定义
     */
    public HttpRoute route() {
        return HttpRoute.getPrefix(DownloadTicketGate.PATH_PREFIX, request -> {
            String token = request.path().substring(DownloadTicketGate.PATH_PREFIX.length());
            DownloadTicketGate.Entry entry = gate.claim(token, request.activeSession());
            if (entry == null) {
                return new HttpResponse.Error(HttpResponseStatus.NOT_FOUND);
            }
            return new HttpResponse.File(entry.path(), entry.downloadName(), entry.contentType());
        });
    }

    @Override
    public void onSessionActivated(Object owner) {
        gate.activateSession(owner);
    }

    @Override
    public void onSessionClosed(Object owner) {
        gate.closeSession(owner);
    }

    @Override
    public void onSessionsCleared() {
        gate.clear();
    }
}
