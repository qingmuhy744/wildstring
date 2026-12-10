状态：已确认

# 版本号自动化、全端构建可追溯与发版命名整理

Batch 1 已实施，停在 Audit Gate 1。Batch 2 待确认后开始。

## 目标

借鉴 `PiliPlus` 的自动提交计数构建号与「关于」可追溯元数据展示，同时完整保留 WildString 现有 SemVer 发布协议、已安装 Android 更新链兼容及 Release R8 映射存档，并顺带统一 macOS DMG 版本化命名：
1. **统一单源构建身份（`scripts/build_identity.py`）**：基于 `git rev-list --count HEAD` 生成严格递增构建号，统一透传完整 **Commit Hash** 与 **UTC Commit Time**（确定性可复现，不破坏构建与离线缓存），由 `release.yml` 的全量检出 `source` 任务一次性算出并注入 Android / macOS / Web / Docker。
2. **Release 产物命名与双代升级兼容**：永久保留 `wildstring-<version>-release.apk`（兼容 `v0.9.0-alpha.5` 更新器协议）与 `wildstring-<version>-mapping.txt`（长期随 Release 留档供崩溃反混淆）；将 macOS DMG 统一为 `wildstring-macos-<version>.dmg`，并让 Homebrew Cask 生成器同时兼容新旧两种 DMG 名称。
3. **全端「关于与诊断」可追溯展示与已知版本比对缺陷修复**：各端「关于」统一展示 `version+N`（本地脏工作区标 `dirty`）、独立 **Commit Time（UTC）** 与可复制完整 **Commit Hash**；同步修复后端旧版本回退硬编码、macOS 预发布升级稳定版判断失效以及 iOS 缺少「关于」版本展示入口的问题。

## 不碰的边界

- 不修改 `AGENTS.md` 与 `DESIGN.md`（若需更新发版说明仅改 `docs/releasing.md` 与对应契约/脚本）。
- 保留标准 `vX.Y.Z[-(dev|alpha|beta|rc).N]` Git Tag 与 SemVer 发布协议；Android `versionName` 保持纯发布版本（绝不拼 `+N` 或 `-sha`），确保已发布 `v0.9.0-alpha.5` 的 `UpdatePolicy.verifyPackage` 与 `selectRelease` 无缝升级。
- 继续发布单通用签名 APK（不拆多 ABI），R8 `mapping.txt` 继续永久随 Release 发布（不移入短期 Actions Artifact）。
- GHCR Docker 镜像 tag 保持现有合法 OCI 标签格式（不含 `+`），完整 Commit SHA 放 OCI label 与 Release 正文。
- 插件 ZIP 维持各自插件 ID 与独立插件版本号，不与主应用混用。

## 方案

分两批单写串行实施（Batch 1 基础设施、发版流水线、后端与 Web → Batch 2 Android / macOS / iOS 原生端与文档）：

### Batch 1：统一构建身份、发版流水线、Docker、后端与 Web 关于页

1. **单一构建身份入口（`scripts/build_identity.py`）**：
   - 统一解析 `{version, build_number, commit_sha, commit_time, dirty}`：优先显式 `WILDSTRING_BUILD_NUMBER` / `WILDSTRING_COMMIT_SHA` / `WILDSTRING_COMMIT_TIME` / `WILDSTRING_DIRTY` 注入 → 随包内置 `build-info.json` → 完整 Git 仓库（`git rev-list --count HEAD`、`git rev-parse HEAD`、`git show -s --format=%cI HEAD` 转为 UTC `...Z`、`git status --porcelain`）→ 本地无 `.git` 开发环境优雅降级为未知，CI/正式发版模式下缺少完整历史或注入值时显式失败。
   - 在 `scripts/release_verify_scope.py` 中登记 `scripts/build_identity.py` 与相关版本配置规则，确保发版验证范围精准识别。
