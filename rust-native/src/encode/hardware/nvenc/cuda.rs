//! CUDA 驱动与显存管理 (CUDA Driver & Memory)
//!
//! 用于 CUDA 锁页帧的设备端输入缓冲，以及 Vulkan 外部显存/信号量安全导入。
//!
//! **上下文模型：primary context，直接使用 `cudarc::driver::CudaContext`**——
//! retain/release 引用计数与线程绑定交给它。本文件只补 cudarc 覆盖不到的部分
//!

use std::ffi::c_void;
use std::ptr::NonNull;
use std::sync::{Arc, Mutex};

use cudarc::driver::CudaContext;

use super::dl::ensure_cuda_init;
use super::ffi::*;

use crate::encode::hardware::slots::{VramSlotDescriptor, close_raw_handle};

pub(super) const COLOR_NUM_CHANNELS_RGBA: u32 = 4;

// ============================================================================
// CUDA 上下文(CUDA Context)
// ============================================================================

/// 进程级 primary context 锚：探测期首次 retain 后常驻至引擎停机，
/// 由 [`release_cuda_context`] 在编码线程退出前统一归还
static CUDA_CONTEXT: Mutex<Option<(i32, Arc<CudaContext>)>> = Mutex::new(None);

/// 归还 primary context 锚；引擎停机与切换到其他后端时调用
///
/// 现存 `NvencBackend` 各自持有上下文引用，最后一个引用释放时由 cudarc 归还
/// primary context；本线程若继续使用 CUDA，须经 `CudaContext::new` 重新 retain 并绑定。
pub(crate) fn release_cuda_context() {
    let old = {
        let mut anchor = CUDA_CONTEXT.lock().unwrap_or_else(|e| e.into_inner());
        anchor.take()
    };
    drop(old);
}

/// 创建（或复用）设备 `ordinal` 上的 CUDA primary context
///
/// **顺序有硬约束：必须先在本地探路 + 初始化，再交给 cudarc。**
///
/// cudarc 的 `dynamic-loading` 在找不到 `libcuda.so` 时调 `panic_no_lib_found()`
/// （返回 `-> !`，直接 panic），而不是返回错误。`ensure_cuda_init` 先 dlopen 探一次
/// 并缓存结果，无 NVIDIA 驱动的机器（核显 / AMD）在这里就拿到 Err，走不到 cudarc，
/// 「降级到 Vulkan / 软编」的路径才成立。
///
/// 必须在持有设备资源的线程（编码线程）调用：cudarc 内部会替换调用线程的当前上下文，
/// 若锚点已存在且换了设备，旧上下文也在本线程释放。返回后不保证当前上下文已绑定
/// （命中缓存时不触发 cudarc 绑定），调用方须显式 `bind_to_thread` 建立长期绑定。
pub(crate) fn new_cuda_context(ordinal: i32) -> Result<Arc<CudaContext>, String> {
    ensure_cuda_init()?;
    let idx = usize::try_from(ordinal).map_err(|_| format!("CUDA 设备序号非法: {ordinal}"))?;
    // 锚未命中时才需首次 retain；闸位须在 CUDA_CONTEXT 锁之前领取，避免持锁等闸与
    // 持闸等锁的线程互锁
    #[cfg(test)]
    let _gpu_slot = {
        let cached = {
            let anchor = CUDA_CONTEXT.lock().unwrap_or_else(|e| e.into_inner());
            matches!(anchor.as_ref(), Some((cached, _)) if *cached == ordinal)
        };
        (!cached).then(crate::encode::hardware::testing::GpuSlot::cuda)
    };
    // cudarc 的 `new` 走 `cuDevicePrimaryCtxRetain`（进程级共享 + 引用计数），
    // 首次 retain 会初始化整套驱动上下文；锚定后每次只需克隆 Arc
    let ctx = {
        let mut anchor = CUDA_CONTEXT.lock().unwrap_or_else(|e| e.into_inner());
        match anchor.as_ref() {
            Some((cached_ordinal, cached)) if *cached_ordinal == ordinal => Arc::clone(cached),
            _ => {
                let ctx = CudaContext::new(idx)
                    .map_err(|e| format!("CUDA primary context 创建失败 (device {idx}): {e}"))?;
                *anchor = Some((ordinal, Arc::clone(&ctx)));
                ctx
            }
        }
    };
    Ok(ctx)
}

