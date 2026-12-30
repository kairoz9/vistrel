package kairo.vistrel.streaming.natives;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.util.List;
import kairo.vistrel.Constants;
import kairo.vistrel.capture.ExportedHandleCloser;
import kairo.vistrel.input.InputEventSource;
import kairo.vistrel.streaming.ControlStatus;
import kairo.vistrel.streaming.EncoderCaps;
import kairo.vistrel.streaming.EncoderChannel;
import kairo.vistrel.streaming.NativeResult;
import kairo.vistrel.streaming.VramBinding;

/**
 * 基于底层 JNI NativeBridge 的推流数据通道默认实现。
 */
public final class NativeEncoderChannel implements EncoderChannel, InputEventSource {
    @Override
    public void pushSystemFrame(ByteBuffer buffer, int width, int height) {
        NativeBridge.pushSystemFrame(buffer, width, height);
    }

    @Override
    public void pushAudioPcm(ByteBuffer buffer, int samplesPerChannel) {
        NativeBridge.pushAudioPcm(buffer, samplesPerChannel);
    }

    @Override
    public int pollInputEvents(ByteBuffer buffer, int maxEvents) {
        if (!NativeBridge.isLoaded()) {
            return 0;
        }
        return NativeBridge.pollInputEvents(buffer, maxEvents);
    }

    /**
     * 能力快照缓存：探测结果在进程生命周期内不变，解析一次长期复用
     *
     * <p>
     * 只在已探测时落地。未探测意味着引擎还没启动，缓存它会让后续调用永远读到未探测
     * ——显存直通门控在启动早期求值时就撞这个现场，必须下次再问。
     */
    private volatile EncoderCaps cachedCaps = null;

    @Override
    public EncoderCaps caps() {
        EncoderCaps cached = cachedCaps;
        if (cached != null) {
            return cached;
        }
        if (!NativeBridge.isLoaded()) {
            return EncoderCaps.EMPTY;
        }
        NativeResult result = NativeResult.parse(NativeBridge.queryEncoderCaps());
        if (!result.ok() || result.data() == null) {
            return EncoderCaps.EMPTY;
        }
        EncoderCaps parsed = EncoderCaps.parse(result.data().toString());
        if (parsed.probed()) {
            cachedCaps = parsed;
        }
        return parsed;
    }

    @Override
    public String applyProfile(int width, int height, int fps, double bpp) {
        // JNI 声明为 float：原生侧按 f32 派生码率，边界上收窄一次
        NativeResult result = NativeResult.parse(NativeBridge.applyProfile(width, height, fps, (float) bpp));
        if (!result.ok()) {
            Constants.LOG.debug("档位请求未生效 ({}): {}", result.status(), result.message());
            return "";
        }
        return result.data() != null ? result.data().toString() : "";
    }

    /**
     * 把类型化槽位描述编码成 JNI 的 7 元组扁平数组。
     *
     * <p>包私有供测试直接钉住字段序，不依赖 JNI。
     *
     * @param slots 槽位描述
     * @return 每槽位 {@link NativeWireContract#VRAM_SLOT_STRIDE} 个 long 的扁平数组
     */
    static long[] encodeSlots(List<VramSlotDescriptor> slots) {
        long[] flat = new long[slots.size() * NativeWireContract.VRAM_SLOT_STRIDE];
        int base = 0;
        for (VramSlotDescriptor slot : slots) {
            flat[base] = slot.slotIdx();
            flat[base + 1] = slot.memHandle();
            flat[base + 2] = slot.semHandle();
            flat[base + 3] = slot.width();
            flat[base + 4] = slot.height();
            flat[base + 5] = slot.sizeBytes();
            flat[base + 6] = slot.offset();
            flat[base + 7] = slot.memoryTypeIndex();
            base += NativeWireContract.VRAM_SLOT_STRIDE;
        }
        return flat;
    }

    /**
     * 关闭尚未交给 {@link #importVramSlots} 的原始系统句柄，由 Java 侧按平台直接关闭
     */
    private static void closeExportedHandles(List<VramSlotDescriptor> slots) {
        for (VramSlotDescriptor slot : slots) {
            ExportedHandleCloser.close(slot.memHandle());
            ExportedHandleCloser.close(slot.semHandle());
        }
    }

    @Override
    public VramBinding bindVram(List<VramSlotDescriptor> slots) {
        if (slots == null || slots.isEmpty()) {
            throw new IllegalArgumentException("显存槽位描述不能为空");
        }
        if (!NativeBridge.isLoaded()) {
            closeExportedHandles(slots);
            throw new IllegalStateException("Native 库未加载，无法注册显存槽位");
        }
        if (slots.size() > NativeWireContract.MAX_VRAM_SLOTS) {
            closeExportedHandles(slots);
            throw new IllegalArgumentException(
                    "显存槽位数量超过掩码容量: " + slots.size() + " > " + NativeWireContract.MAX_VRAM_SLOTS
            );
        }
        // 从本行起句柄所有权移交给 Native：无论导入成败，Rust 描述符负责关闭。
        long[] flat = encodeSlots(slots);
        NativeResult result = NativeResult.parse(NativeBridge.importVramSlots(flat));
        if (!result.ok() || result.data() == null || !result.data().isJsonObject()) {
            throw new EncoderChannel.ControlException(
                    result.message() != null ? result.message() : "显存槽位导入失败",
                    ControlStatus.PIPELINE_DEAD
            );
        }
        JsonObject data = result.data().getAsJsonObject();
        JsonElement codeElement = data.get("code");
        if (codeElement == null || !codeElement.isJsonPrimitive()) {
            throw new EncoderChannel.ControlException("显存槽位导入结果缺少结果码", ControlStatus.PIPELINE_DEAD);
        }
        int code = codeElement.getAsInt();
        if (code != ControlStatus.OK.code()) {
            throw new EncoderChannel.ControlException("NativeBridge.importVramSlots 失败", code);
        }
        JsonElement handleElement = data.get("handle");
        if (handleElement == null || !handleElement.isJsonPrimitive()) {
            throw new EncoderChannel.ControlException("显存槽位导入结果缺少句柄", ControlStatus.PIPELINE_DEAD);
        }
        long handle = handleElement.getAsLong();
        long importedMask = 0L;
        for (VramSlotDescriptor slot : slots) {
            importedMask |= 1L << slot.slotIdx();
        }
        return new NativeVramBinding(handle, importedMask);
    }
}
