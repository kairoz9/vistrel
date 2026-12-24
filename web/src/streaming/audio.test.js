import { describe, expect, it, vi } from "vitest";
import { tryUnmuteAudio } from "./audio.js";

describe("浏览器音频输出解锁", () => {
    it("取消静音、置满音量并发起播放", () => {
        const audio = { muted: true, volume: 0, play: vi.fn().mockResolvedValue(undefined) };
        tryUnmuteAudio(audio);
        expect(audio.muted).toBe(false);
        expect(audio.volume).toBe(1.0);
        expect(audio.play).toHaveBeenCalledTimes(1);
    });

    it("autoplay 被拒时不抛出且保留音量设置", () => {
        const audio = { muted: true, volume: 0.3, play: vi.fn().mockRejectedValue(new Error("blocked")) };
        expect(() => tryUnmuteAudio(audio)).not.toThrow();
        expect(audio.muted).toBe(false);
        expect(audio.volume).toBe(1.0);
    });

    it("元素为空时安全返回", () => {
        expect(() => tryUnmuteAudio(null)).not.toThrow();
    });
});
