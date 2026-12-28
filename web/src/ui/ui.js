import { BPP_TIERS, FIT_MODES, parseCodecToken, resolveAutoCodec } from "../streaming/protocol.js";
import { describeOpenH264Status, fetchOpenH264Status, installOpenH264 } from "../streaming/openh264.js";
import { MetricRow, StatusDot, Modal, DiscreteSlider, Button } from "./components.js";
import { DraggablePanel } from "./draggable-panel.js";
import { copyTextWithFallback, downloadBlob, openExternalUrl } from "../utils.js";
import { dismiss, notice, pin, toast, unpin } from "./notice.js";
import { computeViewportSize, resolveFrameGeometry } from "./video-geometry.js";

const VISTREL_HUD_KEY = "vistrel_hud_pos";
// 上次的画质档位、显示适配与编码偏好：几何与帧率归服务端内容推导，客户端只保留这些偏好
const VISTREL_PROFILE_KEY = "vistrel_profile";
// 解锁后的常驻提示文案：常驻槽位归 notice 模块所有，被一次性提示遮蔽后自动放回
const LOCK_HINT_TEXT = "点击画面锁定鼠标";

/** 读取上次的偏好；旧版含 width/height/fps 的存档只取偏好字段 */
function readProfilePreference() {
    try {
        const raw = localStorage.getItem(VISTREL_PROFILE_KEY);
        if (!raw) return null;
        const saved = JSON.parse(raw);
        const pref = {};
        if (typeof saved.bpp === "number") pref.bpp = saved.bpp;
        if (typeof saved.fitMode === "string") pref.fitMode = saved.fitMode;
        // 编码偏好按线上词汇形状宽松校验（陈旧值会在收到回执后重置为自动）
        if (typeof saved.encoder === "string" && /^[a-z0-9_]+$/.test(saved.encoder)) {
            pref.encoder = saved.encoder;
        }
        if (typeof saved.codec === "string" && /^[a-z0-9]+$/.test(saved.codec)) {
            pref.codec = saved.codec;
        }
        return Object.keys(pref).length > 0 ? pref : null;
    } catch (_) {
        return null;
    }
}

/**
 * 状态点的简短文案，完整描述走 title 悬浮提示
 */
const STATUS_LABELS = {
    connecting: "连接中",
    connected: "已连接",
    disconnected: "重试中",
    rejected: "已拒绝",
    closed: "已关闭",
};

/** 状态名到色点级别的映射：级别由 CSS 的 `.status-dot.is-*` 给出 */
const STATUS_LEVELS = {
    connecting: "is-info",
    connected: "is-ok",
    disconnected: "is-warn",
    rejected: "is-dead",
    closed: "is-dead",
};

/** codec 展示标签（HUD 徽标用） */
function codecLabel(codec) {
    if (codec === "av1") return "AV1";
    if (codec === "h265") return "H.265";
    if (codec === "h264") return "H.264";
    if (codec === "vp9") return "VP9";
    if (codec === "vp8") return "VP8";
    return "未知";
}

/** 编码后端展示标签 */
function backendLabel(backend) {
    if (backend === "nvenc") return "NVENC";
    if (backend === "vulkan_video") return "Vulkan Video";
    if (backend === "software") return "软编";
    return "--";
}

/**
 * 下载文件：携带会话访问令牌拉取受保护下载路径并以指定文件名保存
 *
 * @param {string} url 同源受保护下载路径
 * @param {string} name 下载文件名
 * @param {string|null} token 会话访问令牌
 * @param {{fetchImpl?: typeof fetch, saveBlob?: (blob: Blob, filename: string) => void}} [deps]
 * @returns {Promise<boolean>} 成功为 true；HTTP 失败、网络异常或读取失败为 false
 */
export async function downloadFile(url, name, token, deps) {
    const { fetchImpl = fetch, saveBlob = downloadBlob } = deps || {};
    try {
        const response = await fetchImpl(url, {
            cache: "no-store",
            headers: token ? { Authorization: `Bearer ${token}` } : {},
        });
        if (!response.ok) return false;
        const blob = await response.blob();
        saveBlob(blob, name);
        return true;
    } catch (_) {
        return false;
    }
}

/**
 * Vistrel Web Client UI 与交互管理
 */
