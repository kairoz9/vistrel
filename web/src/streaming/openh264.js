/**
 * OpenH264 软件编码库管理客户端：状态查询与用户导入安装
 *
 * 两个请求都携带同源 WS 认证下发的会话令牌（Authorization: Bearer），
 * 模组侧不发起任何向外的下载请求；浏览器只负责把用户选中的本地文件上传到主机。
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
    const enabled = status?.enabled !== false;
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
            hint: enabled
                ? "软件编码可用。"
                : "配置项 softwareEncoder=false：软件编码已停用，改回 true 并重启后生效。",
            ready: true,
            tone: enabled ? "ok" : "warn",
        };
    }
    if (status.installed) {
        return {
            statusText: "已安装，重启后生效",
            hint: enabled
                ? "重启 Minecraft，或执行 /vistrel stop 后再 /vistrel start。"
                : "配置项 softwareEncoder=false：软件编码已停用，改回 true 并重启后生效。",
            ready: false,
            tone: "warn",
        };
    }
    return {
        statusText: "未安装",
        hint: enabled
            ? "请先下载 Cisco 官方文件，再选择文件导入安装。"
            : "配置项 softwareEncoder=false：软件编码已停用；仍可预先下载安装。",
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
 * 查询主机 OpenH264 安装状态
 *
 * @param {string|null} token 会话访问令牌
 * @param {{fetchImpl?: typeof fetch}} [deps]
 * @returns {Promise<object>} 成功时携带 installed / loaded / enabled / platform / archiveName / downloadUrl 等字段
 */
export async function fetchOpenH264Status(token, deps) {
    const { fetchImpl = fetch } = deps || {};
    if (!token) {
        return { ok: false, code: "unauthorized", message: "尚未完成连接认证" };
    }
    try {
        const response = await fetchImpl(OPENH264_STATUS_PATH, {
            method: "GET",
            cache: "no-store",
            headers: { Authorization: `Bearer ${token}` },
        });
        return await parseJsonResponse(response, "状态查询失败");
    } catch (_) {
        return { ok: false, code: "network_error", message: "无法连接主机，状态查询失败" };
    }
}

/**
 * 上传用户选中的 OpenH264 文件到主机（服务端按 SHA-256 白名单校验后落盘）
 *
 * @param {string|null} token 会话访问令牌
 * @param {File|Blob} file 用户从 Cisco 官方下载的归档或解压后的库文件
 * @param {{fetchImpl?: typeof fetch}} [deps]
 * @returns {Promise<object>} 成功时 ok=true 并携带 restartRequired；失败时携带 code / message
 */
export async function installOpenH264(token, file, deps) {
    const { fetchImpl = fetch } = deps || {};
    if (!token) {
        return { ok: false, code: "unauthorized", message: "尚未完成连接认证" };
    }
    try {
        const response = await fetchImpl(OPENH264_INSTALL_PATH, {
            method: "POST",
            cache: "no-store",
            headers: {
                Authorization: `Bearer ${token}`,
                "Content-Type": "application/octet-stream",
            },
            body: file,
        });
        return await parseJsonResponse(response, "安装失败");
    } catch (_) {
        return { ok: false, code: "network_error", message: "上传失败：无法连接主机" };
    }
}
