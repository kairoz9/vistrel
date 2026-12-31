//! 主机帧池 (Host Frame Pool)
//!
//! 采集侧取用主机帧的统一入口：渲染线程从中取块写入整帧，编码后端从块里读。
//! 块由后端在**自己的设备/上下文**上分配，经 [`FramePool::attach`] 装进池；池负责取用
//! 与归还。CUDA 锁页块的本体由 NVENC 后端独占持有，池与帧缓冲只传递无 `Drop` 的
//! `(ptr, cap)` 句柄；Vulkan 块随 [`HostBuffer`] 自身持有资源。
//!
//! 三条不变量：
//! 1. **块的身份随块走**：`attach` 给整批块绑定同一个 [`BatchLease`]，池据此把归还的
//!    块分回 `current` 或 `stale`，编码线程也据此判断何时可析构退役后端。
//! 2. **任何线程都可以归还块**（[`FrameBuf`] 的 `Drop`），但**只进列表、不碰设备**；
//!    设备的等待与释放全部发生在编码线程取回退役块时；帧缓冲只持弱引用，不延长池寿命。
//! 3. **换代只在池内发生**：后端换批时把新批交给池，旧批连同 `stale` 在编码线程释放。
use std::sync::{Arc, Weak};

use ash::vk;
use parking_lot::Mutex;

use crate::encode::hardware::nvenc::cuda::PinnedHostHandle;
use crate::encode::hardware::vulkan::{HostBuffer, VideoDevice};
use crate::encode::{StreamingProfile, nv12_len};

/// 池深（同时在途的主机帧数上限）
///
/// 3 帧在 240 FPS 下是 12.5 ms 的在途窗口：采集侧比编码侧快一整帧也不至于取不到块；
/// 更深只是把延迟换成空转，取不到块时丢帧比排队正确。
pub(crate) const POOL_DEPTH: usize = 3;

/// 单块容量：当前档位编码尺寸（按后端 coded 对齐）的 NV12 字节数
///
/// 用 coded 而不是 display：GPU 侧 CSC 按编码尺寸读取对齐补齐的行（生产侧只写了
/// display 行），缓冲必须装得下这些读取。后端分配块必须不低于该值，否则编码补齐会越界。
pub(crate) fn slot_bytes(profile: &StreamingProfile, align: (u32, u32)) -> usize {
    let (width, height) = profile.coded_extent((align.0 as usize, align.1 as usize));
    nv12_len(width, height)
}

/// 一批主机帧块的共享寿命凭证：`strong_count == 1` 即该批全部块句柄已消失
pub(crate) type BatchLease = Arc<()>;

/// 池中的一块主机帧内存
///
/// 三种家族只在「谁读得懂这块内存」上不同，对生产者都是可直写的字节区。
/// 跨线程流转，指针值无诊断意义，故 `Debug` 只报家族。
pub(crate) enum HostBlock {
    /// CUDA 锁页内存：内存本体与 NVENC 后端共享持有，最后句柄消失时回收
    Cuda(PinnedHostHandle),
    /// Vulkan 持久映射的 host-visible 缓冲：Vulkan Video 后端可零拷贝直用
    Vulkan(HostBuffer),
    /// 普通堆内存：软编自给自足，不需要设备可读
    Heap(Vec<u8>),
    /// 测试用假设备块：只携带字节区，不持有任何真实设备资源
    #[cfg(test)]
    FakeDevice(Vec<u8>),
}

impl HostBlock {
    pub(crate) fn as_ptr(&self) -> *const u8 {
        match self {
            Self::Cuda(block) => block.as_ptr(),
            Self::Vulkan(buf) => buf.as_ptr(),
            Self::Heap(vec) => vec.as_ptr(),
            #[cfg(test)]
            Self::FakeDevice(buf) => buf.as_ptr(),
        }
    }

    /// 可写视图（长度即容量）：块由 `FrameBuf` 独占，写入期间没有读者
    fn as_mut_slice(&mut self) -> &mut [u8] {
        let capacity = self.capacity();
        match self {
            // SAFETY: 所有权句柄保证锁页内存在本块存活期内有效；`&mut self` 排除别名
            Self::Cuda(block) => unsafe {
                std::slice::from_raw_parts_mut(block.as_ptr() as *mut u8, capacity)
            },
            // SAFETY: 持久映射基址覆盖 `size()` 字节，本块存活期内恒有效
            Self::Vulkan(buf) => unsafe { std::slice::from_raw_parts_mut(buf.as_ptr(), capacity) },
            Self::Heap(vec) => vec.as_mut_slice(),
            #[cfg(test)]
            Self::FakeDevice(buf) => buf.as_mut_slice(),
        }
    }

