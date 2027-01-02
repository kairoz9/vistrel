package kairo.vistrel.streaming;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import kairo.vistrel.Constants;
import kairo.vistrel.config.VistrelConfig;
import kairo.vistrel.platform.Services;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

/**
 * OpenH264 运行期库定位与本地安装器
 *
 * <p>
 * 模组不在运行期下载任何二进制：OpenH264 由远程玩家按设置面板引导，从 Cisco 官方源下载后经本地
 * HTTP 接口上传导入，落盘到加载器配置目录下的 {@code vistrel/natives/}。本类负责定位已安装的库、
 * 查询安装状态、解压官方 {@code .bz2} 归档并原子落盘。
 *
 * <p>
 * 版本与哈希校验通过 {@link LibraryValidator} 委托外部校验器，本类不内嵌任何版本号或哈希：
 * 校验不通过一律拒绝，不做「可能兼容」的回退。官方 {@code .bz2} 归档在导入时由本类使用
 * Minecraft 自带的 commons-compress 解压，只有通过校验的库文件才落盘。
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
     * 解压后库文件大小上限，拦住异常归档撑爆内存
     */
    private static final int MAX_LIBRARY_BYTES = 64 * 1024 * 1024;

    /**
     * 单个平台的 OpenH264 官方文件规格
     *
     * @param archiveName 官方归档远程文件名，仅用于设置面板下载引导，不参与校验
     * @param libName     解压后库文件名
     */
    public record PlatformSpec(String archiveName, String libName) {
        /**
         * 官方归档下载地址
         *
         * @return 完整 HTTPS URL
         */
        public String archiveUrl() {
            return CISCO_BASE_URL + archiveName;
        }
    }

    static final PlatformSpec WINDOWS = new PlatformSpec("openh264-2.7.0-win64.dll.bz2", "openh264.dll");
    static final PlatformSpec LINUX = new PlatformSpec("libopenh264-2.7.0-linux64.8.so.bz2", "libopenh264.so");

    /**
     * 候选库文件校验器：兼容性判断由装配方提供，本类不维护版本或哈希清单
     */
    @FunctionalInterface
    public interface LibraryValidator {
        /**
         * 校验候选库文件
         *
         * @param file 已落盘的候选库文件
         * @return 空串表示通过；非空为面向远程玩家的失败原因
         */
        String validate(Path file);
    }

    /**
     * 安装与状态查询共用结果分类
     */
    public enum InstallStatus {
        /**
         * 校验通过并已原子落盘，或同内容库已就绪
         */
        INSTALLED,
        /**
         * 磁盘上没有通过校验的库文件（仅状态查询返回）
         */
        NOT_INSTALLED,
        /**
         * 配置项 {@code softwareEncoder} 已关闭，软件编码不可用
         */
        DISABLED,
        /**
         * 文件为空、归档解压失败或校验器拒绝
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
     * 库校验器：由运行环境在启动时装配；未装配时一律拒绝
     */
    private static volatile LibraryValidator libraryValidator = file -> "OpenH264 库校验器未装配";

    private OpenH264Loader() {
    }

    /**
     * 装配库校验器，供安装与状态查询校验候选库文件
     *
     * @param validator 校验实现；不可为 {@code null}
     */
    public static void setLibraryValidator(LibraryValidator validator) {
        libraryValidator = Objects.requireNonNull(validator, "validator 不能为空");
    }

    /**
     * 软件编码外部库目录：远程玩家导入的文件与引擎启动时查找的文件都在这里
     *
     * @return {@code <configDir>/vistrel/natives} 的绝对路径
     */
    public static String libDir() {
        return cacheDir().toAbsolutePath().toString();
    }

    /**
     * 当前平台的 Cisco 官方归档下载地址，供设置面板展示下载入口
     *
     * @return 完整 HTTPS URL；当前平台不支持时为空串
     */
    public static String downloadUrl() {
        PlatformSpec spec = currentSpec();
        return spec == null ? "" : spec.archiveUrl();
    }

    /**
     * 当前状态查询：会委托已装配的校验器校验磁盘库文件，供设置面板打开时刷新
     *
     * @return {@link InstallStatus#INSTALLED} / {@link InstallStatus#NOT_INSTALLED} /
     *         {@link InstallStatus#DISABLED} / {@link InstallStatus#UNSUPPORTED_PLATFORM}
     */
    public static InstallStatus status() {
        return status(cacheDir(), currentSpec(), VistrelConfig.current().softwareEncoder(), libraryValidator);
    }

    /**
     * 校验并安装远程玩家上传的 OpenH264 文件：接受官方 {@code .bz2} 归档或解压后的库文件
     *
     * <p>
     * 归档按 bzip2 魔数识别并在内存中解压；候选库先写入同目录临时文件，经校验器校验通过后才
     * 原子改名为目标库文件，失败不覆盖已有库也不留半成品。安装完成后需重启引擎（重启游戏，或
     * {@code /vistrel stop} 后再 {@code /vistrel start}）生效。
     *
     * @param data 上传文件字节；{@code null} 或空数组返回 {@link InstallStatus#INVALID_FILE}
     * @return 安装结果；失败时携带面向远程玩家的说明
     */
    public static InstallResult install(byte[] data) {
        return install(cacheDir(), currentSpec(), VistrelConfig.current().softwareEncoder(), data, libraryValidator);
    }

    static InstallStatus status(Path cacheDir, PlatformSpec spec, boolean enabled, LibraryValidator validator) {
        if (spec == null) {
            return InstallStatus.UNSUPPORTED_PLATFORM;
        }
        if (!enabled) {
            return InstallStatus.DISABLED;
        }
        return resolveLibraryPath(cacheDir, spec, validator) != null
                ? InstallStatus.INSTALLED
                : InstallStatus.NOT_INSTALLED;
    }

    static InstallResult install(
            Path cacheDir,
            PlatformSpec spec,
            boolean enabled,
            byte[] data,
            LibraryValidator validator
    ) {
        if (spec == null) {
            return new InstallResult(InstallStatus.UNSUPPORTED_PLATFORM, "当前平台不支持软件编码（仅支持 Windows x64 / Linux x86_64）");
        }
        if (!enabled) {
            return new InstallResult(InstallStatus.DISABLED, "软件编码已禁用（softwareEncoder=false）");
        }
        if (data == null || data.length == 0) {
            return new InstallResult(InstallStatus.INVALID_FILE, "文件为空");
        }
        byte[] library;
        if (isBzip2Archive(data)) {
            try {
                library = decompressArchive(data);
            } catch (IOException e) {
                return new InstallResult(InstallStatus.INVALID_FILE, "OpenH264 归档解压失败: " + e.getMessage());
            }
        } else {
            library = data;
        }
        Path finalLib = cacheDir.resolve(spec.libName());
        Path temp = null;
        try {
            Files.createDirectories(cacheDir);
            temp = Files.createTempFile(cacheDir, "." + spec.libName() + "-", ".tmp");
            Files.write(temp, library, StandardOpenOption.TRUNCATE_EXISTING);
            String error = validator.validate(temp.toAbsolutePath());
            if (error != null && !error.isEmpty()) {
                return new InstallResult(InstallStatus.INVALID_FILE, "OpenH264 库校验未通过: " + error);
            }
            if (isValidLibrary(finalLib, validator)) {
                // 已就绪的库不再重写：Windows 上已加载的 DLL 会被锁定，覆盖必然失败
                return new InstallResult(InstallStatus.INSTALLED, "OpenH264 库已安装");
            }
            moveAtomic(temp, finalLib);
            return new InstallResult(InstallStatus.INSTALLED, "OpenH264 库已安装，重启后生效");
        } catch (IOException e) {
            Constants.LOG.warn("写入 OpenH264 库失败: {}", e.toString());
            return new InstallResult(InstallStatus.IO_ERROR, "写入 OpenH264 库失败");
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响安装结果
                }
            }
        }
    }

    private static boolean isBzip2Archive(byte[] data) {
        return data.length >= 3 && data[0] == 'B' && data[1] == 'Z' && data[2] == 'h';
    }

    private static byte[] decompressArchive(byte[] data) throws IOException {
        try (InputStream in = new BZip2CompressorInputStream(new ByteArrayInputStream(data))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > MAX_LIBRARY_BYTES) {
                    throw new IOException("解压后文件超过 " + MAX_LIBRARY_BYTES + " 字节上限");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /**
     * 解析当前可用的库路径：仅接受通过校验的解压后库文件；不满足返回 {@code null}
     */
    static String resolveLibraryPath(Path cacheDir, PlatformSpec spec, LibraryValidator validator) {
        Path finalLib = cacheDir.resolve(spec.libName());
        return isValidLibrary(finalLib, validator) ? finalLib.toAbsolutePath().toString() : null;
    }

    private static boolean isValidLibrary(Path file, LibraryValidator validator) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        String error = validator.validate(file.toAbsolutePath());
        return error == null || error.isEmpty();
    }

    private static void moveAtomic(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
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
}
