//! 跨平台硬件视频编码子域 (Hardware Video Encoding Subsystem)
//!
//! 统一封装 NVIDIA NVENC 与 Vulkan Video 硬件编码后端，提供硬件能力快照
//! `hardware_caps`；全后端约定（含软编）见 [`crate::encode::backend`]，
//! 策略层门面见 `encode::encoder`。

pub(crate) mod nvenc;
pub(crate) mod slots;
pub(crate) mod vulkan;

pub use slots::{FLAT_STRIDE, VramSlotDescriptor};

use arc_swap::ArcSwap;
use std::sync::{Arc, LazyLock};

use crate::encode::{VideoCodec, encoder::EncodeBackendKind};

/// 硬件后端统一的 CBR 虚拟缓冲（VBV）深度（帧数）
///
/// WebRTC 实时串流要求超低延迟的码控包络：NVIDIA SDK 指南对超低延迟调优
/// 推荐最紧包络，libwebrtc 封装层同样只取 1~5 帧深度。两后端均配合
/// intra-refresh（约 0.5s 刷新一轮）、无周期性 IDR 突发，5 帧包络既有
/// 突发容忍余量，又让拥塞缓解的延迟增幅有界。NVENC 与 Vulkan Video 统一
/// 取该值，避免同一档位下两后端以不同码控深度竞争。
pub(in crate::encode::hardware) const VBV_FRAMES: u32 = 5;

/// 硬件探测结果：可用硬件后端、支持的 codec 集合与编码设备名
///
/// 线上形状由 [`BackendCapability::to_wire_json`] 单点产出，协商回执的 `backends`
/// 与诊断快照共用它。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BackendCapability {
    pub backend_type: EncodeBackendKind,
    pub supported_codecs: Vec<VideoCodec>,
    /// 显卡设备名（NVENC=CUDA 设备名，Vulkan Video=Vulkan 物理设备名）；
    /// 空串表示未知，软编不产出本结构
    pub gpu_name: String,
    /// 各 codec 的最高 level（与 [`crate::encode::profile_level`] 同域）；
    /// 查不到上限的 codec 不进入清单
    pub max_levels: Vec<(VideoCodec, u32)>,
}

impl BackendCapability {
    /// 线上形状 `{kind, codecs, gpu}`。`gpu` 恒在，未知时为空串——缺席与空串对
    /// 消费方没有区别，恒在可省掉存在性判断。
    pub(crate) fn to_wire_json(&self) -> serde_json::Value {
        serde_json::json!({
            "kind": self.backend_type.as_str(),
            "codecs": self.supported_codecs.iter().map(|c| c.as_str()).collect::<Vec<_>>(),
            "gpu": self.gpu_name,
        })
    }

    /// 该后端对指定 codec 声明的最高 level
    pub(crate) fn max_level(&self, codec: VideoCodec) -> Option<u32> {
        self.max_levels
            .iter()
            .find_map(|(supported, level)| (*supported == codec).then_some(*level))
    }
}

/// 目标后端对某 codec 声明的最高 level（与 [`crate::encode::profile_level`] 同域）
///
/// 软编固定 5.2（OpenH264 上限）；硬件必须能从探测清单取到对应 codec 的上限，
/// 缺失即报错。
pub(crate) fn level_limit(kind: EncodeBackendKind, codec: VideoCodec) -> Result<u32, String> {
    #[cfg(test)]
    if let Some(level) = test_level_limit(kind, codec) {
        return Ok(level);
    }
    match kind {
        EncodeBackendKind::Software => (codec == VideoCodec::H264)
            .then_some(52)
            .ok_or_else(|| format!("软编不支持 {codec:?}")),
        EncodeBackendKind::Nvenc | EncodeBackendKind::VulkanVideo => {
            let backends =
                hardware_backends().ok_or_else(|| "本机硬件编码能力快照尚未建立".to_string())?;
            let caps = backends
                .iter()
                .find(|cap| cap.backend_type == kind)
                .ok_or_else(|| format!("探测清单中没有 {kind:?}"))?;
            caps.max_level(codec)
                .ok_or_else(|| format!("{kind:?} 未声明 {codec:?} 的最高 level"))
        }
    }
}

/// 解析 NVENC 应使用的 CUDA 设备序号
///
/// 优先级：与 Vulkan 主设备名称对齐 > device 0。
/// 多显卡机器（核显输出 + 独显渲染）上若盲目使用 device 0，会与 Vulkan 实际使用的设备不一致，
/// 导致 dma-buf 导入失败；名称由同一份 NVIDIA 驱动提供，是可用的对齐依据。
pub(crate) fn nvenc_device_ordinal() -> i32 {
    static ORDINAL: std::sync::OnceLock<i32> = std::sync::OnceLock::new();
    *ORDINAL.get_or_init(|| {
        if nvenc::probe_cuda().is_err() {
            return 0;
        }
        let devices = nvenc::cuda::enumerate_devices();
        let fallback = devices.first().map(|d| d.ordinal).unwrap_or(0);

        // 显式覆盖优先于一切自动对齐：多卡机器上设备名可能重名，或者名字根本读不到。
        // 序号必须在驱动报告的范围内，否则 `cuDeviceGet` 会在后面失败，报错点离这里很远
        if let Ok(raw) = std::env::var("VISTREL_CUDA_DEVICE") {
            match raw.trim().parse::<i32>() {
                Ok(ordinal) if devices.iter().any(|d| d.ordinal == ordinal) => {
                    log::info!("NVENC 使用 VISTREL_CUDA_DEVICE 指定的 CUDA 设备 {ordinal}");
                    return ordinal;
                }
                _ => log::warn!(
                    "VISTREL_CUDA_DEVICE={raw} 非法（合法范围 0..{}），忽略",
                    devices.len()
                ),
            }
        }

        if devices.len() <= 1 {
            return fallback;
        }

        if let Ok(ctx) = vulkan::context::VulkanInstance::new("Vistrel") {
            let vk_name = ctx.device_name();
            if let Some(dev) = devices.iter().find(|d| d.name == vk_name) {
                log::info!(
                    "NVENC 选择 CUDA 设备 {} ({})，与 Vulkan 设备对齐",
                    dev.ordinal,
                    dev.name
                );
                return dev.ordinal;
            }
            log::warn!(
                "无法按名称对齐 CUDA 设备 (Vulkan: {})，回退 device {}；可用 VISTREL_CUDA_DEVICE 显式指定",
                vk_name,
                fallback
            );
        }
        fallback
    })
}

