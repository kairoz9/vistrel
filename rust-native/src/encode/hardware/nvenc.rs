//! 纯手写 NVENC 视频编码模块 (Pure Handwritten NVENC Subsystem)
//!
//! 零外部 FFI crate 依赖，原生动态加载驱动，解耦显存槽位持久预注册与单帧轻量映射。

#![expect(
    non_snake_case,
    reason = "文件内直接使用 NVENC / CUDA 头文件的原生命名 (nvEnc*, NV_ENC_*)"
)]

pub(crate) mod cuda;
pub(crate) mod dl;
#[expect(clippy::all, reason = "bindgen 生成代码按项目规则整体豁免")]
pub(crate) mod ffi;
pub(crate) mod session;
pub(crate) mod session_params;

/// 取出 NVENC 函数表中的必需函数指针。
///
/// 函数表由驱动侧 `NvEncodeAPICreateInstance` 填充，旧版驱动对新增槽位会填 NULL
/// 统一经此宏转换为可诊断错误，避免直接 `unwrap()` 在热路径上 panic。
///
/// 刻意定义在 `pub mod` 之后：子模块必须显式 `use crate::encode::hardware::nvenc::nvfn;`，
/// 依赖关系写在文件头部而不是藏在声明顺序里。
macro_rules! nvfn {
    ($driver:expr, $name:ident) => {
        $driver
            .api()
            .$name
            .ok_or_else(|| format!("当前 NVENC 驱动不支持 {}", stringify!($name)))?
    };
}

use nvfn;

use std::ffi::c_void;
use std::sync::Arc;
use std::time::{Duration, Instant};

use bytes::Bytes;
use cudarc::driver::{CudaContext, CudaStream};

use crate::encode::encoder::{EncodeBackendKind, VideoEncodeBackend};
use crate::encode::hardware::slots::{SlotTable, VramSlotDescriptor, ensure_batch_geometry};
use crate::encode::pool::{HostBlock, POOL_DEPTH, slot_bytes};
use crate::encode::{EncodeStage, FramePayload, StageCell, StreamingProfile, VideoCodec};

pub(crate) use cuda::new_cuda_context;
use cuda::{
    COLOR_NUM_CHANNELS_RGBA, PinnedHostHandle, VramSlot, import_cuda_slot, wait_timeline_sem,
};
pub(crate) use dl::{NvencDriver, ensure_cuda_init, probe_cuda};
use ffi::*;
use session::NvencSession;

/// 一帧送入编码器的画面规格：宽高 + 行距 + 像素格式
///
/// 宽高只能来自 `StreamingProfile`——NVENC 要求 `inputWidth/Height` 与
/// `nvEncInitializeEncoder` 时一致，规格因此由档位派生，不独立给出
#[derive(Debug, Clone, Copy)]
pub(crate) struct InputSpec {
    pub(crate) width: usize,
    pub(crate) height: usize,
    /// 输入行距：主机 NV12 为 width，CUDA 数组为 width * 4（与 register_resource 一致）
    pub(crate) pitch: usize,
    pub(crate) buffer_format: ffi::NV_ENC_BUFFER_FORMAT,
}

/// 一台 NVENC 编码会话的句柄，由 `nvEncOpenEncodeSessionEx` 产生
///
/// 构造成功即独占所有权：交给 [`NvencSession`](session::NvencSession) 之前的任何失败路径上掉出作用域
/// 都会销毁编码器，会话失败中途不再泄漏 NVENC 会话。自带驱动句柄，销毁时驱动
/// 库必定仍在——不依赖外部字段次序。
pub(crate) struct EncoderHandle {
    raw: *mut c_void,
    driver: NvencDriver,
}

impl Drop for EncoderHandle {
    fn drop(&mut self) {
        let Some(destroy) = self.driver.api().nvEncDestroyEncoder else {
            return;
        };
        unsafe {
            // SAFETY: raw 由 nvEncOpenEncodeSessionEx 成功创建且尚未销毁；
            // driver 由本字段持有，函数表在调用期间有效
            let _ = destroy(self.raw);
        }
    }
}

/// 一个输出码流缓冲句柄，由 `nvEncCreateBitstreamBuffer` 产生
///
/// 生命周期严格短于 `EncoderHandle`：`nvEncDestroyBitstreamBuffer` 需要 encoder。
#[derive(Debug, Clone, Copy)]
struct BitstreamHandle(*mut c_void);

/// 一个输入资源的注册句柄，由 `nvEncRegisterResource` 产生
///
/// 与 `CUarray` 在底层同为指针，但互不通用——这正是本类型存在的理由。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RegisteredResource(*mut c_void);

// 编译期守卫：句柄一旦变回 Copy/Clone，就能复制出第二个「所有者」，
// Drop 逻辑随即失效（重复销毁）。冲突即编译错误
const _: () = {
    #[expect(dead_code, reason = "仅作为编译期约束载体，无运行时调用方")]
    trait SingleOwner {}
    impl<T: Copy> SingleOwner for T {}
    impl SingleOwner for EncoderHandle {}
};

