use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;

use bytes::Bytes;
use openh264::OpenH264API;
use openh264::encoder::{
    BitRate, Complexity, Encoder, EncoderConfig, FrameRate, IntraFramePeriod, Level, QpRange,
    RateControlMode,
};
use openh264::formats::YUVSource;
use openh264_sys2::{
    ENCODER_OPTION, ENCODER_OPTION_BITRATE, ENCODER_OPTION_MAX_BITRATE, SBitrateInfo,
    SPATIAL_LAYER_0, SPATIAL_LAYER_ALL,
};
use parking_lot::Mutex;

#[cfg(test)]
use crate::encode::encoder::BackendStageTimings;
use crate::encode::encoder::{EncodeBackendKind, VideoEncodeBackend};
use crate::encode::frame::FramePayload;
use crate::encode::hardware::slots::VramSlotDescriptor;
use crate::encode::pool::HostBlock;
use crate::encode::{
    MAX_BPP, StreamingProfile, VideoCodec, calculate_dynamic_bitrate, h264_level_idc,
};

/// Cisco OpenH264 的库路径槽位；由 [`init_from_dir`] 在引擎启动时填充
static OPENH264_LIB_PATH: OnceLock<PathBuf> = OnceLock::new();

/// 外部软编库注册表的一条：codec 与它在 natives 目录里的库文件名
struct SoftwareLibSpec {
    codec: VideoCodec,
    /// 解压后的库文件名；平台相关，与 Java 安装器落盘的名字一致
    lib_name: &'static str,
    /// 该 codec 的库路径槽位；进程内只写一次
    path: &'static OnceLock<PathBuf>,
}

#[cfg(windows)]
const OPENH264_LIB_NAME: &str = "openh264.dll";
#[cfg(not(windows))]
const OPENH264_LIB_NAME: &str = "libopenh264.so";

/// 外部软编库注册表：新增 codec 只加一条
///
/// Java 安装器把文件落到 `vistrel/natives/`（库文件或官方 `.bz2` 归档），Native 启动时
/// 在该目录按本表自行解析并注入。目录是两侧唯一的交接面，JNI 签名不随 codec 增加而变。
static SOFTWARE_LIBS: &[SoftwareLibSpec] = &[SoftwareLibSpec {
    codec: VideoCodec::H264,
    lib_name: OPENH264_LIB_NAME,
    path: &OPENH264_LIB_PATH,
}];

/// 配置项 `softwareEncoder` 的启动期快照：决定软编后端是否进入能力清单与协商候选。
/// 与库是否已安装分开：配置启用时即使库尚未安装也保持可选中（设置面板据此提供导入入口），
/// 真正创建编码器时才因缺库显式失败。未调用 `startEngine` 的测试路径按默认启用处理。
static SOFTWARE_ENABLED: AtomicBool = AtomicBool::new(true);

/// 记录配置项 `softwareEncoder`（由 `startEngine` 入口调用）
pub fn set_enabled(enabled: bool) {
    SOFTWARE_ENABLED.store(enabled, Ordering::SeqCst);
}

/// 软件编码后端是否按配置启用
pub fn is_enabled() -> bool {
    SOFTWARE_ENABLED.load(Ordering::SeqCst)
}

/// 指定 codec 的软编库是否已注入
pub fn is_codec_available(codec: VideoCodec) -> bool {
    library_path(codec).is_some()
}

fn library_path(codec: VideoCodec) -> Option<&'static Path> {
    SOFTWARE_LIBS
        .iter()
        .find(|spec| spec.codec == codec)
        .and_then(|spec| spec.path.get())
        .map(PathBuf::as_path)
}

/// 从 natives 目录初始化全部已注册的外部软编库
///
/// 每个 codec 独立成败：目录里有解压后的库文件或官方归档即安装并注入，缺失只跳过。
/// 返回本次成功注入的 codec 清单，供启动回执告知 Java 侧「已加载」状态。
pub fn init_from_dir(dir: &Path) -> Vec<VideoCodec> {
    if !dir.is_dir() {
        log::warn!("natives 目录不存在，软件编码库未加载: {dir:?}");
        return Vec::new();
    }
    let mut loaded = Vec::new();
    for spec in SOFTWARE_LIBS {
        if init_spec(spec, dir) {
            loaded.push(spec.codec);
        }
    }
    loaded
}

/// 初始化单条注册项；已注入时幂等返回 `true`
fn init_spec(spec: &SoftwareLibSpec, dir: &Path) -> bool {
    if spec.path.get().is_some() {
        return true;
    }
    // 目录里可能同时存在库文件与归档：按优先级逐个尝试，前一个校验失败就换下一个，
    // 不让一个损坏的库文件挡住可用的归档
    for source in candidate_sources(dir, spec.lib_name) {
        match install(&source) {
            Ok(final_path) => {
                // 并发启动时先到者胜出：后到者丢弃自己的路径，读取方始终看到同一份
                let _ = spec.path.set(final_path);
                return true;
            }
            Err(e) => log::warn!("{} 软编库来源 {source:?} 不可用: {e}", spec.codec.as_str()),
        }
    }
    false
}

/// 目录里一条库的可能来源，按优先级排序：解压后的库文件优先，其次官方归档
fn candidate_sources(dir: &Path, lib_name: &str) -> Vec<PathBuf> {
    let final_path = dir.join(lib_name);
    let archive = dir.join(format!("{lib_name}.bz2"));
    [final_path, archive]
        .into_iter()
        .filter(|source| source.is_file())
        .collect()
}

