状态：已确认

# Wave 14.3 Android 朗读与喜欢

## 目标
按已确认 B1、U1、V1、G1 方案支持独立朗读播放会话和十二款音色，统一列表喜欢状态。

## 不碰的边界
仅修改 Android，保留已有数据和八款声纹。无外部发布，不提交截图和构建产物。

## 方案
应用级持有朗读会话，服务暴露段落控制，互斥播放并独立保存阅读坐标。复用阅读设置卡片和浮条令牌，旧服务端拒绝新音色时保留本机偏好。歌曲与推荐按实际版本同步喜欢。

## 验收（按 AGENTS.md §3 定级）
L2，另跑 Android Release。检查 ReaderNarrationTest 的暂停、预取和生命周期，OnDeviceReaderTest 的八款哈希集合、ReaderComputeTest 的解析、BookVoiceSettingsTest 的同步、BookReaderSelectionTest 的旧弹窗入口，CatalogWindowTest 的版本选择和 AlbumEditionsTest、CatalogBrowseLayoutTest、ContinuousCatalogTest、PadLayoutTest 的行操作及几何。核对 Roborazzi、Phone 和 Pad 双主题、媒体会话和预览包。

## 风险与回滚
排查焦点抢占、服务停止、重连及多版本爱心回滚。按本地提交回退，交付前删除计划。
