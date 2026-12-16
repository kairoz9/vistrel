package kairo.vistrel.streaming;

import java.util.function.Consumer;

/**
 * 控制面会话服务工厂：组合根每次启动调用一次，以当次启动的端口装配独立服务实例。
 */
@FunctionalInterface
public interface SessionServerFactory {
    /**
     * 创建控制面会话服务实例
     *
     * @param profile   档位协调端口，不为 {@code null}
     * @param textInput 浏览器文本输入出口，不为 {@code null}
     * @return 新的服务实例，不为 {@code null}
     */
    SessionServer create(ProfileCoordinatorPort profile, Consumer<String> textInput);
}