/// `.bz2` 归档安装：解压到最终名并做白名单校验，失败删除产物；非 `.bz2` 校验后原样返回。
fn install(source: &Path) -> Result<PathBuf, String> {
    if source.extension().and_then(|e| e.to_str()) != Some("bz2") {
        // 直接给定的库文件与解压产物用同一把白名单尺子：不通过即视为不可用
        validate_library(source)?;
        return Ok(source.to_path_buf());
    }
    let final_path = source.with_extension("");
    let archive =
        std::fs::File::open(source).map_err(|e| format!("打开归档失败 ({source:?}): {e}"))?;
    let mut decoder = bzip2::read::BzDecoder::new(archive);
    let mut out = std::fs::File::create(&final_path)
        .map_err(|e| format!("创建库文件失败 ({final_path:?}): {e}"))?;
    let copied = std::io::copy(&mut decoder, &mut out);
    // 校验会加载产物：必须先关闭写句柄（Windows 下打开中的文件不可加载）
    drop(out);
    let installed = copied
        .map_err(|e| format!("解压失败 ({source:?} → {final_path:?}): {e}"))
        .and_then(|_| validate_library(&final_path));
    if let Err(e) = installed {
        let _ = std::fs::remove_file(&final_path);
        return Err(e);
    }
    let _ = std::fs::remove_file(source);
    Ok(final_path)
}

/// 白名单校验：SHA-256 固定哈希不匹配即视为不可用
fn validate_library(path: &Path) -> Result<(), String> {
    let _guard = OPENH264_GLOBAL_LOCK.lock();
    OpenH264API::from_blob_path(path)
        .map(|_| ())
        .map_err(|e| format!("白名单校验失败 ({path:?}): {e:?}"))
}

/// 进程内常驻的 OpenH264 动态库句柄；静态槽位不参与 Drop，
/// 任何编码器析构都不会把 .so 从进程地址空间卸载（OpenH264 的 C++ 工作线程
/// 可能仍在执行库内代码）。首次初始化时完成 SHA-256 白名单校验。
static OPENH264_API: OnceLock<Result<OpenH264API, String>> = OnceLock::new();

/// OpenH264 C++ 进程级全局状态锁：`CWelsTaskManageBase::Init` 中 `SetThreadNum` 与
/// `AddReference` 分两次获取内部锁，`Uninit` 的 `RemoveInstance` 在引用计数归零时
/// 销毁线程池；并行加载 / 创建 / 首次初始化 / 反初始化 / 销毁编码器会跨这些临界区竞争。
/// 仅覆盖这些全局状态转换，不锁编码热路径，也不影响非 OpenH264 用例。
static OPENH264_GLOBAL_LOCK: Mutex<()> = Mutex::new(());

/// 取得构造编码器所需的 OpenH264 API 句柄。
///
/// 首次调用通过 `from_blob_path` 校验 SHA-256 白名单并把动态库常驻到进程结束；
/// 之后按值返回独立句柄（[`openh264::encoder::Encoder::with_api_config`] 按值接收），
/// 其析构只递减动态库引用计数，常驻句柄保证镜像永不被卸载。
fn load_api() -> Result<OpenH264API, String> {
    let path = library_path(VideoCodec::H264)
        .ok_or_else(|| "OpenH264 库未注入：natives 目录中没有可用的库文件".to_string())?;
    let _guard = OPENH264_GLOBAL_LOCK.lock();
    OPENH264_API
        .get_or_init(|| {
            OpenH264API::from_blob_path(path)
                .map_err(|e| format!("加载 openh264 库失败 ({path:?}): {e:?}"))
        })
        .as_ref()
        .map_err(Clone::clone)?;
    // SAFETY: 常驻句柄已通过 `from_blob_path` 对同一路径完成 SHA-256 白名单校验，
    // 且该句柄在进程生命周期内不 Drop，动态库镜像不会被卸载。Linux dlopen /
    // Windows LoadLibrary 的引用计数语义一致：此处按值句柄析构不会使镜像失活。
    unsafe { OpenH264API::from_blob_path_unchecked(path) }
        .map_err(|e| format!("加载 openh264 库失败 ({path:?}): {e:?}"))
}

/// OpenH264 软编码后端（系统默认底座）；实现体被编码线程独占，终生不跨线程
pub struct SoftwareBackend {
    /// 仅在本类型析构时短暂置 `None`，其余生命周期恒为 `Some`
    encoder: Option<Encoder>,
    width: usize,
    height: usize,
    /// 编码器当前目标码率 (bps)；用于判断本次升降，决定两个 SetOption 的先后
    applied_bitrate: u32,
    /// 编码器尚未初始化时收到的码率，等首帧编码完成后补发
    pending_bitrate: Option<u32>,
    /// 是否已成功编码过至少一帧，等价于底层编码器已执行 `Initialize`
    initialized: bool,
    u_plane: Vec<u8>,
    v_plane: Vec<u8>,
    #[cfg(test)]
    benchmark_stages: BackendStageTimings,
}

/// OpenH264 2.6.0 的编译期线程上限（`MAX_THREADS_NUM`）；超出部分会被库静默钳掉
const MAX_ENCODER_THREADS: usize = 4;

impl SoftwareBackend {
    /// 构造软编码器：目标 slice 数与 4 线程上限对齐
    pub fn new(profile: StreamingProfile, codec: VideoCodec) -> Result<Self, String> {
        Self::build_with(profile, codec, |config| config)
    }

