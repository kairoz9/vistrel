package kairo.vistrel.streaming.natives;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import kairo.vistrel.Constants;
import kairo.vistrel.config.VistrelConfig;
import kairo.vistrel.platform.Services;

/**
 * Cisco OpenH264 运行期库定位与本地安装器
 *
 * <p>
 * 模组不在运行期下载任何二进制：OpenH264 由远程玩家按设置面板引导，从 Cisco 官方源下载后经本地
 * HTTP 接口上传导入，落盘到加载器配置目录下的 {@code vistrel/natives/}。本类只做三件事：
 * 启动引擎前定位已安装的库（解压后的库文件或官方 {@code .bz2} 归档）、查询安装状态、
 * 校验上传字节的 SHA-256 白名单后原子落盘。
 *
 * <p>
 * 白名单为 Cisco OpenH264 2.6.0 官方两平台归档与解压后二进制的 SHA-256；校验不通过一律拒绝，
 * 不做任何「可能兼容」的回退。归档的落盘名为 {@code <libName>.bz2}，由 Rust 侧
 * {@code software::init_from_dir} 在引擎启动时解压并按其内嵌白名单二次校验。
 */
public final class OpenH264Loader {
    /**
     * Cisco 二进制许可条款与属性声明地址
     */
    public static final String LICENSE_URL = "https://www.openh264.org/BINARY_LICENSE.txt";
    /**
     * Cisco 官方二进制归档目录
     */
    public static final String CISCO_BASE_URL = "https://ciscobinary.openh264.org/";

    /**
     * 单个平台的 OpenH264 官方文件规格
     *
     * @param platform      平台名（{@code windows} / {@code linux}），与网页端词汇一致
     * @param archiveName   官方归档远程文件名
     * @param archiveSha256 归档 SHA-256（小写十六进制）
     * @param libName       解压后库文件名
     * @param libSha256     解压后库 SHA-256（与 openh264-sys2 白名单同值）
     */
    public record PlatformSpec(
            String platform,
            String archiveName,
            String archiveSha256,
            String libName,
            String libSha256
    ) {
        /**
         * 官方归档下载地址
         *
         * @return 完整 HTTPS URL
         */
        public String archiveUrl() {
            return CISCO_BASE_URL + archiveName;
        }
    }

    static final PlatformSpec WINDOWS = new PlatformSpec(
            "windows",
            "openh264-2.6.0-win64.dll.bz2",
            "dab5f2a872777f9a58b69bfa9fbcf20d9f82f2d6ec91383fd70bff49bd34ac9f",
            "openh264.dll",
            "2076cb5675ec6c1a4c70e7a2a322552f547b6eeed649d6dfcd9e02a543b24691"
    );
    static final PlatformSpec LINUX = new PlatformSpec(
            "linux",
            "libopenh264-2.6.0-linux64.8.so.bz2",
            "27ab53323c110b76214c1c72222f459d17febbcd1e252136cadc292b0308d75b",
            "libopenh264.so",
            "2f0cde7c6a6abcf5cae76942894ea42897fa677bce4ed6c91a24dd1b041d5f04"
    );

    /**
     * 安装结果分类
     */
    public enum InstallStatus {
        /**
         * 白名单校验通过并已原子落盘
         */
        INSTALLED,
        /**
         * 文件为空，或既不是当前平台的官方归档，也不是当前平台的解压后库
         */
        INVALID_FILE,
        /**
         * 当前平台不支持软件编码（仅支持 Windows x64 / Linux x86_64）
         */
        UNSUPPORTED_PLATFORM,
        /**
         * 目录不可写或落盘失败
         */
        IO_ERROR
    }

    /**
     * 安装结果
     *
     * @param status  结果分类
     * @param message 面向远程玩家的中文说明
     */
    public record InstallResult(InstallStatus status, String message) {
        /**
         * 是否安装成功
         *
         * @return 状态为 {@link InstallStatus#INSTALLED} 时为 {@code true}
         */
        public boolean ok() {
            return status == InstallStatus.INSTALLED;
        }
    }