fn probe_nvenc_internal() -> Option<BackendCapability> {
    // 闸位覆盖整段探测会话（cuInit → 建会话 → GUID/LEVEL_MAX 查询 → 销毁），
    // 声明在最前保证最后一个释放
    #[cfg(test)]
    let _gpu_slot = testing::GpuSlot::cuda();
    // 探路 + cuInit：无 NVIDIA 驱动时在这里返回 None，不会走到 cudarc 的 panic 路径
    nvenc::ensure_cuda_init().ok()?;
    let nvenc_driver = nvenc::NvencDriver::load().ok()?;
    let ordinal = nvenc_device_ordinal();
    let cuda_ctx = nvenc::new_cuda_context(ordinal).ok()?;
    let gpu_name = nvenc::cuda::enumerate_devices()
        .into_iter()
        .find(|d| d.ordinal == ordinal)
        .map(|d| d.name)
        .unwrap_or_default();
    // 探测只在编码线程执行：显式绑定当前上下文，并保留为该线程的长期绑定
    cuda_ctx.bind_to_thread().ok()?;

    let encoder = nvenc::session_params::open_encoder(nvenc_driver, &cuda_ctx).ok()?;

    let mut guid_count = 0u32;
    let get_guid_count = nvenc_driver.api().nvEncGetEncodeGUIDCount?;
    // SAFETY: encoder 为 open_encoder 刚建立的会话句柄且此刻存活；
    // guid_count 为合法 u32 出参槽位
    let res = unsafe { get_guid_count(encoder.as_raw(), &mut guid_count) };
    if res != nvenc::ffi::NVENCSTATUS::NV_ENC_SUCCESS || guid_count == 0 {
        // 编码器随 encoder 句柄析构销毁
        return None;
    }

    let mut guids = vec![
        nvenc::ffi::GUID {
            Data1: 0,
            Data2: 0,
            Data3: 0,
            Data4: [0; 8],
        };
        guid_count as usize
    ];
    let mut fetched_count = 0u32;
    let get_guids = nvenc_driver.api().nvEncGetEncodeGUIDs?;
    // SAFETY: guids 已按驱动报告的 guid_count 预留且预填零值 GUID（bindgen 生成的
    // C POD，全零位合法），容量与之相符；fetched_count 为合法 u32 出参槽位；
    // encoder 为有效会话句柄且此刻存活
    let res = unsafe {
        get_guids(
            encoder.as_raw(),
            guids.as_mut_ptr(),
            guid_count,
            &mut fetched_count,
        )
    };
    if res != nvenc::ffi::NVENCSTATUS::NV_ENC_SUCCESS {
        return None;
    }
    guids.truncate(fetched_count as usize);

    // 探测期句柄已打开，LEVEL_MAX 每个 codec 只查一次；查不到上限的 codec 不进入可行域
    let mut supported_codecs = Vec::new();
    let mut max_levels = Vec::new();
    for (codec, guid) in [
        (VideoCodec::Av1, nvenc::ffi::NV_ENC_CODEC_AV1_GUID),
        (VideoCodec::H265, nvenc::ffi::NV_ENC_CODEC_HEVC_GUID),
        (VideoCodec::H264, nvenc::ffi::NV_ENC_CODEC_H264_GUID),
    ] {
        if !guids.contains(&guid) {
            continue;
        }
        match nvenc::session_params::query_level_max(nvenc_driver, &encoder, codec) {
            Ok(level) => {
                supported_codecs.push(codec);
                max_levels.push((codec, level));
            }
            Err(e) => {
                log::error!("NVENC {codec:?} 的 LEVEL_MAX 查询失败，不提供该 codec: {e}");
            }
        }
    }

    if supported_codecs.is_empty() {
        return None;
    }

    Some(BackendCapability {
        backend_type: EncodeBackendKind::Nvenc,
        supported_codecs,
        gpu_name,
        max_levels,
    })
}

fn probe_vulkan_video_internal() -> Option<BackendCapability> {
    let ctx = match vulkan::context::VulkanInstance::new("Vistrel") {
        Ok(c) => c,
        Err(e) => {
            log::debug!("Vulkan Video 探测失败或未满足条件: {}", e);
            return None;
        }
    };

    // 逐个 codec 查真实编码能力：能建会话的参数都从这份探测结果派生
    // 顺序与 NVENC 探测一致：压缩效率从高到低
    let mut codecs = Vec::new();
    let mut max_levels = Vec::new();
    for codec in [VideoCodec::Av1, VideoCodec::H265, VideoCodec::H264] {
        match vulkan::probe_codec(&ctx, codec) {
            Ok(caps) => match caps.max_level_syntax() {
                Some(level) => {
                    codecs.push(codec);
                    max_levels.push((codec, level));
                }
                None => log::error!(
                    "Vulkan {codec:?} 的驱动 max level 无法换算到语法域，不提供该 codec"
                ),
            },
            Err(e) => log::debug!("{codec:?} 编码能力探测失败: {}", e),
        }
    }

    if codecs.is_empty() {
        return None;
    }

    let props = ctx.properties();
    log::info!(
        "Probed available Vulkan Video hardware video encoder on device: {} (vendor 0x{:04x}), supported codecs: {:?}",
        ctx.device_name(),
        props.vendor_id,
        codecs
    );

    Some(BackendCapability {
        backend_type: EncodeBackendKind::VulkanVideo,
        supported_codecs: codecs,
        gpu_name: ctx.device_name(),
        max_levels,
    })
}