    #[cfg(test)]
    pub(crate) fn encode_nv12_for_test(&mut self, nv12: &[u8]) -> Result<(Vec<u8>, bool), String> {
        self.encode_nv12(nv12)
    }

    /// 测试专用：在构建期覆盖 OpenH264 配置
    #[cfg(test)]
    pub(crate) fn new_with_tuning(
        profile: StreamingProfile,
        codec: VideoCodec,
        tune: impl FnOnce(EncoderConfig) -> EncoderConfig,
    ) -> Result<Self, String> {
        Self::build_with(profile, codec, tune)
    }

    fn build_with(
        profile: StreamingProfile,
        codec: VideoCodec,
        tune: impl FnOnce(EncoderConfig) -> EncoderConfig,
    ) -> Result<Self, String> {
        let width = profile.width();
        let height = profile.height();
        let threads = thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(1)
            .min(MAX_ENCODER_THREADS);

        let ceiling_bps = calculate_dynamic_bitrate(width, height, profile.fps(), MAX_BPP, codec)
            .max(profile.bitrate());

        // openh264 只在多 slice 时才真正开线程：`SM_SINGLE_SLICE` 下 `InitSliceSettings`
        // 把 `iMultipleThreadIdc` 压回 1，`num_threads` 于是完全失效（默认配置正是单 slice）。
        // 按 CBR 每帧字节预算切出与编码线程数对齐的 slice；上下限防止极小帧退化成
        // 单 slice、极大帧碎出过多 NAL
        let slice_bytes = (profile.bitrate() / profile.fps().max(1) / (8 * MAX_ENCODER_THREADS))
            .clamp(1024, 8192) as u32;

        let config = EncoderConfig::new()
            .bitrate(BitRate::from_bps(profile.bitrate() as u32))
            .max_frame_rate(FrameRate::from_hz(profile.fps() as f32))
            .rate_control_mode(RateControlMode::Bitrate)
            // 与硬编一致不设周期 IDR；关键帧由首帧、重建、显式请求与场景切换触发
            .intra_frame_period(IntraFramePeriod::auto())
            .level(openh264_level(width, height, profile.fps(), ceiling_bps))
            // 软编是「没有硬件编码器」的兜底路径，CPU 预算优先于码率：
            // Low 把宏块模式决策的代价从 SATD 换成 SAD、帧内细分改用方差启发式，
            // 运动搜索 / 熵编码 / 去块 / 参考结构都不变
            .complexity(Complexity::Low)
            .max_slice_len(slice_bytes)
            // 软编不内部丢帧：VBV 越界只输出零 NAL（触发条件是码率不是算力）。
            // 丢帧只留帧池那一处；码率不足让 QP 顶上去，目标不可达时会超调
            .skip_frames(false)
            // 对齐 NVENC/Vulkan H.264 的 min QP 18，限制低 QP 侧的码率花费
            .qp(QpRange::new(18, 51))
            .num_threads(threads as u16);
        let config = tune(config);

        let api = load_api()?;
        let encoder = {
            let _guard = OPENH264_GLOBAL_LOCK.lock();
            Encoder::with_api_config(api, config)
                .map_err(|e| format!("Failed to create openh264 encoder: {:?}", e))?
        };

        let uv_len = (width / 2) * (height / 2);

        Ok(Self {
            encoder: Some(encoder),
            width,
            height,
            applied_bitrate: profile.bitrate() as u32,
            pending_bitrate: None,
            initialized: false,
            u_plane: vec![0u8; uv_len],
            v_plane: vec![0u8; uv_len],
            #[cfg(test)]
            benchmark_stages: BackendStageTimings::default(),
        })
    }

    #[cfg(test)]
    pub(crate) fn width(&self) -> usize {
        self.width
    }

    #[cfg(test)]
    pub(crate) fn height(&self) -> usize {
        self.height
    }

    /// 布下一次性 IDR 意图：只影响紧接着的一次编码，产出关键帧后自动失效
    ///
    /// 意图的失败回滚由门面策略层保管（编码失败即意图未兑现，还原待重试），
    /// 本方法不自管
    pub fn force_intra_frame(&mut self) {
        self.encoder_mut().force_intra_frame();
    }

    /// 提交码率。`ENCODER_OPTION_BITRATE` 不改 `iMaxSpatialBitrate`，而
    /// `WelsBitRateVerification` 要求目标 ≤ 上限：升码率先抬上限，降码率先降目标。
    fn apply_bitrate_change(&mut self, bitrate_bps: u32) -> Result<(), String> {
        let raising = bitrate_bps > self.applied_bitrate;
        if raising {
            self.apply_bitrate_option(ENCODER_OPTION_MAX_BITRATE, SPATIAL_LAYER_0, bitrate_bps)?;
        }
        self.apply_bitrate_option(ENCODER_OPTION_BITRATE, SPATIAL_LAYER_ALL, bitrate_bps)?;
        if !raising {
            self.apply_bitrate_option(ENCODER_OPTION_MAX_BITRATE, SPATIAL_LAYER_0, bitrate_bps)?;
        }
        Ok(())
    }

    /// 补发初始化之前挂起的码率。失败只告警不重试
    fn flush_pending_bitrate(&mut self) {
        let Some(bitrate_bps) = self.pending_bitrate.take() else {
            return;
        };
        match self.apply_bitrate_change(bitrate_bps) {
            Ok(()) => self.applied_bitrate = bitrate_bps,
            Err(e) => log::warn!("软编码率补发失败 ({} kbps): {}", bitrate_bps / 1000, e),
        }
    }

