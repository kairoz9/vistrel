//! 仅测试：显存槽位导出侧替身 (VRAM Slot Producer Stub)
//!
//! 生产路径里，槽位由游戏侧（`RenderpearlVramPipeline`）导出：3 槽轮转，每槽一张
//! 专属导出纹理 + 一个独立导出时间线信号量，信号值取全局帧号。本模块在同构模型下
//! 扮演生产者：**独立的 Vulkan 设备**上建 [`SLOT_COUNT`] 张导出型 RGBA 图与同数时间线
//! 信号量，导出句柄交给 [`super::vram_slot::import`]；内容在构造期各填一次，之后逐帧
//! 只推进所写槽位的时间线——「这一帧渲染完成」用游戏侧 `vkSignalSemaphore` 模拟。
//!
//! 复用纪律对齐生产：生产侧用 `vkGetSemaphoreCounterValue` 实时查询 + 50ms 等待上限
//! **非阻塞**认领槽位，全忙主动丢帧；harness 为计量 600 帧不丢帧，复用槽位前短暂等待
//! 上一轮回执落地——3 槽轮转下等的是 3 帧前的回执，生产中这段被渲染/编码重叠掉，
//! harness 保留的只是重叠后的真实残余。
//!
//! 图的用法必须带 `COLOR_ATTACHMENT`：NVENC 把导入内存映射成 `CUDA_ARRAY3D_COLOR_ATTACHMENT`
//! 数组，生产图不是渲染目标时 CUDA 侧映射会报错。除此之外，图的形状（format/extent/
//! tiling）与导入端 [`super::vram_slot::import`] 建的图一致，保证两边显存布局兼容。

use ash::vk::{self, TaggedStructure};

use super::context::VulkanInstance;
use super::device::{HostBuffer, VideoDevice};
use super::sync::{StageAccess, image_barrier, record_image_barriers};
use crate::encode::VideoCodec;
use crate::encode::hardware::slots::VramSlotDescriptor;

/// 等待消费回执的超时：与编码等待同一量级，超了说明同步链路断了
const ACK_TIMEOUT_NS: u64 = 2_000_000_000;

/// 跨平台外部显存句柄类型：与 [`super::vram_slot::import`] 的导入端一致
#[cfg(target_os = "linux")]
const HANDLE_TYPE: vk::ExternalMemoryHandleTypeFlags = vk::ExternalMemoryHandleTypeFlags::OPAQUE_FD;
#[cfg(target_os = "windows")]
const HANDLE_TYPE: vk::ExternalMemoryHandleTypeFlags =
    vk::ExternalMemoryHandleTypeFlags::OPAQUE_WIN32;

/// 跨平台外部信号量句柄类型：显存与信号量在 Vulkan 里是两套 flags
#[cfg(target_os = "linux")]
const SEM_HANDLE_TYPE: vk::ExternalSemaphoreHandleTypeFlags =
    vk::ExternalSemaphoreHandleTypeFlags::OPAQUE_FD;
#[cfg(target_os = "windows")]
const SEM_HANDLE_TYPE: vk::ExternalSemaphoreHandleTypeFlags =
    vk::ExternalSemaphoreHandleTypeFlags::OPAQUE_WIN32;

/// 逐帧上传 RGBA 的复用资源：暂存缓冲、命令池/命令缓冲与栅栏各建一次
struct UploadResources {
    staging: HostBuffer,
    pool: vk::CommandPool,
    cmd: vk::CommandBuffer,
    fence: vk::Fence,
}