    pub(crate) fn capacity(&self) -> usize {
        match self {
            Self::Cuda(block) => block.capacity(),
            Self::Vulkan(buf) => buf.size() as usize,
            // 堆块按槽长分配且从不缩短，长度即可写容量（与 `as_mut_slice` 同一口径）
            Self::Heap(vec) => vec.len(),
            #[cfg(test)]
            Self::FakeDevice(buf) => buf.len(),
        }
    }

    /// 测试用：是否假设备块；真实块恒为 `false`
    #[cfg(test)]
    fn is_fake_device(&self) -> bool {
        matches!(self, Self::FakeDevice(_))
    }

    pub(crate) fn cuda_ptr(&self) -> Option<*const u8> {
        match self {
            Self::Cuda(block) => Some(block.as_ptr()),
            _ => None,
        }
    }

    /// 本块在此设备上的 `VkBuffer`；家族不符或跨域时 `None`
    ///
    /// 调用方（Vulkan 后端）据此一步完成「是不是我的设备」的复核：跨代的块
    /// 只能走 CPU 路径，绝不能喂给自己的命令缓冲。
    pub(crate) fn vulkan_buffer_of(&self, device: &VideoDevice) -> Option<vk::Buffer> {
        match self {
            Self::Vulkan(buf) if buf.belongs_to(device) => Some(buf.buffer()),
            _ => None,
        }
    }

    /// 本块持有的 `VkBuffer`（不论设备归属）；非 Vulkan 家族为 `None`
    #[cfg(test)]
    pub(crate) fn vulkan_buffer(&self) -> Option<vk::Buffer> {
        match self {
            Self::Vulkan(buf) => Some(buf.buffer()),
            _ => None,
        }
    }
}

impl std::fmt::Debug for HostBlock {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let family = match self {
            Self::Cuda(_) => "Cuda",
            Self::Vulkan(_) => "Vulkan",
            Self::Heap(_) => "Heap",
            #[cfg(test)]
            Self::FakeDevice(_) => "FakeDevice",
        };
        f.debug_struct("HostBlock")
            .field("family", &family)
            .field("capacity", &self.capacity())
            .finish()
    }
}

/// 按档位分配一批堆块（软编输入），容量取该档位编码尺寸
pub(crate) fn heap_blocks_for(profile: &StreamingProfile, align: (u32, u32)) -> Vec<HostBlock> {
    let bytes = slot_bytes(profile, align);
    (0..POOL_DEPTH)
        .map(|_| HostBlock::Heap(vec![0u8; bytes]))
        .collect()
}

/// 测试用假设备块批：按档位尺寸模拟后端在自己的设备上分配的一批块
#[cfg(test)]
pub(crate) fn fake_device_blocks(profile: &StreamingProfile) -> Vec<HostBlock> {
    let bytes = slot_bytes(profile, (1, 1));
    (0..POOL_DEPTH)
        .map(|_| HostBlock::FakeDevice(vec![0u8; bytes]))
        .collect()
}

/// 带批次凭证的池块：块与所属批次的共享寿命绑定在一起
type LeasedBlock = (BatchLease, HostBlock);

struct PoolState {
    /// 当前批凭证（`None` = 尚未装批）
    current_lease: Option<BatchLease>,
    /// 可再取用的块
    current: Vec<LeasedBlock>,
    /// 已被换下、等着在编码线程上释放的块
    stale: Vec<LeasedBlock>,
}

/// 主机帧池
pub(crate) struct FramePool {
    state: Mutex<PoolState>,
}

