package kairo.vistrel.streaming;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * 控制面会话服务的构造期端口集合
 *
 * <p>由组合根在每次启动时装配一次，服务实现以 final 字段持有，生命周期内不再变更。
 *
 * @param profile   档位协调端口，不可为 {@code null}
 * @param textInput 浏览器文本输入出口；{@code null} 视为无接收方（静默丢弃）
 */
public record SessionPorts(ProfileCoordinatorPort profile, Consumer<String> textInput) {
    public SessionPorts {
        Objects.requireNonNull(profile, "profile 不能为空");
        textInput = textInput != null ? textInput : text -> {};
    }
}