/// 在指定流上排队等待外部时间线信号量到达 `value`
///
/// 调用方须已在当前线程绑定所属 CUDA 上下文（编码线程的长期绑定由后端建立）。
pub(crate) fn wait_timeline_sem(
    sem: NonNull<CUextSemaphore_st>,
    value: u64,
    stream: CUstream,
) -> Result<(), String> {
    // SAFETY: 该结构为 bindgen 生成的 C POD，成员均为整型/指针与信号模式共用体，
    // 全零位模式合法；CUDA 约定调用方零初始化参数结构后按信号类型填写 params
    let mut wait_params: CUDA_EXTERNAL_SEMAPHORE_WAIT_PARAMS = unsafe { std::mem::zeroed() };
    wait_params.params.fence.value = value;
    let sem_arr = [sem.as_ptr()];
    let params_arr = [wait_params];
    unsafe {
        // SAFETY: sem 为已导入的有效外部信号量；params 完全初始化；当前线程上下文已绑定；
        // 等待操作入队进 stream，由 GPU 侧按流序生效
        let res = cuWaitExternalSemaphoresAsync(sem_arr.as_ptr(), params_arr.as_ptr(), 1, stream);
        if res != CUresult::CUDA_SUCCESS {
            return Err(format!("cuWaitExternalSemaphoresAsync failed: {:?}", res));
        }
    }
    Ok(())
}

/// 单个 CUDA 设备的身份信息
#[derive(Debug, Clone)]
pub(crate) struct CudaDeviceInfo {
    pub(crate) ordinal: i32,
    pub(crate) name: String,
}

/// 枚举本机所有 CUDA 设备
///
/// 用于与 Vulkan 物理设备对齐：多显卡机器（如核显输出 + 独显渲染）上若盲目使用 device 0，
/// 会与 Vulkan 实际使用的设备不一致，导致 dma-buf 导入失败。
pub(crate) fn enumerate_devices() -> Vec<CudaDeviceInfo> {
    // cudarc 的 sys 在无驱动时会 panic，先探路；失败就当作「没有 CUDA 设备」
    if ensure_cuda_init().is_err() {
        return Vec::new();
    }
    let mut count: i32 = 0;
    unsafe {
        // SAFETY: 出参 count 校验；cuInit 已由 ensure_cuda_init 完成
        if cuDeviceGetCount(&mut count) != CUresult::CUDA_SUCCESS || count <= 0 {
            return Vec::new();
        }
    }

    let mut devices = Vec::with_capacity(count as usize);
    for ordinal in 0..count {
        let mut device: CUdevice = 0;
        unsafe {
            // SAFETY: ordinal 在驱动报告的合法区间内
            if cuDeviceGet(&mut device, ordinal) != CUresult::CUDA_SUCCESS {
                continue;
            }
        }

        let mut name_buf = [0i8; 256];
        let name = unsafe {
            // SAFETY: name_buf 为 256 字节可写缓冲，长度参数与之匹配
            if cuDeviceGetName(name_buf.as_mut_ptr(), name_buf.len() as i32, device)
                != CUresult::CUDA_SUCCESS
            {
                String::new()
            } else {
                std::ffi::CStr::from_ptr(name_buf.as_ptr())
                    .to_string_lossy()
                    .into_owned()
            }
        };

        devices.push(CudaDeviceInfo { ordinal, name });
    }
    devices
}

// ============================================================================
// 锁页主机内存 (Pinned Host Memory)
// ============================================================================

/// 一块由 CUDA 分配的锁页主机内存，可被 NVENC 作为系统内存输入缓冲直接读取
///
/// 这块内存由帧环持有并**跨帧复用**：生产者把整帧直接写进来，NVENC 引擎经
/// PCIe DMA 从同一个指针读帧（`backend.rs` 的系统内存输入缓冲路径）。
///
/// 本体存放在 `Arc` 中，由 NVENC 后端与交付帧池的 [`PinnedHostHandle`] 共享持有；
/// 句柄同时持有分配时的 CUDA 上下文，最后一个引用释放时先绑定上下文再回收内存。
/// 读写通过裸指针由帧池的单槽租借协议保证互斥。
struct PinnedHost {
    ctx: Arc<CudaContext>,
    ptr: NonNull<c_void>,
    cap: usize,
}

