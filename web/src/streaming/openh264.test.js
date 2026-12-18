import { describe, expect, it, vi } from "vitest";
import {
    OPENH264_INSTALL_PATH,
    OPENH264_STATUS_PATH,
    describeOpenH264Status,
    fetchOpenH264Status,
    installOpenH264,
    shouldShowOpenH264Actions,
} from "./openh264.js";

function jsonResponse(status, body) {
    return {
        ok: status >= 200 && status < 300,
        status,
        json: async () => body,
    };
}

describe("describeOpenH264Status", () => {
    it("已加载就绪且启用时给出可用提示", () => {
        const result = describeOpenH264Status({
            platform: "linux",
            installed: true,
            loaded: true,
            enabled: true,
        });
        expect(result.statusText).toBe("已就绪");
        expect(result.hint).toContain("可用");
        expect(result.ready).toBe(true);
        expect(result.tone).toBe("ok");
    });

    it("已安装未加载时提示重启生效", () => {
        const result = describeOpenH264Status({
            platform: "windows",
            installed: true,
            loaded: false,
            enabled: true,
        });
        expect(result.statusText).toBe("已安装，重启后生效");
        expect(result.hint).toContain("重启");
        expect(result.ready).toBe(false);
        expect(result.tone).toBe("warn");
    });

    it("未安装时提示先下载再导入", () => {
        const result = describeOpenH264Status({
            platform: "linux",
            installed: false,
            loaded: false,
            enabled: true,
        });
        expect(result.statusText).toBe("未安装");
        expect(result.hint).toContain("下载");
        expect(result.ready).toBe(false);
    });

    it("已就绪但配置停用时记为 warn", () => {
        const result = describeOpenH264Status({
            platform: "linux",
            installed: true,
            loaded: true,
            enabled: false,
        });
        expect(result.statusText).toBe("已就绪");
        expect(result.ready).toBe(true);
        expect(result.tone).toBe("warn");
    });

    it("配置停用时在提示里说明 softwareEncoder=false", () => {
        const result = describeOpenH264Status({
            platform: "linux",
            installed: true,
            loaded: false,
            enabled: false,
        });
        expect(result.statusText).toBe("已安装，重启后生效");
        expect(result.hint).toContain("softwareEncoder=false");
    });

    it("不支持平台给出明确结论", () => {
        const result = describeOpenH264Status({
            platform: "unsupported",
            installed: false,
            loaded: false,
            enabled: true,
        });
        expect(result.statusText).toBe("当前平台不支持");
        expect(result.hint).toContain("Windows x64");
        expect(result.ready).toBe(false);
    });
});

describe("shouldShowOpenH264Actions", () => {
    it("支持平台未安装时展示下载与导入", () => {
        expect(
            shouldShowOpenH264Actions({
                platform: "linux",
                installed: false,
                loaded: false,
                enabled: true,
            }),
        ).toBe(true);
    });

    it("已加载就绪后收起下载与导入", () => {
        expect(
            shouldShowOpenH264Actions({
                platform: "windows",
                installed: true,
                loaded: true,
                enabled: true,
            }),
        ).toBe(false);
    });

    it("已安装待重启时也收起下载与导入", () => {
        expect(
            shouldShowOpenH264Actions({
                platform: "windows",
                installed: true,
                loaded: false,
                enabled: true,
            }),
        ).toBe(false);
    });

    it("不支持平台不展示入口", () => {
        expect(
            shouldShowOpenH264Actions({
                platform: "macos",
                installed: false,
                loaded: false,
                enabled: true,
            }),
        ).toBe(false);
    });
});

describe("fetchOpenH264Status", () => {
    it("无令牌时直接返回未认证，不发请求", async () => {
        const fetchImpl = vi.fn();
        const result = await fetchOpenH264Status(null, { fetchImpl });
        expect(result.ok).toBe(false);
        expect(result.code).toBe("unauthorized");
        expect(fetchImpl).not.toHaveBeenCalled();
    });

    it("携带 Bearer 令牌查询并原样返回状态字段", async () => {
        const fetchImpl = vi.fn(async () =>
            jsonResponse(200, {
                ok: true,
                installed: true,
                loaded: false,
                enabled: true,
                platform: "linux",
                archiveName: "libopenh264-2.6.0-linux64.8.so.bz2",
                downloadUrl: "https://ciscobinary.openh264.org/libopenh264-2.6.0-linux64.8.so.bz2",
            }),
        );
        const result = await fetchOpenH264Status("tok-1", { fetchImpl });
        expect(fetchImpl).toHaveBeenCalledWith(OPENH264_STATUS_PATH, {
            method: "GET",
            cache: "no-store",
            headers: { Authorization: "Bearer tok-1" },
        });
        expect(result.ok).toBe(true);
        expect(result.platform).toBe("linux");
        expect(result.downloadUrl).toContain("ciscobinary.openh264.org");
    });

    it("HTTP 401 时映射为错误结果", async () => {
        const fetchImpl = vi.fn(async () =>
            jsonResponse(401, { ok: false, code: "unauthorized", message: "认证失效，请重新连接" }),
        );
        const result = await fetchOpenH264Status("stale", { fetchImpl });
        expect(result.ok).toBe(false);
        expect(result.code).toBe("unauthorized");
        expect(result.message).toBe("认证失效，请重新连接");
    });

    it("网络异常返回 network_error", async () => {
        const fetchImpl = vi.fn(async () => {
            throw new Error("offline");
        });
        const result = await fetchOpenH264Status("tok", { fetchImpl });
        expect(result.ok).toBe(false);
        expect(result.code).toBe("network_error");
    });
});

describe("installOpenH264", () => {
    it("POST 上传文件并带 Bearer 令牌", async () => {
        const file = new Blob(["BZh-test"]);
        const fetchImpl = vi.fn(async () => jsonResponse(200, { ok: true, restartRequired: true, message: "已安装" }));
        const result = await installOpenH264("tok-2", file, { fetchImpl });
        expect(fetchImpl).toHaveBeenCalledWith(OPENH264_INSTALL_PATH, {
            method: "POST",
            cache: "no-store",
            headers: {
                Authorization: "Bearer tok-2",
                "Content-Type": "application/octet-stream",
            },
            body: file,
        });
        expect(result).toEqual({ ok: true, restartRequired: true, message: "已安装" });
    });

    it("校验失败时保留服务端错误码与文案", async () => {
        const fetchImpl = vi.fn(async () =>
            jsonResponse(422, { ok: false, code: "invalid_file", message: "文件校验未通过" }),
        );
        const result = await installOpenH264("tok", new Blob(["bad"]), { fetchImpl });
        expect(result.ok).toBe(false);
        expect(result.code).toBe("invalid_file");
        expect(result.message).toBe("文件校验未通过");
    });

    it("无令牌时不上传", async () => {
        const fetchImpl = vi.fn();
        const result = await installOpenH264("", new Blob(["x"]), { fetchImpl });
        expect(result.ok).toBe(false);
        expect(result.code).toBe("unauthorized");
        expect(fetchImpl).not.toHaveBeenCalled();
    });
});
