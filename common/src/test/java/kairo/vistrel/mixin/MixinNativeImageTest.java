package kairo.vistrel.mixin;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 截图写入过滤与下载名策略测试
 */
public class MixinNativeImageTest {
    @TempDir
    Path tempDir;

    @Test
    void testOnlyRegularFilesDirectlyInScreenshotsDirectoryMatch() throws Exception {
        Path screenshots = Files.createDirectories(tempDir.resolve("screenshots"));
        Path valid = screenshots.resolve("2026-12-16_12.34.56.png");
        Files.write(valid, new byte[] {1});

        Path nested = Files.createDirectories(screenshots.resolve("nested")).resolve("nested.png");
        Files.write(nested, new byte[] {1});
        Path save = Files.createDirectories(tempDir.resolve("saves")).resolve("world.png");
        Files.write(save, new byte[] {1});
        Path prefixTrick = Files.createDirectories(tempDir.resolve("screenshots-evil")).resolve("evil.png");
        Files.write(prefixTrick, new byte[] {1});

        Assertions.assertTrue(MixinNativeImage.isScreenshotInDirectory(screenshots, valid), "直接位于 screenshots 的常规文件应匹配");
        Assertions.assertFalse(MixinNativeImage.isScreenshotInDirectory(screenshots, nested), "子目录文件不得匹配");
        Assertions.assertFalse(MixinNativeImage.isScreenshotInDirectory(screenshots, save), "其它目录文件不得匹配");
        Assertions.assertFalse(MixinNativeImage.isScreenshotInDirectory(screenshots, prefixTrick), "前缀相似目录不得匹配");
        Assertions.assertFalse(
                MixinNativeImage.isScreenshotInDirectory(screenshots, screenshots.resolve("missing.png")),
                "不存在的文件不得匹配"
        );
        Assertions.assertFalse(MixinNativeImage.isScreenshotInDirectory(screenshots, null));
        Assertions.assertFalse(MixinNativeImage.isScreenshotInDirectory(null, valid));
    }

    @Test
    void testDownloadNamePrefixAndSanitize() {
        Assertions.assertEquals(
                "vistrel-2026-12-16_12.34.56.png",
                MixinNativeImage.screenshotDownloadName(Path.of("2026-12-16_12.34.56.png"))
        );
        Assertions.assertEquals(
                "vistrel-badX-Injected: 1.png",
                MixinNativeImage.screenshotDownloadName(Path.of("bad\"\r\nX-Injected: 1.png"))
        );
        Assertions.assertEquals("vistrel-screenshot.png", MixinNativeImage.screenshotDownloadName(Path.of("\r\n")));
    }
}