/// 探测进行到哪一步，以及探测到的能力
///
/// 三态编码进同一个值，「是否已探测」与「探测到什么」是一次原子发布。
#[derive(Debug)]
enum ProbeOutcome {
    /// 尚未探测——任何查询都代表调用顺序错误，而不是本机没有硬编
    NotProbed,
    /// 已探测：本机没有可用的硬件编码器（会话仍可建软编，它不需要探测背书）
    NoHardware,
    /// 已探测：全部探测成功的硬编后端，按厂商优先级排序，[0] 为默认胜者
    Capabilities(Arc<[BackendCapability]>),
}

impl ProbeOutcome {
    /// 探测清单（仅已探测且本机有硬编时非空）
    fn backends(&self) -> Option<&[BackendCapability]> {
        match self {
            ProbeOutcome::Capabilities(list) => Some(list),
            ProbeOutcome::NotProbed | ProbeOutcome::NoHardware => None,
        }
    }
}

/// 进程级编码能力：由 `bootstrap_hardware_caps` 在探测时写入，此后常驻
///
/// 探测本身不是查询：它会 retain CUDA primary context、开关一次真实 NVENC session
/// （`bootstrap_hardware_caps` 的探测段），或构建完整的 Vulkan instance + device。
///
/// 用 `LazyLock` 而非 `ArcSwapOption::const_empty()`：`ArcSwap::from_pointee` 不是
/// const fn，而这里需要构造一个带初值的 `NotProbed`，让它只分配一次。
static HARDWARE_CAPS: LazyLock<ArcSwap<ProbeOutcome>> =
    LazyLock::new(|| ArcSwap::from_pointee(ProbeOutcome::NotProbed));

/// 全部已探测的硬编后端清单（厂商优先级序，首元素即默认胜者）
pub fn hardware_backends() -> Option<Arc<[BackendCapability]>> {
    match &*HARDWARE_CAPS.load_full() {
        ProbeOutcome::Capabilities(list) => Some(Arc::clone(list)),
        ProbeOutcome::NotProbed | ProbeOutcome::NoHardware => None,
    }
}

// 测试专用：当前线程的后端能力，仅供 `level_limit` 查询
#[cfg(test)]
std::thread_local! {
    static TEST_LEVEL_CAPS: std::cell::RefCell<Option<Vec<BackendCapability>>> =
        const { std::cell::RefCell::new(None) };
}

/// 测试专用：在当前线程发布后端能力，不污染全局探测快照
#[cfg(test)]
pub(crate) fn install_test_level_caps(backends: Vec<BackendCapability>) {
    TEST_LEVEL_CAPS.with(|caps| *caps.borrow_mut() = Some(backends));
}

#[cfg(test)]
fn test_level_limit(kind: EncodeBackendKind, codec: VideoCodec) -> Option<u32> {
    TEST_LEVEL_CAPS.with(|caps| {
        caps.borrow()
            .as_ref()?
            .iter()
            .find(|cap| cap.backend_type == kind)?
            .max_level(codec)
    })
}

/// 快照是否已建立
///
/// 区分「尚未探测」与「探测过、确实没有」——两者对 [`hardware_caps`] 都是 `None`，
/// 但诊断意义完全相反：前者是调用顺序错误，后者是本机能力缺失。
pub fn is_hardware_caps_bootstrapped() -> bool {
    !matches!(&*HARDWARE_CAPS.load_full(), ProbeOutcome::NotProbed)
}

/// 本机编码能力快照，拉式纯读
///
/// 形状 `{"state":..., "backends":[{kind,codecs,gpu}]}`，`state` 三态见 [`ProbeOutcome`]。
///
/// 「此刻在跑什么」不在这里，那是协商建成的结果，只存在 Java 侧
/// `SessionServer.SessionState.backend`。
pub fn encoder_caps() -> serde_json::Value {
    let caps = HARDWARE_CAPS.load_full();
    let (state, backends) = match &*caps {
        ProbeOutcome::Capabilities(list) => (
            "capabilities",
            list.iter().map(|p| p.to_wire_json()).collect::<Vec<_>>(),
        ),
        ProbeOutcome::NoHardware => ("noHardware", Vec::new()),
        ProbeOutcome::NotProbed => ("notProbed", Vec::new()),
    };
    serde_json::json!({ "state": state, "backends": backends })
}

/// 软编的线上条目。软编只出 H.264，这个可行域是编译期常量，不来自探测
fn software_entry() -> serde_json::Value {
    BackendCapability {
        backend_type: EncodeBackendKind::Software,
        supported_codecs: vec![VideoCodec::H264],
        gpu_name: String::new(),
        max_levels: vec![(VideoCodec::H264, 52)],
    }
    .to_wire_json()
}

