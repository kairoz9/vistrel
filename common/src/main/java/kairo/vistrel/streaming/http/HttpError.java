package kairo.vistrel.streaming.http;

/**
 * HTTP 错误应答常量表与状态码映射
 *
 * @param code   状态码
 * @param phrase 原因短语
 */
public record HttpError(int code, String phrase) {
    /**
     * 400 Bad Request
     */
    public static final HttpError BAD_REQUEST = new HttpError(400, "Bad Request");
    /**
     * 401 Unauthorized
     */
    public static final HttpError UNAUTHORIZED = new HttpError(401, "Unauthorized");
    /**
     * 403 Forbidden
     */
    public static final HttpError FORBIDDEN = new HttpError(403, "Forbidden");
    /**
     * 404 Not Found
     */
    public static final HttpError NOT_FOUND = new HttpError(404, "Not Found");
    /**
     * 405 Method Not Allowed
     */
    public static final HttpError METHOD_NOT_ALLOWED = new HttpError(405, "Method Not Allowed");
    /**
     * 413 Payload Too Large
     */
    public static final HttpError PAYLOAD_TOO_LARGE = new HttpError(413, "Payload Too Large");
    /**
     * 429 Too Many Requests
     */
    public static final HttpError TOO_MANY_REQUESTS = new HttpError(429, "Too Many Requests");
    /**
     * 500 Internal Server Error
     */
    public static final HttpError INTERNAL_ERROR = new HttpError(500, "Internal Server Error");

    /**
     * 按状态码取标准错误应答；未登记状态码回落为短语 {@code "Error"}
     *
     * @param status 状态码
     * @return 对应错误应答
     */
    public static HttpError of(int status) {
        return switch (status) {
            case 400 -> BAD_REQUEST;
            case 401 -> UNAUTHORIZED;
            case 403 -> FORBIDDEN;
            case 404 -> NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 413 -> PAYLOAD_TOO_LARGE;
            case 429 -> TOO_MANY_REQUESTS;
            case 500 -> INTERNAL_ERROR;
            default -> new HttpError(status, "Error");
        };
    }
}
