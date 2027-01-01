package kairo.vistrel.streaming;

/**
 * 档位协调端口：信令面所需的档位规划、协商落账、偏好同步、会话关闭复位与状态读取契约。
 *
 * <p>由 {@link ProfileCoordinator} 提供；会话状态由其单点发布，调用方在动作点经
 * {@link #current()} 或规划/落账结果读取。唤醒监听器注册属装配期接线，不经本端口。
 */
public interface ProfileCoordinatorPort {
    /**
     * 当前会话状态
     *
     * @return 不可变会话状态；无活跃会话时为 {@code null}
     */
    SessionServer.SessionState current();

    /**
     * 用当前内容快照与内部已落账视口规划目标档位
     *
     * @param bpp 请求画质档位 (BPP)
     * @return 档位请求，只作为 ask 目标下发，并非最终生效档位
     */
    SessionServer.Tier plan(double bpp);

    /**
     * offer 协商成功的 Answer 落账
     *
     * @param answerJson   协商应答 JSON
     * @param requestedBpp 请求的画质档位，用于种入去重锚
     * @return 落账的实际档位；不可解析或字段缺失时为 {@code null}
     */
    SessionServer.Tier noteOfferAnswer(String answerJson, double requestedBpp);

    /**
     * 客户端串流偏好更新（settings 消息同步）
     *
     * @param viewportWidth  视口物理像素宽度；{@code null} 表示本字段无变化
     * @param viewportHeight 视口物理像素高度；{@code null} 表示本字段无变化
     * @param bpp            请求画质档位；{@code null} 表示本字段无变化
     */
    void onClientSettings(Integer viewportWidth, Integer viewportHeight, Double bpp);

    /**
     * 会话关闭复位：清空会话状态与待办，使迟到内容按无活跃会话处理
     */
    void onSessionClosed();
}