    /**
     * 软件编码库当前状态（供网页设置面板展示）
     *
     * @param installed   磁盘上存在校验通过的库文件或官方归档
     * @param loaded      本次引擎启动时已成功注入库路径
     * @param enabled     配置项 {@code softwareEncoder} 当前值
     * @param platform    当前平台（{@code windows} / {@code linux} / {@code unsupported}）
     * @param archiveName 当前平台官方归档文件名；不支持平台时为空串
     * @param downloadUrl 当前平台官方归档下载地址；不支持平台时为空串
     */
    public record Status(
            boolean installed,
            boolean loaded,
            boolean enabled,
            String platform,
            String archiveName,
            String downloadUrl
    ) {}

    /**
     * 本次引擎启动时已成功注入的软编库：{@link #confirmLoaded(String)} 按 Native 启动回执刷新
     */
    private static volatile boolean loadedAtStart = false;
    /**
     * 面板展示的 OpenH264 codec 令牌；与 Native 启动回执同词汇，比较时忽略大小写
     */
    private static final String OPENH264_CODEC_TOKEN = "h264";

    private OpenH264Loader() {
    }

    /**
     * 软件编码外部库目录：远程玩家导入的文件与 Native 启动时查找的文件都在这里
     *
     * @return {@code <configDir>/vistrel/natives} 的绝对路径
     */
    public static String nativesDirectory() {
        return cacheDir().toAbsolutePath().toString();
    }

    /**
     * 引擎启动回执：按 Native 报告的已加载 codec 清单刷新本次启动的加载状态
     *
     * @param loadedCodecsJson {@code startEngine} 返回的 JSON 数组；null、空串或解析失败一律按未加载处理
     */
    public static void confirmLoaded(String loadedCodecsJson) {
        loadedAtStart = containsCodec(loadedCodecsJson, OPENH264_CODEC_TOKEN);
    }