impl std::fmt::Debug for PinnedHost {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PinnedHost")
            .field("cap", &self.cap)
            .finish()
    }
}

impl Drop for PinnedHost {
    fn drop(&mut self) {
        if let Err(e) = self.ctx.bind_to_thread() {
            log::warn!("锁页块释放前绑定 CUDA 上下文失败: {e}");
        }
        unsafe {
            // SAFETY: ptr 由 cuMemAllocHost_v2 成功分配且尚未释放，此处释放一次；
            // ctx 字段保证上下文活到此次释放之后，且已绑定到当前线程
            let _ = cuMemFreeHost(self.ptr.as_ptr());
        }
    }
}

impl PinnedHost {
    /// 分配 `cap` 字节锁页内存；容量不足或驱动拒绝时返回错误，由调用方决定是否降级
    pub(crate) fn alloc(cap: usize, ctx: Arc<CudaContext>) -> Result<Self, String> {
        if cap == 0 {
            return Err("锁页缓冲容量不能为 0".to_string());
        }
        let mut ptr: *mut c_void = std::ptr::null_mut();
        unsafe {
            // SAFETY: 出参 ptr 由驱动写入；失败时不接管任何所有权；当前线程上下文已绑定
            let res = cuMemAllocHost_v2(&mut ptr, cap);
            if res != CUresult::CUDA_SUCCESS {
                return Err(format!("cuMemAllocHost_v2 failed: {:?}", res));
            }
        }
        let ptr =
            NonNull::new(ptr).ok_or_else(|| format!("cuMemAllocHost_v2 返回空指针 (cap {cap})"))?;
        Ok(Self { ctx, ptr, cap })
    }

    #[inline]
    pub(crate) fn capacity(&self) -> usize {
        self.cap
    }

    #[inline]
    pub(crate) fn as_ptr(&self) -> *const u8 {
        self.ptr.as_ptr() as *const u8
    }
}

// SAFETY: 结构体只承载不可变的基址与容量以及上下文引用；跨线程读写通过帧池租借
// 协议保证同一块不会同时被写，裸指针访问不属于 Rust 借用约束；真正的释放动作在
// 最后一个引用释放时发生，释放前显式绑定所持上下文。
unsafe impl Send for PinnedHost {}
unsafe impl Sync for PinnedHost {}

/// 锁页块的所有权句柄：后端与帧池块共享同一份 [`PinnedHost`]
///
/// 后端换块后旧批不再留在后端列表里，旧句柄由帧池在途帧自然保活，最后一个引用
/// 释放时才回收内存；与帧池的 `HostBlock::Cuda` 一起区分同一块的归属代次。
#[derive(Clone)]
pub(crate) struct PinnedHostHandle(Arc<PinnedHost>);

impl PinnedHostHandle {
    /// 分配 `cap` 字节锁页内存；调用方须已绑定 `ctx`（编码线程）
    pub(crate) fn alloc(cap: usize, ctx: Arc<CudaContext>) -> Result<Self, String> {
        Ok(Self(Arc::new(PinnedHost::alloc(cap, ctx)?)))
    }

    #[inline]
    pub(crate) fn as_ptr(&self) -> *const u8 {
        self.0.as_ptr()
    }

    #[inline]
    pub(crate) fn capacity(&self) -> usize {
        self.0.capacity()
    }
}

// ============================================================================
// CUDA 显存槽位导入 (CUDA VRAM Slot)
// ============================================================================

/// 一枚外部显存槽位在 CUDA 侧的导入视图：外部显存、映射出的 RGBA8 2D 数组、
/// 跨进程时间线信号量三者成套
///
/// 句柄所有权：导入成功即归本结构独占，`Drop` 逆序销毁（信号量 → 数组 → 外部
/// 显存）。Unix 的 OPAQUE_FD / TIMELINE_SEMAPHORE_FD 在导入成功时由驱动接管 fd，
/// 之后不得再关闭；Windows 的 Win32 HANDLE 不转移所有权，导入成功后仍由本侧
/// `CloseHandle` 关闭。CUDA 调用只发生在上下文已绑定的编码 actor 线程，`Send`
/// 仅服务一次性所有权移交
pub(crate) struct VramSlot {
    ext_mem: NonNull<CUextMemory_st>,
    mipmap_array: NonNull<CUmipmappedArray_st>,
    pub(crate) cu_array: NonNull<CUarray_st>,
    pub(crate) ext_sem: NonNull<CUextSemaphore_st>,
    pub(crate) width: u32,
    pub(crate) height: u32,
}