impl UploadResources {
    fn new(device: &VideoDevice, width: u32, height: u32) -> Result<Self, String> {
        let staging = device.host_buffer(
            width as u64 * height as u64 * 4,
            vk::BufferUsageFlags::TRANSFER_SRC,
            "性能矩阵 VRAM 源",
        )?;
        let raw = device.device();
        let pool_info =
            vk::CommandPoolCreateInfo::default().queue_family_index(device.compute_queue_family());
        // SAFETY: pool_info 已完整初始化
        let pool = unsafe { raw.create_command_pool(&pool_info, None) }
            .map_err(|e| format!("VRAM 源命令池创建失败: {e:?}"))?;
        let alloc_info = vk::CommandBufferAllocateInfo::default()
            .command_pool(pool)
            .level(vk::CommandBufferLevel::PRIMARY)
            .command_buffer_count(1);
        // SAFETY: alloc_info 已完整初始化；命令缓冲随命令池一并回收
        let cmd = unsafe { raw.allocate_command_buffers(&alloc_info) }
            .map_err(|e| format!("VRAM 源命令缓冲分配失败: {e:?}"))?[0];
        // SAFETY: 默认 FenceCreateInfo，初始未触发
        let fence = unsafe { raw.create_fence(&vk::FenceCreateInfo::default(), None) }
            .map_err(|e| format!("VRAM 源栅栏创建失败: {e:?}"))?;
        Ok(Self {
            staging,
            pool,
            cmd,
            fence,
        })
    }
}

/// 导出槽位的生产者替身
///
/// 持有独立的 instance（随 [`VideoDevice`] 存活）与全部导出资源。析构不影响编码器
/// 已导入的副本：外部显存在驱动层按物理页引用计数，导出方与导入方的内存对象各自独立，
/// 因此调用方先拆生产者、后拆编码器是安全的。
pub(crate) struct VramSlotProducer {
    device: VideoDevice,
    width: u32,
    height: u32,
    images: Vec<Option<vk::Image>>,
    memories: Vec<Option<vk::DeviceMemory>>,
    semaphores: Vec<Option<vk::Semaphore>>,
    /// 每张导出显存的分配字节数：CUDA 导入端按它声明外部内存大小
    slot_sizes: Vec<u64>,
    /// 导出池使用的真实 memoryTypeIndex：VUID-01742/01743 要求导入侧原样使用
    memory_type_index: u32,
    upload: UploadResources,
    /// 各槽已上传过内容：首帧从 UNDEFINED 切入 GENERAL，此后是 GENERAL→GENERAL
    uploaded: [bool; Self::SLOT_COUNT],
}

impl VramSlotProducer {
    /// 槽位数量：对齐生产侧 `VramExportSet.SLOT_COUNT`（3 槽轮转）
    pub(crate) const SLOT_COUNT: usize = 3;

    /// 建全部槽位并各填一份内容
    ///
    /// 专用分配 + 导出型分配信息是对端导入（Vulkan dedicated import 与 CUDA
    /// `CUDA_EXTERNAL_MEMORY_DEDICATED`）共同的前提；分配尺寸恰为该图的 requirements。
    /// 逐槽建造，任一失败时半成品析构，由 [`Drop`](Self::drop) 逆序回收已建槽位。
    pub(crate) fn new(contents: &[Vec<u8>], width: u32, height: u32) -> Result<Self, String> {
        assert_eq!(contents.len(), Self::SLOT_COUNT, "内容份数必须与槽数一致");
        let mut producer = Self::open(width, height, false)?;
        for (idx, content) in contents.iter().enumerate() {
            producer.upload_frame(idx, content)?;
        }
        Ok(producer)
    }

    /// `fail_after_memory` 仅用于首个槽位的故障注入，按实例隔离，不跨线程共享状态
    fn open(width: u32, height: u32, fail_after_memory: bool) -> Result<Self, String> {
        let instance = VulkanInstance::new("Vistrel-Perf-Producer")?;
        let device = VideoDevice::new(&instance, VideoCodec::H264)?;
        let upload = UploadResources::new(&device, width, height)?;
        let mut producer = Self {
            device,
            width,
            height,
            images: (0..Self::SLOT_COUNT).map(|_| None).collect(),
            memories: (0..Self::SLOT_COUNT).map(|_| None).collect(),
            semaphores: (0..Self::SLOT_COUNT).map(|_| None).collect(),
            slot_sizes: vec![0; Self::SLOT_COUNT],
            memory_type_index: u32::MAX,
            upload,
            uploaded: [false; Self::SLOT_COUNT],
        };
        for idx in 0..Self::SLOT_COUNT {
            producer.build_slot(idx, fail_after_memory && idx == 0)?;
        }
        Ok(producer)
    }

