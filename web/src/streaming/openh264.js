/**
 * OpenH264 软件编码库管理客户端：状态查询与文件导入安装
 *
 * 两个请求都携带同源 WS 认证下发的会话令牌（Authorization: Bearer），
 * 模组侧不发起任何向外的下载请求；浏览器只负责把选中的本地文件上传到游戏实例。
 */

export const OPENH264_STATUS_PATH = "/api/openh264/status";
export const OPENH264_INSTALL_PATH = "/api/openh264/install";

/**
 * 把状态查询结果映射为设置面板的状态徽标文案、提示、色调与操作可见性
 *
 * 服务端以单个 `status` 枚举描述软件编码库状态：只有 `NOT_INSTALLED` 展示下载与导入入口，
 * `INSTALLED` 收起操作；`DISABLED` / `UNSUPPORTED_PLATFORM` 表示软编不可用（`supported=false`
 * 供调用方决定是否把软件编码并入后端选择器）。重启生效提示只在安装响应中给出一次，不常驻面板。
 *
 * @param {object} status GET /api/openh264/status 的响应体
 * @returns {{statusText: string, hint: string, tone: string, supported: boolean, showActions: boolean}}
 */
export function describeOpenH264Status(status) {
    switch (status?.status) {
        case "INSTALLED":
            return {
                statusText: "已安装",
                hint: "",
                tone: "ok",
                supported: true,
                showActions: false,
            };
        case "NOT_INSTALLED":
            return {
                statusText: "未安装",
                hint: "",
                tone: "muted",
                supported: true,
                showActions: true,
            };
        case "DISABLED":
            return {
                statusText: "已禁用",
                hint: "配置项 softwareEncoder 已关闭。",
                tone: "muted",
                supported: false,
                showActions: false,
            };
        default:
            return {
                statusText: "当前平台不支持",
                hint: "软件编码仅支持 Windows x64 与 Linux x86_64。",
                tone: "muted",
                supported: false,
                showActions: false,
            };
    }
}

/**
 * 解析 JSON 响应；非 2xx 或响应体缺失时归一为 { ok:false, code, message }
 */
async function parseJsonResponse(response, fallbackMessage) {
    const data = await response.json().catch(() => null);
    if (response.ok && data && data.ok === true) {
        return data;
    }
    return {
        ok: false,
        code: data?.code || "http_error",
        message: data?.message || `${fallbackMessage}（HTTP ${response.status}）`,
    };
}

/**
 * 携带会话令牌向游戏实例发起一次 OpenH264 管理请求
 *
 * @param {string|null} token 会话访问令牌；缺失时不发请求
 * @param {string} path 请求路径
 * @param {RequestInit} init 请求方法与头（Authorization 由本函数补齐）
 * @param {string} fallbackMessage 非 2xx 且服务端未给文案时的兜底说明
 * @param {string} networkMessage 网络异常时的说明
 * @param {{fetchImpl?: typeof fetch}} [deps]
 * @returns {Promise<object>} 服务端 JSON 或归一化的 { ok:false, code, message }
 */
async function requestOpenH264(token, path, init, fallbackMessage, networkMessage, deps) {
    const { fetchImpl = fetch } = deps || {};
    if (!token) {
        return { ok: false, code: "unauthorized", message: "尚未完成连接认证" };
    }
    try {
        const response = await fetchImpl(path, {
            ...init,
            cache: "no-store",
            headers: { ...init.headers, Authorization: `Bearer ${token}` },
        });
        return await parseJsonResponse(response, fallbackMessage);
    } catch (_) {
        return { ok: false, code: "network_error", message: networkMessage };
    }
}

/**
 * 查询游戏实例的 OpenH264 安装状态
 *
 * @param {string|null} token 会话访问令牌
 * @param {{fetchImpl?: typeof fetch}} [deps]
 * @returns {Promise<object>} 成功时携带 status / downloadUrl / licenseUrl 等字段
 */
export function fetchOpenH264Status(token, deps) {
    return requestOpenH264(
        token,
        OPENH264_STATUS_PATH,
        { method: "GET" },
        "状态查询失败",
        "无法连接游戏实例，状态查询失败",
        deps,
    );
}

/**
 * 上传选中的 OpenH264 文件到游戏实例（服务端经校验器校验通过后原子落盘）
 *
 * @param {string|null} token 会话访问令牌
 * @param {File|Blob} file 从 Cisco 官方下载的归档或解压后的库文件
 * @param {{fetchImpl?: typeof fetch}} [deps]
 * @returns {Promise<object>} 成功时 ok=true 并携带 message；失败时携带 code / message
 */
export function installOpenH264(token, file, deps) {
    return requestOpenH264(
        token,
        OPENH264_INSTALL_PATH,
        {
            method: "POST",
            headers: { "Content-Type": "application/octet-stream" },
            body: file,
        },
        "安装失败",
        "上传失败：无法连接游戏实例",
        deps,
    );
}