export class UIManager {
    constructor() {
        this.video = document.getElementById("remoteVideo");
        this.videoViewportElement = document.getElementById("videoViewport");
        // 显示几何由 Answer 初值与推送更新给出；解码帧可能因编码对齐更大
        this.displayWidth = 0;
        this.displayHeight = 0;
        this.video.addEventListener("resize", () => this.handleVideoResize());
        // 可见区尺寸随窗口变化，显示视口的 contain/cover 布局必须跟着重算
        window.addEventListener("resize", () => this.updateVideoGeometry());
        this.audio = document.getElementById("remoteAudio");
        this.videoContainer = document.getElementById("video-container");
        // 输入汇聚点：边内 DOM 属游戏，边外一律视为页面 UI
        this.gameSurface = document.getElementById("game-surface");
        this.overlay = document.getElementById("overlay");
        this.statusDot = new StatusDot(document.getElementById("hudStatus"));
        this.setStatus("connecting");
        this.netDiag = document.getElementById("netDiag");
        // 指标行：标签格静态，值由调用方算好推入
        this.metrics = new MetricRow(document.getElementById("hudMetrics"), {
            quality: { label: "画质" },
            codec: { label: "Codec" },
            backend: { label: "编码后端" },
            rtt: { label: "RTT", value: "-- ms", minCh: 5 },
            fps: { label: "帧率", value: "-- FPS", minCh: 5 },
        });

        // 弹窗可见性向输入层推式通知：任一遮罩翻转后统一派生「是否有弹窗」，仅在整层翻转时通知
        this.modalChangeCallback = null;
        this.modalVisibleNotified = false;
        const onModalChange = () => this.syncModalVisibility();
        // 卡片壳层由 Modal 生成，表单与富文本段落留在 index.html 的模板里，克隆后作为 content 插入
        this.modals = {
            password: new Modal({
                id: "passwordModal",
                eyebrow: "Vistrel",
                title: "访问认证",
                desc: ["输入服务端配置的访问密码，以接入游戏画面与键鼠控制。"],
                content: this.cloneTemplate("passwordBodyTpl"),
                // 法律声明入口：非认证动作，用 bare 变体当文字链接放在卡片底部
                footer: new Button({
                    id: "aboutFromAuthBtn",
                    text: "关于 Vistrel 与法律声明",
                    variant: "bare",
                    size: "xs",
                    onClick: () => this.showAboutModal(),
                }).getElement(),
                actions: [{ label: "进入游戏", primary: true, onClick: () => this.submitPassword() }],
                onChange: onModalChange,
            }),
            kicked: new Modal({
                id: "kickedModal",
                eyebrow: "会话已中断",
                title: "连接已断开",
                desc: ["当前游戏会话已在其他窗口或设备接入。"],
                actions: [{ label: "重新连接", onClick: () => this.reconnect() }],
                actionsAlignCenter: true,
                onChange: onModalChange,
            }),
            rejected: new Modal({
                id: "rejectedModal",
                eyebrow: "协商失败",
                title: "连接被拒绝",
                content: this.cloneTemplate("rejectedBodyTpl"),
                actions: [{ label: "重试", primary: true, onClick: () => this.reconnect() }],
                actionsAlignCenter: true,
                onChange: onModalChange,
            }),
            about: new Modal({
                id: "aboutModal",
                eyebrow: "Vistrel",
                title: "关于与法律声明",
                content: this.cloneTemplate("aboutBodyTpl"),
                actions: [{ label: "关闭", onClick: () => this.hideAboutModal() }],
                closeOnBackdrop: true,
                onChange: onModalChange,
            }),
            settings: new Modal({
                id: "settingsModal",
                title: "设置",
                content: this.cloneTemplate("settingsBodyTpl"),
                actions: [{ label: "关闭", onClick: () => this.hideSettingsModal() }],
                closeOnBackdrop: true,
                onChange: onModalChange,
            }),
        };

        this.passwordSubmitHandler = null;
        this.reconnectHandler = null;
        this.passwordInput = document.getElementById("passwordInput");
        this.passwordError = document.getElementById("passwordError");
        this.submitPasswordBtn = this.modals.password.buttons[0];
        this.rejectedReason = this.modals.rejected.element.querySelector("#rejectedReason");

        // 页面里的按钮统一包成 Button：状态、无障碍属性与就地提示都只在 button.js 里改 DOM
        this.hudActions = document.getElementById("hudActions");
        this.recordBtn = new Button({
            id: "recordBtn",
            text: "开始录制",
            tooltip: "录制",
            size: "sm",
            variant: "ghost",
        });
        this.clipBtn = new Button({ text: "回放", tooltip: "回放", size: "sm", variant: "ghost" });
        this.replayToggle = new Button({ id: "replayToggle" });
        this.settingsBtn = new Button({
            id: "settingsBtn",
            tooltip: "设置",
            size: "sm",
            variant: "ghost",
            shape: "square",
            icon: "/icons/settings.svg",
            onClick: () => this.showSettingsModal(),
        });
        this.settingsBtn.getElement().style.marginLeft = "auto";
        this.aboutBtn = new Button({
            tooltip: "关于",
            size: "sm",
            variant: "ghost",
            shape: "square",
            icon: "/icons/about.svg",
            onClick: () => this.showAboutModal(),
        });
        this.hudActions.append(
            this.recordBtn.getElement(),
            this.clipBtn.getElement(),
            this.settingsBtn.getElement(),
            this.aboutBtn.getElement(),
        );

        this.profileChangeCallback = null;

        // 档位表就是唯一事实源：数量、刻度文案、当前值标签全由 DiscreteSlider 派生，松手才提交
        // 滑条挂在设置弹窗卡片里（模板克隆时已插入卡片）。
        // 分辨率与帧率控件已退役：几何与帧率由游戏实例决定，客户端只保留 BPP 与显示适配
        const qualityHost = this.modals.settings.element.querySelector("#qualityControls");
        this.fitModeSlider = new DiscreteSlider({
            host: qualityHost,
            label: "显示模式",
            options: FIT_MODES,
            value: FIT_MODES[0], // 默认包含（letterbox）
            format: (mode) => mode.label,
            onCommit: () => this.applyFitMode(),
        });
        this.bppSlider = new DiscreteSlider({
            host: qualityHost,
            label: "画质档位",
            options: BPP_TIERS,
            value: BPP_TIERS[0], // 默认 0.10
            format: (bpp) => bpp.toFixed(2),
            tickLabel: (bpp) => (bpp === BPP_TIERS[0] || bpp === BPP_TIERS[BPP_TIERS.length - 1] ? bpp.toFixed(2) : ""),
            onCommit: () => this.notifyProfileChange(),
        });

        // 编码偏好选择器：选项由协商回执填充，回执前禁用；变更存偏好、重连生效（HUD 徽标为实际值）
        this.encoderOptions = null;
        this.encoderPref = "auto";
        this.codecPref = "auto";
        this.encoderSelect = this.modals.settings.element.querySelector("#encoderBackendSelect");
        this.codecSelect = this.modals.settings.element.querySelector("#codecSelect");
        this.renderEncoderOptions();
        this.renderCodecOptions();
        this.encoderSelect.addEventListener("change", () => {
            this.encoderPref = this.encoderSelect.value;
            this.renderCodecOptions();
            this.saveProfilePreference();
            this.refreshOpenH264Panel();
        });
        this.codecSelect.addEventListener("change", () => {
            this.codecPref = this.codecSelect.value;
            this.saveProfilePreference();
            this.refreshOpenH264Panel();
        });

        this.restoreProfilePreference();
        this.initOpenH264Panel();
        this.initHudPanel();
    }