    /// 建第 `idx` 个槽位：导出型图 + 专用可导显存 + 导出型时间线信号量
    ///
    /// 句柄一建成就写进字段：本槽后续任一步失败时，已建资源随 [`Drop`](Self::drop)
    /// 统一回收，不会留下未登记的半成品。
    fn build_slot(&mut self, idx: usize, fail_after_memory: bool) -> Result<(), String> {
        let (width, height) = (self.width, self.height);
        let device = self.device.device();

        let mut ext_image = vk::ExternalMemoryImageCreateInfo::default().handle_types(HANDLE_TYPE);
        let image_info = vk::ImageCreateInfo::default()
            .image_type(vk::ImageType::TYPE_2D)
            .format(vk::Format::R8G8B8A8_UNORM)
            .extent(vk::Extent3D {
                width,
                height,
                depth: 1,
            })
            .mip_levels(1)
            .array_layers(1)
            .samples(vk::SampleCountFlags::TYPE_1)
            .tiling(vk::ImageTiling::OPTIMAL)
            .usage(
                vk::ImageUsageFlags::SAMPLED
                    | vk::ImageUsageFlags::TRANSFER_DST
                    | vk::ImageUsageFlags::COLOR_ATTACHMENT,
            )
            .sharing_mode(vk::SharingMode::EXCLUSIVE)
            .initial_layout(vk::ImageLayout::UNDEFINED)
            .push(&mut ext_image);
        // SAFETY: image_info 及其 pNext 在调用期间存活
        let image = unsafe { device.create_image(&image_info, None) }
            .map_err(|e| format!("槽位 {idx} 导出图像创建失败: {e:?}"))?;
        self.images[idx] = Some(image);

        // SAFETY: image 为上一行刚创建成功的本设备图像句柄，尚未销毁
        let requirements = unsafe { device.get_image_memory_requirements(image) };
        let memory_type = self
            .device
            .find_memory_type(
                requirements.memory_type_bits,
                vk::MemoryPropertyFlags::DEVICE_LOCAL,
            )
            .ok_or_else(|| {
                format!(
                    "槽位 {idx} 找不到 DEVICE_LOCAL 显存类型 (bits: {:#x})",
                    requirements.memory_type_bits
                )
            })?;
        let mut export_info = vk::ExportMemoryAllocateInfoKHR::default().handle_types(HANDLE_TYPE);
        let mut dedicated = vk::MemoryDedicatedAllocateInfo::default().image(image);
        let alloc_info = vk::MemoryAllocateInfo::default()
            .allocation_size(requirements.size)
            .memory_type_index(memory_type)
            .push(&mut export_info)
            .push(&mut dedicated);
        // SAFETY: alloc_info 及其 pNext 在调用期间存活
        let memory = unsafe { device.allocate_memory(&alloc_info, None) }
            .map_err(|e| format!("槽位 {idx} 导出显存分配失败: {e:?}"))?;
        self.memories[idx] = Some(memory);
        self.memory_type_index = memory_type;
        // SAFETY: image 与 memory 均刚创建成功；专用分配 offset 固定为 0
        unsafe { device.bind_image_memory(image, memory, 0) }
            .map_err(|e| format!("槽位 {idx} 导出显存绑定失败: {e:?}"))?;

        // 故障注入点：image 与 memory 已登记，信号量尚未创建
        if fail_after_memory {
            return Err("测试注入：绑定后失败".to_string());
        }

        let mut type_info = vk::SemaphoreTypeCreateInfo::default()
            .semaphore_type(vk::SemaphoreType::TIMELINE)
            .initial_value(0);
        let mut export_sem =
            vk::ExportSemaphoreCreateInfoKHR::default().handle_types(SEM_HANDLE_TYPE);
        let sem_info = vk::SemaphoreCreateInfo::default()
            .push(&mut type_info)
            .push(&mut export_sem);
        // SAFETY: sem_info 及其 pNext 在调用期间存活
        let semaphore = unsafe { device.create_semaphore(&sem_info, None) }
            .map_err(|e| format!("槽位 {idx} 导出信号量创建失败: {e:?}"))?;
        self.semaphores[idx] = Some(semaphore);
        self.slot_sizes[idx] = requirements.size;
        Ok(())
    }

