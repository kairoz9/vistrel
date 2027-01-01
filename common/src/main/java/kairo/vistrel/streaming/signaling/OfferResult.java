package kairo.vistrel.streaming.signaling;

import java.util.Objects;

/**
 * offer 协商结果
 *
 * @param answerJson 成功时的 Answer JSON；失败时为 {@code null}
 * @param error      失败原因；成功时为 {@code null}
 * @param retryable  失败是否可重试
 */
public record OfferResult(String answerJson, String error, boolean retryable) {
    /**
     * 协商成功并产出 Answer
     *
     * @param answerJson Answer JSON，不为 {@code null}
     * @return 成功结果
     */
    public static OfferResult accepted(String answerJson) {
        return new OfferResult(Objects.requireNonNull(answerJson, "answerJson 不能为空"), null, false);
    }

    /**
     * 协商被拒绝
     *
     * @param error     面向浏览器的拒绝原因
     * @param retryable 同一 offer 稍后是否可能成功
     * @return 失败结果
     */
    public static OfferResult rejected(String error, boolean retryable) {
        return new OfferResult(null, error, retryable);
    }

    /**
     * 协商是否成功
     *
     * @return true 表示 {@link #answerJson()} 可用
     */
    public boolean ok() {
        return answerJson != null;
    }
}