    /// 单个 `SetOption` 调用。`layer` 取 `SPATIAL_LAYER_ALL`（整体目标）或
    /// `SPATIAL_LAYER_0`（该空域层的码率上限）。
    fn apply_bitrate_option(
        &mut self,
        option: ENCODER_OPTION,
        layer: i32,
        bitrate_bps: u32,
    ) -> Result<(), String> {
        let bitrate = i32::try_from(bitrate_bps)
            .map_err(|_| format!("码率 {bitrate_bps} bps 超出 openh264 的 i32 参数范围"))?;
        let mut info = SBitrateInfo {
            iLayer: layer,
            iBitrate: bitrate,
        };

        // SAFETY: `info` 是 `SBitrateInfo`（C 布局），与 BITRATE / MAX_BITRATE 期望的参数
        // 类型一致；`set_option` 只读该指针，返回时 `info` 仍在作用域内。
        // `raw_api` 的文档警告「不要设置编码器依赖的参数」，而码率正是我们刻意要改的运行期
        // 参数——这正是 openh264 C API 为动态码率提供的官方入口。
        let ret = unsafe {
            self.encoder_mut()
                .raw_api()
                .set_option(option, std::ptr::from_mut(&mut info).cast())
        };
        if ret != 0 {
            return Err(format!("openh264 SetOption({option}) 返回错误码 {ret}"));
        }
        Ok(())
    }

    /// 把 NV12 的交织 UV 拆到 U/V 暂存平面；Y 平面由 [`Nv12Source`] 直接借用。
    ///
    /// openh264 编码入口只接受 I420，交织 UV 无法零拷贝拆开，解交织是固有成本。
    fn deinterleave_uv(&mut self, nv12: &[u8]) -> Result<(), String> {
        let width = self.width;
        let height = self.height;
        let y_len = width * height;
        let uv_len = y_len / 2;
        if nv12.len() < y_len + uv_len {
            return Err(format!(
                "NV12 帧长度不足: 收到 {} 字节，期望 {}",
                nv12.len(),
                y_len + uv_len
            ));
        }

        let uv = &nv12[y_len..y_len + uv_len];

        #[cfg(target_arch = "x86_64")]
        {
            if is_x86_feature_detected!("ssse3") {
                // SAFETY: 长度校验已在上方完成，`u_plane`/`v_plane` 各为 `uv.len()/2`，
                // 由构造不变式（`uv_len = 2 * (w/2) * (h/2)`）保证；两个目标平面互不重叠，
                // 也与源 `uv` 不重叠（源在调用方的帧缓冲里）
                unsafe { deinterleave_uv_ssse3(uv, &mut self.u_plane, &mut self.v_plane) };
                return Ok(());
            }
        }

        deinterleave_uv_scalar(uv, &mut self.u_plane, &mut self.v_plane);
        Ok(())
    }

    /// 拆分 UV 后交给 openh264 编码；采集侧已完成 BT.709 转换，这里不做色彩换算。
    fn encode_nv12(&mut self, nv12: &[u8]) -> Result<(Vec<u8>, bool), String> {
        self.deinterleave_uv(nv12)?;
        let source = Nv12Source {
            nv12,
            width: self.width,
            height: self.height,
            u: &self.u_plane,
            v: &self.v_plane,
        };

        #[cfg(test)]
        let encode_start = std::time::Instant::now();
        // 首帧才触发惰性 InitializeExt（SetThreadNum + AddReference）；
        // 后续帧运行在已持有的线程池上，引用计数保证其不会被其它编码器销毁
        // 字段级拆分借用：`source` 借 `u_plane`/`v_plane`，与 `encoder` 互不重叠
        let encoder = self.encoder.as_mut().expect("编码器在析构前应始终存在");
        let (nalu, is_keyframe) = if self.initialized {
            encode_i420(encoder, &source)?
        } else {
            let _guard = OPENH264_GLOBAL_LOCK.lock();
            encode_i420(encoder, &source)?
        };
        #[cfg(test)]
        {
            self.benchmark_stages.encode_ns = encode_start.elapsed().as_nanos() as u64;
        }

        // 首帧编码成功后底层才真正 Initialize，也才能接受 SetOption
        self.initialized = true;
        self.flush_pending_bitrate();

        Ok((nalu, is_keyframe))
    }

    /// 取得底层编码器；`None` 只存在于 [`Drop`] 取走所有权的瞬间
    fn encoder_mut(&mut self) -> &mut Encoder {
        self.encoder.as_mut().expect("编码器在析构前应始终存在")
    }
}

impl Drop for SoftwareBackend {
    fn drop(&mut self) {
        // Uninitialize 与 WelsDestroySVCEncoder 会触发全局线程池 RemoveInstance，
        // 必须与其它编码器的创建 / 首次 InitializeExt 互斥
        if let Some(encoder) = self.encoder.take() {
            let _guard = OPENH264_GLOBAL_LOCK.lock();
            drop(encoder);
        }
    }
}

/// 标量回退：逐对拆交织，覆盖非 x86_64 与无 SSSE3 的机器
///
/// `u`、`v` 必须各为 `uv.len() / 2`；长度不足时只拆到最短的那个，不报错。
fn deinterleave_uv_scalar(uv: &[u8], u: &mut [u8], v: &mut [u8]) {
    for (pair, (u, v)) in uv
        .as_chunks::<2>()
        .0
        .iter()
        .zip(u.iter_mut().zip(v.iter_mut()))
    {
        *u = pair[0];
        *v = pair[1];
    }
}

