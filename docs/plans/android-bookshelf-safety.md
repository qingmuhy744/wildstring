状态：已实施

# Android 书架元数据并发冲突保护与电子书上传可写目标预判（Batch 2）

## 目标

修复产品 IA 与业务流程只读审计中已核实的 **2 项 Android 端 P1 问题**（本批次暂跳过 macOS #7）：
1. **A1（P1）书目元数据乐观并发版本校验与 `409` 冲突保护**：防止 Android 手工保存或应用在线元数据候选时无提示覆盖 Web 或撒野助手刚保存的书目改动。
2. **A2（P1）电子书上传可写目标预判**：在调起系统文件选择器前依据书库存储模式、`storage_backend` 与 `ebook_upload_enabled` 精确判定可写目标，避免无本地副本书库权限的 `librarian`（或选中 Google Drive 书库时）选完文件提交固定吃 `403`。

## 不碰的边界

- **不修改 `AGENTS.md`、`DESIGN.md`、`.env*`、`runtime/local-test`**。
- **不修改 `backend/`、`frontend/web/`、`frontend/ios/`、`frontend/macos/`**（除按事实增补 Android 冲突行为说明至 `contracts/bookshelf.md` 若确有需要外，不改动后端接口契约）。
- **不执行 `git commit` 或 `git push`**，完整保留工作区已有未提交改动。

## 方案

### A1（P1）：Android 书目元数据乐观并发版本校验与 409 冲突保护

- **涉及文件**：
  - `frontend/android/app/src/main/java/com/wildstring/app/data/Books.kt`（或抽取独立纯 Kotlin 冲突/版本辅助文件，如 `BookMetadataConflict.kt`）
  - `frontend/android/app/src/main/java/com/wildstring/app/data/Repository.kt`
  - `frontend/android/app/src/main/java/com/wildstring/app/ui/BookshelfScreen.kt`
  - `frontend/android/app/src/main/res/values/strings.xml` 与 `frontend/android/app/src/main/res/values-zh/strings.xml`
  - `frontend/android/app/src/test/java/com/wildstring/app/`（扩展 `BookshelfCatalogTest.kt` 或新增单元测试类）
  - （仅限必要时）`contracts/bookshelf.md`

- **数据模型与纯逻辑辅助（保证 JVM 单测全覆盖）**：
  1. `BookSummary` 新增可空字段 `@SerializedName("metadata_version") val metadataVersion: Int? = null`（保持旧本地 Room / Gson 缓存向后兼容）。
  2. 抽取纯 Kotlin 元数据版本与冲突解决辅助函数：
     - 从 `GET /api/v1/books/{id}/metadata` 返回的 `JsonObject` 提取 `metadata_version: Int?` 及标准字段基线 `Map<String, String>`（与 Web `bookshelf.tsx` / `contracts/bookshelf.md` 字段一一对应）；
     - 手工保存构造 `PATCH /api/v1/books/{id}/metadata` payload 时，除差异字段外**始终写入 `metadata_version`**（取加载编辑表单时的基线版本号，若缺省则回退 `book.metadataVersion`）；
     - 在线候选应用（`BookshelfScreen.kt:1550` 附近）构造 `PATCH` payload 时，复制 `candidate.fields` 并**始终附带当前基线 `metadata_version`**（编辑状态已加载最新基线版本时优先取最新基线版本，否则取 `book.metadataVersion`）；
     - 冲突检测与分组：对比 `baseline`（开窗/载入快照）、`draft`（用户本地未保存输入）、`latestRemote`（收到 409 后重读的服务端最新元数据）：
       - 严格遵循 `contracts/bookshelf.md` 契约：独立字段分别判定，`series_name` 与 `series_index` 作为一组联合判定与联合提交；
       - 识别与远端变更**重叠冲突的字段/分组** vs. **无重叠冲突的本地草稿字段**；
       - 无重叠冲突时，允许保留未冲突草稿字段并以最新基线安全合并提交（最多自动合并重传 1 次，避免静默覆盖服务端刚修改的其他字段）；
       - 存在同字段/同组重叠冲突时，完整保留全部未冲突草稿字段，逐项提供「保留我的修改 / 采用服务端最新」选择，确认后附带 `latestVersion` 提交，或支持「放弃草稿并载入最新」。