    /* ---------------- OpenH264 编码库安装 ---------------- */

    initOpenH264Panel() {
        const root = this.modals.settings.element;
        this.openH264 = {
            block: root.querySelector("#openh264Block"),
            status: root.querySelector("#openh264Status"),
            lead: root.querySelector("#openh264Lead"),
            actions: root.querySelector("#openh264Actions"),
            downloadLink: root.querySelector("#openh264DownloadLink"),
            uploadLabel: root.querySelector("#openh264UploadLabel"),
            fileInput: root.querySelector("#openh264FileInput"),
            hint: root.querySelector("#openh264Hint"),
        };
        this.openH264TokenProvider = null;
        /** 最近一次成功的状态响应；选择器变化时据此重渲染，不重复请求 */
        this.openH264Status = null;
        if (this.openH264.fileInput) {
            this.openH264.fileInput.addEventListener("change", () => {
                const file = this.openH264.fileInput.files?.[0];
                this.handleOpenH264File(file);
            });
        }
        this.updateOpenH264Visibility();
    }

    /**
     * 编码后端归一化：能力清单已知时，不在清单内的偏好按自动处理。
     * 清单未到（首次连接）时保留持久化值，协商被拒后由上层自动重试兜底；持久化值本身不被改写
     */
    effectiveEncoder() {
        if (this.encoderPref === "auto" || !this.encoderOptions) return this.encoderPref;
        return this.encoderOptions.some((b) => b.kind === this.encoderPref) ? this.encoderPref : "auto";
    }

    /**
     * 当前偏好下的有效 codec：手动值须被选中后端支持，否则按自动解析。
     * 与 effectiveEncoder 同语义：清单未知时保留持久化值
     */
    effectiveCodec() {
        if (!this.encoderOptions) return this.codecPref;
        const backend = this.encoderOptions.find((b) => b.kind === this.effectiveEncoder()) ?? this.encoderOptions[0];
        const supported = new Set((backend?.codecs ?? []).map(parseCodecToken));
        if (this.codecPref !== "auto" && supported.has(this.codecPref)) return this.codecPref;
        return resolveAutoCodec(backend?.codecs, this.browserDecodableCodecs());
    }

    /** 面板可见条件：服务端能力清单含软编、选中软编且实际 codec 为 H.264（自动解析到或手动选择） */
    isOpenH264PanelVisible() {
        const softwareOffered = this.encoderOptions?.some((b) => b.kind === "software");
        return !!softwareOffered && this.encoderPref === "software" && this.effectiveCodec() === "h264";
    }

    /** 仅切换安装区块的显隐；状态取用与渲染由 {@link #refreshOpenH264Panel} 负责 */
    updateOpenH264Visibility() {
        const els = this.openH264;
        if (!els?.block) return;
        els.block.hidden = !this.isOpenH264PanelVisible();
    }

    /** 选择器变化后：可见时用缓存状态重渲染，从未取过状态才发请求 */
    refreshOpenH264Panel() {
        this.updateOpenH264Visibility();
        if (!this.modals.settings.visible || !this.isOpenH264PanelVisible()) return;
        if (this.openH264Status) {
            this.renderOpenH264(this.openH264Status);
        } else {
            this.refreshOpenH264();
        }
    }