impl EncoderHandle {
    /// 出参校验：驱动在失败路径上可能留下未写入的 `null`
    #[inline]
    fn from_raw(driver: NvencDriver, raw: *mut c_void) -> Option<Self> {
        (!raw.is_null()).then_some(Self { raw, driver })
    }

    #[inline(always)]
    pub(crate) fn as_raw(&self) -> *mut c_void {
        self.raw
    }
}

impl BitstreamHandle {
    #[inline]
    fn from_raw(raw: *mut c_void) -> Option<Self> {
        (!raw.is_null()).then_some(Self(raw))
    }

    #[inline(always)]
    pub(crate) fn as_raw(self) -> *mut c_void {
        self.0
    }
}

impl RegisteredResource {
    #[inline]
    fn from_raw(raw: *mut c_void) -> Option<Self> {
        (!raw.is_null()).then_some(Self(raw))
    }

    #[inline(always)]
    pub(crate) fn as_raw(self) -> *mut c_void {
        self.0
    }
}

/// 一个已导入的显存槽位，连同它在当前会话上的 NVENC 注册句柄
struct SlotEntry {
    cuda: VramSlot,
    /// 注册句柄；空表示尚未登记或已归还
    registered: Option<RegisteredResource>,
}

impl SlotEntry {
    fn new(cuda: VramSlot) -> Self {
        Self {
            cuda,
            registered: None,
        }
    }
}

impl Drop for SlotEntry {
    fn drop(&mut self) {
        // 释放点是唯一能检查「句柄是否已归还」的地方：带着注册去释放 CUarray，
        // 驱动就会拿着指向已释放显存的注册继续存活
        debug_assert!(
            self.registered.is_none(),
            "槽位在仍注册时被释放：句柄必须先通过 take 归还"
        );
    }
}

/// NVENC 硬件编码后端门面
///
/// 注册的建立与撤销只发生在控制面：`new` / `import_vram_slots` / `clear_vram_slots` /
/// `reconfigure`。编码路径不判断、不分配、不注册——查不到句柄就报错。
pub(crate) struct NvencBackend {
    cuda_ctx: Arc<CudaContext>,
    /// 当前编码会话；重建期间与失败后为 `None`——失败不保留旧会话，
    /// 由下一次协商（用户刷新）整体重建
    session: Option<NvencSession>,
    /// 锁页块所有权：与交付帧池的块句柄共享持有，全部句柄消失时回收
    /// （排在 `session` 之后，保证先注销输入登记再放开内存）
    blocks: Vec<PinnedHostHandle>,
    slots: SlotTable<SlotEntry>,
    /// 编码阻塞阶段出口：本后端只写阶段码，心跳由编码循环推进
    stage: Arc<StageCell>,
    /// 必须排在 session / slots 之后（字段按声明顺序析构）：NVENC 在 set_io 时
    /// 拷贝句柄值并在会话存续期间持续使用，流对象必须比会话活得久（先销毁流会导致编码
    /// 路径 SIGSEGV，本机实验证实）；cudarc 流内部持有的 Arc<CudaContext> 也是全后端
    /// CUDA 资源析构期间唯一的上下文锚——排在它们之后才释放。
    stream: Arc<CudaStream>,
    /// 测试并发闸（见 [`crate::encode::hardware::testing`]）：声明在最后，字段按声明顺序析构，
    /// 闸位等整套 CUDA 资源清完才归还。
    #[cfg(test)]
    #[allow(dead_code)]
    gpu_slot: Arc<crate::encode::hardware::testing::GpuSlot>,
}

impl Drop for NvencBackend {
    fn drop(&mut self) {
        // 固定次序析构：注册句柄 → 槽位显存 → 会话（输入缓冲随会话析构，见
        // `NvencSession::drop`）。只在编码 actor 线程析构，上下文已绑定
        self.clear_vram_slots();
    }
}

/// 排空等待的超时（2s）：已远超一帧的编码时间，超了就是上下文侧出了问题。
/// 与 Vulkan 编码路径的等待超时同一纪律——等待必须有界，失败即弃置
const DRAIN_TIMEOUT: Duration = Duration::from_secs(2);

/// 排空轮询间隔：事件查询是纯状态读取的非阻塞调用，轮询期间 CPU 占用可忽略
const DRAIN_POLL_INTERVAL: Duration = Duration::from_millis(10);

impl NvencBackend {
    /// 当前会话；重建失败后为 Err
    fn session(&self) -> Result<&NvencSession, String> {
        self.session
            .as_ref()
            .ok_or_else(|| "NVENC 会话不可用".to_string())
    }

    fn session_mut(&mut self) -> Result<&mut NvencSession, String> {
        self.session
            .as_mut()
            .ok_or_else(|| "NVENC 会话不可用".to_string())
    }