impl FramePool {
    pub(crate) fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(PoolState {
                current_lease: None,
                current: Vec::with_capacity(POOL_DEPTH),
                stale: Vec::new(),
            }),
        })
    }

    /// 取一块给这一帧用：只加一次锁、只做一次出栈
    ///
    /// 取不到返回 `None`——池里的块全在途，丢这一帧比在渲染线程排队等待正确。
    pub(crate) fn acquire(self: &Arc<Self>) -> Option<FrameBuf> {
        let block = self.state.lock().current.pop()?;
        Some(FrameBuf {
            block: Some(block),
            len: 0,
            display: None,
            pool: Arc::downgrade(self),
        })
    }

    /// 装新批：后端新建/换设备后调用（「只在编码线程碰设备」的不变量见模块文档 2/3）
    ///
    /// 为新批创建凭证并装到每块上；被换下的旧批与 `stale` 在本线程（编码线程）释放：
    /// Vulkan 缓冲在此析构，CUDA 句柄无析构（块本体归后端）。空批表示「沿用当前批」，
    /// 仍收走 `stale`。
    pub(crate) fn attach(&self, blocks: Vec<HostBlock>) {
        let retired = {
            let mut state = self.state.lock();
            let mut retired = std::mem::take(&mut state.stale);
            if !blocks.is_empty() {
                let lease = Arc::new(());
                retired.append(&mut std::mem::take(&mut state.current));
                state.current = blocks
                    .into_iter()
                    .map(|block| (Arc::clone(&lease), block))
                    .collect();
                state.current_lease = Some(lease);
            }
            retired
        };
        drop(retired);
    }

    /// 清空池并在本线程释放全部块（当前批与 `stale`）：停机前由编码线程调用
    pub(crate) fn clear(&self) {
        let all = {
            let mut state = self.state.lock();
            state.current_lease = None;
            let mut all = std::mem::take(&mut state.stale);
            all.append(&mut std::mem::take(&mut state.current));
            all
        };
        drop(all);
    }

    /// 取走池中迟到归还的陈旧块并在本线程释放（编码线程每轮调用）
    pub(crate) fn drain_stale(&self) {
        let stale = {
            let mut state = self.state.lock();
            std::mem::take(&mut state.stale)
        };
        drop(stale);
    }

    /// 当前批凭证的克隆：退役后端据此等待该批块全部消失
    pub(crate) fn current_lease(&self) -> Option<BatchLease> {
        self.state.lock().current_lease.clone()
    }

    /// 归还一块：任意线程，只进列表
    ///
    /// 批次与当前批一致就回到可再取队列，否则进 `stale` 等编码线程取走释放。
    fn recycle(&self, block: LeasedBlock) {
        let mut state = self.state.lock();
        if state
            .current_lease
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(current, &block.0))
        {
            state.current.push(block);
        } else {
            state.stale.push(block);
        }
    }

    #[cfg(test)]
    pub(crate) fn len(&self) -> usize {
        self.state.lock().current.len()
    }

    #[cfg(test)]
    pub(crate) fn stale_len(&self) -> usize {
        self.state.lock().stale.len()
    }
}

/// 一块已出池的主机帧缓冲
///
/// 析构即归还（任何线程、任何路径：编码成功、编码失败、收件箱覆盖），因此不存在泄漏，
/// 也不需要调用方显式释放。`len` 是生产者写进去的整帧字节数。
pub(crate) struct FrameBuf {
    block: Option<LeasedBlock>,
    len: usize,
    /// 采集几何：随帧写入声明（`None` = 调用方直给成品布局，见 [`FrameBuf::write`]）
    ///
    /// 判断的是几何本身而非字节数：两种几何可能长度相同而行距不同
    display: Option<(usize, usize)>,
    /// 弱引用：不延长池寿命
    pool: Weak<FramePool>,
}

impl FrameBuf {
    fn block(&self) -> &HostBlock {
        // 只在本结构析构时取出，此前固定为 Some
        &self.block.as_ref().expect("帧缓冲已归还").1
    }

    fn block_mut(&mut self) -> &mut HostBlock {
        // 与 `block` 同一不变量：只在本结构析构时取出
        &mut self.block.as_mut().expect("帧缓冲已归还").1
    }