- **Retrofit `errorBody` 不可重复消费坑点修复（`Repository.kt`）**：
  - 现有 `Repository.kt:723` 在 `friendlyError(error)` 内直接调用 `error.response()?.errorBody()?.string()`，OkHttp `ResponseBody` 流消费一次后再次读取会得到空字符串。
  - 必须提取统一的错误详情读取与判断机制（例如通过 `source().peek()` 只读预览，或将 `extractHttpErrorDetail(error: HttpException): String?` 抽成一次读取/安全缓存并在 `friendlyError` 与 409 错误码判断间共用），同时为 `friendlyError` 补齐 `book_metadata_version_conflict` 与 `book_upload_library_required` 的平静中英文提示（遵循 `DESIGN.md` §5.4 原因 + 下一步）。

- **UI 交互改造（`BookshelfScreen.kt`）**：
  - 将 `BookMetadataEditor` 内的基线版本与加载后的元数据和在线候选应用处打通或统一管理，确保：
    - 手工编辑保存收到 `409 book_metadata_version_conflict` 时：**绝不清空 `draft`**；立即重拉 `repository.api().bookMetadata(book.id)` 获取最新服务端快照与 `latestVersion`：
      - 若无重叠冲突：基于最新服务端基线合并未冲突草稿最多自动重试 1 次（再次 409 则退回手工冲突确认）；
      - 若存在重叠冲突：在编辑区内渲染克制的冲突解决面板（逐冲突字段/系列组展示本地草稿值与服务端最新值、单选切换「保留我的 / 用服务端」、提交按钮与「放弃草稿载入最新」）；
      - 重拉元数据本身失败时：保留草稿并提供平静错误提示与「重试」动作。
    - 应用在线元数据候选（`BookshelfScreen.kt:1550` 附近）收到 `409 book_metadata_version_conflict` 时：保留 `candidates` 列表不丢弃、保留用户尚在编辑中的手工 `draft`，重拉最新书目元数据与 `metadata_version` 并显示平静提示（提醒书目信息已更新，请核对后重新选择候选或保存）。
    - 手工保存或候选应用成功后：刷新书目详请与列表、将基线与版本号推进至最新返回值（保留 `draft` 清空规则）。

---

### A2（P1）：Android 电子书上传可写目标预判

- **涉及文件**：
  - `frontend/android/app/src/main/java/com/wildstring/app/data/Books.kt`
  - `frontend/android/app/src/main/java/com/wildstring/app/ui/BookshelfScreen.kt`
  - `frontend/android/app/src/main/res/values/strings.xml` 与 `frontend/android/app/src/main/res/values-zh/strings.xml`
  - `frontend/android/app/src/test/java/com/wildstring/app/`（扩展或新增 JVM 单测）

- **数据模型与纯函数解析器（与后端 `books/content.py:109-111, 722-768`、`books/router.py:137-143` 一致）**：
  1. `BookLibrary` 新增 `@SerializedName("ebook_upload_enabled") val ebookUploadEnabled: Boolean? = null`。
  2. 新增纯 Kotlin 目标判定逻辑：
     - `BookLibrary.isUploadWritable(): Boolean`：若 `storageBackend == "gdrive"`，必须 `ebookUploadEnabled == true`（注意：非所有者在 Drive 库上服务端固定返回 `false` 或拒绝上传）；否则（本地库）必须 `storageMode == "copy"`。
     - `BookLibrary.canAttachEbook(): Boolean`：`storageBackend != "gdrive" || ebookUploadEnabled == true`（与后端 `POST /books/{id}/ebook` 对齐：本地 `copy` / `hardlink` 库下均允许对已有书目附加仅托管电子书，Drive 库需 `ebookUploadEnabled == true`）。
     - `resolveEbookUploadTarget(libraries: List<BookLibrary>, selectedLibraryId: String?, isOwner: Boolean): EbookUploadTarget`（使用 `sealed interface` 覆盖 `Library(val library: BookLibrary)`、`OwnerAutoCreate`、`Unavailable`）：
       1. 若当前选中库存在且 `isUploadWritable()` 为 `true` -> `EbookUploadTarget.Library(selected)`；
       2. 否则回退查找首个本地副本书库 `libraries.firstOrNull { it.storageBackend != "gdrive" && it.storageMode == "copy" }` -> `EbookUploadTarget.Library(fallback)`（避免选中硬链接库或只读/无权 Drive 库但账号另有本地副本书库时直接撞 403）；
       3. 否则若 `isOwner == true` -> `EbookUploadTarget.OwnerAutoCreate`（请求时不附带 `library_id`，保留所有者由后端自动创建「默认书库」的能力）；
       4. 否则（例如仅获硬链接库或 Drive 库权限的 `librarian`）-> `EbookUploadTarget.Unavailable`。