    /// 拆旧建新：NVENC 并发会话配额有限，新旧会话不得并存
    ///
    /// 先归还槽位注册再拆会话，新会话才拿得到配额。失败不恢复旧会话，后端保持
    /// 无会话态，由下一次协商（用户刷新）重建；返回 Err 时槽位表已清空。
    /// 几何超过当前块容量时换一批新尺寸锁页块并交回调用方装池；旧块由帧池旧批
    /// 句柄保活，句柄全部消失时在编码线程回收。缩小时沿用大块，不额外换批。
    fn rebuild_session(
        &mut self,
        new_profile: StreamingProfile,
        new_codec: VideoCodec,
    ) -> Result<Vec<HostBlock>, String> {
        let driver = match &self.session {
            Some(session) => session.driver(),
            None => NvencDriver::load()?,
        };
        // 槽位句柄绑定旧会话，必须在拆会话前归还
        self.clear_vram_slots();
        drop(self.session.take());

        let needed = slot_bytes(&new_profile, (1, 1));
        let reuse = self
            .blocks
            .first()
            .is_some_and(|block| block.capacity() >= needed);
        let wrap_err = |e: String| {
            format!(
                "NVENC 会话重建失败（{}x{} {:?}）: {e}",
                new_profile.width(),
                new_profile.height(),
                new_codec
            )
        };

        let (session, fresh_blocks) = if reuse {
            let session = NvencSession::new(
                driver,
                self.cuda_ctx.clone(),
                new_profile,
                new_codec,
                &self.blocks,
                self.stream.cu_stream(),
            )
            .map_err(wrap_err)?;
            (session, Vec::new())
        } else {
            let new_blocks: Vec<PinnedHostHandle> = (0..POOL_DEPTH)
                .map(|_| PinnedHostHandle::alloc(needed, Arc::clone(&self.cuda_ctx)))
                .collect::<Result<_, _>>()?;
            let session = NvencSession::new(
                driver,
                self.cuda_ctx.clone(),
                new_profile,
                new_codec,
                &new_blocks,
                self.stream.cu_stream(),
            )
            .map_err(wrap_err)?;
            let handles: Vec<HostBlock> = new_blocks
                .iter()
                .map(|block| HostBlock::Cuda(block.clone()))
                .collect();
            // 旧批块由帧池旧句柄保活，最后一个句柄随编码线程清 stale 释放
            self.blocks = new_blocks;
            (session, handles)
        };
        self.session = Some(session);
        Ok(fresh_blocks)
    }

    /// 按档位构建（主机帧一律 NV12，行距即宽度）
    ///
    /// 帧块必须分配在**本后端自己的 CUDA 上下文**上，且几何一变也不失效
    /// （`cuda_ctx` 不随会话重建），因此构造时分配一次，块句柄随构造交回门面装进帧池。
    /// 任一分配或会话建立失败即整体构造失败，已分配的块随构造返回就地析构（仍在编码线程）。
    pub(crate) fn new(
        profile: StreamingProfile,
        codec: VideoCodec,
        stage: Arc<StageCell>,
    ) -> Result<(Self, Vec<HostBlock>), String> {
        // 闸位必须在 CUDA 上下文绑定与 NVENC 会话创建之前领取
        #[cfg(test)]
        let gpu_slot = crate::encode::hardware::testing::GpuSlot::cuda();

        let driver = NvencDriver::load()?;
        let cuda_ctx = new_cuda_context(crate::encode::hardware::nvenc_device_ordinal())?;
        cuda_ctx
            .bind_to_thread()
            .map_err(|e| format!("CUDA 上下文绑定失败: {e}"))?;
        let stream = cuda_ctx
            .new_stream()
            .map_err(|e| format!("CUDA 流创建失败: {e}"))?;

        // 池块先分配：会话构造期就要用它们的基址包装成系统内存输入缓冲，
        // 会话因此不会出现「已建但还没有输入缓冲」的状态
        let block_bytes = slot_bytes(&profile, (1, 1));
        let blocks: Vec<PinnedHostHandle> = (0..POOL_DEPTH)
            .map(|_| PinnedHostHandle::alloc(block_bytes, Arc::clone(&cuda_ctx)))
            .collect::<Result<_, _>>()?;
        let handles: Vec<HostBlock> = blocks
            .iter()
            .map(|block| HostBlock::Cuda(block.clone()))
            .collect();
        let session = NvencSession::new(
            driver,
            cuda_ctx.clone(),
            profile,
            codec,
            &blocks,
            stream.cu_stream(),
        )?;

        Ok((
            Self {
                cuda_ctx,
                session: Some(session),
                blocks,
                slots: SlotTable::new(),
                stage,
                stream,
                // 测试并发闸：构造入口领取，字段按声明顺序析构，
                // 声明在最后才能等整套 CUDA 资源清完之后再归还闸位
                #[cfg(test)]
                gpu_slot,
            },
            handles,
        ))
    }