// SAFETY: 成员均为指针尺寸的驱动侧不透明句柄与整型，不承载 Rust 线程借用不变量；
// CUDA 调用的线程归属不属于内存安全约束，由编码 actor 单线程所有权保证（构造与
// Drop 都只发生在上下文已绑定的编码 actor 线程），Send 仅服务句柄值在线程间的
// 所有权移交
unsafe impl Send for VramSlot {}

impl Drop for VramSlot {
    fn drop(&mut self) {
        // SAFETY: 只在编码 actor 线程析构，CUDA 上下文已绑定；三个句柄均由导入
        // 成功时刻起归本结构独占（失败路径由 SlotImportGuard 收尾），且尚未销毁；
        // 调用方须确保本流在途等待已 drain（见 NvencBackend::clear_vram_slots）
        unsafe {
            let _ = cuDestroyExternalSemaphore(self.ext_sem.as_ptr());
            let _ = cuMipmappedArrayDestroy(self.mipmap_array.as_ptr());
            let _ = cuDestroyExternalMemory(self.ext_mem.as_ptr());
        }
    }
}

struct SlotImportGuard {
    ext_mem: Option<NonNull<CUextMemory_st>>,
    mipmap_array: Option<NonNull<CUmipmappedArray_st>>,
    ext_sem: Option<NonNull<CUextSemaphore_st>>,
    mem_handle: Option<i64>,
    sem_handle: Option<i64>,
}

impl SlotImportGuard {
    fn new(mem_handle: i64, sem_handle: i64) -> Self {
        Self {
            ext_mem: None,
            mipmap_array: None,
            ext_sem: None,
            mem_handle: (mem_handle > 0).then_some(mem_handle),
            sem_handle: (sem_handle > 0).then_some(sem_handle),
        }
    }

    fn finish(
        mut self,
        cu_array: NonNull<CUarray_st>,
        width: u32,
        height: u32,
    ) -> Result<VramSlot, String> {
        // 先整体校验再取走：任一缺失时三个句柄仍归守卫所有，由 Drop 逆序回滚
        if self.ext_mem.is_none() || self.mipmap_array.is_none() || self.ext_sem.is_none() {
            return Err("CUDA 导入句柄不完整，拒绝提交槽位".to_string());
        }
        let ext_mem = self.ext_mem.take().expect("已校验非空");
        let mipmap_array = self.mipmap_array.take().expect("已校验非空");
        let ext_sem = self.ext_sem.take().expect("已校验非空");
        self.mem_handle = None;
        self.sem_handle = None;

        Ok(VramSlot {
            ext_mem,
            mipmap_array,
            cu_array,
            ext_sem,
            width,
            height,
        })
    }
}

impl Drop for SlotImportGuard {
    fn drop(&mut self) {
        // SAFETY: 只在编码 actor 线程析构，上下文已绑定；守卫登记的句柄归本守卫
        // 独占——mem_handle/sem_handle 是导入失败的原始系统句柄（Unix fd 未转移、
        // Windows HANDLE 由本侧关闭，close_raw_handle 自带正值守卫），ext_* 是导入
        // 成功后取得的 CUDA 句柄，销毁前未重复销毁
        unsafe {
            if let Some(h) = self.sem_handle.take() {
                close_raw_handle(h);
            }
            if let Some(h) = self.mem_handle.take() {
                close_raw_handle(h);
            }
            if let Some(sem) = self.ext_sem.take() {
                let _ = cuDestroyExternalSemaphore(sem.as_ptr());
            }
            if let Some(array) = self.mipmap_array.take() {
                let _ = cuMipmappedArrayDestroy(array.as_ptr());
            }
            if let Some(mem) = self.ext_mem.take() {
                let _ = cuDestroyExternalMemory(mem.as_ptr());
            }
        }
    }
}