/// 交织 UV → 两个连续平面（SSSE3 `pshufb`）
///
/// 每轮消费 16 字节 UV，产出 8 字节 U + 8 字节 V：两次 `pshufb` 分别把偶数位、
/// 奇数位压到低 8 字节，再用 64 位存储写进目标平面。尾部不足 16 字节走标量。
///
/// # Safety
///
/// `uv.len()` 必须为偶数且等于 `u.len() * 2`、`v.len() * 2`；`u`、`v` 互不重叠，
/// 也不与 `uv` 重叠。SSSE3 支持由调用方用 `is_x86_feature_detected!` 校验
/// （`target_feature` 只声明编译期可能性）。
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "ssse3")]
unsafe fn deinterleave_uv_ssse3(uv: &[u8], u: &mut [u8], v: &mut [u8]) {
    use std::arch::x86_64::*;

    // SAFETY: 整块循环只读写 `uv.len() / 16` 个 16 字节块，对应 `u`/`v` 各自的
    // 前 `chunks * 8` 字节；尾部按对补齐其余部分。长度匹配与不重叠由 # Safety 保证
    unsafe {
        let even = _mm_setr_epi8(0, 2, 4, 6, 8, 10, 12, 14, 0, 0, 0, 0, 0, 0, 0, 0);
        let odd = _mm_setr_epi8(1, 3, 5, 7, 9, 11, 13, 15, 0, 0, 0, 0, 0, 0, 0, 0);

        let chunks = uv.len() / 16;
        let mut sp = uv.as_ptr();
        let mut up = u.as_mut_ptr();
        let mut vp = v.as_mut_ptr();

        for _ in 0..chunks {
            let x = _mm_loadu_si128(sp.cast());
            _mm_storel_epi64(up.cast(), _mm_shuffle_epi8(x, even));
            _mm_storel_epi64(vp.cast(), _mm_shuffle_epi8(x, odd));
            sp = sp.add(16);
            up = up.add(8);
            vp = vp.add(8);
        }

        let done = chunks * 8;
        for (i, pair) in uv[chunks * 16..].as_chunks::<2>().0.iter().enumerate() {
            u[done + i] = pair[0];
            v[done + i] = pair[1];
        }
    }
}

/// NV12 帧的零拷贝 I420 视图：Y 直接借用，U/V 由调用方预先解交织。
struct Nv12Source<'a> {
    nv12: &'a [u8],
    width: usize,
    height: usize,
    u: &'a [u8],
    v: &'a [u8],
}

impl YUVSource for Nv12Source<'_> {
    fn dimensions(&self) -> (usize, usize) {
        (self.width, self.height)
    }

    fn strides(&self) -> (usize, usize, usize) {
        (self.width, self.width / 2, self.width / 2)
    }

    fn y(&self) -> &[u8] {
        &self.nv12[..self.width * self.height]
    }

    fn u(&self) -> &[u8] {
        self.u
    }

    fn v(&self) -> &[u8] {
        self.v
    }
}

/// 一次 I420 编码：openh264 本体 + 关键帧判定
///
/// 自由函数而非方法：`Nv12Source` 借 `u_plane`/`v_plane` 的同时还要可变借用
/// `encoder`，字段级拆分借用只在同一函数体内成立。
fn encode_i420<S: YUVSource>(encoder: &mut Encoder, source: &S) -> Result<(Vec<u8>, bool), String> {
    let bitstream = encoder
        .encode(source)
        .map_err(|e| format!("Encode error: {e:?}"))?;
    let is_keyframe = matches!(
        bitstream.frame_type(),
        openh264::encoder::FrameType::IDR | openh264::encoder::FrameType::I
    );
    let output = bitstream.to_vec();
    Ok((output, is_keyframe))
}

/// [`VideoEncodeBackend`] 落点：软编作为第三后端接入统一门面。
/// 能力面以 Err / no-op 诚实作答——软编无显存槽位、不碰设备内存、无在途 GPU 任务
impl VideoEncodeBackend for SoftwareBackend {
    fn kind(&self) -> EncodeBackendKind {
        EncodeBackendKind::Software
    }

    fn coded_align(&self) -> (u32, u32) {
        // 软编无设备粒度对齐，与 NVENC 同取 (1, 1)
        (1, 1)
    }

    fn encode(
        &mut self,
        payload: &FramePayload,
        force_idr: bool,
        _frame_idx: u64,
    ) -> Result<(Bytes, bool), String> {
        #[cfg(test)]
        {
            self.benchmark_stages = BackendStageTimings::default();
        }
        if force_idr {
            self.force_intra_frame();
        }
        match payload.host_slice() {
            Some(bytes) => self
                .encode_nv12(bytes)
                .map(|(out, is_key)| (Bytes::from(out), is_key)),
            None => Err("收到非 RAM 显存载荷，但当前是软件编码器".to_string()),
        }
    }

    /// 软编吃堆块，与设备块走同一个池；它不碰设备，重配也不换内存域，故恒返回空批。
    /// codec 不参与几何比对：软编域只出 H264，上游钳制已保证
    fn reconfigure(
        &mut self,
        new_profile: StreamingProfile,
        new_codec: VideoCodec,
    ) -> Result<Vec<HostBlock>, String> {
        if self.width == new_profile.width() && self.height == new_profile.height() {
            return Ok(Vec::new());
        }
        *self = Self::new(new_profile, new_codec)?;
        Ok(Vec::new())
    }