2. **Release 校验、macOS DMG 命名与 CI 传播**（`scripts/package_release.py`、`scripts/package_android.py`、`scripts/package_macos_dmg.sh`、`scripts/generate_homebrew_cask.py`、`.github/workflows/release.yml`、`.github/workflows/release-channels.yml`、`.github/workflows/macos.yml`、`deploy/Dockerfile`）：
   - `.github/workflows/release.yml`：仅全量检出（`fetch-depth: 0`）的 `source` 任务计算并校验 `build_number`、`commit_sha`、`commit_time`，通过 `source.outputs` 注入 `android`、`macos`、`publish` 与容器构建参数（`deploy/Dockerfile` 在依赖安装层之后接收构建参数，避免失效上游缓存），其余任务保留浅克隆；Web 与 Android Artifact 分别在独立子目录暂存并在合入总 `SHA256SUMS` 前生成全部最终资产与摘要；Release 正文增记完整 Commit SHA、Commit Time、构建号、APK SHA-256、mapping SHA-256 与镜像 digest。
   - `scripts/package_release.py`：支持“两代基线”构建号单调递进校验——遇到旧格式历史标签时从其配置文件读字面量基线，遇到接入 `build_identity` 之后的历史标签时从 `git rev-list --count refs/tags/<previous_tag>` 计算历史基线，严格要求当前提交构建号大于上一版；允许通过环境变量传入 `WILDSTRING_BUILD_NUMBER` 并于上传前核对签名 APK `AndroidManifest.xml` 与 macOS DMG `.app/Contents/Info.plist` 中的实际版本号与构建号。
   - `scripts/package_android.py`：保留 `wildstring-<version>-release.apk` 与 `wildstring-<version>-mapping.txt` 命名，当环境提供 `WILDSTRING_BUILD_NUMBER` 时严格校验 `output-metadata.json` 中的 `versionCode`。
   - `scripts/package_macos_dmg.sh`、`scripts/generate_homebrew_cask.py`、`.github/workflows/release-channels.yml`：将新发版 DMG 统一为 `wildstring-macos-<version>.dmg`（`package_macos_dmg.sh` 按环境版本号输出，CI 传递标准版本），`generate_homebrew_cask.py` 与稳定渠道同步逻辑优先解析 `wildstring-macos-<version>.dmg` 并在回溯旧稳定版时平滑回退 `WildString-macOS.dmg`，生成的 `url` 精准对应实测文件名。
3. **后端构建身份暴露**（`backend/src/wildstring/__init__.py`、`auth.py`、`management.py`、`diagnostics.py`、`backend/pyproject.toml`、`deploy/Dockerfile`）：
   - 将 `__init__.py` 异常回退从陈旧硬编码 `"0.8.1"` 改为从 `pyproject.toml` / 包元数据 / 常量读取，新增 `get_build_info()`（读包内构建信息 JSON → 环境变量 → Git，缺失时返回安全空字段）。
   - `/api/v1/auth/status`、系统诊断及管理状态继续原样返回 `version: str` 以兼容旧端，新增可选 `build` 对象（`{build_number, commit_sha, commit_time, dirty}`）。
4. **Web 构建注入与「关于」页可追溯升级**（`frontend/web/vite.config.ts`、`frontend/web/src/personal-settings.tsx`、`frontend/web/src/locales/{zh-CN,en}.json`、对应样式）：
   - `vite.config.ts` 在构建期确定性注入 `__WILDSTRING_BUILD__`（从环境变量或 Git Commit Time 读取，绝不调用当前墙钟时间，避免触发 Vite 资源哈希与 Service Worker 缓存抖动）。
   - `AboutSettings` 分别、清晰展示 **Web 客户端** 与 **服务端** 各自的版本（`version+N`，若为本地脏构建带 `dirty`）、**Commit Time（提交时间，UTC）** 与 **可复制完整 Commit Hash**（使用 `tabular-nums`、保留服务端请求失败边界态，遵守 `AGENTS.md` §2 与 `DESIGN.md`）。

### Batch 2：Android / macOS / iOS 原生端与发布文档

1. **Android 端**（`frontend/android/app/build.gradle.kts`、`ui/SettingsScreen.kt`、`diagnostics/CrashHandler.kt`、`res/values*/strings.xml`、`backend/scripts` / JVM 单测）：
   - Gradle Provider 按 `WILDSTRING_BUILD_NUMBER` 环境变量 → Git 全量提交数 → 本地兜底 `70` 解析 `versionCode`，保持 `versionName` 为纯发布语义化版本，向 `BuildConfig` 注入 `GIT_SHA`、`COMMIT_TIME`、`BUILD_DIRTY`（遵循配置缓存与可重现约定）。
   - 「关于」页展示 `versionName+versionCode`、**Commit Time（UTC）** 与可复制完整 **Commit Hash**（不改变 `UpdateSettings` 与 `UpdatePolicy.kt` 对外比对与下载协议）；`CrashHandler` 一并记录上述构建身份。
