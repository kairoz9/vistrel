package kairo.vistrel.capture;

//? if vulkan_backend {
import kairo.vistrel.Constants;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * 关闭仍归 Java 所有的 Vulkan 导出原始句柄（POSIX fd / Win32 HANDLE）；提交给 Native 后禁止调用。
 *
 * <p>JDK 与 LWJGL 3.4.3 无关闭任意原始句柄的 API，故用 Java 25 FFM 绑定平台 C 函数。
 */
@SuppressWarnings("restricted")
public final class ExportedHandleCloser {
    /**
     * 保活符号查找所用的 Arena，使动态库在本类生命周期内保持加载
     */
    private static final Arena LIBRARY_ARENA = Arena.ofAuto();
    private static final MethodHandle CLOSE_FD;
    private static final MethodHandle CLOSE_HANDLE;

    static {
        Linker linker = Linker.nativeLinker();
        if (Constants.IS_WINDOWS) {
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32.dll", LIBRARY_ARENA);
            CLOSE_HANDLE = linker.downcallHandle(
                    kernel32.find("CloseHandle").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG)
            );
            CLOSE_FD = null;
        } else {
            CLOSE_HANDLE = null;
            CLOSE_FD = linker.downcallHandle(
                    linker.defaultLookup().find("close").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT)
            );
        }
    }

    private ExportedHandleCloser() {
    }

    /**
     * 关闭一个原始系统句柄；0 与负值视为无效句柄直接忽略。
     *
     * @param handle POSIX fd 或 Win32 HANDLE，必须仍归 Java 所有
     */
    public static void close(long handle) {
        if (handle <= 0L) {
            return;
        }
        try {
            if (Constants.IS_WINDOWS) {
                CLOSE_HANDLE.invokeExact(handle);
            } else {
                CLOSE_FD.invokeExact((int) handle);
            }
        } catch (Throwable ignored) {
            // 关闭失败不影响导出集其余资源的释放
        }
    }

    /**
     * 逐槽位关闭成对的原始显存与信号量句柄。
     *
     * @param memHandles 显存句柄数组
     * @param semHandles 信号量句柄数组，长度与 {@code memHandles} 相同
     */
    public static void closeAll(long[] memHandles, long[] semHandles) {
        for (int i = 0; i < memHandles.length; i++) {
            close(memHandles[i]);
            close(semHandles[i]);
        }
    }
}
//? } else {
/*public final class ExportedHandleCloser {
    public static void close(long handle) {
    }

    public static void closeAll(long[] memHandles, long[] semHandles) {
    }
}*/
//? }
