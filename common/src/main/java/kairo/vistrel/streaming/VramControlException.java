package kairo.vistrel.streaming;

/**
 * 显存控制失败的异常载体，消费方按恢复类别分支；判别值语义由实现侧翻译后注入。
 */
public class VramControlException extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    /**
     * 控制面原始判别值；表外码也保留。
     */
    public final int code;
    private final boolean encoderUnavailable;
    private final boolean poisoned;

    /**
     * @param message            含可读原因的完整异常文案
     * @param code               控制面原始判别值
     * @param encoderUnavailable 是否属于「编码器不可用」恢复类别
     * @param poisoned           是否属于「显存绑定毒化」恢复类别
     */
    public VramControlException(String message, int code, boolean encoderUnavailable, boolean poisoned) {
        super(message);
        this.code = code;
        this.encoderUnavailable = encoderUnavailable;
        this.poisoned = poisoned;
    }

    /**
     * 是否属于「编码器不可用」类故障（无硬编 / 建成失败 / 编码器已失联）：降级采集救不了，
     * 唯一恢复路径是整引擎自愈重启。
     *
     * @return true 表示应触发引擎自愈而不是降级到 RAM
     */
    public boolean encoderUnavailable() {
        return encoderUnavailable;
    }

    /**
     * 显存绑定是否已毒化：在途 GPU 工作可能仍在读槽位纹理，必须拒绝后续推送
     *
     * @return true 表示绑定不可用且不可继续提交
     */
    public boolean poisoned() {
        return poisoned;
    }
}