/// 指定后端是否可选：软编看配置项 `softwareEncoder` 是否启用，硬编须在探测清单内
///
/// 这是协商白名单的唯一判定点——`streaming.rs` 拒掉清单外后端时用它，
/// 不必先构造整份可选清单。
pub fn is_selectable(kind: EncodeBackendKind) -> bool {
    is_selectable_with(kind, crate::encode::software::is_enabled())
}

fn is_selectable_with(kind: EncodeBackendKind, software_enabled: bool) -> bool {
    match kind {
        EncodeBackendKind::Software => software_enabled,
        _ => HARDWARE_CAPS
            .load_full()
            .backends()
            .is_some_and(|list| list.iter().any(|p| p.backend_type == kind)),
    }
}

/// 协商回执的 `backends` 字段：`[{kind, codecs, gpu}]`，硬编按优先级序，软编启用时排末尾
pub fn encoder_caps_options_json() -> Vec<serde_json::Value> {
    encoder_caps_options_json_with(crate::encode::software::is_enabled())
}

fn encoder_caps_options_json_with(software_enabled: bool) -> Vec<serde_json::Value> {
    let mut entries: Vec<_> = HARDWARE_CAPS
        .load_full()
        .backends()
        .unwrap_or(&[])
        .iter()
        .map(|p| p.to_wire_json())
        .collect();
    if software_enabled {
        // 软编启用时恒排末尾
        entries.push(software_entry());
    }
    entries
}

/// 探测并发布硬件能力快照——**唯一写入点**，由引擎启动路径调用
///
/// **首探之后快照常驻**：同一进程内的后续调用直接返回既有快照，不再重探。
/// 反复「retain → 建 NVENC 会话 → 销毁 → release」全周期会触发驱动状态劣化
/// （十余轮后 `cuDevicePrimaryCtxRetain` 永久返回 `CUDA_ERROR_UNKNOWN`，
/// 引用计数配平且全部销毁调用成功仍复现，已在测试中实证）；而硬件能力在
/// 进程生命周期内不会变化，重探唯一换来的只是踩中该限制的风险。
///
/// 探测按 Vulkan 主设备厂商圈定候选：NVIDIA 上 NVENC 与 Vulkan Video 都试，
/// NVENC 优先（Tier 1）；AMD/Intel 探测 Vulkan Video；无 Vulkan 环境兜底探测
/// NVENC。全部成功的后端进入清单，优先序即清单序。探测后只保留首选后端的
/// 常驻驱动资源，其余后端的缓存经 [`retain_backend_resources`] 释放。
///
/// # 返回
/// 探测后的完整清单；本机无硬编时为 `None`。
pub fn bootstrap_hardware_caps() -> Option<Arc<[BackendCapability]>> {
    // 首探之后常驻：只有尚未探测（NotProbed）才走真实探测流程
    {
        let existing = HARDWARE_CAPS.load_full();
        match &*existing {
            ProbeOutcome::Capabilities(list) => return Some(Arc::clone(list)),
            ProbeOutcome::NoHardware => return None,
            ProbeOutcome::NotProbed => {}
        }
    }

    let detected: Vec<BackendCapability> = match vulkan::context::VulkanInstance::new("Vistrel") {
        // NVIDIA：NVENC (Tier 1) 与 Vulkan Video (Tier 2) 都进候选清单
        Ok(ctx) if ctx.properties().vendor_id == 0x10DE => {
            let mut found = Vec::new();
            if let Some(probe) = probe_nvenc_internal() {
                found.push(probe);
            }
            if let Some(probe) = probe_vulkan_video_internal() {
                found.push(probe);
            }
            found
        }
        // AMD (0x1002) / Intel (0x8086) / 其他：探测 Vulkan Video
        Ok(_) => probe_vulkan_video_internal().into_iter().collect(),
        // 无 Vulkan 环境兜底探测 NVENC
        Err(_) => probe_nvenc_internal().into_iter().collect(),
    };

    let probe = if detected.is_empty() {
        log::warn!("未探测到硬件编码器，本引擎生命周期内将使用软件编码");
        ProbeOutcome::NoHardware
    } else {
        log::info!(
            "硬件编码能力快照: {}",
            detected
                .iter()
                .map(|p| format!("{:?} codecs={:?}", p.backend_type, p.supported_codecs))
                .collect::<Vec<_>>()
                .join("; ")
        );
        ProbeOutcome::Capabilities(detected.into())
    };
    let selected = probe
        .backends()
        .and_then(|list| list.first().map(|p| p.backend_type));

    // 一次 store 发布「已探测」与探测结果——两者同处一个值，不存在标志与内容分叉的窗口
    HARDWARE_CAPS.store(Arc::new(probe));

    // 探测期两套驱动栈都可能已初始化；只保留默认首选后端的常驻资源，
    // 其余后端的实例/上下文缓存立即释放，待切换选中时按需重建
    retain_backend_resources(selected);

    hardware_backends()
}

/// 收敛进程级硬编驱动资源：只保留 `selected` 后端的常驻资源，释放其余后端的缓存
///
/// 能力快照不受影响（清单仍如实列出全部硬编后端），仅摘除驱动驻留资源：
/// [`VulkanInstance::release_shared`](vulkan::context::VulkanInstance::release_shared)
/// 与 CUDA primary context 锚。现存设备/后端各自持有引用，最后一个引用释放时完成销毁；
/// `selected` 为 `None`（软编在位或引擎停机）时释放全部硬编资源。
pub(crate) fn retain_backend_resources(selected: Option<EncodeBackendKind>) {
    if selected != Some(EncodeBackendKind::VulkanVideo) {
        vulkan::context::VulkanInstance::release_shared();
    }
    if selected != Some(EncodeBackendKind::Nvenc) {
        nvenc::cuda::release_cuda_context();
    }
}

