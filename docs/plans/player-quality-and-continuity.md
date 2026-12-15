状态：已确认

# 播放器体验与接续

## 目标与方案

1. alpha.27 按 [Web 审查](web-ui-emil-review.md) 处理全部 P1、P2，统一播客时长和时间码、完善待播规则批量操作，修复 Android 收起控件重叠。
2. alpha.28 按 [Compose 审查](android-compose-performance-audit.md) 消除可证明的重复计算和组合期 IO，记录计数与设备测量边界。
3. alpha.29 按 [长音频接续](long-form-handoff.md) 复用账号设置和进度，在 Web 与 Android 实现暂停接续。
4. [播客内容识别](podcast-people-and-transcription.md) 两端提供可达入口与简介时间轴。支持本机临时打开 MOSS 导出的 segments.json，按起止秒、说话人和正文排版，点句定位与跟读，不接入识别服务。

## 不碰的边界

不改小爱、识别算法或投放协议，不上传音频或逐字稿。保留 .27 与 .28 本地 milestone 节点，.29 统一发布。保留独立进度冲突规则。

## 验收

L3。git grep 已定位 playback-sync、podcast-progress、bookshelf、collections、management、command-search、Android MobileContracts、MobileCompletion 等关联用例，按各子方案补充断言。使用隔离合成数据，执行检查、受影响测试、CI、设备与浏览器验收并分别记录缺口。

## 风险与回滚

按批次回退界面和计算改动。接续保留音乐旧接口，新增事件可停用，不回退或覆盖各媒体断点。
