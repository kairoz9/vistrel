package kairo.vistrel.streaming.signaling;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 信令文本协议编解码：入站消息分型与出站提示帧形状
 */
final class SignalingMessages {
    private static final Gson GSON = new Gson();

    private SignalingMessages() {
    }

    private record TextSignal(String type, String message, Boolean retryable, String token) {
        static TextSignal authOk(String token) {
            return new TextSignal("auth_ok", null, null, token);
        }

        static TextSignal authFailed(String message) {
            return new TextSignal("auth_failed", message, null, null);
        }

        static TextSignal error(String message, boolean retryable) {
            return new TextSignal("error", message, retryable, null);
        }
    }

    /**
     * 认证成功提示帧 JSON：携带会话访问令牌，供后续 HTTP 受保护接口使用
     *
     * @param token 会话访问令牌明文
     * @return 可直接写入 WS 文本帧的 JSON 文本
     */
    static String authOkText(String token) {
        return GSON.toJson(TextSignal.authOk(token));
    }

    /**
     * 认证失败提示帧 JSON
     *
     * @param message 提示文案
     * @return 可直接写入 WS 文本帧的 JSON 文本
     */
    static String authFailedText(String message) {
        return GSON.toJson(TextSignal.authFailed(message));
    }

    /**
     * 协商错误提示帧 JSON
     *
     * @param message   错误文案
     * @param retryable 是否可重试
     * @return 可直接写入 WS 文本帧的 JSON 文本
     */
    static String errorText(String message, boolean retryable) {
        return GSON.toJson(TextSignal.error(message, retryable));
    }

    /**
     * 信令入站消息：按 type 在解析处单点分型，各型只带自己用得到的字段；
     * 非法字段组合与未知类型在 parse 处拒绝。
     * sdp 与 candidate 保留为 JsonElement 原样透传，不做结构解包。
     */
    sealed interface Inbound permits Offer, Candidate, TextInput, Settings {
    }

    /**
     * Offer 载荷：密码随 offer 认证；sdp 原样透传；bpp 与 viewport 是串流偏好；
     * codec 与 backend 是编码偏好（线上词汇，缺省表示无偏好，能否满足由 Native 决定）
     */
    record Offer(String password, JsonElement sdp, Double bpp, Viewport viewport, String codec, String backend)
            implements Inbound
    {}

    record Candidate(JsonElement candidate) implements Inbound {}

    record TextInput(String text) implements Inbound {}

    record Settings(Double bpp, Viewport viewport) implements Inbound {}

    /**
     * 视口上限：网页端已按视频显示区 CSS 尺寸 × devicePixelRatio 算好的物理像素，
     * 服务端零换算；字段缺失或非正数视为无效（保持既有上限）
     */
    record Viewport(Integer width, Integer height) {
        boolean valid() {
            return width != null && height != null && width > 0 && height > 0;
        }
    }

    /**
     * 解析入站信令：非对象、缺 type、未知 type 一律返回 null
     */
    static Inbound parse(String text) {
        JsonElement parsed = JsonParser.parseString(text);
        if (!parsed.isJsonObject()) {
            return null;
        }
        JsonObject root = parsed.getAsJsonObject();
        JsonElement typeField = root.get("type");
        if (typeField == null || typeField.isJsonNull()) {
            return null;
        }
        return switch (typeField.getAsString()) {
            case "offer" -> GSON.fromJson(root, Offer.class);
            case "candidate" -> GSON.fromJson(root, Candidate.class);
            case "text_input" -> GSON.fromJson(root, TextInput.class);
            case "settings" -> GSON.fromJson(root, Settings.class);
            default -> null;
        };
    }
}
