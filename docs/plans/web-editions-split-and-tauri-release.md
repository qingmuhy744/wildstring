状态：已确认

# Web 专辑版本、分轨与桌面发布

## 目标

按 Wave 9D-Web 定稿接入专辑折叠、版本与子曲号、静音分析分轨、阅读器分页三区点击及 Tauri Release。

## 不碰的边界

基于 4caa8a44 的新分支。仅改 Web、Tauri 版本和锁、指定打包脚本与用例、两份工作流、发布说明和本计划。保留原分支，不改后端、Android 或契约，不推送。

## 方案

专辑列表和队列共享折叠查询，基于完整 Track 切换。按音乐库管理权限复用菜单和 ModalShell，试听独占私有音频。资料编辑复用并发恢复及标签预览。阅读器翻页避开选区与交互控件。发版复用指定提交构建，校验版本并在校验和生成前收齐四种桌面安装包。

## 验收（按 AGENTS.md §3 定级）

L3 发布流水线与 Web L2。核对 catalog-sort-real、collections、multipage-real、browse-real 的分页与播放顺序，manual-edit-conflict、management 的资料和写回，bookshelf 的选区与翻页、test_release_packaging 的版本与产物清单。补充分轨权限、试听隔离、版本切换及几何断言。执行用户指定检查、桌面回归、actionlint 与 Rust 测试，留存宽窄浅深截图。

## 风险与回滚

防止原长母带重复播放、误删子轨、覆盖无关字段或误打包非目标提交。按功能提交回退，保留已有数据。