- **UI 交互改造（`BookshelfScreen.kt`）**：
  - 记录 `librariesLoaded` 状态（在尚未完成书库列表首次加载前不要误显示不可用警告）。
  - 顶部新建上传按钮（`BookshelfScreen.kt:503-521`）：
    - 基于 `uploadTarget = resolveEbookUploadTarget(bookLibraries, libraryFilter, profileName == "owner")` 控制交互；
    - `librariesLoaded && uploadTarget is EbookUploadTarget.Unavailable` 时：禁用上传按钮，并在按钮附近（或工具栏下方）显示一条平静简明的说明（说明需由所有者创建或授权本地副本书库，才可上传新建电子书），不再弹出文件选择器；
    - `uploadTarget is EbookUploadTarget.Library` 时：记录 `uploadLibrary = uploadTarget.library` 并调起文件选择器；上传成功后若当前 `libraryFilter != null && libraryFilter != uploadTarget.library.id`，自动切换或清除 `libraryFilter` 使新上传的书立即可见；
    - `uploadTarget is EbookUploadTarget.OwnerAutoCreate` 时：`uploadLibrary = null`（不传 `library_id`），上传成功后清除不匹配的库筛选并刷新书库/书目列表。
  - 书目详情页的「附加电子书」（`BookshelfScreen.kt:1609-1615`）：
    - 判断当前书所属库的 `canAttachEbook = bookLibraries.find { it.id == book.libraryId }?.canAttachEbook() != false`；不可附加时隐藏或禁用并给出明确原因（保持与 Web 一致）。

---

## 验收（按 AGENTS.md §3 定级：L2 Android 逻辑与静态检查）

1. **JVM 单元测试（补齐并全绿）**：
   - `BookSummary.metadataVersion` 与 `BookLibrary.ebookUploadEnabled` Gson 反序列化（含缺少字段时的旧缓存兼容性）。
   - 手工编辑 PATCH payload 与在线候选应用 payload 均带 `metadata_version`。
   - 409 冲突检测、系列名 + 卷号成组规则、无重叠冲突保留未改草稿自动变基 1 次、同字段重叠冲突切换选项与放弃草稿重置。
   - `resolveEbookUploadTarget` 全场景矩阵测试（`owner` / `librarian` × 空库 / 仅硬链接库 / 仅不可写 Drive / 选中硬链接或 Drive 但另有本地副本库 / 选中可写 Drive / 选中本地副本书库）与 `canAttachEbook`。
   - `extractHttpErrorDetail` / `friendlyError` 对 `book_metadata_version_conflict`、`book_upload_library_required` 及不可重复消费流的单测。
2. **Android 构建与静态检查**：
   - 运行 `make android-test`（JVM 单测 + Kotlin/Compose 校验）全部通过；
   - 运行 `make android-ci`（含 lint / `androidTest` 编译等 CI 门禁）全部通过；
   - 运行 `make check` 与 `git diff --check` 全部通过。
3. **验证边界诚实报告**：
   - 明确说明当前 Linux 宿主环境无法运行 Android 模拟器回归、视觉截图及真机 R8 APK 冒烟，相关真实 UI 交互将在有设备/CI 环境补充验证。
4. **收尾状态**：
   - 全部验证通过后，将本文件第一行更新为 `状态：已实施`，如实汇报改动清单、实测命令、测试条数与未覆盖范围。

## 风险与回滚

- **风险**：Android `BookMetadataEditor` 与在线候选应用各自保存状态，如果两处版本状态未同步，容易在用户切换方式时仍带旧 `metadata_version`；另外 `OkHttp ResponseBody` 一次消费问题若漏修会导致 `friendlyError` 看不到 409 具体错误码。
- **缓解与回滚**：在 `BookDetailScreen` / 编辑态提升并共享当前书目的最新基线元数据与版本号，并在 JVM 单测专门构造带真实 `ResponseBody` 的 `HttpException(409)` 验证连续读取不会丢失错误码；全部改动留在工作区未提交状态，可随时按文件回退。