    /// 显存槽位编码：等待生产者就绪 → 映射 → 提交 → 锁定 → 拷出 → 解映射
    ///
    /// 前置校验失败（查不到槽位/未注册/几何过期）与编码失败统一以 Err 出口；
    /// 槽位认领随帧载荷析构归还，本方法只写阶段码
    fn encode_vram_slot(
        &mut self,
        slot_idx: u32,
        sync_value: u64,
        force_idr: bool,
        frame_idx: u64,
    ) -> Result<(Vec<u8>, bool), String> {
        // 1. 取槽位的时间线信号量、注册句柄与几何（都是槽位自己的属性）
        let entry = self
            .slots
            .get(slot_idx)
            .ok_or_else(|| format!("Vram slot {slot_idx} not found in pre-registered slots"))?;
        let registered = entry
            .registered
            .ok_or_else(|| format!("Vram slot {slot_idx} 尚未在当前会话上注册"))?;
        let (ext_sem, slot_width, slot_height) =
            (entry.cuda.ext_sem, entry.cuda.width, entry.cuda.height);
        // 兜底不变量：旧代帧已在 Actor 入口被拒收，导入期整批校验也保证
        // 槽位几何与会话一致，到这里还不符只可能是前两道防线的漏网。核对仍必须在
        // 等待与映射之前，让漏网帧以可诊断的错误丢在入口而不是交给驱动
        let profile = *self.session()?.profile();
        let (profile_width, profile_height) = (profile.width() as u32, profile.height() as u32);
        if slot_width != profile_width || slot_height != profile_height {
            return Err(format!(
                "Vram slot {slot_idx} 几何 {slot_width}x{slot_height} 与编码器 {profile_width}x{profile_height} 不一致"
            ));
        }
        // 2. 时间线信号量等待：异步入队进专属 CUDA Stream，由 GPU 硬件流调度
        self.stage.set(EncodeStage::WaitTimeline);
        wait_timeline_sem(ext_sem, sync_value, self.stream.cu_stream())?;
        // 3. 映射 → 提交 → 锁定 → 拷出 → 解映射
        let spec = InputSpec {
            width: slot_width as usize,
            height: slot_height as usize,
            pitch: (slot_width * COLOR_NUM_CHANNELS_RGBA) as usize,
            buffer_format: NV_ENC_BUFFER_FORMAT::NV_ENC_BUFFER_FORMAT_ABGR,
        };
        // 直接拆字段借用：`session` 与 `stage` 互不相交，走 `session_mut()` 会整借 `self`
        self.session
            .as_mut()
            .ok_or_else(|| "NVENC 会话不可用".to_string())?
            .encode_from_resource(registered, spec, force_idr, frame_idx, &self.stage)
    }
}

/// [`VideoEncodeBackend`] 落点：NVENC 的 CUDA 上下文全部内化于本 adapter，绝不外泄——
/// 门面与调用方只见 trait 方法。
impl VideoEncodeBackend for NvencBackend {
    fn kind(&self) -> EncodeBackendKind {
        EncodeBackendKind::Nvenc
    }

    fn coded_align(&self) -> (u32, u32) {
        // NVENC 会话按显示尺寸建（inputWidth 必须与 nvEncInitializeEncoder 一致），无设备粒度对齐
        (1, 1)
    }

    fn is_usable(&self) -> bool {
        self.session.is_some()
    }

    /// 批量注册导入显存槽位并一次性完成 NVENC 资源预注册
    fn import_vram_slots(&mut self, descriptors: &mut [VramSlotDescriptor]) -> Result<(), String> {
        if descriptors.is_empty() {
            return Err("待导入显存描述符列表为空".to_string());
        }

        // 几何核验先于任何状态变更：不符批次整批拒绝时既有槽位表原样保留，
        // 与 import_all 的全成全败同层
        //
        // NVENC 无设备粒度对齐，编码尺寸即采集尺寸：只收一种几何
        let profile = *self.session()?.profile();
        ensure_batch_geometry(
            descriptors,
            (profile.width() as u32, profile.height() as u32),
            None,
        )?;

        // 阶段零：整表清空——注册句柄先归还再释放 CUarray，否则驱动会拿着已销毁的
        // 显存去注销。只清槽位：系统内存输入缓冲不经注册表，不受影响。
        // 旧槽位不保留可用性：重导入是整批事务，失败即整批报错降级 RAM 回读
        self.clear_vram_slots();

        // 阶段一：导入外部显存
        if let Err(e) = self.slots.import_all(descriptors, |desc| {
            import_cuda_slot(desc).map(SlotEntry::new)
        }) {
            log::error!("显存槽位导入失败: {}", e);
            return Err(e);
        }
        // 阶段二：为全部新槽位建立预注册，失败即整表清空。
        // 注册期间句柄不落表：全部成功才一次性写入，任一失败则把已建立的逐个归还
        let mut registered: Vec<(u32, RegisteredResource)> = Vec::with_capacity(self.slots.len());
        let mut failure = None;
        let session = self.session()?;
        for (slot_idx, entry) in self.slots.iter() {
            let slot = &entry.cuda;
            match session.register_resource(
                NV_ENC_INPUT_RESOURCE_TYPE::NV_ENC_INPUT_RESOURCE_TYPE_CUDAARRAY,
                slot.cu_array.as_ptr().cast(),
                slot.width,
                slot.height,
                slot.width * COLOR_NUM_CHANNELS_RGBA,
                NV_ENC_BUFFER_FORMAT::NV_ENC_BUFFER_FORMAT_ABGR,
            ) {
                Ok(handle) => registered.push((slot_idx, handle)),
                Err(e) => {
                    failure = Some(e);
                    break;
                }
            }
        }

        // 任一注册失败：归还已建立的句柄后整表清空，保持「槽位只在当前 encoder 上有效」
        if let Some(e) = failure {
            for (_, handle) in registered {
                if let Some(session) = &self.session {
                    session.unregister_resource(handle);
                }
            }
            self.clear_vram_slots();
            return Err(e);
        }

        for (slot_idx, handle) in registered {
            if let Some(entry) = self.slots.get_mut(slot_idx) {
                entry.registered = Some(handle);
            }
        }
        Ok(())
    }

