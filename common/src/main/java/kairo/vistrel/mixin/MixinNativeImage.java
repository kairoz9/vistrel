package kairo.vistrel.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import java.nio.file.Files;
import java.nio.file.Path;
import kairo.vistrel.VistrelClientHooks;
import kairo.vistrel.VistrelService;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 旁听原版截图写入：{@code writeToFile(File)} 委托至 Path 重载，仅在成功返回后回调
 */
@Mixin(NativeImage.class)
public abstract class MixinNativeImage {
    @Inject(method = "writeToFile(Ljava/nio/file/Path;)V", at = @At("RETURN"))
    private void vistrel$onScreenshotWritten(Path path, CallbackInfo ci) {
        if (!VistrelService.isStreaming()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameDirectory == null) {
            return;
        }
        Path normalized = path.toAbsolutePath().normalize();
        Path screenshotsDir = minecraft.gameDirectory.toPath().toAbsolutePath().normalize().resolve("screenshots");
        if (!isScreenshotInDirectory(screenshotsDir, normalized)) {
            return;
        }
        VistrelClientHooks.onScreenshotWritten(normalized, screenshotDownloadName(normalized));
    }

    /**
     * 候选文件是否直接位于 screenshots 目录且为常规文件
     *
     * @param screenshotsDir screenshots 目录
     * @param candidate      候选文件
     * @return 匹配时为 {@code true}
     */
    private static boolean isScreenshotInDirectory(Path screenshotsDir, Path candidate) {
        if (screenshotsDir == null || candidate == null) {
            return false;
        }
        Path dir = screenshotsDir.toAbsolutePath().normalize();
        Path file = candidate.toAbsolutePath().normalize();
        Path parent = file.getParent();
        return parent != null && parent.equals(dir) && Files.isRegularFile(file);
    }

    /**
     * 截图下载名：{@code vistrel-} + 过滤控制字符与引号/反斜杠后的原文件名
     *
     * @param screenshotFile 截图文件路径
     * @return 安全下载文件名
     */
    private static String screenshotDownloadName(Path screenshotFile) {
        Path fileName = screenshotFile.getFileName();
        String raw = fileName == null ? "" : fileName.toString();
        StringBuilder clean = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '"' || c == '\\') {
                continue;
            }
            clean.append(c);
        }
        if (clean.length() == 0) {
            clean.append("screenshot.png");
        }
        return "vistrel-" + clean;
    }
}
