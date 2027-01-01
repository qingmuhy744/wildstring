状态：已确认

# Wave 9E Web 反馈与控件统一

## 目标

执行已定稿的 L1A、L2B、S1A、S2A，统一确定和未知进度、按钮等待反馈、加载防闪、非播放滑块及数字输入框。

## 不碰的边界

仅修改 frontend/web 与本临时计划。保留播放器专用轨道、业务数据和权限、所有契约与其他端。截图使用合成数据，存放在 /tmp/wave9e-web-evidence/。

## 方案

- 在 ui 中定义轨道、进度与 SVG 环，收拢原生及手绘进度，保留布局和本地化名称。
- 加载占位立即提供状态和尺寸，仅延迟绘制 250ms。保留失败、空态和已有内容。
- 控件层统一普通滑块和数字输入，核查精细指针悬停条件。

## 验收（按 AGENTS.md §3 定级）

- L2。已检索 agent-platform、podcast-player 和 provider-diagnostics 的 progressbar 原生 max/value 断言，迁移为可访问名称及 ARIA 值。复查加载态、专用播放器和书籍场景。
- 扩展 ui-kit.audit 验证几何、防闪、减弱动效与键盘操作。运行 make check-fast、check、ui-tokens、test-ui、audit-ui 和 test-affected-desktop，复核浅深色截图。

## 风险与回滚

核实进度上限未知时不报告虚假百分比，避免专用轨道被覆盖。按提交回退对应的 Web 变更。最后一笔提交删除本计划。