    /** 注入当前会话访问令牌读取函数（设置面板的安装操作统一携带它的 Bearer 凭据） */
    bindAuthTokenProvider(provider) {
        this.openH264TokenProvider = provider;
    }

    currentAuthToken() {
        try {
            return this.openH264TokenProvider ? this.openH264TokenProvider() : null;
        } catch (_) {
            return null;
        }
    }

    /** 设置状态徽标文案与色调（pending / ok / warn / error / muted） */
    setOpenH264Status(text, tone = "muted") {
        const els = this.openH264;
        if (!els?.status) return;
        els.status.textContent = text;
        els.status.dataset.tone = tone;
    }

    /** 设置提示文案，空串时收起该行避免占位 */
    setOpenH264Hint(text) {
        const els = this.openH264;
        if (!els?.hint) return;
        els.hint.textContent = text || "";
        els.hint.hidden = !text;
    }

    /** 下载与导入仅在尚未安装且平台受支持时展示；已安装或就绪后整组收起 */
    setOpenH264ActionsVisible(visible) {
        const els = this.openH264;
        if (!els?.actions) return;
        els.actions.hidden = !visible;
        if (els.lead) els.lead.hidden = !visible;
        if (!visible) els.downloadLink.hidden = true;
    }

    /** 查询并渲染安装状态；令牌缺失时只提示，不发请求 */
    async refreshOpenH264() {
        const els = this.openH264;
        if (!els?.status) return;
        this.setOpenH264Status("检测中…", "pending");
        this.setOpenH264Hint("");
        this.setOpenH264ActionsVisible(false);
        this.setOpenH264InputEnabled(false);
        const token = this.currentAuthToken();
        if (!token) {
            this.openH264Status = null;
            this.setOpenH264Status("未认证", "muted");
            this.setOpenH264Hint("连接并完成认证后，可在此安装软件编码库。");
            this.updateOpenH264Visibility();
            return;
        }
        const result = await fetchOpenH264Status(token);
        if (!result.ok) {
            this.openH264Status = null;
            const unauthorized = result.code === "unauthorized";
            this.setOpenH264Status(unauthorized ? "未认证" : "状态未知", unauthorized ? "warn" : "error");
            this.setOpenH264Hint(result.message);
            this.updateOpenH264Visibility();
            return;
        }
        this.openH264Status = result;
        this.ensureSoftwareBackend(result);
        this.updateOpenH264Visibility();
        this.renderOpenH264(result);
    }

    /** 服务端启用软编且平台受支持时，把 software 条目并入能力清单；Answer 到达后由真实清单覆盖 */
    ensureSoftwareBackend(status) {
        if (!describeOpenH264Status(status).supported || !status.enabled) return;
        if (this.encoderOptions?.some((b) => b.kind === "software")) return;
        this.encoderOptions = [...(this.encoderOptions ?? []), { kind: "software", codecs: ["H264"], gpu: "" }];
        this.renderEncoderOptions();
        this.renderCodecOptions();
    }

    /** 渲染服务端返回的安装状态与平台对应的官方下载入口 */
    renderOpenH264(data) {
        const els = this.openH264;
        const summary = describeOpenH264Status(data);
        this.setOpenH264Status(summary.statusText, summary.tone);
        this.setOpenH264Hint(summary.hint);
        this.setOpenH264ActionsVisible(summary.showActions);
        if (summary.showActions && data.downloadUrl) {
            els.downloadLink.href = data.downloadUrl;
            els.downloadLink.hidden = false;
        }
        this.setOpenH264InputEnabled(summary.showActions && !!this.currentAuthToken());
    }

    setOpenH264InputEnabled(enabled) {
        const els = this.openH264;
        if (!els) return;
        if (els.fileInput) {
            els.fileInput.disabled = !enabled;
            if (enabled) els.fileInput.value = "";
        }
        els.uploadLabel?.classList.toggle("is-disabled", !enabled);
    }

    /** 选定文件后上传：成功刷新状态，失败就地保留原因 */
    async handleOpenH264File(file) {
        if (!file) return;
        const token = this.currentAuthToken();
        if (!token) {
            await this.refreshOpenH264();
            return;
        }
        this.setOpenH264Status("上传中…", "pending");
        this.setOpenH264Hint(`正在上传 ${file.name}…`);
        this.setOpenH264InputEnabled(false);
        const result = await installOpenH264(token, file);
        if (result.ok) {
            this.showToast(result.restartRequired ? "OpenH264 已安装，重启游戏后生效" : "OpenH264 已就绪");
            await this.refreshOpenH264();
            return;
        }
        if (result.code === "unauthorized") {
            await this.refreshOpenH264();
            return;
        }
        this.setOpenH264Status("安装失败", "error");
        this.setOpenH264Hint(result.message || "安装失败");
        this.setOpenH264InputEnabled(true);
    }

