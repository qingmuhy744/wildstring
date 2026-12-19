# 调研材料

[2026-10-15-original-discussion.txt](2026-10-15-original-discussion.txt) 原样保存用户提供的历史讨论，包含音乐信息、歌词、跨平台客户端和项目命名建议。

其中涉及的项目状态、版本、许可、接口与平台能力尚未在本仓库重新核验；这些内容用于保留背景，不作为当前技术决策的依据。此前讨论的 Flutter 路线不是当前选型；当前使用 Python 后端与 Web、Android、macOS、iOS 客户端，见 [产品范围](../product/scope.md)。

后续调研记录应附来源、核验日期和实际测试结果。

- [转写 Worker 首轮单卡基准](worker-benchmark-round1.md)（2026-12-17）记录 RTX 5060 Laptop 的 18 批队列实测、单曲插队、断点恢复、模型驻留和逐字时间对照。
- [Cast Bridge 真机协议与格式互通调研](cast-bridge-device-interop.md)（2026-12-11）：记录 OpenWrt ARM64 环境下 **小爱音箱-7972**（DLNA）、**漫步者 EDIFIER S260**（AirPlay 2）与局域网其它设备的实测格式兼容矩阵、UPnP/PTP 协议怪癖与 Phase 2 工程约束。