    /// 就地补齐到编码尺寸：右侧复制行尾采样、底部复制最后一行
    ///
    /// 编码尺寸只有编码线程知道；校验先于补齐——免补的帧也可能是旧几何的错帧
    pub(crate) fn pad_in_place(&mut self, coded: (usize, usize)) -> Result<(), String> {
        let Some((display_w, display_h)) = self.display else {
            return Err("帧未声明采集几何，无法补齐".to_string());
        };
        let (coded_w, coded_h) = coded;
        if display_w == 0
            || display_h == 0
            || display_w % 2 != 0
            || display_h % 2 != 0
            || coded_w % 2 != 0
            || coded_h % 2 != 0
            || coded_w < display_w
            || coded_h < display_h
        {
            return Err(format!(
                "几何非法: 采集 {display_w}x{display_h} / 编码 {coded_w}x{coded_h}（需偶数，且编码尺寸不小于采集尺寸）"
            ));
        }
        let src_len = nv12_len(display_w, display_h);
        if self.len != src_len {
            return Err(format!(
                "主机帧长度不符: 期望 {src_len}（采集 {display_w}x{display_h}, NV12）, 实际 {}",
                self.len
            ));
        }
        if (display_w, display_h) == (coded_w, coded_h) {
            return Ok(());
        }
        let total = nv12_len(coded_w, coded_h);
        let buf = self.block_mut().as_mut_slice();
        if total > buf.len() {
            return Err(format!(
                "主机帧容量不足: 需要 {total} 字节, 容量 {}",
                buf.len()
            ));
        }
        let buf = &mut buf[..total];
        // 先 UV（高地址）后 Y：Y 的目标会覆写 UV 的源区
        expand_plane(
            buf,
            PlaneMove {
                src_off: display_w * display_h,
                src_w: display_w,
                src_rows: display_h / 2,
                dst_off: coded_w * coded_h,
                dst_w: coded_w,
                dst_rows: coded_h / 2,
                sample: 2,
            },
        );
        expand_plane(
            buf,
            PlaneMove {
                src_off: 0,
                src_w: display_w,
                src_rows: display_h,
                dst_off: 0,
                dst_w: coded_w,
                dst_rows: coded_h,
                sample: 1,
            },
        );
        self.len = total;
        Ok(())
    }

    /// 本帧声明的采集几何；`None` = 尚未写入 / 调用方直给了成品布局
    pub(crate) fn display(&self) -> Option<(usize, usize)> {
        self.display
    }

    /// 写入整帧并声明它的采集几何：容量不足直接报错，不截断
    ///
    /// 几何由写入方一并声明而不是事后补登记——分家就会静默落进「成品布局」那一支。
    pub(crate) fn write(
        &mut self,
        src: &[u8],
        display: Option<(usize, usize)>,
    ) -> Result<(), String> {
        let block = self.block_mut();
        let capacity = block.capacity();
        if src.len() > capacity {
            return Err(format!(
                "主机帧容量不足: 需要 {} 字节, 容量 {capacity}",
                src.len()
            ));
        }
        match block {
            HostBlock::Cuda(pinned) => {
                // SAFETY: 块由本结构独占租借，所有权句柄保证 `pinned` 指向的 `capacity`
                // 字节锁页内存在归还前有效且无别名；长度已按容量校验；源切片与它不可能重叠。
                // 刻意不用流式 NT（copy_streaming）：1080p 时目标大部分落在 L3 内，
                // NT 绕缓存即放弃该收益（实测 +44~78%）；1440p 超 L3 后受 NT 存储吞吐
                // 上限限制仍略慢（+11~18%）
                unsafe {
                    std::ptr::copy_nonoverlapping(
                        src.as_ptr(),
                        pinned.as_ptr() as *mut u8,
                        src.len(),
                    );
                }
                Ok(())
            }
            // 持久映射缓冲自带长度校验与流式直写
            HostBlock::Vulkan(buf) => buf.write(src),
            // 堆块整块可写（长度即容量）：只覆盖前缀，不缩短可写视图
            HostBlock::Heap(vec) => {
                vec[..src.len()].copy_from_slice(src);
                Ok(())
            }
            #[cfg(test)]
            HostBlock::FakeDevice(buf) => {
                buf[..src.len()].copy_from_slice(src);
                Ok(())
            }
        }?;
        self.len = src.len();
        self.display = display;
        Ok(())
    }

    pub(crate) fn as_slice(&self) -> &[u8] {
        let ptr = self.block().as_ptr();
        // SAFETY: ptr 指向本块独占持有的 `capacity` 字节映射/堆内存，`len` 已由
        // `write` 校验为不超过容量且此后不再增长；块的生命周期覆盖本借用
        unsafe { std::slice::from_raw_parts(ptr, self.len) }
    }