    initHudPanel() {
        this.hud = document.getElementById("hud");
        if (!this.hud) return;

        this.hudToggle = new Button({
            id: "hudToggle",
            icon: "/icons/collapse.svg",
            onClick: () => this.hudPanel.toggle(),
        });

        // 收起/展开的几何与轻点展开全归组件，这里只管按钮的点击入口
        this.hudPanel = new DraggablePanel({
            element: this.hud,
            storageKey: VISTREL_HUD_KEY,
        });
    }

    bindProfileChange(callback) {
        this.profileChangeCallback = callback;
    }

    notifyProfileChange() {
        this.saveProfilePreference();
        if (this.profileChangeCallback) {
            this.profileChangeCallback(this.bppSlider.value);
        }
    }

    /** 偏好跨会话保持：BPP、显示适配与编码偏好属于客户端；协商回执不覆盖它们 */
    saveProfilePreference() {
        try {
            localStorage.setItem(
                VISTREL_PROFILE_KEY,
                JSON.stringify({
                    bpp: this.curBpp,
                    fitMode: this.fitMode,
                    encoder: this.encoderPref,
                    codec: this.codecPref,
                }),
            );
        } catch (_) {
            // 隐私模式下写入失败，仅本次会话内生效
        }
    }

    /** 当前是否有非自动的编码偏好（编码后端或 Codec） */
    hasCustomEncodingPreferences() {
        return this.encoderPref !== "auto" || this.codecPref !== "auto";
    }

    /** 恢复上次的偏好；存档缺失或形状不符保持默认 */
    restoreProfilePreference() {
        const saved = readProfilePreference();
        if (!saved) return;
        if (typeof saved.bpp === "number") this.selectBpp(saved.bpp);
        if (typeof saved.fitMode === "string") {
            const mode = FIT_MODES.find((m) => m.value === saved.fitMode);
            if (mode) this.fitModeSlider.select(mode);
        }
        if (typeof saved.encoder === "string") this.encoderPref = saved.encoder;
        if (typeof saved.codec === "string") this.codecPref = saved.codec;
        this.renderEncoderOptions();
        this.renderCodecOptions();
        this.applyFitMode();
    }

    /* ---------------- 编码偏好选择器 ---------------- */

    /** 编码后端偏好（线上词汇或 "auto"），会话建连时现读 */
    get encoderPreference() {
        return this.encoderPref;
    }

    /** Codec 偏好（token 或 "auto"），现读语义同 encoderPreference */
    get codecPreference() {
        return this.codecPref;
    }

    /** 串流偏好束（设置面板的持久化选择）：offer/settings 载荷的单一来源；
     *  视口上限与显示适配是即时测量/纯呈现，不属偏好 */
    get streamPreferences() {
        return {
            bpp: this.curBpp,
            encoder: this.effectiveEncoder(),
            codec: this.effectiveCodec(),
        };
    }

    /**
     * 协商回执的能力清单 → 选择器可选值，随后启用
     *
     * <p>已存偏好不在清单内时只在界面上回退显示「自动」，不改写偏好本身：偏好是用户的
     * 持久化选择，一次能力裁剪（或协商被拒后的临时自动重试）不应把它抹掉。
     *
     * @param {Array<{kind: string, codecs: string[]}>} backends answer 携带的能力清单
     */
    setEncoderOptions(backends) {
        if (!Array.isArray(backends)) return;
        const options = backends.filter(
            (b) => b && typeof b.kind === "string" && Array.isArray(b.codecs) && b.codecs.length > 0,
        );
        if (options.length === 0) return;
        this.encoderOptions = options;
        this.renderEncoderOptions();
        this.renderCodecOptions();
        this.refreshOpenH264Panel();
    }

    /** 编码后端选项表：自动 + 回执清单；回执未到前只有自动且禁用 */
    renderEncoderOptions() {
        const options = [{ value: "auto", label: "自动" }];
        for (const backend of this.encoderOptions ?? []) {
            options.push({ value: backend.kind, label: backendLabel(backend.kind) });
        }
        // 陈旧偏好只在拿到真实清单后校验：回执未到时保持持久化值不动；
        // 不在清单内只回退显示值（fillSelect 落回自动），不写回 encoderPref
        this.fillSelect(this.encoderSelect, options, this.encoderPref, !this.encoderOptions);
    }

    /** Codec 选项表：自动 + 选中后端的能力 ∩ 浏览器解码能力（解不动的直接隐藏） */
    renderCodecOptions() {
        const decodable = this.browserDecodableCodecs();
        const backend = this.encoderOptions?.find((b) => b.kind === this.encoderPref);
        const seen = new Set();
        const options = [{ value: "auto", label: "自动" }];
        for (const wireName of backend?.codecs ?? []) {
            const token = parseCodecToken(wireName);
            // 解码能力探测失败按全可解码处理；同一 token（AVC1/h264 等拼写）只留一项
            if (decodable && !decodable.has(token)) continue;
            if (seen.has(token)) continue;
            seen.add(token);
            options.push({ value: token, label: codecLabel(token) });
        }
        // 同 renderEncoderOptions：不可用只影响显示，不改写持久化偏好
        this.fillSelect(this.codecSelect, options, this.codecPref, !this.encoderOptions);
    }

