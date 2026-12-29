import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

/** 动态重导入拿干净单例：notice.js 的实例藏在模块闭包里，无 reset 入口 */
async function freshNotice() {
    vi.resetModules();
    return await import("./notice.js");
}

function toastElement() {
    return document.querySelector(".toast");
}

function isHidden() {
    return toastElement().classList.contains("fade-hidden");
}

beforeEach(() => {
    document.body.innerHTML = "";
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
    // 关闭按钮的图标按需 fetch，测试环境无静态服务：桩成返回合法 SVG 走成功路径
    vi.stubGlobal(
        "fetch",
        vi.fn(async () => ({ ok: true, text: async () => "<svg xmlns='http://www.w3.org/2000/svg'/>" })),
    );
});

afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
});

describe("通知单例", () => {
    it("toast 挂载卡片，超时后渐隐收起", async () => {
        const { toast } = await freshNotice();
        toast("你好");
        const el = toastElement();
        expect(el).not.toBeNull();
        expect(el.textContent).toContain("你好");
        expect(isHidden()).toBe(false);
        vi.advanceTimersByTime(3000);
        expect(isHidden()).toBe(true);
    });

    it("单槽位复用：连续 toast 不叠加卡片，换条窗口后展示新内容", async () => {
        const { toast } = await freshNotice();
        toast("第一条");
        toast("第二条");
        expect(document.querySelectorAll(".toast")).toHaveLength(1);
        vi.advanceTimersByTime(160);
        const el = toastElement();
        expect(el.textContent).toContain("第二条");
        expect(isHidden()).toBe(false);
    });

    it("pin 常驻内容：被一次性提示遮蔽，其收起后自动放回", async () => {
        const { pin, toast } = await freshNotice();
        pin("点击画面锁定鼠标");
        expect(toastElement().textContent).toContain("点击画面锁定鼠标");
        toast("动作反馈");
        vi.advanceTimersByTime(160);
        expect(toastElement().textContent).toContain("动作反馈");
        vi.advanceTimersByTime(3000);
        expect(toastElement().textContent).toContain("点击画面锁定鼠标");
        expect(isHidden()).toBe(false);
    });

    it("unpin：一次性内容正在展示时让它自然播完，不立刻杀掉也不放回", async () => {
        const { pin, toast, unpin } = await freshNotice();
        pin("常驻");
        toast("一次性");
        vi.advanceTimersByTime(160);
        unpin();
        expect(isHidden()).toBe(false);
        vi.advanceTimersByTime(3000);
        expect(isHidden()).toBe(true);
    });

    it("unpin：常驻内容正占着浮层时立即收起且不放回", async () => {
        const { pin, unpin } = await freshNotice();
        pin("常驻");
        unpin();
        expect(isHidden()).toBe(true);
        vi.advanceTimersByTime(5000);
        expect(isHidden()).toBe(true);
    });

    it("关闭按钮：收起一次性内容则放回常驻，收起常驻内容即视为放弃", async () => {
        const { pin, toast } = await freshNotice();
        pin("常驻");
        toast("一次性", { timeoutMs: 0 });
        vi.advanceTimersByTime(160);
        document.querySelector(".toast button").click();
        expect(toastElement().textContent).toContain("常驻");

        document.querySelector(".toast button").click();
        expect(isHidden()).toBe(true);
        vi.advanceTimersByTime(5000);
        expect(isHidden()).toBe(true);
    });

    it("multiline 以只读文本域承载长文本", async () => {
        const { notice } = await freshNotice();
        notice({ text: "长文本", multiline: true, timeoutMs: 0 });
        const textarea = document.querySelector(".toast textarea");
        expect(textarea).not.toBeNull();
        expect(textarea.readOnly).toBe(true);
        expect(textarea.value).toBe("长文本");
        // timeoutMs <=0 常驻
        vi.advanceTimersByTime(10_000);
        expect(isHidden()).toBe(false);
    });

    it("动作按钮点击回调收到本条标题与内容", async () => {
        const { notice } = await freshNotice();
        const action = vi.fn();
        notice({ text: "内容", title: "标题", actions: [{ label: "执行", onClick: action }], timeoutMs: 0 });
        const button = [...document.querySelectorAll(".toast-actions button")].at(-1);
        button.click();
        expect(action).toHaveBeenCalledWith("标题", "内容");
    });

    it("dismiss：收起当前一次性卡片并停止自动收起计时", async () => {
        const { notice, dismiss } = await freshNotice();
        notice({ text: "已保存截图", title: "已保存截图", timeoutMs: 10000 });
        expect(isHidden()).toBe(false);
        dismiss();
        expect(isHidden()).toBe(true);
        vi.advanceTimersByTime(10000);
        expect(isHidden()).toBe(true);
    });

    it("dismiss：一次性卡片遮蔽常驻 pin 时收起后恢复常驻内容", async () => {
        const { pin, notice, dismiss } = await freshNotice();
        pin("点击画面锁定鼠标");
        notice({ text: "已保存截图", title: "已保存截图", actions: [{ label: "下载", onClick: () => {} }] });
        vi.advanceTimersByTime(160);
        expect(toastElement().textContent).toContain("已保存截图");
        dismiss();
        const el = toastElement();
        expect(el.textContent).toContain("点击画面锁定鼠标");
        expect(isHidden()).toBe(false);
    });
});
