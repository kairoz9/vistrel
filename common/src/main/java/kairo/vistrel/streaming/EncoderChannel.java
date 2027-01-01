package kairo.vistrel.streaming;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * 推流数据面端口：系统内存帧、音频 PCM 与显存直通会话的投递入口，以及编码能力查询。
 * 上行输入事件由 {@link kairo.vistrel.input.InputEventSource} 端口承载，数据面实现
 * 同时提供两个面。
 */
public interface EncoderChannel {
    /**
     * 投递系统内存帧 (RGBA DirectByteBuffer)。
     *
     * @param buffer 包含未压缩 RGBA 像素数据的堆外缓冲区
     * @param width  可见区宽度（像素）
     * @param height 可见区高度（像素）
     */
    void pushSystemFrame(ByteBuffer buffer, int width, int height);

    /**
     * 投递音频 PCM 数据帧。
     *
     * @param buffer            包含 16-bit PCM 的堆外 DirectBuffer
     * @param samplesPerChannel 单声道采样点数 (通常为 960，对应 20ms)
     */
    default void pushAudioPcm(ByteBuffer buffer, int samplesPerChannel) {}

    /**
     * 本机编码能力快照，拉式纯读，无等待、无设备调用
     *
     * <p>
     * 会话实际在跑什么由 {@link SessionServer.EncoderGeneration#backend()} 承载。
     *
     * @return 能力快照，不为 {@code null}
     */
    default EncoderCaps caps() {
        return EncoderCaps.EMPTY;
    }

    /**
     * 把当前导出资源整批绑定到编码器。
     *
     * <p>整批处理：要么全成要么全败。绑定只对导入时取得的绑定句柄有效；编码器重建后
     * 旧绑定的推送在入口丢弃，调用方应重新导入。
     *
     * <p>一旦提交给编码器，这批槽位的原始系统句柄就由编码侧一次性接管：导入失败后
     * 句柄也不可再次提交，调用方必须弃用整个导出集。
     *
     * @param slots 槽位描述，索引与几何由调用方与编码侧双重校验
     * @return 已导入的显存绑定
     * @throws UnsupportedOperationException 实现不支持显存直通
     * @throws VramControlException           通道拒绝整批导入
     */
    default VramBinding bindVram(List<VramSlotDescriptor> slots) {
        throw new UnsupportedOperationException("此通道不支持显存直通");
    }

    /**
     * 一个可被硬件编码器导入的显存槽位描述。
     *
     * <p>这是采集侧的类型化视图；线协议编码由数据面实现封装，采集来源不接触底层句柄布局。
     *
     * @param slotIdx   槽位索引，0 起始，必须小于槽位环容量
     * @param memHandle 外部显存句柄（Linux fd / Win32 handle / OpenGL 纹理 ID）
     * @param semHandle 时间线信号量句柄；OpenGL 后端无信号量，固定为 0
     * @param width     纹理宽度（像素）
     * @param height    纹理高度（像素）
     * @param sizeBytes      外部显存总大小（字节）；OpenGL 后端固定为 0
     * @param offset         纹理在外部显存中的字节偏移；OpenGL 后端固定为 0
     * @param memoryTypeIndex 导出侧实际 memory type index；不透明句柄须原样使用（VUID-01742/01743）
     */
    record VramSlotDescriptor(
            int slotIdx,
            long memHandle,
            long semHandle,
            int width,
            int height,
            long sizeBytes,
            long offset,
            int memoryTypeIndex
    ) {
        public VramSlotDescriptor {
            if (slotIdx < 0) {
                throw new IllegalArgumentException("槽位索引不能为负: " + slotIdx);
            }
            if (memHandle == 0L) {
                throw new IllegalArgumentException("槽位 " + slotIdx + " 缺少外部显存句柄");
            }
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException("槽位 " + slotIdx + " 几何非法: " + width + "x" + height);
            }
            if (sizeBytes < 0L || offset < 0L) {
                throw new IllegalArgumentException("槽位 " + slotIdx + " 大小/偏移不能为负");
            }
            if (memoryTypeIndex < 0) {
                throw new IllegalArgumentException("槽位 " + slotIdx + " memoryTypeIndex 不能为负");
            }
        }
    }
}
