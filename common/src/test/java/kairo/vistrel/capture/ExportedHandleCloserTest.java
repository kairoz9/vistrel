//? if vulkan_backend {
package kairo.vistrel.capture;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import kairo.vistrel.Constants;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

@SuppressWarnings("restricted")
class ExportedHandleCloserTest {
    @Test
    void invalidHandlesAreIgnored() {
        assertDoesNotThrow(() -> ExportedHandleCloser.close(0L));
        assertDoesNotThrow(() -> ExportedHandleCloser.close(-1L));
        assertDoesNotThrow(() -> ExportedHandleCloser.closeAll(new long[] {0L, -1L}, new long[] {-1L, 0L}));
    }

    @Test
    void closesRealPosixFd() throws Throwable {
        Assumptions.assumeTrue(Constants.IS_LINUX, "仅 Linux 校验 POSIX fd 关闭");
        Linker linker = Linker.nativeLinker();
        MethodHandle dup = linker.downcallHandle(
                linker.defaultLookup().find("dup").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        );
        MethodHandle fcntl = linker.downcallHandle(
                linker.defaultLookup().find("fcntl").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        );
        // 复制 stdin：只关闭副本，不触碰标准输入本身
        int fd = (int) dup.invokeExact(0);
        ExportedHandleCloser.close(fd);
        assertEquals(-1, (int) fcntl.invokeExact(fd, 1), "关闭后 fd 必须已失效 (F_GETFD=1)");
    }
}
//? } else {
/*class ExportedHandleCloserTest {
}*/
//? }