    /// 运行期改目标码率 (bps)，不重建编码器、不强制关键帧
    ///
    /// 编码器尚未初始化时只记录不落盘：openh264-rs 是惰性初始化（首次 `encode` 才调
    /// `Initialize`），而 openh264 的 `SetOption` 在未初始化时会直接返回 `cmInitExpected`。
    /// 定档命令重建软编后会立刻下发码率，正好落在这一刻，不延后就会变成一次假失败。
    fn set_bitrate(&mut self, bitrate_bps: u32) -> Result<(), String> {
        if bitrate_bps == self.applied_bitrate {
            self.pending_bitrate = None;
            return Ok(());
        }
        if !self.initialized {
            self.pending_bitrate = Some(bitrate_bps);
            return Ok(());
        }
        self.apply_bitrate_change(bitrate_bps)?;
        self.applied_bitrate = bitrate_bps;
        self.pending_bitrate = None;
        Ok(())
    }

    fn import_vram_slots(&mut self, _descriptors: &mut [VramSlotDescriptor]) -> Result<(), String> {
        Err("软件编码器不支持显存槽位注册".to_string())
    }

    fn clear_vram_slots(&mut self) {}

    fn drain(&mut self) -> Result<(), String> {
        Ok(())
    }

    #[cfg(test)]
    fn benchmark_stages(&self) -> BackendStageTimings {
        self.benchmark_stages
    }
}

/// 把 `h264_level_idc` 的结果映射到 openh264 的 `Level` 枚举
fn openh264_level(width: usize, height: usize, fps: usize, bitrate_bps: usize) -> Level {
    match h264_level_idc(width, height, fps, (bitrate_bps / 1000) as u32) {
        0..=30 => Level::Level_3_0,
        31 => Level::Level_3_1,
        32 => Level::Level_3_2,
        40 => Level::Level_4_0,
        41 => Level::Level_4_1,
        42 => Level::Level_4_2,
        50 => Level::Level_5_0,
        51 => Level::Level_5_1,
        _ => Level::Level_5_2,
    }
}

/// 测试专用：定位或下载官方预编译库并注入（幂等）；失败返回 false。
#[cfg(test)]
pub(crate) fn init_api_for_tests() -> bool {
    static ATTEMPTED: OnceLock<bool> = OnceLock::new();
    *ATTEMPTED.get_or_init(|| {
        let archive = if cfg!(windows) {
            "openh264-2.6.0-win64.dll.bz2"
        } else {
            "libopenh264-2.6.0-linux64.8.so.bz2"
        };
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target/test-assets");
        let _ = std::fs::create_dir_all(&dir);
        if init_from_dir(&dir).contains(&VideoCodec::H264) {
            return true;
        }
        let bz2 = dir.join(format!("{OPENH264_LIB_NAME}.bz2"));
        let fetched = std::process::Command::new("curl")
            .args(["-fSL", "--max-time", "120", "-o"])
            .arg(&bz2)
            .arg(format!("https://ciscobinary.openh264.org/{archive}"))
            .status()
            .map(|s| s.success())
            .unwrap_or(false);
        if !fetched {
            eprintln!("跳过软编用例：openh264 测试库不可用（无法下载，检查网络）");
            return false;
        }
        init_from_dir(&dir).contains(&VideoCodec::H264)
    })
}

/// 统计 Annex-B 码流里的 VCL NAL（1 = 非 IDR 分片，5 = IDR 分片）
#[cfg(test)]
fn vcl_nal_count(stream: &[u8]) -> usize {
    let (mut count, mut i) = (0usize, 0usize);
    while i + 3 <= stream.len() {
        if stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1 {
            let nal_type = stream[i + 3] & 0x1f;
            if nal_type == 1 || nal_type == 5 {
                count += 1;
            }
            i += 3;
        } else {
            i += 1;
        }
    }
    count
}

#[cfg(test)]
mod tests {
    use openh264::decoder::{Decoder, DecoderConfig};

    use super::*;

    #[test]
    fn test_encode_1080p_and_720p() {
        if !init_api_for_tests() {
            eprintln!("跳过：openh264 测试库不可用");
            return;
        }
        let p1080 = StreamingProfile::new(1920, 1080, 60, 12_400_000);
        let mut enc1080 = SoftwareBackend::new(p1080, crate::encode::VideoCodec::H264)
            .expect("Should create 1080p encoder");
        assert_eq!(enc1080.height(), 1080);
        let dummy1080 = vec![128u8; p1080.width() * p1080.height() * 3 / 2];
        let (nalu1080, is_keyframe1080) = enc1080
            .encode_nv12(&dummy1080)
            .expect("Should encode 1080p frame");
        assert!(!nalu1080.is_empty(), "Encoded NALU should not be empty");
        assert!(is_keyframe1080, "OpenH264 首帧必须是 IDR 关键帧");

        let p900 = StreamingProfile::new(1600, 900, 60, 9_600_000);
        let mut enc900 = SoftwareBackend::new(p900, crate::encode::VideoCodec::H264)
            .expect("Should create 900p encoder");
        assert_eq!(enc900.width(), 1600);
        assert_eq!(enc900.height(), 900);
        let dummy900 = vec![128u8; p900.width() * p900.height() * 3 / 2];
        let (nalu900, is_keyframe900) = enc900
            .encode_nv12(&dummy900)
            .expect("Should encode 900p frame");
        assert!(!nalu900.is_empty(), "Encoded NALU should not be empty");
        assert!(is_keyframe900, "OpenH264 首帧必须是 IDR 关键帧");

        let p720 = StreamingProfile::new(1280, 720, 60, 7_000_000);
        let mut enc720 = SoftwareBackend::new(p720, crate::encode::VideoCodec::H264)
            .expect("Should create 720p encoder");
        assert_eq!(enc720.width(), 1280);
        assert_eq!(enc720.height(), 720);
        let dummy720 = vec![128u8; 1280 * 720 * 3 / 2];
        let (nalu720, is_keyframe720) = enc720
            .encode_nv12(&dummy720)
            .expect("Should encode 720p frame");
        assert!(!nalu720.is_empty(), "Encoded NALU should not be empty");
        assert!(is_keyframe720, "OpenH264 首帧必须是 IDR 关键帧");
    }