    /**
     * JSON 字符串数组里是否含指定 codec 令牌（忽略大小写）
     *
     * @param loadedCodecsJson JSON 数组文本
     * @param token            codec 令牌
     * @return 命中时为 true；输入缺失或不是合法的字符串数组时为 false
     */
    static boolean containsCodec(String loadedCodecsJson, String token) {
        if (loadedCodecsJson == null || loadedCodecsJson.isBlank()) {
            return false;
        }
        try {
            JsonArray array = JsonParser.parseString(loadedCodecsJson).getAsJsonArray();
            for (JsonElement element : array) {
                if (element.isJsonPrimitive() && token.equalsIgnoreCase(element.getAsString())) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /**
     * 当前状态查询：会校验磁盘文件哈希，供设置面板打开时刷新
     *
     * @return 当前平台、磁盘与注入状态
     */
    public static Status status() {
        return status(cacheDir(), currentSpec(), VistrelConfig.current().softwareEncoder(), loadedAtStart);
    }

    /**
     * 校验并安装远程玩家上传的 OpenH264 文件：接受当前平台的官方 {@code .bz2} 归档或解压后的库文件
     *
     * <p>
     * 只接受 SHA-256 白名单命中的两种输入；写入采用同目录临时文件 + 原子改名，失败不留半成品。
     * 安装完成后需重启引擎（重启游戏，或 {@code /vistrel stop} 后再 {@code /vistrel start}）生效。
     *
     * @param data 上传文件字节；{@code null} 或空数组返回 {@link InstallStatus#INVALID_FILE}
     * @return 安装结果；失败时携带面向远程玩家的说明
     */
    public static InstallResult install(byte[] data) {
        return install(cacheDir(), currentSpec(), data);
    }

    static Status status(Path cacheDir, PlatformSpec spec, boolean enabled, boolean loaded) {
        if (spec == null) {
            return new Status(false, false, enabled, "unsupported", "", "");
        }
        boolean installed = resolveLibraryPath(cacheDir, spec) != null;
        return new Status(installed, loaded, enabled, platformName(spec), spec.archiveName(), spec.archiveUrl());
    }

    static InstallResult install(Path cacheDir, PlatformSpec spec, byte[] data) {
        if (spec == null) {
            return new InstallResult(InstallStatus.UNSUPPORTED_PLATFORM, "当前平台不支持软件编码（仅支持 Windows x64 / Linux x86_64）");
        }
        if (data == null || data.length == 0) {
            return new InstallResult(InstallStatus.INVALID_FILE, "文件为空");
        }
        String sha = sha256Hex(data);
        Path finalLib = cacheDir.resolve(spec.libName());
        Path archive = cacheDir.resolve(spec.libName() + ".bz2");
        try {
            Files.createDirectories(cacheDir);
            if (spec.libSha256().equalsIgnoreCase(sha)) {
                if (!isValidLibrary(finalLib, spec)) {
                    // 已就绪的同版本库不再重写：Windows 上已加载的 DLL 会被锁定，覆盖必然失败
                    writeAtomic(cacheDir, finalLib, data);
                }
                // 新库原子就位后才清理旧归档：写入失败不得销毁原有可用安装
                deleteQuietly(archive);
                return new InstallResult(InstallStatus.INSTALLED, "OpenH264 库已安装");
            }
            if (spec.archiveSha256().equalsIgnoreCase(sha)) {
                if (isValidLibrary(finalLib, spec)) {
                    // 已存在校验通过的同版本库，无需再次落归档
                    return new InstallResult(InstallStatus.INSTALLED, "OpenH264 库已安装");
                }
                writeAtomic(cacheDir, archive, data);
                // 新归档就位后再移除旧库，确保下次启动解压新归档而不是加载旧文件
                deleteQuietly(finalLib);
                return new InstallResult(InstallStatus.INSTALLED, "OpenH264 归档已安装，重启后生效");
            }
            return new InstallResult(
                    InstallStatus.INVALID_FILE,
                    "文件校验未通过：请上传 Cisco 官方 OpenH264 2.6.0 的 " + spec.archiveName() + " 或解压后的 " + spec.libName()
            );
        } catch (IOException e) {
            return new InstallResult(InstallStatus.IO_ERROR, "写入 OpenH264 库失败: " + e.getMessage());
        }
    }

    /**
     * 解析当前可用的库路径：优先校验通过的已解压库，其次校验通过的官方归档；都不满足返回 {@code null}
     */
    static String resolveLibraryPath(Path cacheDir, PlatformSpec spec) {
        Path finalLib = cacheDir.resolve(spec.libName());
        if (isValidLibrary(finalLib, spec)) {
            return finalLib.toAbsolutePath().toString();
        }
        Path archive = cacheDir.resolve(spec.libName() + ".bz2");
        if (hasExpectedSha(archive, spec.archiveSha256())) {
            return archive.toAbsolutePath().toString();
        }
        return null;
    }

    private static boolean isValidLibrary(Path file, PlatformSpec spec) {
        return hasExpectedSha(file, spec.libSha256());
    }

    private static boolean hasExpectedSha(Path file, String expectedSha256) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        return sha256Hex(file).map(expectedSha256::equalsIgnoreCase).orElse(false);
    }

    /**
     * 尽力删除旧文件：新产物已就位，清理失败只影响目录整洁，不得把成功安装报成失败
     */
    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            Constants.LOG.warn("清理 OpenH264 旧文件失败 ({}): {}", file, e.getMessage());
        }
    }

    private static void writeAtomic(Path dir, Path target, byte[] data) throws IOException {
        Path temp = Files.createTempFile(dir, "." + target.getFileName() + "-", ".tmp");
        try {
            Files.write(temp, data, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Path cacheDir() {
        return Services.PLATFORM.getConfigDir().resolve(Constants.MOD_ID).resolve("natives");
    }

    private static PlatformSpec currentSpec() {
        if (Constants.IS_WINDOWS) {
            return WINDOWS;
        }
        if (Constants.IS_LINUX) {
            return LINUX;
        }
        return null;
    }

    private static String platformName(PlatformSpec spec) {
        return spec.platform();
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static Optional<String> sha256Hex(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return Optional.of(HexFormat.of().formatHex(digest.digest()));
        } catch (Exception e) {
            Constants.LOG.warn("计算 OpenH264 文件哈希失败 ({}): {}", file, e.getMessage());
            return Optional.empty();
        }
    }
}
