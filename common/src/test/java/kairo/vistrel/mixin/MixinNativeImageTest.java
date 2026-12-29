package kairo.vistrel.mixin;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 截图写入过滤与下载名策略测试
 */
public class MixinNativeImageTest {
    private static Method isScreenshotInDirectoryMethod;
    private static Method screenshotDownloadNameMethod;
    @TempDir
    Path tempDir;

    @BeforeAll
    static void reflectPrivateHelpers() throws Exception {
        isScreenshotInDirectoryMethod = MixinNativeImage.class
            .getDeclaredMethod("isScreenshotInDirectory", Path.class, Path.class);
        isScreenshotInDirectoryMethod.setAccessible(true);
        screenshotDownloadNameMethod = MixinNativeImage.class.getDeclaredMethod("screenshotDownloadName", Path.class);
        screenshotDownloadNameMethod.setAccessible(true);
    }

    private static boolean isScreenshotInDirectory(Path screenshotsDir, Path candidate) throws Exception {
        return (boolean) isScreenshotInDirectoryMethod.invoke(null, screenshotsDir, candidate);
    }

    private static String screenshotDownloadName(Path screenshotFile) throws Exception {
        return (String) screenshotDownloadNameMethod.invoke(null, screenshotFile);
    }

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

        Assertions.assertTrue(isScreenshotInDirectory(screenshots, valid), "直接位于 screenshots 的常规文件应匹配");
        Assertions.assertFalse(isScreenshotInDirectory(screenshots, nested), "子目录文件不得匹配");
        Assertions.assertFalse(isScreenshotInDirectory(screenshots, save), "其它目录文件不得匹配");
        Assertions.assertFalse(isScreenshotInDirectory(screenshots, prefixTrick), "前缀相似目录不得匹配");
        Assertions.assertFalse(isScreenshotInDirectory(screenshots, screenshots.resolve("missing.png")), "不存在的文件不得匹配");
        Assertions.assertFalse(isScreenshotInDirectory(screenshots, null));
        Assertions.assertFalse(isScreenshotInDirectory(null, valid));
    }

    @Test
    void testDownloadNamePrefixAndSanitize() throws Exception {
        Assertions.assertEquals(
                "vistrel-2026-12-16_12.34.56.png",
                screenshotDownloadName(Path.of("2026-12-16_12.34.56.png"))
        );
        Assertions.assertEquals(
                "vistrel-badX-Injected: 1.png",
                screenshotDownloadName(Path.of("bad\"\r\nX-Injected: 1.png"))
        );
        Assertions.assertEquals("vistrel-screenshot.png", screenshotDownloadName(Path.of("\r\n")));
    }
}