    /// 多 slice 是软编真并行的前提：openh264 在单 slice 下把 `iMultipleThreadIdc`
    /// 压回 1，内部线程池根本不会创建。这里同时钉住两点——确实切出多个 VCL NAL，
    /// 以及多 slice 码流仍然可解码（去块滤波在 slice 边界会关闭，切碎了会花屏）
    #[test]
    fn test_encoded_frame_is_multi_slice_and_decodable() {
        if !init_api_for_tests() {
            eprintln!("跳过：openh264 测试库不可用");
            return;
        }
        let (w, h) = (1280usize, 720usize);
        let profile = StreamingProfile::new(w, h, 60, 7_000_000);
        let mut enc = SoftwareBackend::new(profile, crate::encode::VideoCodec::H264)
            .expect("Should create encoder");

        // 必须是真的有内容才花得掉码率：均匀填充会被压成几十字节，
        // 连带只切出一个 slice——那样的输入证明不了并行前提
        let mut nv12 = vec![0u8; w * h * 3 / 2];
        for (i, px) in nv12.iter_mut().enumerate() {
            *px = (i * 37 % 251) as u8;
        }

        let (nalu, is_keyframe) = enc.encode_nv12(&nv12).expect("编码应成功");
        assert!(is_keyframe, "首帧必须是 IDR");
        let vcl = vcl_nal_count(&nalu);
        assert!(
            vcl > 1,
            "单 slice 会让 openh264 退回单线程，实际 VCL NAL 数 {vcl}"
        );

        let api = load_api().expect("加载 openh264");
        let mut decoder = Decoder::with_api_config(api, DecoderConfig::new()).expect("建解码器");
        let frame = decoder
            .decode(&nalu)
            .expect("多 slice 码流必须可解码")
            .expect("应解出一帧");
        assert_eq!(frame.dimensions(), (w, h));
    }

    /// 升 / 降码率都必须被 openh264 接受，且初始化之前收到的码率要能延后补发。
    ///
    /// 真正钉住的是「两个 SetOption 的顺序」：`iMaxSpatialBitrate` 建编码器时就等于初始目标
    /// 码率，若升码率时先改目标，`WelsBitRateVerification` 会以 max < target 拒绝。
    #[test]
    fn test_set_bitrate_both_directions() {
        if !init_api_for_tests() {
            eprintln!("跳过：openh264 测试库不可用");
            return;
        }
        let profile = StreamingProfile::new(1280, 720, 60, 7_000_000);
        let initial = profile.bitrate() as u32;
        let raised = initial * 3 / 2;
        let dummy = vec![128u8; 1280 * 720 * 3 / 2];
        let mut enc = SoftwareBackend::new(profile, crate::encode::VideoCodec::H264)
            .expect("Should create encoder");

        // 首帧之前：底层还没 Initialize，SetOption 只会返回 cmInitExpected，必须挂起
        enc.set_bitrate(raised).expect("首帧前改码率不应报错");
        assert_eq!(enc.pending_bitrate, Some(raised));
        assert_eq!(
            enc.applied_bitrate, initial,
            "未初始化时不得改 applied_bitrate"
        );

        enc.encode_nv12(&dummy).expect("首帧编码应成功");
        assert_eq!(enc.pending_bitrate, None, "首帧后必须补发挂起的码率");
        assert_eq!(enc.applied_bitrate, raised, "补发必须真的落到编码器上");

        // 初始化之后：降码率走「先降目标、再降上限」
        enc.set_bitrate(initial / 2).expect("降码率必须成功");
        assert_eq!(enc.applied_bitrate, initial / 2);

        // 同值重复下发是幂等空操作
        enc.set_bitrate(initial / 2).expect("同值下发不应报错");
        assert_eq!(enc.applied_bitrate, initial / 2);

        let (nalu, _) = enc.encode_nv12(&dummy).expect("改码率后仍应能编码");
        assert!(!nalu.is_empty(), "改码率后编码产物不应为空");
    }

    /// 首帧之外不得出现周期 IDR
    #[test]
    fn test_no_periodic_idr_without_force() {
        if !init_api_for_tests() {
            eprintln!("跳过：openh264 测试库不可用");
            return;
        }
        let (w, h, fps) = (640usize, 360usize, 60usize);
        let profile = StreamingProfile::new(w, h, fps, 2_000_000);
        let mut enc = SoftwareBackend::new(profile, crate::encode::VideoCodec::H264)
            .expect("Should create encoder");
        let dummy = vec![128u8; w * h * 3 / 2];

        let (_, first_is_key) = enc.encode_nv12(&dummy).expect("首帧编码应成功");
        assert!(first_is_key, "首帧必须是 IDR");

        for frame in 1..=fps + 5 {
            let (_, is_key) = enc.encode_nv12(&dummy).expect("后续帧编码应成功");
            assert!(!is_key, "第 {frame} 帧不得出现周期 IDR");
        }
    }

