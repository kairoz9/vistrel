import { describe, expect, it, vi } from "vitest";
import { UIManager, downloadFile } from "./ui.js";

describe("编码偏好选择", () => {
    it("仅当编码后端与 Codec 均为自动时不算自定义偏好", () => {
        const ui = Object.create(UIManager.prototype);
        ui.encoderPref = "auto";
        ui.codecPref = "auto";
        expect(ui.hasCustomEncodingPreferences()).toBe(false);
        ui.codecPref = "h264";
        expect(ui.hasCustomEncodingPreferences()).toBe(true);
        ui.codecPref = "auto";
        ui.encoderPref = "software";
        expect(ui.hasCustomEncodingPreferences()).toBe(true);
    });

    /** 能力清单裁剪（后端被移除或协商被拒后的临时自动重试）只影响显示，不碰持久化偏好 */
    it("不在清单内的已存偏好只回退显示自动，不被改写", () => {
        const ui = Object.create(UIManager.prototype);
        ui.encoderOptions = [{ kind: "nvenc", codecs: ["H264"] }];
        ui.encoderPref = "software";
        ui.codecPref = "h265";
        ui.encoderSelect = document.createElement("select");
        ui.codecSelect = document.createElement("select");

        ui.renderEncoderOptions();
        ui.renderCodecOptions();

        expect(ui.encoderPref).toBe("software");
        expect(ui.codecPref).toBe("h265");
        expect(ui.encoderSelect.value).toBe("auto");
        expect(ui.codecSelect.value).toBe("auto");

        // 后端重新出现后，原偏好立即恢复为选中值
        ui.encoderOptions = [{ kind: "software", codecs: ["H264"] }];
        ui.renderEncoderOptions();
        expect(ui.encoderSelect.value).toBe("software");
    });
});

describe("downloadFile", () => {
    it("成功：no-store fetch + blob 后以给定文件名触发保存", async () => {
        const blob = { size: 3 };
        const fetchImpl = vi.fn(async () => ({ ok: true, blob: async () => blob }));
        const saveBlob = vi.fn();
        const ok = await downloadFile("/api/download/abc", "vistrel-shot.png", { fetchImpl, saveBlob });
        expect(ok).toBe(true);
        expect(fetchImpl).toHaveBeenCalledWith("/api/download/abc", { cache: "no-store" });
        expect(saveBlob).toHaveBeenCalledWith(blob, "vistrel-shot.png");
    });

    it("失败：非 2xx 不保存并返回 false", async () => {
        const fetchImpl = vi.fn(async () => ({ ok: false, status: 404, blob: async () => ({}) }));
        const saveBlob = vi.fn();
        const ok = await downloadFile("/api/download/used", "vistrel-shot.png", { fetchImpl, saveBlob });
        expect(ok).toBe(false);
        expect(saveBlob).not.toHaveBeenCalled();
    });

    it("失败：网络异常或响应体读取失败不抛出且返回 false", async () => {
        const saveBlob = vi.fn();
        const rejectedFetch = vi.fn(async () => {
            throw new Error("network down");
        });
        expect(
            await downloadFile("/api/download/x", "vistrel-shot.png", {
                fetchImpl: rejectedFetch,
                saveBlob,
            }),
        ).toBe(false);
        const brokenBody = vi.fn(async () => ({
            ok: true,
            blob: async () => {
                throw new Error("body read failed");
            },
        }));
        expect(
            await downloadFile("/api/download/x", "vistrel-shot.png", {
                fetchImpl: brokenBody,
                saveBlob,
            }),
        ).toBe(false);
        expect(saveBlob).not.toHaveBeenCalled();
    });
});
