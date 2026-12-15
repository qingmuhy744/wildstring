状态：草案

# Android 与 Web 的错误反馈

## 目标

用户主动进行的操作最终失败时，明确告诉用户哪一步没有完成、哪些内容仍在、下一步能做什么。优先在操作发生的地方解决。只有继续操作需要用户做决定时才打断用户。

## 范围与排查依据

以 [DESIGN.md §5.4](../../DESIGN.md#54-boundary-state-patterns) 为准。静态扫描 Android 主应用目录的 137 个 Kotlin 文件和 Web src 的 156 个 TS/TSX 文件，复核下表中的具体路径。Android 找到 58 处 `AlertDialog` 调用、8 处 `showSnackbar`、4 处系统 Toast 和 4 处共享 `ErrorMessage` 调用。Web 有 136 处显式 `role="alert"`，分布在 68 个文件。计数包含正常确认、说明、授权等场景，只说明现有反馈方式分散，不能作为缺陷数量。

| 优先级 | 复核位置 | 观察与建议 |
| --- | --- | --- |
| P0 | Android [音乐](../../frontend/android/app/src/main/java/com/wildstring/app/ui/WildStringApp.kt)、[播客](../../frontend/android/app/src/main/java/com/wildstring/app/ui/PodcastPlayerScreen.kt)、[有声书](../../frontend/android/app/src/main/java/com/wildstring/app/ui/BookAudioPlayerScreen.kt) | 音乐用通用错误行，播客有带重试的色块，直连有声书定位失败或音乐、播客、有声书起播后持续停滞时弹出短提示，可直接重试。三者都应提供易找到的恢复动作。保留播放主键，失败时说明再按播放会发生什么。 |
| P0 | Android [投放面板](../../frontend/android/app/src/main/java/com/wildstring/app/ui/CastOutputSheet.kt)、Web [播放器](../../frontend/web/src/player.tsx)和[投放面板](../../frontend/web/src/cast-output.tsx) | 已有切回本机入口。音箱仍在线且断点可信时，优先重试断点，切回本机为备选。只有错误所属的活动输出可以响应。面板与播放器共用一次错误状态，打开面板时不要重复播报。 |
| P0 | Android [直连命令](../../frontend/android/app/src/main/java/com/wildstring/app/cast/CastCoordinator.kt) | 已处理有声书定位失败。其他直连异常仍可能展示原始异常消息。区分设备已离线、音箱拒绝定位、读取超时及连接异常。把协议码放入诊断，普通提示不显示 URL、设备标识或凭据。 |
| P1 | Android [歌单操作](../../frontend/android/app/src/main/java/com/wildstring/app/ui/WildStringApp.kt) | 创建并添加时先关闭输入，失败后通用对话框只有关闭动作。保留名称和已选曲目。明确未提交时可重试，提交结果不明时先刷新确认，防止重复创建。 |
| P1 | Android [同步和冲突](../../frontend/android/app/src/main/java/com/wildstring/app/ui/SnackbarMessage.kt)、[队列](../../frontend/android/app/src/main/java/com/wildstring/app/ui/QueuePanel.kt) | 移除后短提示加撤销合理。同步失败有临时重试入口，未同步状态还应能在对应页面找到。确需选本地或云端时再显示决策对话框。 |
| P1 | Web [播客目录设置](../../frontend/web/src/podcast-catalog-settings.tsx) | 成功和失败共用 status。加载失败缺少原地重试，保存失败自动重读可能替换刚刚修改的选项。分离成功与失败，保留未保存值，冲突时再提示比较。 |
| P1 | Android [书架](../../frontend/android/app/src/main/java/com/wildstring/app/ui/BookshelfScreen.kt)、Web [阅读器](../../frontend/web/src/book-reader.tsx) | 章节列表和阅读进度已有局部重试，适合复用。搜索失败保留查询和输入焦点，权限不足给出可行的授权或切换账号路径，避免无效重试。 |
| P2 | Android [播客下载](../../frontend/android/app/src/main/java/com/wildstring/app/ui/PodcastDownloadSettings.kt)、Web [播客下载](../../frontend/web/src/podcast-downloads.tsx) | 已有失败任务列表与本地化处理。后台批次汇总失败数，保留逐项原因和重试，未知错误给用户可读的兜底说明，避免按文件逐次弹窗。 |
| P2 | Android [助手](../../frontend/android/app/src/main/java/com/wildstring/app/ui/AgentWorkspace.kt)、Web [工作台](../../frontend/web/src/agent-workbench.tsx) | 错误应跟随失败的消息或任务。保留输入，区分重新生成与重新执行写入，模型故障不影响基础播放。 |

## 方案

| 发生了什么 | 反馈与操作 |
| --- | --- |
| 音箱未能恢复有声书，当前仍在播放器 | 在播放器顶部弹出「音箱续播失败，进度已保留」，提供「重试」。提示自动收起，不挤动控制区。也可从投放面板切回手机。成功后清除。 |
| 同一失败发生在迷你播放器或其他页面 | 在当前可见位置提示一次，允许「查看」。播放器保留待解决状态。已经在前台看见错误的用户不重复收到短提示。 |
| 自动恢复成功、用户取消、旧请求被新请求替代 | 无需弹错。持续重连时显示进行中，最终失败再提示。 |
| 输入无效、内容加载失败或权限不足 | 错误贴近输入项或受影响区域。保留已有内容。权限不足给授权路径，不提供无效重试。 |
| 短时反馈、可撤销操作 | 使用短提示条。仅当撤销确实可用时提供「撤销」。不要覆盖播放、提交或键盘操作区。 |
| 必须决定保留哪一份数据、重新登录后才能继续或可能丢失未保存修改 | 用有明确动作的对话框或专门页面，写清每个选择的后果。避免只有「知道了」的中断。 |

### 不碰的边界

- 沿用各业务现有错误状态和重试操作。只共享展示、可访问性及动作排列，不在全局拦截器里对所有 HTTP 失败弹窗。
- 不自动切换输出、提高音量或重放写入请求。相同操作的同一失败只通知一次。切换内容、账号、输出或恢复成功时清理旧提示。
- 诊断信息按需展开。Android 对新错误进行一次礼貌播报，Web 对错误用 alert、非紧急进展用 status。保留焦点，弹窗关闭后焦点回到触发控件。

## 验收

按 L2 分批，跨端交付按 L3。第一批先覆盖音乐、播客、有声书和投放面板。后续按上表安排写入操作和后台任务。逐项注入超时、离线、无权限、重试成功、重复失败、切换输出、离开页面和恢复后迟到回包。核对一次播报、可操作的重试、输入和断点保留、无误重复写入。手机覆盖浅深色和大字号，确认错误出现时完整露出播放键。Web 检查桌面与窄窗口、键盘操作和焦点归还。

静态覆盖到源码中的调用和分支。已在 Android 模拟器上对直连有声书注入暂停后归零、两次定位拒绝和重试成功，检查错误提示、断点及按钮可见。直连播客已模拟单次自动恢复、持续停滞和保留原书签重试。此次没有逐项触发其余模块的全部异常。上表为统一反馈的改进建议。

## 风险与回滚

按业务页面替换，保留原操作回调和业务状态。任一页面回退时，其余页面的播放、同步和权限逻辑应不受影响。