    /// 清空槽位表并释放底层显存句柄
    ///
    /// 释放外部信号量前先有界 drain 本流：所有 `wait_timeline_sem` 都入队于此，
    /// 事件完成即代表在途 wait 已结束，避免 `cuDestroyExternalSemaphore` 竞态。
    /// drain 失败时弃置 CUDA 句柄（上下文不可信，销毁可能同样挂死）。
    /// 随后先解注册再释放 CUarray，否则驱动会拿着已销毁的显存去注销。
    /// 只清槽位：系统内存输入缓冲是持久句柄，不挂注册表，原样保留。
    /// 无会话时句柄已随旧会话失效，只丢包装，不再触碰驱动。
    fn clear_vram_slots(&mut self) {
        let drained = self.slots.iter().next().is_none() || self.drain().is_ok();
        if !drained {
            log::error!("释放显存槽位前排空失败，弃置 CUDA 句柄");
        }
        if let Some(session) = &self.session {
            for entry in self.slots.values_mut() {
                if let Some(registered) = entry.registered.take() {
                    session.unregister_resource(registered);
                }
            }
        }
        if drained {
            self.slots.clear();
        } else {
            std::mem::forget(std::mem::take(&mut self.slots));
        }
    }

    /// 提前拆掉 NVENC 会话与显存槽位，保留锁页块本体
    ///
    /// 重建/换后端时 NVENC 并发会话配额有限，旧会话必须先关闭才能开新会话；
    /// 块内存则须留到池确认该批块句柄全部消失后才能释放。
    fn shutdown_session(&mut self) {
        self.clear_vram_slots();
        self.session = None;
    }

    /// 重新配置编码器分辨率与码率
    ///
    /// 几何与 codec 都未变时走会话内 `nvEncReconfigureEncoder`（帧率 / 码率）；
    /// 否则重建：max 包络是构造期常量，AV1 要求 level 覆盖包络，放宽到 4K 又会
    /// 拒绝 720p 的 level，所以包络只能与当前档位同源。
    fn reconfigure(
        &mut self,
        new_profile: StreamingProfile,
        new_codec: VideoCodec,
    ) -> Result<Vec<HostBlock>, String> {
        let in_place = self.session.as_ref().is_some_and(|session| {
            session.codec() == new_codec
                && new_profile.width() == session.profile().width()
                && new_profile.height() == session.profile().height()
        });
        if in_place {
            self.session_mut()?.reconfigure(new_profile)?;
            return Ok(Vec::new());
        }
        self.rebuild_session(new_profile, new_codec)
    }

    /// 动态修改目标码率
    fn set_bitrate(&mut self, bps: u32) -> Result<(), String> {
        if bps == 0 {
            return Ok(());
        }
        let mut new_profile = *self.session()?.profile();
        new_profile.set_bitrate(bps as usize);
        self.session_mut()?.reconfigure(new_profile)
    }

    /// 编码统一入口：派发 CUDA 主机帧或 Vulkan Vram
    fn encode(
        &mut self,
        payload: &FramePayload,
        force_idr: bool,
        frame_idx: u64,
    ) -> Result<(Bytes, bool), String> {
        let (nalu, is_key) = match payload {
            FramePayload::Host { frame } => {
                let host = frame
                    .cuda_ptr()
                    .ok_or_else(|| "NVENC 收到非 CUDA 主机帧".to_string())?;
                // 池块已按 CUDADEVICEPTR 登记（UVA 主机别名，零拷贝）：每帧映射后由
                // 引擎经 PCIe 直读帧内容，没有 H2D 拷贝也没有主机同步点。
                // 直接拆字段借用，理由同 `encode_vram_slot`
                self.session
                    .as_mut()
                    .ok_or_else(|| "NVENC 会话不可用".to_string())?
                    .encode_host(host, force_idr, frame_idx, &self.stage)?
            }
            FramePayload::VramSlot { slot, sync_value } => {
                // 同步编码：`lock_bitstream` 返回时输入已读完；槽位认领随帧载荷析构归还
                self.encode_vram_slot(slot.slot(), *sync_value, force_idr, frame_idx)?
            }
        };
        Ok((Bytes::from(nalu), is_key))
    }