/// 导入成功后释放原始系统句柄：Unix fd 由驱动接管，Windows HANDLE 仍由本侧关闭
fn release_imported_handle(handle: &mut Option<i64>) {
    let Some(h) = handle.take() else {
        return;
    };
    #[cfg(windows)]
    unsafe {
        // SAFETY: Win32 HANDLE 不随导入转移所有权，此刻仍归本守卫且尚未关闭
        close_raw_handle(h);
    }
    #[cfg(not(windows))]
    let _ = h;
}

/// 把一枚显存槽位描述符整体导入 CUDA 侧：校验 → 接管句柄 → 导入外部显存 →
/// 映射 RGBA8 数组（取 level 0）→ 导入时间线信号量
///
/// 全成全败：任一步失败由 `SlotImportGuard` 逆序回滚并关闭未成功导入的句柄；
/// 校验先于接管，校验失败时描述符仍是句柄所有者、由它自己的 Drop 收尾。
/// Unix 下导入成功的 fd 所有权归驱动，Windows 下导入成功后仍由本侧关闭 HANDLE
pub(crate) fn import_cuda_slot(slot: &mut VramSlotDescriptor) -> Result<VramSlot, String> {
    let width = slot.width;
    let height = slot.height;
    let size = slot.size_bytes;

    // 先校验再接管：校验失败时描述符仍是句柄所有者，由其 Drop 统一关闭，避免半接管泄漏
    if slot.mem_handle <= 0 || slot.sem_handle <= 0 {
        return Err(format!(
            "Invalid slot handles: mem={}, sem={}",
            slot.mem_handle, slot.sem_handle
        ));
    }
    let (mem_handle, sem_handle) = slot.take_handles();

    let mut guard = SlotImportGuard::new(mem_handle, sem_handle);

    // 1. 导入外部显存 (Linux: dma-buf fd, Windows: Win32 HANDLE)
    #[cfg(unix)]
    let mem_desc = ExternalMemoryHandleDesc {
        type_: CU_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD,
        handle: ExternalMemoryHandleUnion {
            fd: mem_handle as i32,
        },
        size: size as u64,
        // CUDA_EXTERNAL_MEMORY_DEDICATED
        flags: 1,
        reserved: [0; 16],
    };

    #[cfg(windows)]
    let mem_desc = ExternalMemoryHandleDesc {
        type_: CU_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32,
        handle: ExternalMemoryHandleUnion {
            win32: ExternalMemoryWin32Handle {
                handle: mem_handle as *mut c_void,
                name: std::ptr::null(),
            },
        },
        size: size as u64,
        flags: 1,
        reserved: [0; 16],
    };

    let mut ext_mem: CUexternalMemory = std::ptr::null_mut();
    unsafe {
        // SAFETY: mem_desc 完整初始化（`#[repr(C)]` 布局与 CUDA 头逐字段一致，
        // 见 `ffi::ExternalMemoryHandleDesc`），指针 cast 只改变静态类型；
        // 出参 ext_mem 校验非空
        let res = cuImportExternalMemory(
            &mut ext_mem,
            &mem_desc as *const ExternalMemoryHandleDesc as *const CUDA_EXTERNAL_MEMORY_HANDLE_DESC,
        );
        if res != CUresult::CUDA_SUCCESS || ext_mem.is_null() {
            return Err(format!(
                "cuImportExternalMemory failed ({}x{}): {:?}",
                width, height, res
            ));
        }
    }
    guard.ext_mem = NonNull::new(ext_mem);

    // Unix: 导入成功即接管 fd 所有权（CUDA §6.18），之后 close 是 UB；
    // Windows: HANDLE 不转移，仍由本侧关闭
    release_imported_handle(&mut guard.mem_handle);

    // 2. 映射为 CUDA 2D 纹理数组 (CUmipmappedArray -> CUarray)
    //
    // SURFACE_LDST 是 NV_ENC_INPUT_RESOURCE_TYPE_CUDAARRAY 的硬性要求；
    // 不叠加 VIDEO_ENCODE_DECODE：Vulkan 导出图未声明 VIDEO_ENCODE_SRC 用法，
    // 叠加会破坏 COLOR_ATTACHMENT 的兼容性
    let mipmap_desc = CUDA_EXTERNAL_MEMORY_MIPMAPPED_ARRAY_DESC {
        offset: slot.offset,
        arrayDesc: CUDA_ARRAY3D_DESCRIPTOR {
            Width: width as usize,
            Height: height as usize,
            Depth: 0,
            Format: CUarray_format::CU_AD_FORMAT_UNSIGNED_INT8,
            NumChannels: COLOR_NUM_CHANNELS_RGBA,
            Flags: CUDA_ARRAY3D_COLOR_ATTACHMENT | CUDA_ARRAY3D_SURFACE_LDST,
        },
        numLevels: 1,
        reserved: [0; 16],
    };

    let mut mipmap_array: CUmipmappedArray = std::ptr::null_mut();
    unsafe {
        // SAFETY: ext_mem 为有效外部显存；mipmap_desc 经格式完全初始化
        let res = cuExternalMemoryGetMappedMipmappedArray(&mut mipmap_array, ext_mem, &mipmap_desc);
        if res != CUresult::CUDA_SUCCESS || mipmap_array.is_null() {
            return Err(format!(
                "cuExternalMemoryGetMappedMipmappedArray failed ({}x{}): {:?}",
                width, height, res
            ));
        }
    }
    guard.mipmap_array = NonNull::new(mipmap_array);

    let mut cu_array: CUarray = std::ptr::null_mut();
    unsafe {
        // SAFETY: 提取 mipmap level 0 对应的 CUarray 句柄
        let res = cuMipmappedArrayGetLevel(&mut cu_array, mipmap_array, 0);
        if res != CUresult::CUDA_SUCCESS || cu_array.is_null() {
            return Err(format!(
                "cuMipmappedArrayGetLevel failed ({}x{}): {:?}",
                width, height, res
            ));
        }
    }
    let cu_array = NonNull::new(cu_array).expect("上一段已校验非空");

    // 3. 导入时间线信号量 (Linux: POSIX fd, Windows: Win32 HANDLE)
    #[cfg(unix)]
    let sem_desc = CUDA_EXTERNAL_SEMAPHORE_HANDLE_DESC {
        type_:
            CUexternalSemaphoreHandleType::CU_EXTERNAL_SEMAPHORE_HANDLE_TYPE_TIMELINE_SEMAPHORE_FD,
        handle: CUDA_EXTERNAL_SEMAPHORE_HANDLE_DESC_st__bindgen_ty_1 {
            fd: sem_handle as i32,
        },
        flags: 0,
        reserved: [0; 16],
    };

    #[cfg(windows)]
    let sem_desc = CUDA_EXTERNAL_SEMAPHORE_HANDLE_DESC {
        type_: CUexternalSemaphoreHandleType::CU_EXTERNAL_SEMAPHORE_HANDLE_TYPE_TIMELINE_SEMAPHORE_WIN32,
        handle: CUDA_EXTERNAL_SEMAPHORE_HANDLE_DESC_st__bindgen_ty_1 {
            win32: CUDA_EXTERNAL_SEMAPHORE_HANDLE_DESC_st__bindgen_ty_1__bindgen_ty_1 {
                handle: sem_handle as *mut c_void,
                name: std::ptr::null(),
            },
        },
        flags: 0,
        reserved: [0; 16],
    };

    let mut ext_sem: CUexternalSemaphore = std::ptr::null_mut();
    unsafe {
        // SAFETY: sem_desc 为有效信号量描述；校验导入结果
        let res = cuImportExternalSemaphore(&mut ext_sem, &sem_desc);
        if res != CUresult::CUDA_SUCCESS || ext_sem.is_null() {
            return Err(format!(
                "cuImportExternalSemaphore failed ({}x{}): {:?}",
                width, height, res
            ));
        }
    }
    guard.ext_sem = NonNull::new(ext_sem);

    // Unix: TIMELINE_SEMAPHORE_FD 导入成功即由驱动接管（CUDA §6.18）；
    // Windows: Win32 HANDLE 仍由本侧关闭
    release_imported_handle(&mut guard.sem_handle);

    guard.finish(cu_array, width, height)
}
