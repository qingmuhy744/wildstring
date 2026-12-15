状态：已实施

# 播放器体验与接续

## 目标与方案

1. alpha.27 按 [Web 审查](web-ui-emil-review.md) 处理全部 P1、P2，统一播客时长和时间码、完善待播规则批量操作，修复 Android 收起控件重叠，并完成[桌面音量和推荐反馈](web-desktop-volume.md)。
2. alpha.28 按 [Compose 审查](android-compose-performance-audit.md) 消除可证明的重复计算和组合期 IO，记录计数与设备测量边界。
3. alpha.29 按 [长音频接续](long-form-handoff.md) 复用账号设置和进度，在 Web 与 Android 实现暂停接续。
4. [播客内容识别](podcast-people-and-transcription.md) 两端提供可达入口与简介时间轴。支持本机临时打开 MOSS 导出的 segments.json，按起止秒、说话人和正文排版，点句定位与跟读，不接入识别服务。
5. Android 播客在平板按播放和阅读分栏，收藏靠近单集标题。保持手机阅读时的收藏入口，复查长标题、控件对齐、切页动效和字号变化。关联断言来自 PodcastPresentationTest、PodcastTabTransitionTest 与 PodcastPlayerLayoutTest。

6. 统一 Android 音乐、播客与听书的顶栏和迷你条，听书跳转与播客同序，保留横屏卡带专用键、各媒体的收藏与章节能力。git grep 反查 NativePlaybackTest、CastUiTest、PadLayoutTest、BookPlayerActionsTest 和收起、定时、听书停止断言。

## 不碰的边界

不改小爱、识别算法或投放协议，不上传音频或逐字稿。保留 .27 与 .28 本地 milestone 节点，.29 统一发布。保留独立进度冲突规则。

## 验收

L3。git grep 已定位 playback-sync、podcast-progress、bookshelf、collections、management、command-search、Android MobileContracts、MobileCompletion 等关联用例，按各子方案补充断言。使用隔离合成数据，执行检查、受影响测试、CI、设备与浏览器验收并分别记录缺口。

实测用同一合成账号和隔离服务。Chromium 在单集与章节的第 3 秒暂停，Android Phone 载入后继续播放并定位到第 6 秒暂停，Chromium 接回。两次载入均保持暂停，版本未因载入递增，听书保留 1.5 倍速。功能验证与性能计数见各子方案。未用真机测量帧耗时与功耗。

## 风险与回滚

按批次回退界面和计算改动。接续保留音乐旧接口，新增事件可停用，不回退或覆盖各媒体断点。
