package kairo.vistrel.mixin;

//? if >=26.3 {
/**
 * 26.3+ 占位存根（SDL3 输入路径无需 GLFW 按键状态同步）
 */
public class MixinGlfw {
}
//? } else {
/*import kairo.vistrel.input.GlfwInputAdapter;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// 让绕过回调、直接查询 GLFW.glfwGetKey 的 vanilla 逻辑看到当前会话注入的按键状态：
// 仅对当前绑定窗口的已接管按键返回虚拟状态，其余情况穿透真实 GLFW 状态
@Mixin(value = GLFW.class, remap = false)
public class MixinGlfw {
    @Inject(method = "glfwGetKey", at = @At("HEAD"), cancellable = true)
    private static void onVirtualKey(long window, int key, CallbackInfoReturnable<Integer> cir) {
        Integer state = GlfwInputAdapter.virtualKeyState(window, key);
        if (state != null) {
            cir.setReturnValue(state);
        }
    }
}
*/
//? }
