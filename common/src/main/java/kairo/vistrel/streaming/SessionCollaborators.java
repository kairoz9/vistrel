package kairo.vistrel.streaming;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * 当轮会话协作对象：由服务实例持有，组合根在每次启动前更新当轮档位协调端口与
 * 浏览器文本输入出口，控制面在 {@code start(address, port)} 内读取
 */
public final class SessionCollaborators {
    /**
     * 当轮协作对象快照
     */
    public record Snapshot(ProfileCoordinatorPort profile, Consumer<String> textInput) {
        public Snapshot {
            Objects.requireNonNull(profile, "profile 不能为空");
            Objects.requireNonNull(textInput, "textInput 不能为空");
        }
    }

    private volatile Snapshot current = null;

    /**
     * 发布当轮协作对象：组合根在启动控制面之前调用
     *
     * @param profile   档位协调端口
     * @param textInput 浏览器文本输入出口
     */
    public void bind(ProfileCoordinatorPort profile, Consumer<String> textInput) {
        current = new Snapshot(profile, textInput);
    }

    /**
     * 读取当轮协作对象快照
     *
     * @return 当前绑定
     * @throws IllegalStateException 尚未绑定（或已清理）时抛出
     */
    public Snapshot current() {
        Snapshot binding = current;
        if (binding == null) {
            throw new IllegalStateException("会话协作对象尚未绑定");
        }
        return binding;
    }

    /**
     * 清除绑定：停机时由组合根调用
     */
    public void clear() {
        current = null;
    }
}
