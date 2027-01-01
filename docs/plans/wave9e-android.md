状态：已确认

# Wave 9E Android 质感统一

## 目标

执行已确认的 L1A、L2B、R1A、S1A、S2A。统一进度、滑块、筛选、菜单、数字与阅读工具。

## 不碰的边界

仅修改 frontend/android，本临时计划在最后一笔提交删除。不推送、不发 PR，保持业务与权限判断。

## 方案

集中设计值与共享控件后迁移调用。阅读器保留锚点和工具栏动效，快切显式展示两种状态，移除重复入口。

## 验收（按 AGENTS.md §3 定级）

L2。先核对 BookReaderSelectionTest、BookshelfRealBackendTest、PadLayoutTest 的目录文字、工具内搜索、分页切换及深色阅读选中断言，AppUpdateTest 的 KB 数值断言与截图基线。执行 check-fast、ui-tokens、test-affected-desktop、android-screenshots、android-pr-ci、android-ci，审查差异后按需更新基准。在两台模拟器验证交互，导出截图到 Android 构建报告。

## 风险与回滚

检查重复加载、点击范围、菜单溢出与原生滑块语义。按提交回退本批 Android 变更。