    /// 导出全部槽位的句柄对并打包成描述符：每次调用产出新句柄，所有权随导入方接管
    ///
    /// `size_bytes` 取导出分配的真实尺寸：CUDA 导入端按它声明外部内存大小，
    /// Vulkan 导入端以其为专用分配尺寸。
    pub(crate) fn descriptors(&self) -> Result<Vec<VramSlotDescriptor>, String> {
        (0..Self::SLOT_COUNT)
            .map(|idx| self.descriptor(idx))
            .collect()
    }

    /// 导出第 `idx` 槽的句柄对
    ///
    /// 平台分派写成「各分支 return + 一条无条件尾表达式」：rust-analyzer 会同时求值全部
    /// cfg 分支，若把 cfg 块当作函数尾表达式会看到多个返回类型并误报类型错误
    #[expect(
        unreachable_code,
        reason = "各 cfg 分支均已 return，尾表达式按平台恒不可达"
    )]
    fn descriptor(&self, idx: usize) -> Result<VramSlotDescriptor, String> {
        let memory = self.memories[idx].expect("导出源显存已创建");
        let semaphore = self.semaphores[idx].expect("导出源信号量已创建");

        #[cfg(target_os = "linux")]
        {
            // SAFETY: 外部内存/信号量扩展由 VideoDevice 按实例支持情况启用，
            // 导入端（vram_slot::import）依赖同样两个扩展，可用性一致
            let mem_table = ash::khr::external_memory_fd::Device::load(
                self.device.instance(),
                self.device.device(),
            );
            let sem_table = ash::khr::external_semaphore_fd::Device::load(
                self.device.instance(),
                self.device.device(),
            );
            // SAFETY: 导出只读既有句柄，返回的 fd 所有权移交描述符
            let mem_fd = unsafe {
                mem_table.get_memory_fd(
                    &vk::MemoryGetFdInfoKHR::default()
                        .memory(memory)
                        .handle_type(HANDLE_TYPE),
                )
            }
            .map_err(|e| format!("槽位 {idx} 导出显存 fd 失败: {e:?}"))?;
            // SAFETY: 同上方显存导出——只读既有信号量句柄并按 HANDLE_TYPE 导出，
            // 返回的 fd 所有权移交描述符
            let sem_fd = unsafe {
                sem_table.get_semaphore_fd(
                    &vk::SemaphoreGetFdInfoKHR::default()
                        .semaphore(semaphore)
                        .handle_type(SEM_HANDLE_TYPE),
                )
            }
            .map_err(|e| format!("槽位 {idx} 导出信号量 fd 失败: {e:?}"))?;
            return Ok(VramSlotDescriptor {
                slot_idx: idx as u32,
                mem_handle: mem_fd as i64,
                sem_handle: sem_fd as i64,
                width: self.width,
                height: self.height,
                size_bytes: self.slot_sizes[idx] as usize,
                offset: 0,
                memory_type_index: self.memory_type_index,
                handles_taken: false,
            });
        }
        #[cfg(target_os = "windows")]
        {
            let mem_table = ash::khr::external_memory_win32::Device::load(
                self.device.instance(),
                self.device.device(),
            );
            let sem_table = ash::khr::external_semaphore_win32::Device::load(
                self.device.instance(),
                self.device.device(),
            );
            // SAFETY: 导出只读既有句柄，返回的 HANDLE 所有权移交描述符
            let mem_handle = unsafe {
                mem_table.get_memory_win32_handle(
                    &vk::MemoryGetWin32HandleInfoKHR::default()
                        .memory(memory)
                        .handle_type(HANDLE_TYPE),
                )
            }
            .map_err(|e| format!("槽位 {idx} 导出显存 HANDLE 失败: {e:?}"))?;
            // SAFETY: 同上方显存导出——只读既有信号量句柄并按 HANDLE_TYPE 导出，
            // 返回的 HANDLE 所有权移交描述符
            let sem_handle = unsafe {
                sem_table.get_semaphore_win32_handle(
                    &vk::SemaphoreGetWin32HandleInfoKHR::default()
                        .semaphore(semaphore)
                        .handle_type(SEM_HANDLE_TYPE),
                )
            }
            .map_err(|e| format!("槽位 {idx} 导出信号量 HANDLE 失败: {e:?}"))?;
            return Ok(VramSlotDescriptor {
                slot_idx: idx as u32,
                mem_handle: mem_handle as i64,
                sem_handle: sem_handle as i64,
                width: self.width,
                height: self.height,
                size_bytes: self.slot_sizes[idx] as usize,
                offset: 0,
                memory_type_index: self.memory_type_index,
                handles_taken: false,
            });
        }
        // 其余平台：显式拒绝，不静默降级
        {
            let _ = (idx, memory, semaphore);
            Err("本平台不支持外部显存导出".to_string())
        }
    }

    /// 模拟「这一帧渲染完成」：游戏侧把该槽时间线推进到 `value`
    ///
    /// 比真实渲染少了队列提交，但跨设备可见性与回执纪律相同：编码侧的 GPU 等待
    /// （Vulkan 计算队列 / CUDA 流）消费的就是这个值。
    pub(crate) fn signal_frame(&self, slot: usize, value: u64) -> Result<(), String> {
        let semaphore = self.semaphores[slot].expect("导出源信号量已创建");
        let info = vk::SemaphoreSignalInfo::default()
            .semaphore(semaphore)
            .value(value);
        // SAFETY: 调用方按全局帧号推进同一槽位的信号值（3 槽轮转下严格递增），
        // 复用前已等上一轮回执落地，value 严格大于信号量当前值
        unsafe { self.device.device().signal_semaphore(&info) }
            .map_err(|e| format!("槽位 {slot} 时间线推进到 {value} 失败: {e:?}"))
    }

    /// 把一帧 RGBA 上传进第 `idx` 槽的导出图，完成后留在 `GENERAL`
    ///
    /// 首帧从 `UNDEFINED` 切入 GENERAL，续帧 GENERAL→GENERAL；导入端每帧只读，
    /// 写侧可用性由随后推进的时间线信号量承担。调用方须先确认编码器已归还该槽。
    pub(crate) fn upload_frame(&mut self, idx: usize, content: &[u8]) -> Result<(), String> {
        let device = self.device.device();
        let image = self.images[idx].expect("导出源图像已创建");
        let (width, height) = (self.width, self.height);
        let upload = &mut self.upload;
        upload.staging.write(content)?;
        let cmd = upload.cmd;
        let fence = upload.fence;

        // SAFETY: 上次提交已等过 fence，cmd 可重置；staging 覆盖整帧字节数
        unsafe {
            device
                .reset_command_buffer(cmd, vk::CommandBufferResetFlags::empty())
                .map_err(|e| format!("槽位 {idx} 命令缓冲重置失败: {e:?}"))?;
            device
                .begin_command_buffer(
                    cmd,
                    &vk::CommandBufferBeginInfo::default()
                        .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT),
                )
                .map_err(|e| format!("槽位 {idx} 命令缓冲开始失败: {e:?}"))?;
        }
        let old_layout = if self.uploaded[idx] {
            vk::ImageLayout::GENERAL
        } else {
            vk::ImageLayout::UNDEFINED
        };
        let to_general = image_barrier(
            image,
            old_layout,
            vk::ImageLayout::GENERAL,
            StageAccess::all_commands(),
            StageAccess::transfer_write(),
        );
        // SAFETY: cmd 处于录制态；image 由本结构持有
        unsafe { record_image_barriers(device, cmd, &[to_general]) };
        let region = vk::BufferImageCopy::default()
            .buffer_offset(0)
            .buffer_row_length(0)
            .buffer_image_height(0)
            .image_subresource(
                vk::ImageSubresourceLayers::default()
                    .aspect_mask(vk::ImageAspectFlags::COLOR)
                    .mip_level(0)
                    .base_array_layer(0)
                    .layer_count(1),
            )
            .image_offset(vk::Offset3D { x: 0, y: 0, z: 0 })
            .image_extent(vk::Extent3D {
                width,
                height,
                depth: 1,
            });
        // SAFETY: GENERAL 布局接受拷贝目标；staging 覆盖整帧字节数
        unsafe {
            device.cmd_copy_buffer_to_image(
                cmd,
                upload.staging.buffer(),
                image,
                vk::ImageLayout::GENERAL,
                &[region],
            )
        };
        // SAFETY: 一次性命令缓冲录制完成
        unsafe { device.end_command_buffer(cmd) }
            .map_err(|e| format!("槽位 {idx} 命令缓冲结束失败: {e:?}"))?;
        let submit = vk::SubmitInfo::default().command_buffers(std::slice::from_ref(&cmd));
        // SAFETY: submit 引用的 cmd 在调用期间存活；compute 族支持拷贝命令
        unsafe { device.queue_submit(self.device.compute_queue(), &[submit], fence) }
            .map_err(|e| format!("槽位 {idx} 填充提交失败: {e:?}"))?;
        // SAFETY: fence 为本条提交关联且尚未等待的栅栏，ACK_TIMEOUT_NS 为有界超时
        unsafe { device.wait_for_fences(&[fence], true, ACK_TIMEOUT_NS) }
            .map_err(|e| format!("槽位 {idx} 填充未完成: {e:?}"))?;
        self.uploaded[idx] = true;
        Ok(())
    }
}