    pub(crate) fn len(&self) -> usize {
        self.len
    }

    pub(crate) fn cuda_ptr(&self) -> Option<*const u8> {
        self.block().cuda_ptr()
    }

    /// 本帧在此设备上的 `VkBuffer`；跨域或家族不符时为 `None`
    pub(crate) fn vulkan_buffer_of(&self, device: &VideoDevice) -> Option<vk::Buffer> {
        self.block().vulkan_buffer_of(device)
    }

    #[cfg(test)]
    pub(crate) fn vulkan_buffer(&self) -> Option<vk::Buffer> {
        self.block().vulkan_buffer()
    }

    /// 测试用：是否为假设备块；真实块恒为 `false`
    #[cfg(test)]
    pub(crate) fn is_fake_device(&self) -> bool {
        self.block().is_fake_device()
    }
}

impl Drop for FrameBuf {
    fn drop(&mut self) {
        let Some(block) = self.block.take() else {
            return;
        };
        match self.pool.upgrade() {
            Some(pool) => pool.recycle(block),
            // 池已析构：编码线程已退出，块无并发使用者，就地释放
            None => drop(block),
        }
    }
}

impl std::fmt::Debug for FrameBuf {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FrameBuf")
            .field("backing", &self.block.as_ref().map(|(_, block)| block))
            .field("len", &self.len)
            .finish()
    }
}

/// 测试共用的池取样：走的就是生产者的逐帧路径（取块 → 整帧写入 → 装载）
#[cfg(test)]
pub(crate) mod test_support {
    use std::sync::Arc;

    use super::{FramePool, HostBlock};
    use crate::encode::FramePayload;

    /// 建池并装进后端交回的块（生产路径里这件事由 Actor 做）
    pub(crate) fn pool_with(blocks: Vec<HostBlock>) -> Arc<FramePool> {
        let pool = FramePool::new();
        pool.attach(blocks);
        pool
    }

    /// 从池里取一块写进 `bytes`，作为主机帧载荷
    ///
    /// 测试里池的余量与容量都是既定前提，失败直接 panic
    pub(crate) fn host_payload(pool: &Arc<FramePool>, bytes: Vec<u8>) -> FramePayload {
        let mut frame = pool.acquire().expect("池里必须有余量");
        frame.write(&bytes, None).expect("写入主机帧失败");
        FramePayload::Host { frame }
    }
}

#[cfg(test)]
mod tests {
    use super::test_support::pool_with;
    use super::*;

    /// 测试用堆块批：容量足够覆盖小块读写与补齐用例
    fn test_blocks() -> Vec<HostBlock> {
        heap_blocks_for(&StreamingProfile::new(128, 128, 30, 1_000_000), (1, 1))
    }

    /// 归还后必须能再取到：池深固定，取空即 None
    #[test]
    fn test_acquire_and_recycle_round_trip() {
        let pool = pool_with(test_blocks());

        let mut held = Vec::new();
        for _ in 0..POOL_DEPTH {
            held.push(pool.acquire().expect("装批后池里必须有块"));
        }
        assert!(pool.acquire().is_none(), "块全在途时取块必须返回 None");
        drop(held);
        assert_eq!(pool.len(), POOL_DEPTH, "归还后必须全部回到可再取队列");
        assert_eq!(pool.stale_len(), 0);
    }

    /// 长度与采集几何不符时必须拒：短了读不到，长了会被按 display 行距重读而错位
    #[test]
    fn test_pad_in_place_rejects_length_mismatch() {
        let pool = pool_with(test_blocks());
        let display = (4usize, 4usize);
        let coded = (8usize, 8usize);
        let exact = nv12_len(display.0, display.1);

        let mut short = pool.acquire().expect("装批后池里必须有块");
        short
            .write(&vec![0u8; exact - 1], Some(display))
            .expect("容量内写入");
        let err = short.pad_in_place(coded).unwrap_err();
        assert!(err.contains("长度不符"), "短帧必须被拒: {err}");
        drop(short);

        let mut long = pool.acquire().expect("归还后必须能再取到");
        long.write(&vec![0u8; exact + 1], Some(display))
            .expect("容量内写入");
        let err = long.pad_in_place(coded).unwrap_err();
        assert!(err.contains("长度不符"), "超长帧必须被拒: {err}");
        drop(long);

        // 采集几何已等于编码尺寸（NVENC / 软编）：免补也不能跳过校验
        let mut aligned = pool.acquire().expect("归还后必须能再取到");
        aligned
            .write(&vec![0u8; exact - 1], Some(display))
            .expect("容量内写入");
        let err = aligned.pad_in_place(display).unwrap_err();
        assert!(err.contains("长度不符"), "免补的路径同样必须校验: {err}");
    }

