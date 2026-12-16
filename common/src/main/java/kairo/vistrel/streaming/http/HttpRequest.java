package kairo.vistrel.streaming.http;

/**
 * HTTP 路由请求视图
 *
 * @param path          去掉查询串后的请求路径
 * @param activeSession 当次请求命中的活跃信令会话不透明身份；无活跃会话或会话已不活跃时为 {@code null}。
 *                      仅供功能端口做会话归属比对，不得持有或跨请求缓存
 */
public record HttpRequest(String path, Object activeSession) {}
