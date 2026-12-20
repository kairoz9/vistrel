/**
 * OpenH264 软件编码库管理客户端：状态查询与文件导入安装
 *
 * 两个请求都携带同源 WS 认证下发的会话令牌（Authorization: Bearer），
 * 模组侧不发起任何向外的下载请求；浏览器只负责把选中的本地文件上传到游戏实例。
 */

export const OPENH264_STATUS_PATH = "/api/openh264/status";
export const OPENH264_INSTALL_PATH = "/api/openh264/install";

const SUPPORTED_PLATFORMS = new Set(["windows", "linux"]);

/**
 * 下载与导入入口是否展示：仅在平台受支持且尚未安装或就绪时展示
 *
 * @param {object} status GET /api/openh264/status 的响应体
 * @returns {boolean} 已安装（含已加载就绪）或不支持平台时返回 false
 */
export function shouldShowOpenH264Actions(status) {
    if (!status || !SUPPORTED_PLATFORMS.has(status.platform)) return false;
    return !status.installed && !status.loaded;
}

/**
 * 把状态查询结果映射为设置面板的状态徽标文案、提示与色调
 *
 * @param {object} status GET /api/openh264/status 的响应体
 * @returns {{statusText: string, hint: string, ready: boolean, tone: string}} ready 表示本次已加载就绪（下载与导入入口应收起）
 */
export function describeOpenH264Status(status) {
    if (!status || !SUPPORTED_PLATFORMS.has(status.platform)) {
        return {
            statusText: "当前平台不支持",
            hint: "软件编码仅支持 Windows x64 与 Linux x86_64。",
            ready: false,
            tone: "muted",
        };
    }
    if (status.loaded) {
        return {
            statusText: "已就绪",
            hint: "软件编码可用。",
            ready: true,
            tone: "ok",
        };
    }
    if (status.installed) {
        return {
            statusText: "已安装，重启后生效",
            hint: "重启 Minecraft，或执行 /vistrel stop 后再 /vistrel start。",
            ready: false,
            tone: "warn",
        };
    }
    return {
        statusText: "未安装",
        hint: "",
        ready: false,
        tone: "muted",
    };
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
 * @returns {Promise<object>} 成功时携带 installed / loaded / enabled / platform / archiveName / downloadUrl 等字段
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
 * 上传选中的 OpenH264 文件到游戏实例（服务端按 SHA-256 白名单校验后落盘）
 *
 * @param {string|null} token 会话访问令牌
 * @param {File|Blob} file 从 Cisco 官方下载的归档或解压后的库文件
 * @param {{fetchImpl?: typeof fetch}} [deps]
 * @returns {Promise<object>} 成功时 ok=true 并携带 restartRequired；失败时携带 code / message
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
