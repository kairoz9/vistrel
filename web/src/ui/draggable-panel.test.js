import { beforeEach, describe, expect, it } from "vitest";
import { DraggablePanel } from "./draggable-panel.js";

function makePanel(storageKey = "vistrel_hud_pos") {
    const el = document.createElement("div");
    document.body.append(el);
    Object.defineProperty(el, "offsetWidth", { value: 200, configurable: true });
    Object.defineProperty(el, "offsetLeft", { value: 0, configurable: true });
    el.setPointerCapture = () => {};
    el.hasPointerCapture = () => false;
    el.releasePointerCapture = () => {};
    return new DraggablePanel({ element: el, storageKey });
}

function pointer(type, x, y, id = 1) {
    const e = new MouseEvent(type, { bubbles: true, button: 0, clientX: x, clientY: y });
    Object.defineProperty(e, "pointerId", { value: id });
    return e;
}

beforeEach(() => {
    document.body.innerHTML = "";
    localStorage.clear();
});

describe("可拖动面板", () => {
    it("小于阈值的位移视为轻点，不保存位置", () => {
        const panel = makePanel();
        panel.element.dispatchEvent(pointer("pointerdown", 10, 10));
        panel.element.dispatchEvent(pointer("pointermove", 12, 11));
        panel.element.dispatchEvent(pointer("pointerup", 12, 11));
        expect(panel.position).toBeNull();
        expect(localStorage.getItem("vistrel_hud_pos")).toBeNull();
    });

    it("拖拽超过阈值后夹取到视口内并持久化", () => {
        const panel = makePanel();
        panel.element.dispatchEvent(pointer("pointerdown", 10, 10));
        panel.element.dispatchEvent(pointer("pointermove", 90, 70));
        panel.element.dispatchEvent(pointer("pointerup", 90, 70));
        expect(JSON.parse(localStorage.getItem("vistrel_hud_pos"))).toEqual({ left: 80, top: 60 });
        expect(panel.element.style.transform).toContain("translate(80px, 60px)");
    });

    it("构造时从持久化位置恢复", () => {
        localStorage.setItem("vistrel_hud_pos", JSON.stringify({ left: 123, top: 45 }));
        const panel = makePanel();
        expect(panel.position).toEqual({ left: 123, top: 45 });
        expect(panel.element.style.transform).toContain("translate(123px, 45px)");
    });

    it("moveTo 夹取到视口范围内", () => {
        const panel = makePanel(null);
        panel.moveTo(-50, 99999);
        expect(panel.position.left).toBe(0);
        expect(panel.position.top).toBe(Math.max(0, window.innerHeight - panel.element.offsetHeight));
    });

    it("收起态轻点展开，且收起幂等", () => {
        const panel = makePanel(null);
        panel.setCollapsed(true);
        expect(panel.element.classList.contains("is-collapsed")).toBe(true);
        panel.setCollapsed(true);
        panel.element.dispatchEvent(pointer("pointerdown", 10, 10));
        panel.element.dispatchEvent(pointer("pointerup", 10, 10));
        expect(panel.collapsed).toBe(false);
        expect(panel.element.classList.contains("is-collapsed")).toBe(false);
    });
});