    /** 浏览器可解码 token 集合；RTCRtpReceiver 能力不可用时返回 null（不设限） */
    browserDecodableCodecs() {
        try {
            const caps = RTCRtpReceiver.getCapabilities?.("video");
            if (!caps?.codecs) return null;
            const tokens = new Set();
            for (const codec of caps.codecs) {
                if (typeof codec.mimeType === "string") tokens.add(parseCodecToken(codec.mimeType));
            }
            return tokens;
        } catch (_) {
            return null;
        }
    }

    /** 填充选项并回挂当前值；disabled 表示「回执未到，暂不可选」 */
    fillSelect(select, options, current, disabled) {
        select.replaceChildren(
            ...options.map((opt) => {
                const el = document.createElement("option");
                el.value = opt.value;
                el.textContent = opt.label;
                return el;
            }),
        );
        select.value = options.some((opt) => opt.value === current) ? current : "auto";
        select.disabled = disabled;
    }

    /**
     * HUD 画质徽标：画面实际可见的分辨率（显示几何；未知时退回解码帧尺寸），
     * 协商前 / 无帧时为占位符。实测帧率与编解码器由 stats 行另行展示
     */
    setStreamExtent(width, height) {
        if (width > 0 && height > 0) {
            this.metrics.quality.set(`${width}×${height}`);
        } else {
            this.metrics.quality.set("--");
        }
    }

    /** 登记当前生效的显示几何：初值随 Answer 下发，此后由服务端推送；同一几何重复到达直接忽略 */
    setDisplayGeometry(width, height) {
        const nextWidth = width > 0 ? width : 0;
        const nextHeight = height > 0 ? height : 0;
        if (nextWidth === this.displayWidth && nextHeight === this.displayHeight) return;
        this.displayWidth = nextWidth;
        this.displayHeight = nextHeight;
        this.setStreamExtent(nextWidth, nextHeight);
        this.updateVideoGeometry();
    }

    /**
     * 视频尺寸变化：重算显示视口与视频元素盒，HUD 报告显示区域而非编码尺寸。
     * 显示几何与解码尺寸各自独立更新，任一侧变化都按当下两者重算裁切比。
     */
    handleVideoResize() {
        this.updateVideoGeometry();
        if (this.displayWidth > 0 && this.displayHeight > 0) {
            this.setStreamExtent(this.displayWidth, this.displayHeight);
        } else {
            this.setStreamExtent(this.video.videoWidth, this.video.videoHeight);
        }
    }

    /**
     * 按显示几何与显示适配模式同步 DOM 尺寸：视口只承载显示区域，
     * 视频盒按「编码尺寸 / 显示尺寸」放大，右/下补齐边落到视口外被裁掉。
     */
    updateVideoGeometry() {
        const video = this.video;
        const viewport = this.videoViewportElement;
        const surface = this.gameSurface;
        if (!video || !viewport || !surface) return;

        const geometry = resolveFrameGeometry(
            video.videoWidth,
            video.videoHeight,
            this.displayWidth,
            this.displayHeight,
        );
        const surfaceRect = surface.getBoundingClientRect();
        const size =
            geometry &&
            computeViewportSize(
                surfaceRect.width,
                surfaceRect.height,
                geometry.displayWidth,
                geometry.displayHeight,
                this.fitMode,
            );
        if (!size) {
            viewport.style.width = "0px";
            viewport.style.height = "0px";
            return;
        }
        viewport.style.width = `${size.width}px`;
        viewport.style.height = `${size.height}px`;
        video.style.width = `${size.width * geometry.scaleX}px`;
        video.style.height = `${size.height * geometry.scaleY}px`;
    }

    get fitMode() {
        return this.fitModeSlider.value.value;
    }

    get curBpp() {
        return this.bppSlider.value;
    }

    /** 显示适配只改浏览器内呈现（显示视口布局），绝不触达编码帧 */
    applyFitMode() {
        this.updateVideoGeometry();
        this.saveProfilePreference();
    }

    /**
     * 可见画面区的物理像素上限（CSS × DPR，服务端零换算）：取显示视口与汇聚点的交集，
     * letterbox 与 cover/none 的溢出都不计入；首帧前视口未布局，按汇聚点上报。
     */
    videoViewport() {
        const viewport = this.videoViewportElement;
        const surface = this.gameSurface;
        if (!surface) return null;
        const surfaceRect = surface.getBoundingClientRect();
        const viewportRect = viewport ? viewport.getBoundingClientRect() : null;
        const rect = viewportRect && viewportRect.width > 0 && viewportRect.height > 0 ? viewportRect : surfaceRect;
        const left = Math.max(rect.left, surfaceRect.left);
        const top = Math.max(rect.top, surfaceRect.top);
        const right = Math.min(rect.left + rect.width, surfaceRect.left + surfaceRect.width);
        const bottom = Math.min(rect.top + rect.height, surfaceRect.top + surfaceRect.height);
        const dpr = window.devicePixelRatio || 1;
        const width = Math.round((right - left) * dpr);
        const height = Math.round((bottom - top) * dpr);
        if (width <= 0 || height <= 0) return null;
        return { width, height };
    }