/// 测试专用：GPU 资源并发闸
///
/// Vulkan 与 CUDA/NVENC 跨 API 同时初始化会撞驱动全局状态，因此两类互斥；
/// 同类内部允许有限并发。按领取时的线程记账，同线程重入只增计数不占新闸位，
/// `Arc<GpuSlot>` 在任意线程析构都不破坏计数，闸位随最后一个 `Arc` 引用归还。
#[cfg(test)]
pub(crate) mod testing {
    use std::collections::HashMap;
    use std::sync::{Arc, Condvar, LazyLock, Mutex};
    use std::thread::{ThreadId, current};

    const MAX_VULKAN: usize = 4;
    const MAX_CUDA: usize = 4;

    #[derive(Clone, Copy, PartialEq, Eq)]
    pub(crate) enum GpuApi {
        Vulkan,
        Cuda,
    }

    #[derive(Default)]
    struct Live {
        vulkan: HashMap<ThreadId, usize>,
        cuda: HashMap<ThreadId, usize>,
    }

    static LIVE: LazyLock<Mutex<Live>> = LazyLock::new(|| Mutex::new(Live::default()));
    static RELEASED: Condvar = Condvar::new();

    /// CUDA 驱动已就绪时，NVENC 构造失败不得当作「环境不支持」静默跳过
    pub(crate) fn fail_if_cuda_ready(what: &str, err: &str) {
        if crate::encode::hardware::nvenc::ensure_cuda_init().is_ok() {
            panic!("{what} 失败（CUDA 驱动就绪）: {err}");
        }
    }

    pub(crate) struct GpuSlot {
        owner: ThreadId,
        api: GpuApi,
    }

    impl GpuSlot {
        pub(crate) fn vulkan() -> Arc<Self> {
            Self::acquire(GpuApi::Vulkan)
        }

        pub(crate) fn cuda() -> Arc<Self> {
            Self::acquire(GpuApi::Cuda)
        }

        /// 领取闸位：异类活跃或本类已满时 Condvar 睡眠等待；同线程重入只发搭车位
        fn acquire(api: GpuApi) -> Arc<Self> {
            let owner = current().id();
            let mut live = LIVE.lock().unwrap();
            let self_map = match api {
                GpuApi::Vulkan => &mut live.vulkan,
                GpuApi::Cuda => &mut live.cuda,
            };
            if let Some(count) = self_map.get_mut(&owner) {
                *count += 1;
                return Arc::new(Self { owner, api });
            }
            loop {
                // 同线程跨类是顺序构造（前一类已完成初始化），不算并发交错；
                // 不同线程分属两类时才必须等待对方完全退出
                let ready = match api {
                    GpuApi::Vulkan => {
                        (live.cuda.is_empty() || live.cuda.contains_key(&owner))
                            && live.vulkan.len() < MAX_VULKAN
                    }
                    GpuApi::Cuda => {
                        (live.vulkan.is_empty() || live.vulkan.contains_key(&owner))
                            && live.cuda.len() < MAX_CUDA
                    }
                };
                if ready {
                    break;
                }
                live = RELEASED.wait(live).unwrap();
            }
            match api {
                GpuApi::Vulkan => {
                    live.vulkan.insert(owner, 1);
                }
                GpuApi::Cuda => {
                    live.cuda.insert(owner, 1);
                }
            }
            Arc::new(Self { owner, api })
        }
    }