2. **macOS 与 iOS 端**（`frontend/macos/project.yml`、`MacUpdater.swift`、`MacLibrary.swift`、`frontend/ios/project.yml`、`SettingsHubView.swift`、对应本地化与 Swift 测试）：
   - 在 XcodeGen 构建设置/构建生成环节注入 `CURRENT_PROJECT_VERSION`、`WILDSTRING_RELEASE_VERSION`、`WILDSTRING_GIT_SHA`、`WILDSTRING_COMMIT_TIME`；
   - 修复 `MacUpdater.swift` 的 `parseVersion` / 本机与远端比较，使其完整识别 `0.9.0-alpha.N` 与稳定版 `0.9.0` 的先后（`0.9.0-alpha.5` < `0.9.0`），移除陈旧 `"0.8.7"` 回退；
   - macOS 软件更新/关于卡与 iOS 设置中明确提供客户端「关于」信息展示（`version+build`、**Commit Time**、可复制完整 **Commit Hash**）。
3. **发版文档对齐**（`docs/releasing.md`、`contracts/`、`frontend/android/README.md` 如有引用）：同步记录 Commit Time 语义、自动构建号、macOS DMG 版本化命名及新旧校验规则。

## 验收（按 AGENTS.md §3 定级）

属于跨后端、Web、原生多端与发版脚本的 **L3** 级改造，分批逐关验收：

- **动工前反查**：用 `git grep` 反查依赖 `versionCode =` 字面量、`WildString-macOS.dmg`、`/auth/status` 响应结构、`0.8.1`/`0.8.7` 与 About 页文案的后端、脚本、Swift、Kotlin 及 Playwright 测试（不含 `.env*`），逐一同步更新。
- **Batch 1 验证（Audit Gate 1）**：
  - Python 单元测试全通过：`build_identity.py`（环境变量/Git/dirty/缺失兜底）、`package_release.py`（两代历史标签对比与递增失败场景）、`package_android.py`（`versionCode` 校验与 mapping 检查）、`generate_homebrew_cask.py`（新版 `wildstring-macos-<ver>.dmg` + 旧版 `WildString-macOS.dmg` 回退）、`release_verify_scope.py` 与后端 `/auth/status` 等用例；
  - `make build-web`、`make check`、`git diff --check` 全通过；
  - 新增 Web 关于页 Playwright E2E（验证 Web 与 Server 各自 `version+N`、Commit Time、点击复制完整 Commit Hash、服务端拉取失败提示、浅深主题 `1360×900` & `1024×768` 无横向溢出），产出 [`artifacts/version-about-visual/`](file:///home/yangzhao/develop/wildstring/artifacts/version-about-visual) 截图并由视觉子代理逐张核审。
- **Batch 2 验证（Audit Gate 2）**：
  - `make android-test`、Release Lint / R8 构建与 `CrashHandlerTest` / `UpdatePolicyTest`、macOS/iOS 对应构建或 Swift 测试、以及 `make check` 与相关 E2E；
  - 合入前走完整 GitHub Actions CI + CodeQL 零告警门禁。

## 风险与回滚

- **主要风险与防呆**：
  1. `package_release.py` 跨时代校验容易在下次正式发版时因“旧版配置没写字面量”报错：通过在脚本里同时支持字面量基线与标签提交计数，并用历史真实标签场景写单测覆盖解决。
  2. 将 `BUILD_TIME` 或无防护的 Git 信息写进 Docker / Vite / Gradle 输入容易打碎构建缓存：本方案明确采用确定性 **Commit Time**、仅在 `release.yml` 全量 `source` 节点解析一次，且在 `deploy/Dockerfile` 依赖缓存层之后传入构建参数。
  3. 修改产品版本与产物命名规则前，用 `git grep` 排查现有后端、脚本、Playwright、JVM/Android（含 `UpdatePolicyTest`、`AppUpdateTest`、`CrashHandlerTest`）与 macOS `MacUpdaterTests` 对旧格式与旧资产名的所有断言。
- **回滚策略**：
  - Batch 1 与 Batch 2 独立提交；若容器或客户端关于页展示需调整，均不破坏既有 `/auth/status.version` 与 Android `UpdatePolicy` 在线升级契约，可安全按提交粒回退。