    /// 多线程并发创建、首帧初始化、编码与析构：OpenH264 的进程级线程池单例
    /// （`SetThreadNum` + `AddReference` / `RemoveInstance`）在并发生命周期下的非原子切换
    /// 会引发 SIGSEGV，且每编码器独立 dlopen/dlclose 会在析构时卸载仍被工作线程使用的 .so。
    #[test]
    fn test_concurrent_encoder_lifecycle() {
        if !init_api_for_tests() {
            eprintln!("跳过：openh264 测试库不可用");
            return;
        }
        let (w, h) = (640usize, 360usize);
        let mut nv12 = vec![0u8; w * h * 3 / 2];
        for (i, px) in nv12.iter_mut().enumerate() {
            *px = (i * 37 % 251) as u8;
        }
        let threads = thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4)
            .clamp(4, 8);

        let handles: Vec<_> = (0..threads)
            .map(|id| {
                let nv12 = nv12.clone();
                thread::spawn(move || {
                    let profile = StreamingProfile::new(w, h, 60, 2_000_000 + id * 100_000);
                    for _ in 0..4 {
                        let mut enc =
                            SoftwareBackend::new(profile, crate::encode::VideoCodec::H264)
                                .expect("并发构建编码器应成功");
                        // 首帧触发 InitializeExt（线程池 AddReference），后续帧走编码热路径
                        let (first, is_key) = enc.encode_nv12(&nv12).expect("并发首帧编码应成功");
                        assert!(!first.is_empty() && is_key, "首帧必须是非空 IDR");
                        for _ in 0..3 {
                            let (nalu, _) = enc.encode_nv12(&nv12).expect("并发编码应成功");
                            assert!(!nalu.is_empty(), "编码产物不应为空");
                        }
                        // 离开作用域触发 Uninitialize 与销毁（线程池 RemoveInstance）
                        drop(enc);
                    }
                })
            })
            .collect();
        for handle in handles {
            handle.join().expect("并发编码器线程不得崩溃");
        }
    }

    /// SSSE3 拆分必须与标量回退逐字节一致，含不足 16 字节的尾部
    #[test]
    fn test_deinterleave_uv_matches_scalar() {
        // 162 = 10 个整块 + 1 对尾部；其余长度覆盖整块与零尾部的边界
        for len in [2usize, 16, 30, 32, 162, 1024, 1920 * 1080 / 2] {
            let uv: Vec<u8> = (0..len).map(|i| ((i * 37 + 11) % 251) as u8).collect();
            let mut slow_u = vec![0u8; len / 2];
            let mut slow_v = vec![0u8; len / 2];
            deinterleave_uv_scalar(&uv, &mut slow_u, &mut slow_v);

            let mut fast_u = vec![0u8; len / 2];
            let mut fast_v = vec![0u8; len / 2];
            #[cfg(target_arch = "x86_64")]
            {
                if is_x86_feature_detected!("ssse3") {
                    // SAFETY: 三个缓冲长度分别为 len、len/2、len/2 且互不重叠，
                    // len 为偶数；SSSE3 已运行时检测
                    unsafe { deinterleave_uv_ssse3(&uv, &mut fast_u, &mut fast_v) };
                    assert_eq!(fast_u, slow_u, "len={len}: U 平面与标量实现不一致");
                    assert_eq!(fast_v, slow_v, "len={len}: V 平面与标量实现不一致");
                    continue;
                }
            }
            // 无 SSSE3 的机器上没有快速路径可对比
            let _ = (fast_u, fast_v);
        }
    }

    /// 目录来源与 Java 安装器同序：库文件优先，其次官方归档
    #[test]
    fn test_candidate_sources_prefer_library_then_archive() {
        let dir = std::env::temp_dir().join(format!("vistrel-softlib-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let lib_name = "libopenh264.so";
        let archive = dir.join(format!("{lib_name}.bz2"));
        let library = dir.join(lib_name);

        assert!(
            candidate_sources(&dir, lib_name).is_empty(),
            "空目录没有可用来源"
        );

        std::fs::write(&archive, b"archive").unwrap();
        assert_eq!(candidate_sources(&dir, lib_name), vec![archive.clone()]);

        std::fs::write(&library, b"library").unwrap();
        assert_eq!(
            candidate_sources(&dir, lib_name),
            vec![library, archive],
            "解压后的库文件必须排在归档之前"
        );

        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// 归档损坏时解压失败：不得在目录里留下半成品库文件
    #[test]
    fn test_install_corrupt_archive_leaves_no_partial_library() {
        let dir =
            std::env::temp_dir().join(format!("vistrel-softlib-corrupt-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let archive = dir.join("libopenh264.so.bz2");
        std::fs::write(&archive, b"not a bzip2 stream").unwrap();

        let err = install(&archive).unwrap_err();

        assert!(err.contains("解压失败"), "错误信息应说明解压失败: {err}");
        assert!(
            !dir.join("libopenh264.so").exists(),
            "解压失败不得留下半成品库文件"
        );
        assert!(archive.exists(), "失败时保留原始归档，便于用户重新导入");

        std::fs::remove_dir_all(&dir).unwrap();
    }
}
