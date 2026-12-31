状态：已确认

# Android 人物发言、检索和轻量触发

## 目标
复用现有播放、权限和检索，手机在下半屏完成跨集定位，平板并排查找。补齐笔记授权、搜索方式提示、库扫描和转写入口，按马达能力选择触感。

## 不碰的边界
不改上游协议、后端、桌面、版本或发布配置，不接生产服务。不增加触感选项、批量管理界面或播客首页导航。

## 方案
- 同一份人物和检索状态随窗口切换抽屉或右栏，跳播前重查单集与投放能力。只读成员只走公开检索。
- 笔记授权沿用账号设置。对具体库按权限显示扫描，单集复用转写任务。反馈走已有触感门控。
- 已用 `git grep` 核对 PodcastTranscriptTest、PodcastPlayerLayoutTest、BookTranscriptAlignmentUiTest、CatalogInputGestureTest、TactileFeedbackTest 和 TactileFeedbackGateTest。保留旧播放、已选说话人筛选及权限断言，扩展新行为与布局覆盖。

## 验收（L3）
检查 check-fast、check、ui-tokens、test-tools，运行 JVM、双尺寸浅深截图、Android PR 和完整 CI。隔离 Phone 与 Pad 上实际操作搜索、播放、键盘、旋转、扫描和权限收回。区分可自动验证的事件与实体马达效果。

## 风险与回滚
保留未授权用户的关键词搜索。禁止旧搜索结果跳到其他账号。按主题回退功能提交即可，不需要数据库迁移。
