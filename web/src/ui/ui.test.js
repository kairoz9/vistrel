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