impl Drop for VramSlotProducer {
    fn drop(&mut self) {
        if let Some(device) = self.device.live_device() {
            // SAFETY: 句柄均由 build_slot 创建且只销毁一次；编码器已导入的副本按
            // 外部显存的物理页引用计数独立存活，不受导出方析构影响
            unsafe {
                let _ = device.device_wait_idle();
                for semaphore in self.semaphores.drain(..).flatten() {
                    device.destroy_semaphore(semaphore, None);
                }
                for image in self.images.drain(..).flatten() {
                    device.destroy_image(image, None);
                }
                for memory in self.memories.drain(..).flatten() {
                    device.free_memory(memory, None);
                }
                device.destroy_fence(self.upload.fence, None);
                device.destroy_command_pool(self.upload.pool, None);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 建造中途失败不得留下半成品：已登记的 image/memory 由 Drop 各回收一次
    ///
    /// 注入点在绑定成功之后、信号量创建之前。回收若重复或漏掉，随后新建生产者会
    /// 因驱动错误（或 validation 报错）失败；设备保持可用即证明清理路径正确。
    #[test]
    #[ignore = "requires GPU"]
    fn test_build_slot_failure_reclaims_partial_resources() {
        let failed = VramSlotProducer::open(64, 64, true);
        assert!(failed.is_err(), "注入的失败必须上抛");
        VramSlotProducer::open(64, 64, false).expect("失败清理后设备必须仍可用");
    }
}