    impl Drop for GpuSlot {
        fn drop(&mut self) {
            let mut live = LIVE.lock().unwrap();
            let map = match self.api {
                GpuApi::Vulkan => &mut live.vulkan,
                GpuApi::Cuda => &mut live.cuda,
            };
            if let Some(count) = map.get_mut(&self.owner) {
                if *count > 1 {
                    *count -= 1;
                } else {
                    map.remove(&self.owner);
                    RELEASED.notify_all();
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use crate::encode::encoder::VideoEncoder;
    use crate::encode::hardware::nvenc::new_cuda_context;
    use crate::encode::hardware::slots::VramBinding;
    use crate::encode::pool::test_support::{host_payload, pool_with};
    use crate::encode::pool::{FramePool, POOL_DEPTH, heap_blocks_for};
    use crate::encode::{FramePayload, StageCell, StreamingProfile};

    use super::*;

    /// 硬编后端用例的槽位所有权块：随用例泄漏 64B，测试进程内可忽略
    fn test_stage() -> std::sync::Arc<StageCell> {
        std::sync::Arc::new(StageCell::new())
    }

    /// 建测试后端并把新批帧块装进给定帧池；硬件缺席时打印原因并返回 `None`，由调用方跳过
    fn new_test_backend(
        profile: StreamingProfile,
        codec: VideoCodec,
        kind: EncodeBackendKind,
        pool: &std::sync::Arc<FramePool>,
    ) -> Option<VideoEncoder> {
        match VideoEncoder::new_backend(
            profile,
            codec,
            kind,
            Some(test_stage()),
            std::sync::Arc::clone(pool),
        ) {
            Ok(encoder) => Some(encoder),
            Err(e) => {
                if kind == EncodeBackendKind::Nvenc {
                    testing::fail_if_cuda_ready("NVENC 后端构造", &e);
                }
                println!("{kind:?} 初始化失败 (驱动不支持或无硬件)，跳过: {e}");
                None
            }
        }
    }

    /// 线上形状的契约：字段名、codec 拼写（大写，与前端 parseCodecToken 一致）、
    /// `gpu` 恒在。协商回执与诊断快照共用这一形状
    #[test]
    fn test_capability_wire_shape() {
        let nvenc = BackendCapability {
            backend_type: EncodeBackendKind::Nvenc,
            supported_codecs: vec![VideoCodec::H264, VideoCodec::H265, VideoCodec::Av1],
            gpu_name: "NVIDIA GeForce RTX 5060".to_string(),
            max_levels: vec![(VideoCodec::H264, 62)],
        };
        assert_eq!(
            nvenc.to_wire_json(),
            serde_json::json!({
                "kind": "nvenc",
                "codecs": ["H264", "H265", "AV1"],
                "gpu": "NVIDIA GeForce RTX 5060",
            })
        );

        let vulkan = BackendCapability {
            backend_type: EncodeBackendKind::VulkanVideo,
            supported_codecs: vec![VideoCodec::H264],
            gpu_name: "AMD Radeon".to_string(),
            max_levels: vec![(VideoCodec::H264, 52)],
        };
        assert_eq!(
            vulkan.to_wire_json(),
            serde_json::json!({
                "kind": "vulkan_video",
                "codecs": ["H264"],
                "gpu": "AMD Radeon",
            })
        );

        // 显卡名未知时为空串，恒在
        let anonymous = BackendCapability {
            backend_type: EncodeBackendKind::Nvenc,
            supported_codecs: vec![VideoCodec::H264],
            gpu_name: String::new(),
            max_levels: Vec::new(),
        };
        assert_eq!(
            anonymous.to_wire_json(),
            serde_json::json!({ "kind": "nvenc", "codecs": ["H264"], "gpu": "" })
        );
    }

    /// 软编条目：形状固定，可行域是编译期常量，不依赖探测
    #[test]
    fn test_software_entry_shape() {
        assert_eq!(
            software_entry(),
            serde_json::json!({
                "kind": "software",
                "codecs": ["H264"],
                "gpu": "",
            })
        );
    }

    /// 白名单判定：软编随配置启用/禁用；硬编须在探测清单内
    #[test]
    fn test_is_selectable() {
        bootstrap_hardware_caps();

        assert!(
            !is_selectable_with(EncodeBackendKind::Software, false),
            "softwareEncoder=false 时软编不可选"
        );
        assert!(
            is_selectable_with(EncodeBackendKind::Software, true),
            "softwareEncoder=true 时软编可选（库缺失在创建阶段显式失败）"
        );

        let list = hardware_backends();
        for kind in [EncodeBackendKind::Nvenc, EncodeBackendKind::VulkanVideo] {
            let in_list = list
                .as_deref()
                .is_some_and(|l| l.iter().any(|p| p.backend_type == kind));
            assert_eq!(
                is_selectable(kind),
                in_list,
                "{kind:?} 的可选性必须与探测清单一致"
            );
        }
    }

    /// 能力清单只在软编配置启用时附带软编条目，且恒排末尾
    #[test]
    fn test_encoder_caps_options_respects_software_enabled() {
        let disabled = encoder_caps_options_json_with(false);
        assert!(
            disabled.iter().all(|entry| entry["kind"] != "software"),
            "softwareEncoder=false 时能力清单不得出现软编"
        );

        let enabled = encoder_caps_options_json_with(true);
        assert_eq!(
            enabled.last(),
            Some(&software_entry()),
            "softwareEncoder=true 时软编条目必须排在末尾"
        );
    }

    /// 探测已并入 `bootstrap_hardware_caps`，没有绕开快照的旁路。并行执行时两个用例
    /// 各写一次快照，但写的是同一个值，且断言用的是各自返回值，无逻辑冲突。
    #[test]
    #[ignore = "requires GPU"]
    fn test_hardware_encoder_probing() {
        let probed = bootstrap_hardware_caps();
        println!("Probed Hardware Video Encoder: {:?}", probed);
        // 快照常驻行为下本测试的断言：有 NVENC 驱动库的机器上探测必须成功。
        // 不断言「首探产出 Nvenc」——探测失败时的回退路径也会返回 Some，backend_type
        // 不能被钉死为单一值。
        #[cfg(target_os = "linux")]
        {
            if std::path::Path::new("/lib64/libnvidia-encode.so.1").exists() {
                assert!(
                    probed.is_some_and(|l| !l.is_empty()),
                    "本机有 NVENC 驱动库，快照必须探测到硬件"
                );
            }
        }
    }

    /// 验证 Vulkan Video 硬件编码器生命周期及多编解码器 (H.264 / H.265 / AV1)
    #[test]
    #[ignore = "requires GPU"]
    fn test_vulkan_video_hardware_encoder_lifecycle() {
        let probe = bootstrap_hardware_caps();
        let supported = probe
            .as_deref()
            .and_then(|l| l.first())
            .map(|p| p.supported_codecs.clone())
            .unwrap_or_default();
        for codec in [VideoCodec::H264, VideoCodec::H265, VideoCodec::Av1] {
            if supported.contains(&codec) {
                let profile = StreamingProfile::new(320, 180, 60, 1_000_000);
                let pool = FramePool::new();
                let Some(mut encoder) =
                    new_test_backend(profile, codec, EncodeBackendKind::VulkanVideo, &pool)
                else {
                    continue;
                };
                assert_eq!(encoder.backend_kind(), EncodeBackendKind::VulkanVideo);
                assert_eq!(encoder.profile(), profile);

                // 测试重配分辨率 (320x180 -> 640x360)：几何变化换了设备，门面把新批装进池
                let new_profile = StreamingProfile::new(640, 360, 60, 2_000_000);
                encoder
                    .reconfigure(new_profile, codec)
                    .expect("重配必须成功");
                assert_eq!(pool.len(), POOL_DEPTH, "重配后池必须装着新设备块批");
                assert_eq!(encoder.profile(), new_profile);
            }
        }
    }

    /// 编码器构造时采纳的初始 Profile，必须与传入的目标一致
    #[test]
    #[ignore = "requires GPU"]
    fn test_new_backend_keeps_requested_profile() {
        let profile = StreamingProfile::new(320, 180, 60, 1_000_000);
        let pool = FramePool::new();
        let Some(encoder) =
            new_test_backend(profile, VideoCodec::H264, EncodeBackendKind::Nvenc, &pool)
        else {
            return;
        };
        assert_eq!(encoder.profile(), profile);
    }

    /// NVENC 重建式重配后编码器继续可用：`cuda_ctx` 不随会话重建，几何扩大时换新尺寸块
    #[test]
    #[ignore = "requires GPU"]
    fn test_reconfigure_keeps_imported_vram_slots() {
        if new_cuda_context(0).is_err() {
            println!("无 CUDA 环境，跳过重配存活用例");
            return;
        }
        let pool = FramePool::new();
        let Some(mut encoder) = new_test_backend(
            StreamingProfile::new(320, 180, 60, 1_000_000),
            VideoCodec::H264,
            EncodeBackendKind::Nvenc,
            &pool,
        ) else {
            return;
        };

        encoder
            .reconfigure(
                StreamingProfile::new(640, 360, 60, 2_000_000),
                VideoCodec::H264,
            )
            .expect("NVENC 重配失败");
        assert_eq!(pool.len(), POOL_DEPTH, "扩容换批后池必须重新装满");
        assert_eq!(encoder.profile().width(), 640);

        // 重配后编码路径仍然可用：产出有效码流
        let (cw, ch) = encoder.coded_extent();
        let payload = host_payload(&pool, vec![128u8; crate::encode::nv12_len(cw, ch)]);
        let (nalu, _) = encoder
            .encode(&payload, true)
            .expect("重配后主机帧编码必须成功");
        assert!(!nalu.is_empty());
    }

    /// 硬编一批设备块，软编一批堆块：门面把各自块批装进帧池，池不关心是哪族
    #[test]
    #[ignore = "requires GPU"]
    fn test_backend_supplies_blocks_for_the_pool() {
        crate::encode::software::init_api_for_tests();
        let profile = StreamingProfile::new(320, 180, 60, 1_000_000);

        let hw_pool = FramePool::new();
        if let Some(_hw) = new_test_backend(
            profile,
            VideoCodec::H264,
            EncodeBackendKind::VulkanVideo,
            &hw_pool,
        ) {
            assert_eq!(hw_pool.len(), POOL_DEPTH, "硬编必须装回一整批块");
            assert!(hw_pool.acquire().is_some(), "装进池后必须能取到块");
        }

        let soft_pool = FramePool::new();
        let _soft = VideoEncoder::new_software(
            profile,
            VideoCodec::H264,
            std::sync::Arc::clone(&soft_pool),
        )
        .expect("软编必须可建");
        assert_eq!(soft_pool.len(), POOL_DEPTH, "软编装回的是一整批堆块");
        let frame = soft_pool.acquire().expect("软编池必须能取到块");
        assert!(
            frame.cuda_ptr().is_none() && frame.vulkan_buffer().is_none(),
            "软编的块不得持有任何设备内存"
        );
    }

    /// 几何变化重建后端 = 新设备 = 新内存域：旧域的块绝不能被新设备再取用
    #[test]
    #[ignore = "requires GPU"]
    fn test_geometry_change_moves_old_blocks_to_stale() {
        use crate::encode::VideoCodec::H264;
        let pool = FramePool::new();
        let Some(mut encoder) = new_test_backend(
            StreamingProfile::new(320, 180, 60, 1_000_000),
            H264,
            EncodeBackendKind::VulkanVideo,
            &pool,
        ) else {
            return;
        };
        // 旧域在途帧：还回时域已变，只能进 stale
        let in_flight = pool.acquire().expect("池里必须有余量");

        encoder
            .reconfigure(StreamingProfile::new(640, 360, 60, 2_000_000), H264)
            .expect("几何变化必须能重配");
        assert_eq!(pool.stale_len(), 0, "换批时池里旧域的块必须已释放");
        assert_eq!(pool.len(), POOL_DEPTH, "当前批是全新的一批");

        drop(in_flight);
        assert_eq!(pool.stale_len(), 1, "晚归的旧域块只能进 stale");
        assert_eq!(pool.len(), POOL_DEPTH, "旧域块不得回到当前批");
    }

    /// 对 trait 编写的共享生命周期用例：请求哪个后端，同一组动作就跑在哪个后端上。
    /// 硬件缺席的后端自动跳过；此用例是「新后端接入 = 一个 impl」的验收面。
    #[test]
    #[ignore = "requires GPU"]
    fn test_backend_trait_shared_lifecycle() {
        for encoder_type in [EncodeBackendKind::Nvenc, EncodeBackendKind::VulkanVideo] {
            let (w, h) = (320usize, 180usize);
            let profile = StreamingProfile::new(w, h, 60, 1_000_000);
            let pool = FramePool::new();
            let Some(mut encoder) =
                new_test_backend(profile, VideoCodec::H264, encoder_type, &pool)
            else {
                continue;
            };
            assert_eq!(encoder.backend_kind(), encoder_type, "请求即所得");

            let (cw, ch) = encoder.coded_extent();
            let payload = host_payload(&pool, vec![128u8; crate::encode::nv12_len(cw, ch)]);
            let (nalu, is_key) = encoder
                .encode(&payload, true)
                .expect("首帧关键帧编码必须成功");
            assert!(is_key, "首帧必须是关键帧");
            assert!(!nalu.is_empty(), "码流不得为空");

            encoder
                .reconfigure(
                    StreamingProfile::new(640, 360, 60, 2_000_000),
                    VideoCodec::H264,
                )
                .expect("重配必须成功");
            encoder.drain().expect("排空必须成功");
        }
    }

    /// NVENC 直接消费 CUDA 锁页块并输出有效码流
    #[test]
    #[ignore = "requires GPU"]
    fn test_nvenc_encodes_device_pool_frame() {
        if new_cuda_context(0).is_err() {
            println!("无 CUDA 环境，跳过锁页硬编测试");
            return;
        }
        let (w, h) = (320, 180);
        let profile = StreamingProfile::new(w, h, 60, 1_000_000);
        let pool = FramePool::new();
        let Some(mut encoder) =
            new_test_backend(profile, VideoCodec::H264, EncodeBackendKind::Nvenc, &pool)
        else {
            return;
        };

        let (cw, ch) = encoder.coded_extent();
        let payload = host_payload(&pool, vec![128u8; crate::encode::nv12_len(cw, ch)]);

        let (nalu, is_key) = encoder
            .encode(&payload, true)
            .expect("NVENC 硬件编码必须成功");
        assert!(is_key, "请求关键帧必须返回 true");
        assert!(!nalu.is_empty(), "NVENC 硬件编码必须产出非空码流");
        assert!(
            nalu.starts_with(&[0, 0, 0, 1]) || nalu.starts_with(&[0, 0, 1]),
            "NALU 必须以标准起始码开头"
        );
    }

    /// 堆块也是合法输入：Vulkan 后端没有设备块时走 CPU 暂存路径，仍须产出正确码流
    #[test]
    #[ignore = "requires GPU"]
    fn test_vulkan_video_encodes_heap_frame() {
        let (w, h) = (320, 180);
        let profile = StreamingProfile::new(w, h, 60, 1_000_000);
        let device_pool = FramePool::new();
        let Some(mut encoder) = new_test_backend(
            profile,
            VideoCodec::H264,
            EncodeBackendKind::VulkanVideo,
            &device_pool,
        ) else {
            return;
        };

        let heap_pool = pool_with(heap_blocks_for(&profile, (16, 16)));
        let (cw, ch) = encoder.coded_extent();
        let payload = host_payload(&heap_pool, vec![128u8; crate::encode::nv12_len(cw, ch)]);
        let (nalu, is_key) = encoder
            .encode(&payload, true)
            .expect("Vulkan Video 必须能编码堆块（CPU 暂存路径）");
        assert!(is_key, "请求关键帧必须返回 true");
        assert!(!nalu.is_empty(), "编码必须产出非空码流");
    }

    /// Vulkan 设备块的端到端：后端交回块 → 装池 → 生产者取块直写 → 编码
    /// 产出有效码流；帧归还后池恢复深度。GPU CSC 可用的机器上走零拷贝快路径
    /// (`encode_buffer_frame`)，不可用的机器走主机字节路径，两者产出都必须正确
    #[test]
    #[ignore = "requires GPU"]
    fn test_vulkan_video_encodes_pool_frame() {
        let (w, h) = (320, 180);
        let profile = StreamingProfile::new(w, h, 60, 1_000_000);
        let pool = FramePool::new();
        let Some(mut encoder) = new_test_backend(
            profile,
            VideoCodec::H264,
            EncodeBackendKind::VulkanVideo,
            &pool,
        ) else {
            return;
        };
        assert_eq!(pool.len(), POOL_DEPTH, "装批后池深度必须等于批大小");

        let (cw, ch) = encoder.coded_extent();
        let payload = host_payload(&pool, vec![128u8; crate::encode::nv12_len(cw, ch)]);
        assert_eq!(pool.len(), POOL_DEPTH - 1, "取走一块后池里必须少一块");

        let (nalu, is_key) = encoder
            .encode(&payload, true)
            .expect("Vulkan 设备块编码必须成功");
        assert!(is_key, "请求关键帧必须返回 true");
        assert!(!nalu.is_empty(), "编码必须产出非空码流");
        assert!(
            nalu.starts_with(&[0, 0, 0, 1]) || nalu.starts_with(&[0, 0, 1]),
            "NALU 必须以标准起始码开头"
        );
        drop(payload);

        // 编码同步完成后帧才析构归还：池必须恢复满深度，下一帧可再次取块
        assert_eq!(pool.len(), POOL_DEPTH, "帧归还后池必须恢复深度");
    }

    /// 验证 Vulkan Video 编码未注册的 VRAM 槽位时能正确报错
    #[test]
    #[ignore = "requires GPU"]
    fn test_vulkan_video_vram_slot_not_found_returns_err() {
        let profile = StreamingProfile::new(320, 180, 60, 1_000_000);
        let pool = FramePool::new();
        let Some(mut encoder) = new_test_backend(
            profile,
            VideoCodec::H264,
            EncodeBackendKind::VulkanVideo,
            &pool,
        ) else {
            return;
        };

        // 槽位 7 在绑定里合法，但后端槽位表未导入它
        let binding = VramBinding::new_for_test(8);
        let payload = FramePayload::VramSlot {
            slot: binding.try_acquire(7).expect("测试槽位必须空闲"),
            sync_value: 0,
        };
        let res = encoder.encode(&payload, false);
        assert!(res.is_err(), "未导入槽位编码必须返回 Err");
        assert!(res.unwrap_err().contains("VRAM slot 7 not found"));
    }
}
