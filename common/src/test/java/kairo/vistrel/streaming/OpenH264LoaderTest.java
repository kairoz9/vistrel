package kairo.vistrel.streaming;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OpenH264 本地安装器的校验委托、归档解压、原子落盘与库解析
 */
class OpenH264LoaderTest {
    private static final byte[] LIB_BYTES = "fake-openssl-library-binary".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ARCHIVE_BYTES = bzip2(LIB_BYTES);
    @TempDir
    Path tempDir;

    private static OpenH264Loader.PlatformSpec spec() {
        return new OpenH264Loader.PlatformSpec("openh264-test.dll.bz2", "openh264.dll");
    }

    private static OpenH264Loader.LibraryValidator accepting(byte[] expected) {
        return file -> {
            try {
                return Arrays.equals(expected, Files.readAllBytes(file)) ? "" : "库内容与预期不符";
            } catch (IOException e) {
                return "读取候选库失败: " + e.getMessage();
            }
        };
    }

    private static OpenH264Loader.LibraryValidator rejecting(String reason) {
        return file -> reason;
    }

    private static byte[] bzip2(byte[] data) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (var compressor = new BZip2CompressorOutputStream(out)) {
                compressor.write(data);
            }
            return out.toByteArray();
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
    void testInstallArchiveDecompressesToLibrary() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = accepting(LIB_BYTES);
        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec, true, ARCHIVE_BYTES, validator);

        Assertions.assertTrue(result.ok());
        Assertions.assertEquals(OpenH264Loader.InstallStatus.INSTALLED, result.status());
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir), "归档应解压为库文件且不留归档与临时文件");
        Assertions.assertTrue(Arrays.equals(LIB_BYTES, Files.readAllBytes(tempDir.resolve("openh264.dll"))));
        Assertions.assertEquals(
                tempDir.resolve("openh264.dll").toAbsolutePath().toString(),
                OpenH264Loader.resolveLibraryPath(tempDir, spec, validator)
        );
    }

    @Test
    void testFailedLibraryWriteReportsIoErrorWithoutPartialFiles() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        // 目标库路径被目录占住：原子改名必然失败，模拟磁盘/权限错误
        Files.createDirectory(tempDir.resolve("openh264.dll"));

        OpenH264Loader.InstallResult result =
                OpenH264Loader.install(tempDir, spec, true, LIB_BYTES, accepting(LIB_BYTES));

        Assertions.assertEquals(OpenH264Loader.InstallStatus.IO_ERROR, result.status());
        Assertions.assertFalse(result.message().contains(tempDir.toAbsolutePath().toString()), "IO 失败原因不得泄露服务器绝对路径");
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir), "写入失败不得留下临时文件");
    }

    @Test
    void testInstallArchiveReplacesInvalidLibrary() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        Files.write(tempDir.resolve("openh264.dll"), new byte[] {1, 2, 3});

        OpenH264Loader.InstallResult result =
                OpenH264Loader.install(tempDir, spec, true, ARCHIVE_BYTES, accepting(LIB_BYTES));

        Assertions.assertTrue(result.ok());
        Assertions.assertTrue(Arrays.equals(LIB_BYTES, Files.readAllBytes(tempDir.resolve("openh264.dll"))));
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir));
    }

    @Test
    void testInvalidAndEmptyFilesAreRejectedWithoutWrites() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();

        OpenH264Loader.InstallResult invalid = OpenH264Loader.install(
                tempDir,
                spec,
                true,
                "not-an-openh264-file".getBytes(StandardCharsets.UTF_8),
                rejecting("白名单校验失败")
        );
        Assertions.assertEquals(OpenH264Loader.InstallStatus.INVALID_FILE, invalid.status());
        Assertions.assertFalse(invalid.ok());
        Assertions.assertFalse(invalid.message().isEmpty());

        OpenH264Loader.InstallResult empty =
                OpenH264Loader.install(tempDir, spec, true, new byte[0], accepting(LIB_BYTES));
        Assertions.assertEquals(OpenH264Loader.InstallStatus.INVALID_FILE, empty.status());

        Assertions.assertTrue(filesIn(tempDir).isEmpty(), "校验失败不得留下任何文件");
    }

    @Test
    void testCorruptOrRejectedUploadIsRejectedWithoutWrites() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        byte[] corrupt = "BZh9corrupt-bzip2-stream".getBytes(StandardCharsets.UTF_8);
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.INVALID_FILE,
                OpenH264Loader.install(tempDir, spec, true, corrupt, accepting(LIB_BYTES)).status()
        );

        byte[] wrongLib = "another-library".getBytes(StandardCharsets.UTF_8);
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.INVALID_FILE,
                OpenH264Loader.install(tempDir, spec, true, bzip2(wrongLib), accepting(LIB_BYTES)).status()
        );
        Assertions.assertTrue(filesIn(tempDir).isEmpty(), "解压或校验失败不得留下半成品库文件");
    }

    @Test
    void testValidatorReceivesTemporaryFileAndRejectionLeavesNoFiles() throws Exception {
        AtomicReference<Path> seen = new AtomicReference<>();
        OpenH264Loader.LibraryValidator validator = file -> {
            seen.set(file);
            return "白名单校验失败: InvalidHash";
        };

        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec(), true, ARCHIVE_BYTES, validator);

        Assertions.assertEquals(OpenH264Loader.InstallStatus.INVALID_FILE, result.status());
        Assertions.assertTrue(result.message().contains("InvalidHash"), "应透出校验器给出的原因");
        Assertions.assertNotNull(seen.get(), "校验器必须收到候选库文件路径");
        Assertions.assertEquals(tempDir.toAbsolutePath(), seen.get().getParent());
        Assertions.assertTrue(seen.get().getFileName().toString().startsWith(".openh264.dll-"), "校验对象应为同目录临时文件");
        Assertions.assertTrue(filesIn(tempDir).isEmpty(), "校验失败不得留下临时文件");
    }

    @Test
    void testReinstallingSameLibraryIsIdempotent() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = accepting(LIB_BYTES);
        Assertions.assertTrue(OpenH264Loader.install(tempDir, spec, true, LIB_BYTES, validator).ok());
        OpenH264Loader.InstallResult again = OpenH264Loader.install(tempDir, spec, true, LIB_BYTES, validator);
        Assertions.assertTrue(again.ok(), "已就绪的库重复安装应成功且不改写文件");
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir));
    }

    @Test
    void testInstallArchiveWhenSameLibraryAlreadyPresentKeepsLibrary() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = accepting(LIB_BYTES);
        Assertions.assertTrue(OpenH264Loader.install(tempDir, spec, true, LIB_BYTES, validator).ok());
        Assertions.assertTrue(OpenH264Loader.install(tempDir, spec, true, ARCHIVE_BYTES, validator).ok());
        Assertions.assertEquals(List.of("openh264.dll"), filesIn(tempDir), "库已就绪时无需再落归档");
        Assertions.assertEquals(
                tempDir.resolve("openh264.dll").toAbsolutePath().toString(),
                OpenH264Loader.resolveLibraryPath(tempDir, spec, validator)
        );
    }

    @Test
    void testDisabledRejectsInstallAndReportsDisabledStatus() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = accepting(LIB_BYTES);

        OpenH264Loader.InstallResult result = OpenH264Loader.install(tempDir, spec, false, ARCHIVE_BYTES, validator);

        Assertions.assertEquals(OpenH264Loader.InstallStatus.DISABLED, result.status());
        Assertions.assertFalse(result.ok());
        Assertions.assertTrue(filesIn(tempDir).isEmpty(), "禁用时不得落盘");
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.DISABLED,
                OpenH264Loader.status(tempDir, spec, false, validator)
        );
    }

    @Test
    void testUnsupportedPlatformIsRejected() {
        OpenH264Loader.InstallResult result =
                OpenH264Loader.install(tempDir, null, true, ARCHIVE_BYTES, accepting(LIB_BYTES));
        Assertions.assertEquals(OpenH264Loader.InstallStatus.UNSUPPORTED_PLATFORM, result.status());
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.UNSUPPORTED_PLATFORM,
                OpenH264Loader.status(tempDir, null, true, accepting(LIB_BYTES))
        );
    }

    @Test
    void testStatusTracksInstalledNotInstalledAndDisabled() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = accepting(LIB_BYTES);

        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.NOT_INSTALLED,
                OpenH264Loader.status(tempDir, spec, true, validator)
        );

        OpenH264Loader.install(tempDir, spec, true, ARCHIVE_BYTES, validator);
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.INSTALLED,
                OpenH264Loader.status(tempDir, spec, true, validator)
        );
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.DISABLED,
                OpenH264Loader.status(tempDir, spec, false, validator),
                "配置禁用优先于磁盘状态"
        );
    }

    @Test
    void testBz2FileOnDiskIsNotResolvedAsInstalledLibrary() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = accepting(LIB_BYTES);
        Files.write(tempDir.resolve("openh264.dll.bz2"), ARCHIVE_BYTES);

        Assertions.assertNull(OpenH264Loader.resolveLibraryPath(tempDir, spec, validator), "只解析解压后的库文件");
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.NOT_INSTALLED,
                OpenH264Loader.status(tempDir, spec, true, validator)
        );
        Assertions.assertEquals(List.of("openh264.dll.bz2"), filesIn(tempDir), "状态查询不得改动磁盘文件");
    }

    @Test
    void testTamperedLibraryIsIgnored() throws Exception {
        OpenH264Loader.PlatformSpec spec = spec();
        OpenH264Loader.LibraryValidator validator = rejecting("白名单校验失败");
        Files.write(tempDir.resolve("openh264.dll"), "tampered".getBytes(StandardCharsets.UTF_8));

        Assertions.assertNull(OpenH264Loader.resolveLibraryPath(tempDir, spec, validator), "校验不通过的库不得被使用");
        Assertions.assertEquals(
                OpenH264Loader.InstallStatus.NOT_INSTALLED,
                OpenH264Loader.status(tempDir, spec, true, validator)
        );
    }
}