    /** 回包/存档里的画质值按百分数就近对齐滑杆档位 */
    selectBpp(bpp) {
        if (typeof bpp !== "number") return;
        const hundredths = Math.round(bpp * 100);
        const option = BPP_TIERS.find((v) => Math.round(v * 100) === hundredths);
        if (option !== undefined) this.bppSlider.select(option);
    }

    setStatus(state) {
        this.statusDot.set(STATUS_LEVELS[state] || "is-info", STATUS_LABELS[state] || "未知");
    }

    setCodec(codec) {
        if (codec) this.metrics.codec.set(codecLabel(codec));
    }

    setBackend(backend) {
        if (backend) this.metrics.backend.set(backendLabel(backend));
    }

    setRtt(rttMs) {
        this.metrics.rtt.set(`${rttMs} ms`);
    }

    setFps(fps) {
        this.metrics.fps.set(`${fps} FPS`);
    }

    setNetDiag(text) {
        if (this.netDiag) {
            this.netDiag.innerText = text;
        }
    }

    /**
     * 锁定状态切换系统光标显隐：锁定后光标交给游戏画面，解锁后还给页面
     */
    updateSystemCursor(isLocked) {
        if (this.videoContainer) this.videoContainer.style.cursor = isLocked ? "none" : "default";
    }

    /**
     * 解锁提示（无 GUI 且指针未锁定）：常驻一条纯提示，点击穿透到画面即可回锁
     */
    setLockHint(visible) {
        if (visible) {
            pin(LOCK_HINT_TEXT);
        } else {
            unpin();
        }
    }

    /** 一次性动作反馈：默认 3 秒自动收起 */
    showToast(text) {
        toast(text);
    }

    /** 克隆 index.html 里的 <template>：节点交给组件插入，作者仍在 HTML 里写结构 */
    cloneTemplate(id) {
        const template = document.getElementById(id);
        return template ? template.content.cloneNode(true) : null;
    }

    showPasswordModal(errorMsg) {
        this.modals.password.show();
        if (this.passwordInput) this.passwordInput.value = "";
        if (this.passwordError) {
            if (errorMsg) {
                this.passwordError.innerText = errorMsg;
                this.passwordError.style.display = "block";
            } else {
                this.passwordError.style.display = "none";
                this.passwordError.innerText = "";
            }
        }
        if (this.submitPasswordBtn) {
            this.submitPasswordBtn.setDisabled(false);
            this.submitPasswordBtn.setText("进入游戏");
        }
        setTimeout(() => {
            if (this.passwordInput) this.passwordInput.focus();
        }, 50);
    }

    hidePasswordModal() {
        this.modals.password.hide();
        if (this.passwordError) {
            this.passwordError.style.display = "none";
            this.passwordError.innerText = "";
        }
    }

    /** 无法自动恢复的协商拒绝：收起密码弹窗，展示原因并等待手动重试 */
    showRejectedModal(message) {
        this.modals.password.hide();
        if (this.rejectedReason) this.rejectedReason.textContent = message || "协商被拒绝";
        this.modals.rejected.show();
    }

    showSettingsModal() {
        this.modals.settings.show();
        // 打开时即查询状态：它决定软编条目是否可选，也驱动安装区块的显隐
        this.refreshOpenH264();
    }

    showAboutModal() {
        this.modals.about.show();
    }

    hideAboutModal() {
        this.modals.about.hide();
    }

    hideSettingsModal() {
        this.modals.settings.hide();
    }
    bindPasswordSubmit(onSubmit) {
        this.passwordSubmitHandler = onSubmit;
        if (this.passwordInput) {
            this.passwordInput.addEventListener("keydown", (e) => {
                if (e.key === "Enter") this.submitPassword();
            });
        }
    }

    /** 密码提交：空值就地报错，否则按钮挂起并交给外部提交 */
    submitPassword() {
        const code = this.passwordInput ? this.passwordInput.value.trim() : "";
        if (!code) {
            if (this.passwordError) {
                this.passwordError.innerText = "请输入访问密码";
                this.passwordError.style.display = "block";
            }
            return;
        }
        if (this.submitPasswordBtn) {
            this.submitPasswordBtn.setDisabled(true);
            this.submitPasswordBtn.setText("连接中...");
        }
        if (this.passwordSubmitHandler) this.passwordSubmitHandler(code);
    }

    bindReconnect(onReconnect) {
        this.reconnectHandler = onReconnect;
    }

    /** 重新连接：先收起打断弹窗再交给外部重建会话 */
    reconnect() {
        this.modals.kicked.hide();
        this.modals.rejected.hide();
        if (this.reconnectHandler) this.reconnectHandler();
    }

    setRecordAvailability(supported, connected) {
        this.recordBtn.setDisabled(!(supported && connected));
        this.recordBtn.setTooltip(!supported ? "当前浏览器不支持 MP4 录制" : !connected ? "连接建立后可录制" : "");
    }

