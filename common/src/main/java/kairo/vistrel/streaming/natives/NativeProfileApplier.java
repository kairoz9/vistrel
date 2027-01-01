package kairo.vistrel.streaming.natives;

import kairo.vistrel.Constants;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.ProfileCoordinator;

/**
 * 生产档位 ask 出口：向 Native 编码器下发阻塞式档位请求，回传生效档位 JSON
 */
public final class NativeProfileApplier implements ProfileCoordinator.Applier {
    @Override
    public String apply(int width, int height, int fps, double bpp) {
        // JNI 声明为 float：原生侧按 f32 派生码率，边界上收窄一次
        NativeResult result = NativeResult.parse(NativeBridge.applyProfile(width, height, fps, (float) bpp));
        if (!result.ok()) {
            Constants.LOG.debug("档位请求未生效 ({}): {}", result.status(), result.message());
            return "";
        }
        return result.data() != null ? result.data().toString() : "";
    }
}