    /// 未声明采集几何的帧不得就地补齐（成品布局的帧应直接交给编码器）
    #[test]
    fn test_pad_in_place_requires_display() {
        let pool = pool_with(test_blocks());
        let mut frame = pool.acquire().expect("装批后池里必须有块");
        frame
            .write(&vec![0u8; nv12_len(4, 4)], None)
            .expect("容量内写入");
        let err = frame.pad_in_place((8, 8)).unwrap_err();
        assert!(err.contains("未声明采集几何"), "未声明几何必须报错: {err}");
    }

    /// 就地补齐：右侧复制行尾采样（UV 成对）、底部复制最后一行，整块恰为编码尺寸
    #[test]
    fn test_pad_in_place_layout_matches_coded_extent() {
        let pool = pool_with(test_blocks());
        let mut frame = pool.acquire().expect("装批后池里必须有块");

        // 采集 4x4 → 编码 8x8（两个方向都要补）
        let (display_w, display_h) = (4usize, 4usize);
        let (coded_w, coded_h) = (8usize, 8usize);
        let mut src = vec![0u8; nv12_len(display_w, display_h)];
        for y in 0..display_h {
            for x in 0..display_w {
                src[y * display_w + x] = (y + 1) as u8;
            }
        }
        let uv = &mut src[display_w * display_h..];
        for row in 0..display_h / 2 {
            for i in 0..display_w {
                uv[row * display_w + i] = if i % 2 == 0 {
                    100 + row as u8
                } else {
                    200 + row as u8
                };
            }
        }

        frame
            .write(&src, Some((display_w, display_h)))
            .expect("容量内写入必须成功");
        frame
            .pad_in_place((coded_w, coded_h))
            .expect("就地补齐必须成功");

        let out = frame.as_slice();
        assert_eq!(
            out.len(),
            nv12_len(coded_w, coded_h),
            "落盘长度必须是编码尺寸"
        );
        for row in 0..coded_h {
            let value = (row.min(display_h - 1) + 1) as u8;
            assert!(
                out[row * coded_w..(row + 1) * coded_w]
                    .iter()
                    .all(|b| *b == value),
                "Y 第 {row} 行必须是该行采样铺满（含右侧与底部补齐）"
            );
        }
        let y_bytes = coded_w * coded_h;
        for row in 0..coded_h / 2 {
            let sample = row.min(display_h / 2 - 1) as u8;
            let expected = [
                100 + sample,
                200 + sample,
                100 + sample,
                200 + sample,
                100 + sample,
                200 + sample,
                100 + sample,
                200 + sample,
            ];
            assert_eq!(
                &out[y_bytes + row * coded_w..y_bytes + (row + 1) * coded_w],
                &expected,
                "UV 第 {row} 行必须按采样整对复制，否则 U/V 串位"
            );
        }
    }

    /// 生产块容量按档位编码尺寸推导，不再固定吃最大几何
    #[test]
    fn test_slot_bytes_and_heap_blocks_follow_profile_geometry() {
        let profile = StreamingProfile::new(1920, 1080, 60, 4_000_000);
        let coded = slot_bytes(&profile, (16, 16));
        assert_eq!(coded, nv12_len(1920, 1088));

        let blocks = heap_blocks_for(&profile, (16, 16));
        assert_eq!(blocks.len(), POOL_DEPTH);
        assert!(blocks.iter().all(|block| block.capacity() == coded));
    }