    setRecordState(active, text) {
        this.recordBtn.setText(active ? "停止录制" : "开始录制");
        this.recordBtn.setActive(active);
        // 录制时长与体积留在按钮悬浮提示上；禁用态的提示语由 setRecordAvailability 管
        if (active) this.recordBtn.setTooltip(text ? `停止录制并保存（${text}）` : "停止录制并保存");
        else if (!this.recordBtn.disabled) this.recordBtn.setTooltip("");
    }

    bindRecordToggle(onToggle) {
        this.recordBtn.bindClick(() => onToggle());
    }

    /* ---------------- 回放剪辑 ---------------- */

    setReplayToggle(on) {
        this.replayToggle.setActive(on);
    }

    bindReplayToggle(onToggle) {
        this.replayToggle.bindClick(() => onToggle());
    }

    bindClipSave(onSave) {
        this.clipBtn.bindClick(() => onSave());
    }

    setClipAvailability(active, reason) {
        this.clipBtn.setDisabled(!active);
        this.clipBtn.setTooltip(reason || "保存最近 60 秒画面与声音为 MP4");
    }

    /** 任一遮罩可见即视为有弹窗：每次现算，读取不依赖缓存 */
    isAnyModalVisible() {
        return Object.values(this.modals).some((modal) => modal.visible);
    }

    /** 遮罩自身翻转后统一派生整层状态，仅在真实翻转时通知输入层一次 */
    syncModalVisibility() {
        const anyVisible = this.isAnyModalVisible();
        if (anyVisible === this.modalVisibleNotified) return;
        this.modalVisibleNotified = anyVisible;
        if (this.modalChangeCallback) this.modalChangeCallback(anyVisible);
    }

    /** 订阅弹窗可见性：订阅即回放当前状态，输入层无需另行初始化 */
    bindModalChange(callback) {
        this.modalChangeCallback = callback;
        this.modalVisibleNotified = this.isAnyModalVisible();
        if (callback) callback(this.modalVisibleNotified);
    }

    /* ---------------- 游戏实例推送事件弹窗 ---------------- */

    /**
     * 展示截图已保存提示
     *
     * @param {string} name 带 vistrel- 前缀的下载文件名
     * @param {string} url 同源受保护下载路径
     */
    showScreenshotNotice(name, url) {
        this.showDownloadNotice("已保存截图", name, url);
    }

    /**
     * 展示通用下载提示：10 秒自动收起，点击「下载」立即收起并异步拉取受保护下载路径
     *
     * @param {string} title 通知卡片标题
     * @param {string} name 下载文件名
     * @param {string} url 同源受保护下载路径
     */
    showDownloadNotice(title, name, url) {
        notice({
            title: title || "文件下载",
            text: name,
            timeoutMs: 10000,
            actions: [
                {
                    label: "下载",
                    onClick: async () => {
                        dismiss();
                        const ok = await downloadFile(url, name, this.currentAuthToken());
                        if (!ok) {
                            this.showToast("下载失败：认证失效或文件已被移除");
                        }
                    },
                },
            ],
        });
    }

    /**
     * 展示游戏实例推送的事件卡片（默认顶部居中）：新卡片替换旧卡片，超时自动消退
     * 复制结果用按钮文案就地反馈，卡片内容不因复制而消失
     *
     * @param {string} kind 'url' 链接+打开；'clipboard' 可整段选中的文本+复制
     * @param {string} value 链接地址 / 文本内容
     * @param {{title?: string, timeoutMs?: number}} [opts] 覆盖默认标题与展示时长（timeoutMs<=0 常驻）
     */
    showNoticeCard(kind, value, opts) {
        const options = opts || {};
        const timeoutMs = options.timeoutMs ?? 10000;
        if (kind === "url") {
            notice({
                title: options.title || "游戏内链接",
                text: value,
                timeoutMs,
                actions: this.openUrlAction(),
            });
            return;
        }
        notice({
            title: options.title || "复制到剪贴板",
            text: value,
            multiline: true,
            timeoutMs,
            actions: this.copyAction(),
        });
    }

    /** 打开链接：点击即真实 user gesture，被浏览器拦截时落到可手动复制的卡片 */
    openUrlAction() {
        return [
            {
                label: "打开链接",
                onClick: (_title, url) => {
                    if (!openExternalUrl(url)) {
                        this.showManualCopyCard(url);
                    }
                },
            },
        ];
    }

    /** 复制动作：目标文本由通知在回调时回传，这里不闭包捕获内容 */
    copyAction() {
        return [
            {
                label: "复制",
                onClick: (_title, text) =>
                    copyTextWithFallback(
                        text,
                        () => this.showToast("已复制到浏览器剪贴板"),
                        () => this.showManualCopyCard(text),
                    ),
            },
        ];
    }

    /** 两条写入路径都不可行：常驻卡片，让用户在只读文本框里手动选中 */
    showManualCopyCard(text) {
        notice({
            title: "复制失败，请手动选中复制",
            text,
            multiline: true,
            timeoutMs: 0,
        });
    }
}
