//! Vistrel 原生多媒体与 WebRTC 引擎核心
//!
//! 提供基于硬件加速与 WebRTC 的超低延迟 Minecraft 像素串流服务：
//! - `encode`: 视频与音频编码管线（NVENC / Vulkan Video / OpenH264 / Opus）
//! - `streaming`: WebRTC 会话管理、拥塞控制、输入事件流与信令服务器
//! - `jni`: 游戏侧互操作层（导出符号、回调分发与全局引擎生命周期管理）

pub mod encode;
pub mod jni;
pub mod streaming;