    #[test]
    fn test_write_and_slice() {
        let pool = pool_with(test_blocks());
        let mut frame = pool.acquire().unwrap();
        let src = vec![7u8; 4096];
        frame.write(&src, None).expect("容量内写入必须成功");
        assert_eq!(frame.as_slice(), src.as_slice());
        assert_eq!(frame.len(), src.len());

        let too_big = vec![0u8; nv12_len(128, 128) + 1];
        assert!(frame.write(&too_big, None).is_err(), "超容量必须报错");
    }

    /// 同批换块（如重新分配相同家族的一批）：池仍满，不产生 stale
    #[test]
    fn test_attach_replaces_batch_and_keeps_pool_full() {
        let pool = pool_with(test_blocks());
        let inflight = pool.acquire().unwrap();
        drop(inflight);
        assert_eq!(pool.len(), POOL_DEPTH);

        pool.attach(test_blocks());
        assert_eq!(pool.len(), POOL_DEPTH, "换批后仍是满池");
        assert_eq!(
            pool.stale_len(),
            0,
            "换批时已归还的旧块直接退役，不进 stale"
        );
    }

    /// 批次凭证在旧块全部离开池与在途帧后才结清
    #[test]
    fn test_batch_lease_settles_after_old_handles_gone() {
        let pool = pool_with(test_blocks());
        let lease = pool.current_lease().expect("装批后必须有当前批凭证");
        assert!(Arc::strong_count(&lease) > 1, "池内仍有旧批块");

        let in_flight = pool.acquire().expect("池里必须有块");
        pool.attach(test_blocks());
        assert!(
            Arc::strong_count(&lease) > 1,
            "在途帧仍持有旧批块，不得结清"
        );

        drop(in_flight);
        assert_eq!(pool.stale_len(), 1, "晚归的旧批块只能进 stale");
        pool.drain_stale();
        assert_eq!(Arc::strong_count(&lease), 1, "旧批句柄全部消失后即结清");
    }

    /// 空批是「沿用当前批」，绝不能换批或把当前批清掉
    #[test]
    fn test_attach_empty_keeps_current_batch() {
        let pool = pool_with(test_blocks());
        let before = pool.current_lease().expect("装批后必须有当前批凭证");
        pool.attach(Vec::new());
        assert!(
            Arc::ptr_eq(&before, &pool.current_lease().expect("当前批不得被清")),
            "空批不得换批"
        );
        assert_eq!(pool.len(), POOL_DEPTH);
        assert!(pool.acquire().is_some());
    }
}

/// 一个平面在块内的迁移与补齐：源布局 → 目标布局
struct PlaneMove {
    src_off: usize,
    src_w: usize,
    src_rows: usize,
    dst_off: usize,
    dst_w: usize,
    dst_rows: usize,
    /// 右补的采样组宽：Y 为 1，交织 UV 为 2（必须成对，否则 U/V 串位）
    sample: usize,
}

/// 把一个平面原地展开到更大的几何：右侧复制行尾采样、底部复制最后一行
///
/// 源与目标同处一块内存：倒序逐行展开时目标偏移 ≥ 源偏移，每行读到的源都还没被覆写
/// （行内重叠交给 `copy_within` 的 memmove 语义）。
fn expand_plane(buf: &mut [u8], m: PlaneMove) {
    // pad_in_place 已校验这些不变量，不成立只可能是调用写错
    assert!(m.dst_off >= m.src_off && m.dst_w >= m.src_w && m.dst_rows >= m.src_rows);
    assert!(m.sample > 0 && m.src_w >= m.sample && m.src_rows > 0);
    // 逐行从后往前：写进高地址的字节只属于已处理过的行
    for y in (0..m.src_rows).rev() {
        let src = m.src_off + y * m.src_w;
        let dst = m.dst_off + y * m.dst_w;
        buf.copy_within(src..src + m.src_w, dst);
        // 右侧补齐：整组复制行尾采样（UV 必须成对，否则 U/V 串位）
        let (visible, pad) = buf[dst..dst + m.dst_w].split_at_mut(m.src_w);
        for (i, byte) in pad.iter_mut().enumerate() {
            *byte = visible[m.src_w - m.sample + i % m.sample];
        }
    }
    // 底部补齐：复制最后一条已写满的行
    let last = m.dst_off + (m.src_rows - 1) * m.dst_w;
    for y in m.src_rows..m.dst_rows {
        buf.copy_within(last..last + m.dst_w, m.dst_off + y * m.dst_w);
    }
}
