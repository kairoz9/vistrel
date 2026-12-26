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

// 让直接查询 glfwGetKey 的路径看到远程注入状态，未接管时穿透真实值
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