    /// 排空：确认本流上的全部在途工作已经完成
    ///
    /// 记录事件后轮询到 deadline，健康路径一次查询即返回。超时与错误都成为
    /// **有界**的失败而不是新的挂死点。失败即上下文不可信：调用方据此整体弃置
    /// （`mem::forget`，永不析构——病态上下文上的释放调用可能同样卡死线程）
    fn drain(&mut self) -> Result<(), String> {
        let deadline = Instant::now() + DRAIN_TIMEOUT;
        let event = match self.stream.record_event(None) {
            Ok(event) => event,
            Err(e) => return Err(format!("排空事件记录失败: {e}")),
        };
        loop {
            match event.try_is_complete() {
                Ok(true) => return Ok(()),
                Ok(false) => {}
                Err(e) => {
                    // 上下文粘性错误：事件句柄一并弃置，失败后不再触碰驱动
                    std::mem::forget(event);
                    return Err(format!("排空查询失败: {e}"));
                }
            }
            if Instant::now() >= deadline {
                std::mem::forget(event);
                return Err(format!(
                    "排空 {}s 内未完成（上下文可能挂死）",
                    DRAIN_TIMEOUT.as_secs()
                ));
            }
            std::thread::sleep(DRAIN_POLL_INTERVAL);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::encode::encoder::VideoEncodeBackend;
    use crate::encode::hardware::testing::fail_if_cuda_ready;
    use crate::encode::pool::test_support::{host_payload, pool_with};
    use crate::encode::{StreamingProfile, VideoCodec};

    /// 分辨率切换必须产出新几何的可用码流
    ///
    /// 重建按几何声明 max 包络并先拆旧会话，不占并发会话配额；每个档位重配后
    /// 必须立刻编出非空 IDR。
    #[test]
    #[ignore = "requires GPU"]
    fn test_reconfigure_across_resolutions_yields_idr() {
        let initial = StreamingProfile::new(320, 180, 30, 1_000_000);
        let (mut backend, blocks) =
            match NvencBackend::new(initial, VideoCodec::Av1, Arc::new(StageCell::new())) {
                Ok(pair) => pair,
                Err(e) => {
                    fail_if_cuda_ready("NVENC 重配用例后端构造", &e);
                    println!("硬编不可用（{e}），跳过分辨率重配用例");
                    return;
                }
            };
        let pool = pool_with(blocks);

        let mut failures = Vec::new();
        for (w, h) in [(480usize, 270usize), (640, 360), (400, 224), (320, 180)] {
            let target = StreamingProfile::new(w, h, 30, 1_000_000);
            match backend.reconfigure(target, VideoCodec::Av1) {
                Ok(fresh) => pool.attach(fresh),
                Err(e) => {
                    println!("重配 → {w}x{h}: 失败（{e}）");
                    failures.push((w, h, e));
                    continue;
                }
            }
            // 重配后必须立刻能编出关键帧：分辨率变了而码流还是旧几何，
            // 解码端就会一直等到序列头
            let payload = host_payload(&pool, vec![128u8; w * h * 3 / 2]);
            match backend.encode(&payload, true, 1) {
                Ok((data, is_key)) => {
                    assert!(!data.is_empty(), "{w}x{h} 重配后码流不得为空");
                    assert!(is_key, "{w}x{h} 强制 IDR 后必须报告关键帧");
                    println!("重配 → {w}x{h}: 成功，IDR {} 字节", data.len());
                }
                Err(e) => {
                    println!("重配 → {w}x{h}: 编码失败（{e}）");
                    failures.push((w, h, e));
                }
            }
        }
        assert!(
            failures.is_empty(),
            "分辨率切换必须全部可用（重建会话），实际失败: {failures:?}"
        );
    }

    /// 非 64 对齐几何 @240fps：AV1 level 必须按超级块对齐后的尺寸推导
    ///
    /// 1392×784 对齐为 1408×832 后样本率越过 Level 5.0；按显示尺寸推导会被驱动
    /// 以 `Invalid Level` 拒绝初始化。控制组先确认本机 AV1 可用，避免无 GPU 时静默跳过。
    #[test]
    #[ignore = "requires GPU: 非 64 对齐几何的 AV1 level 边界"]
    fn test_av1_non_aligned_geometry_initializes() {
        let control = StreamingProfile::new(640, 360, 60, 2_000_000);
        if let Err(e) = NvencBackend::new(control, VideoCodec::Av1, Arc::new(StageCell::new())) {
            fail_if_cuda_ready("NVENC AV1 控制组构造", &e);
            println!("NVENC AV1 不可用，跳过用例");
            return;
        }

        let profile = StreamingProfile::new(1392, 784, 240, 18_500_000);
        let (mut backend, blocks) =
            NvencBackend::new(profile, VideoCodec::Av1, Arc::new(StageCell::new()))
                .expect("1392x784@240 AV1 初始化不得因 level 被拒");
        let pool = pool_with(blocks);

        let payload = host_payload(&pool, vec![0u8; 1392 * 784 * 3 / 2]);
        let (nalu, is_key) = backend.encode(&payload, true, 1).expect("编码必须成功");
        assert!(is_key, "强制 IDR 后必须报告关键帧");
        assert!(!nalu.is_empty());
    }

    #[test]
    fn test_ffi_struct_sizes_match_official_abi() {
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_INITIALIZE_PARAMS>(), 1808);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_CONFIG>(), 3584);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_RC_PARAMS>(), 128);
        assert_eq!(
            std::mem::size_of::<ffi::NV_ENC_CONFIG_H264_VUI_PARAMETERS>(),
            112
        );
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_CONFIG_H264>(), 1792);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_CONFIG_HEVC>(), 1560);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_CONFIG_AV1>(), 1552);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_CODEC_CONFIG>(), 1792);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_PIC_PARAMS>(), 3360);
        assert_eq!(std::mem::size_of::<ffi::NV_ENC_LOCK_BITSTREAM>(), 1552);
    }

    /// CUDA 外部信号量参数：驱动按官方头文件布局读取 `flags`，
    /// `params` 必须是 72 字节（fence 8 + nvSciSync 8 + keyedMutex 16 + reserved[10] 40），
    /// 否则 `flags` 偏移错位。
    ///
    /// 这三个数字来自 `cuda.h` 的 clang 布局计算（生成产物的 layout_tests 亦断言
    /// 72 / 144 / 72）。
    #[test]
    fn test_cuda_external_semaphore_params_abi() {
        use std::mem::offset_of;

        assert_eq!(
            std::mem::size_of::<ffi::CUDA_EXTERNAL_SEMAPHORE_WAIT_PARAMS_st__bindgen_ty_1>(),
            72
        );
        assert_eq!(
            std::mem::size_of::<ffi::CUDA_EXTERNAL_SEMAPHORE_SIGNAL_PARAMS_st__bindgen_ty_1>(),
            72
        );
        assert_eq!(
            std::mem::size_of::<ffi::CUDA_EXTERNAL_SEMAPHORE_WAIT_PARAMS>(),
            144
        );
        assert_eq!(
            std::mem::size_of::<ffi::CUDA_EXTERNAL_SEMAPHORE_SIGNAL_PARAMS>(),
            144
        );
        assert_eq!(
            offset_of!(ffi::CUDA_EXTERNAL_SEMAPHORE_WAIT_PARAMS, flags),
            72
        );
        assert_eq!(
            offset_of!(ffi::CUDA_EXTERNAL_SEMAPHORE_SIGNAL_PARAMS, flags),
            72
        );
        assert_eq!(std::mem::size_of::<ffi::CUuuid>(), 16);
    }

    /// 总尺寸相等不足以证明 ABI 正确：真正被驱动读取的是字段偏移
    #[test]
    fn test_ffi_field_offsets_match_official_abi() {
        use std::mem::offset_of;

        // NV_ENC_PIC_PARAMS：驱动读取的输入/输出描述字段
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, inputWidth), 4);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, encodePicFlags), 16);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, inputTimeStamp), 24);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, inputBuffer), 40);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, outputBitstream), 48);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, bufferFmt), 64);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, pictureType), 72);
        assert_eq!(offset_of!(ffi::NV_ENC_PIC_PARAMS, codecPicParams), 80);

        // NV_ENC_LOCK_BITSTREAM：驱动回填的码流视图
        assert_eq!(offset_of!(ffi::NV_ENC_LOCK_BITSTREAM, outputBitstream), 8);
        assert_eq!(
            offset_of!(ffi::NV_ENC_LOCK_BITSTREAM, bitstreamSizeInBytes),
            36
        );
        assert_eq!(
            offset_of!(ffi::NV_ENC_LOCK_BITSTREAM, bitstreamBufferPtr),
            56
        );
        assert_eq!(offset_of!(ffi::NV_ENC_LOCK_BITSTREAM, pictureType), 64);

        // NV_ENC_REGISTER_RESOURCE：槽位预注册的入参
        assert_eq!(offset_of!(ffi::NV_ENC_REGISTER_RESOURCE, resourceType), 4);
        assert_eq!(offset_of!(ffi::NV_ENC_REGISTER_RESOURCE, width), 8);
        assert_eq!(offset_of!(ffi::NV_ENC_REGISTER_RESOURCE, pitch), 16);
        assert_eq!(
            offset_of!(ffi::NV_ENC_REGISTER_RESOURCE, resourceToRegister),
            24
        );
        assert_eq!(
            offset_of!(ffi::NV_ENC_REGISTER_RESOURCE, registeredResource),
            32
        );
        assert_eq!(offset_of!(ffi::NV_ENC_REGISTER_RESOURCE, bufferFormat), 40);

        // NV_ENC_INITIALIZE_PARAMS：encodeConfig 指针必须在 88 偏移处
        assert_eq!(offset_of!(ffi::NV_ENC_INITIALIZE_PARAMS, encodeWidth), 36);
        assert_eq!(offset_of!(ffi::NV_ENC_INITIALIZE_PARAMS, encodeConfig), 88);
        assert_eq!(offset_of!(ffi::NV_ENC_INITIALIZE_PARAMS, tuningInfo), 136);
    }

    #[test]
    #[ignore = "requires GPU"]
    fn test_raw_nvenc_dynamic_load() {
        if let Err(e) = ensure_cuda_init() {
            println!("Skipping test: CUDA driver not available ({e})");
            return;
        }

        let nvenc_driver = match NvencDriver::load() {
            Ok(drv) => drv,
            Err(e) => {
                fail_if_cuda_ready("NVENC 驱动加载", &e);
                println!("Skipping test: NVENC driver not available ({})", e);
                return;
            }
        };
        assert_eq!(
            nvenc_driver.api().version,
            ffi::NV_ENCODE_API_FUNCTION_LIST_VER
        );
        println!("Raw NVENC and CUDA drivers dynamically loaded successfully!");
    }

    #[test]
    #[ignore = "requires GPU"]
    fn test_raw_cuda_context_initialization() {
        let ctx = match new_cuda_context(0) {
            Ok(c) => c,
            Err(e) => {
                fail_if_cuda_ready("CUDA primary context 初始化", &e);
                println!("Skipping test: RawCudaContext init failed ({})", e);
                return;
            }
        };
        assert!(!ctx.cu_ctx().is_null());
        assert!(ctx.bind_to_thread().is_ok());
        println!("Raw CUDA Context on device 0 initialized and bound successfully!");
    }

    #[test]
    #[ignore = "requires GPU"]
    fn test_raw_nvenc_encode_pinned_ram_codecs() {
        let codecs = [VideoCodec::H264, VideoCodec::H265, VideoCodec::Av1];

        for codec in codecs {
            let profile = StreamingProfile::new(320, 180, 60, 1_000_000);
            // 编码几何的唯一来源是 `session.profile`：320x180 原样保留，
            // 帧缓冲按档案尺寸分配
            let (width, height) = (profile.width(), profile.height());

            let (mut backend, blocks) =
                match NvencBackend::new(profile, codec, Arc::new(StageCell::new())) {
                    Ok(pair) => pair,
                    Err(e) => {
                        fail_if_cuda_ready(&format!("NVENC {codec:?} 后端构造"), &e);
                        println!(
                            "Codec {:?} initialization failed or unsupported on this GPU: {}",
                            codec, e
                        );
                        continue;
                    }
                };
            let pool = pool_with(blocks);

            // 输入一律 NV12：Y 平面 + 交织 UV 平面
            let frame_bytes = vec![128u8; width * height * 3 / 2];
            let payload = host_payload(&pool, frame_bytes);

            let (data, is_key) = backend
                .encode(&payload, true, 1)
                .expect("Raw NVENC encode failed");
            assert!(!data.is_empty(), "NALU should not be empty");
            assert!(is_key, "force_idr=true 且为首帧必须返回 is_key=true");
            println!(
                "Raw NVENC {:?} successfully encoded host frame! Output NALU size: {} bytes, is_key: {}",
                codec,
                data.len(),
                is_key
            );
        }
    }

    #[test]
    #[ignore = "requires GPU"]
    fn test_raw_nvenc_consecutive_encode_recycles_bitstream() {
        let profile = StreamingProfile::new(320, 180, 60, 1_000_000);
        // 几何取自钳制后的 profile，与编码路径的取用点保持一致
        let (width, height) = (profile.width(), profile.height());

        let (mut backend, blocks) =
            match NvencBackend::new(profile, VideoCodec::H264, Arc::new(StageCell::new())) {
                Ok(pair) => pair,
                Err(e) => {
                    fail_if_cuda_ready("NVENC 连续编码后端构造", &e);
                    println!("Skipping test: NVENC not available ({})", e);
                    return;
                }
            };
        let pool = pool_with(blocks);

        // 输入一律 NV12：Y 平面 + 交织 UV 平面
        let frame_bytes = vec![128u8; width * height * 3 / 2];
        let payload = host_payload(&pool, frame_bytes);

        // 首帧强制 IDR，随后两帧为 P 帧：验证码流句柄的「取用 → 提交 → 锁定 → 拷出 → 归还」
        // 流程在多帧之间正确复用，且帧型判定取自驱动回填的 pictureType 而非自行解析 NALU
        let (nalu1, is_key1) = backend.encode(&payload, true, 1).expect("首帧编码失败");
        assert!(!nalu1.is_empty(), "首帧 NALU 不应为空");
        assert!(is_key1, "force_idr=true 且为首帧必须返回 is_key=true");

        let (nalu2, is_key2) = backend.encode(&payload, false, 2).expect("第二帧编码失败");
        assert!(!nalu2.is_empty(), "第二帧 NALU 不应为空");
        assert!(!is_key2, "未强制 IDR 的后续帧不应报告为关键帧");

        let (nalu3, is_key3) = backend.encode(&payload, false, 3).expect("第三帧编码失败");
        assert!(!nalu3.is_empty(), "第三帧 NALU 不应为空");
        assert!(!is_key3);
    }
}
