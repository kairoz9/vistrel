package kairo.vistrel.streaming.natives;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OpenH264 本地安装器的白名单校验、原子落盘与解析优先级
 */
class OpenH264LoaderTest {
    private static final byte[] ARCHIVE_BYTES = "BZh-fake-official-archive".getBytes(StandardCharsets.UTF_8);
    private static final byte[] LIB_BYTES = "fake-openssl-library-binary".getBytes(StandardCharsets.UTF_8);
    @TempDir
    Path tempDir;

    private static OpenH264Loader.PlatformSpec spec() {
        return new OpenH264Loader.PlatformSpec(
                "windows",
                "openh264-test.dll.bz2",
                sha(ARCHIVE_BYTES),
                "openh264.dll",
                sha(LIB_BYTES)
        );
    }

    private static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> filesIn(Path dir) throws Exception {
        try (var stream = Files.list(dir)) {
            return stream
                .map(p -> p.getFileName().toString())
                .sorted()
                .toList();
        }
    }

    @Test
    void testInstallArchiveStoresAsBz2AndResolvesToIt() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec, ARCHIVE_BYTES);

        Assertions.assertTrue(result.ok());
        Assertions.assertEquals(OpenH264Loader.InstallStatus.INSTALLED, result.status());
        Assertions.assertEquals(List.of("openh264.dll.bz2"), filesIn(tempDir), "归档应落为 <libName>.bz2 且不留临时文件");
        Assertions.assertTrue(java.util.Arrays.equals(
                ARCHIVE_BYTES,
                Files.readAllBytes(tempDir.resolve("openh264.dll.bz2"))
        ));
        Assertions.assertEquals(
                tempDir.resolve("openh264.dll.bz2").toAbsolutePath().toString(),
                OpenH264Loader.resolveLibraryPath(tempDir, spec),
                "只有归档时解析结果应交给 Rust 解压"
        );
    }

    @Test
    void testInstallFinalLibraryRemovesStaleArchive() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Files.write(tempDir.resolve("openh264.dll.bz2"), ARCHIVE_BYTES);

        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec, LIB_BYTES);

        Assertions.assertTrue(result.ok());
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir), "装库文件后应删掉旧归档");
        Assertions.assertEquals(
                tempDir.resolve("openh264.dll").toAbsolutePath().toString(),
                OpenH264Loader.resolveLibraryPath(tempDir, spec)
        );
    }

    @Test
    void testFailedLibraryWriteKeepsStaleArchive() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Files.write(tempDir.resolve("openh264.dll.bz2"), ARCHIVE_BYTES);
        // 目标库路径被目录占住：原子改名必然失败，模拟磁盘/权限错误
        Files.createDirectory(tempDir.resolve("openh264.dll"));

        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec, LIB_BYTES);

        Assertions.assertEquals(OpenH264Loader.InstallStatus.IO_ERROR, result.status());
        Assertions.assertTrue(Files.exists(tempDir.resolve("openh264.dll.bz2")), "写入失败不得销毁原有可用归档");
    }

    @Test
    void testInstallArchiveRemovesStaleInvalidLibrary() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Files.write(tempDir.resolve("openh264.dll"), new byte[] {1, 2, 3});

        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec, ARCHIVE_BYTES);

        Assertions.assertTrue(result.ok());
        Assertions.assertFalse(Files.exists(tempDir.resolve("openh264.dll")), "旧库必须先移除，避免下次启动优先加载旧文件");
        Assertions.assertEquals(List.of("openh264.dll.bz2"), filesIn(tempDir));
    }

    @Test
    void testInvalidAndEmptyFilesAreRejectedWithoutWrites() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();

        OpenH264Loader.InstallResult invalid =
                OpenH264Loader.install(tempDir, spec, "not-an-openh264-file".getBytes(StandardCharsets.UTF_8));
        Assertions.assertEquals(OpenH264Loader.InstallStatus.INVALID_FILE, invalid.status());
        Assertions.assertFalse(invalid.ok());
        Assertions.assertFalse(invalid.message().isEmpty());

        OpenH264Loader.InstallResult empty = OpenH264Loader.install(tempDir, spec, new byte[0]);
        Assertions.assertEquals(OpenH264Loader.InstallStatus.INVALID_FILE, empty.status());

        Assertions.assertTrue(filesIn(tempDir).isEmpty(), "校验失败不得留下任何文件");
    }

    @Test
    void testReinstallingSameLibraryIsIdempotent() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Assertions.assertTrue(OpenH264Loader.install(tempDir, spec, LIB_BYTES).ok());
        OpenH264Loader.InstallResult again = OpenH264Loader.install(tempDir, spec, LIB_BYTES);
        Assertions.assertTrue(again.ok(), "已就绪的同版本库重复安装应成功且不改写文件");
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir));
    }

    @Test
    void testInstallArchiveWhenSameLibraryAlreadyPresentKeepsLibrary() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Assertions.assertTrue(OpenH264Loader.install(tempDir, spec, LIB_BYTES).ok());
        Assertions.assertTrue(OpenH264Loader.install(tempDir, spec, ARCHIVE_BYTES).ok());
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir), "库已就绪时无需再落归档");
        Assertions.assertEquals(
                tempDir.resolve("openh264.dll").toAbsolutePath().toString(),
                OpenH264Loader.resolveLibraryPath(tempDir, spec)
        );
    }

    @Test
    void testUnsupportedPlatformIsRejected() {
        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, null, ARCHIVE_BYTES);
        Assertions.assertEquals(OpenH264Loader.InstallStatus.UNSUPPORTED_PLATFORM, result.status());

        OpenH264Loader.Status status = OpenH264Loader.status(tempDir, null, true, false);
        Assertions.assertEquals("unsupported", status.platform());
        Assertions.assertFalse(status.installed());
        Assertions.assertTrue(status.archiveName().isEmpty());
    }

    @Test
    void testStatusTracksInstalledAndLoadedIndependently() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();

        OpenH264Loader.Status missing = OpenH264Loader.status(tempDir, spec, true, false);
        Assertions.assertFalse(missing.installed());
        Assertions.assertFalse(missing.loaded());
        Assertions.assertEquals("windows", missing.platform(), "平台名来自 spec 本身，而不是常量身份");
        Assertions.assertEquals(spec.archiveName(), missing.archiveName());
        Assertions.assertEquals(spec.archiveUrl(), missing.downloadUrl());

        OpenH264Loader.install(tempDir, spec, ARCHIVE_BYTES);
        OpenH264Loader.Status installed = OpenH264Loader.status(tempDir, spec, false, false);
        Assertions.assertTrue(installed.installed());
        Assertions.assertFalse(installed.loaded(), "未重启时 loaded 仍为 false");
        Assertions.assertFalse(installed.enabled(), "配置开关原样透出");

        OpenH264Loader.Status ready = OpenH264Loader.status(tempDir, spec, true, true);
        Assertions.assertTrue(ready.installed());
        Assertions.assertTrue(ready.loaded());
    }

    @Test
    void testResolvePrefersValidFinalLibraryOverArchive() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Files.write(tempDir.resolve("openh264.dll"), LIB_BYTES);
        Files.write(tempDir.resolve("openh264.dll.bz2"), ARCHIVE_BYTES);

        Assertions.assertEquals(
                tempDir.resolve("openh264.dll").toAbsolutePath().toString(),
                OpenH264Loader.resolveLibraryPath(tempDir, spec)
        );
    }

    @Test
    void testTamperedLibraryIsIgnored() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Files.write(tempDir.resolve("openh264.dll"), "tampered".getBytes(StandardCharsets.UTF_8));

        Assertions.assertNull(OpenH264Loader.resolveLibraryPath(tempDir, spec), "哈希不符的库不得被使用");
        Assertions.assertFalse(OpenH264Loader.status(tempDir, spec, true, false).installed());
    }

    /**
     * Native 启动回执：codec 令牌大小写不敏感，缺失或畸形输入按未加载处理
     */
    @Test
    void testLoadedCodecReceiptParsing() {
        Assertions.assertTrue(OpenH264Loader.containsCodec("[\"H264\"]", "h264"));
        Assertions.assertTrue(OpenH264Loader.containsCodec("[\"av1\",\"h264\"]", "h264"));
        Assertions.assertFalse(OpenH264Loader.containsCodec("[\"av1\"]", "h264"));
        Assertions.assertFalse(OpenH264Loader.containsCodec("[]", "h264"));
        Assertions.assertFalse(OpenH264Loader.containsCodec("", "h264"));
        Assertions.assertFalse(OpenH264Loader.containsCodec(null, "h264"));
        Assertions.assertFalse(OpenH264Loader.containsCodec("not json", "h264"), "畸形回执不得当成已加载");
        Assertions.assertFalse(OpenH264Loader.containsCodec("{\"loaded\":[\"h264\"]}", "h264"), "只接受数组回执");
    }
}
