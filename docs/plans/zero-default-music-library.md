状态：已实施

# 音乐库零默认库冷启动（方案 A）

## 目标

让 WildString 音乐库生命周期与[自托管书架](../../contracts/bookshelf.md)彻底对齐：

1. 全新空实例以 **0 音乐库**冷启动，不再无条件预建锁死 `copy` 模式的“默认音乐库”。
2. 所有音乐库地位平等：用户在界面、API 或 [local_env.py](../../scripts/local_env.py) 新建首个音乐库时可直接选择 `copy` 或 `hardlink`（或云端存储），并可按需停用或删除任何音乐库。
3. 在 **0 音乐库**状态下，播客、书库、AI 对话、社区数据源插件、网络代理、元数据源配置、诊断与账号个人歌单/播放状态全链路正常可用，不触发隐式建库或误拦 `403`。
4. 既有实例从旧版升级时无损保留原有音乐库、曲目、授权、歌单与播放状态。

## 不碰的边界

- 不删除或迁移既有用户升级数据库里的已有音乐库、曲目、封面、歌单与收听进度。
- 不重写单库内部的音频扫描、入库、硬链接迁移、`managed_root` 重绑定或便携侧车写回逻辑。
- Schema 与 API 已完全移除 `is_default` 列及响应字段（0.x 版本要求客户端与服务端同步升级），所有音乐库地位完全平等，按创建顺序（`rowid`）排列。
- 原生客户端（Android / iOS / macOS）沿用[多库与个人关注契约](../../contracts/multiple-libraries.md)“授权和目录配置放在网页管理”的边界，本方案仅核对并确保 `GET /api/v1/libraries` 返回空列表 `[]` 时零崩溃、播放权限判断和空态显示正常，不在原生端新增建库向导。

## 已确认的产品决策

1. **全新空实例与 `WILDSTRING_MUSIC_DIR` / Docker 行为**
   - 全新空实例一律以 **0 音乐库**冷启动，即便 `WILDSTRING_MUSIC_DIR`（如 Docker `/music` 或 `./music`）目录存在也不自动建库；该路径仅继续作为管理端目录选择器中的快捷项，由用户在网页、「新建音乐库」接口或 [local_env.py](../../scripts/local_env.py) 中按需创建并选择 `copy` 或 `hardlink`。
2. **已有旧库与完整生命周期 CRUD（对标书库）**
   - 移除 `PUT /api/v1/libraries/{id}` 对 `is_default` 停用的 `409 default_library_required` 限制，允许停用任意音乐库（不删磁盘托管文件）。
   - 允许**空音乐库**（0 曲目、0 导入/intake 记录、无进行中迁移任务）通过 `PUT` 原地切换 `storage_mode`。
   - 新增 `DELETE /api/v1/libraries/{id}`（仅所有者且要求客户端标头，对标 `DELETE /api/v1/book-libraries/{library_id}`）：校验无进行中的扫描/导入/歌词批量/迁移任务及托管根目录路径安全后，按严格外键顺序清理所有库关联子表记录、将 `playlists.library_id` 置空（保留个人歌单，删除所属曲目后由既有机制度移除失效曲目引用）、删除 `libraries` 行并刷新访问版本，最后删除 `managed_root` 托管目录（**绝不触碰任何只读导入源 `source_roots`**）。
3. **`local_env` 配置中的 `default = true`**
   - 从 [.env.test.example.toml](../../.env.test.example.toml) 与 [scripts/local_env.py](../../scripts/local_env.py) 中完全移除 `default = true` 与 `"default"` 别名支持；遇到残留 `default` 配置直接报错并提示按 `name` 匹配。

## 方案

### 阶段 1：Schema 68 迁移与用户级表解耦

- 在 [database.py](../../backend/src/wildstring/database.py) 将 `SCHEMA_VERSION` 从 `67` 升至 `68`，新增迁移模块 `backend/src/wildstring/library/zero_default_schema.py` 在单事务内迁移并移除 `libraries.is_default` 列：
  - **重建 `playlists` 表**：将 `library_id` 改为 `TEXT NULL`（移除 `NOT NULL REFERENCES libraries(id)` 外键约束），去重合并同一用户下的多条 `kind='favorites'` 记录并保留关联曲目，完整复制已有歌单与 `playlist_tracks` 关联数据，建立 `one_favorites_playlist(user_id) WHERE kind='favorites'` 与 `playlists_owner(user_id)`。个人“♥ 我喜欢”和跨库歌单在 0 音乐库时也能正常初始化与存取。
  - **重建 `playback_states` 表**：保留原有列（含 `playback_state`、`paused_at` 等字段），将主键从 `(user_id, library_id)` 收敛为 `user_id PRIMARY KEY`（迁移时按用户取 `updated_at` 最新的一行保留），移除对 `libraries(id)` 的外键约束。
  - **`agent_tasks` / `agent_schedules`**：沿用[catalog_schema.py](../../backend/src/wildstring/library/catalog_schema.py) 已有的可空 `library_id` 定义（当 `active_library()` 为 `None` 时保持为 `NULL`）。
  - **分库推荐表**：`recommendation_preferences`、`recommendation_daily`、`recommendation_external`、`recommendation_external_feedback` 仍保留按 `library_id` 分库隔离的结构，但取消 0 音乐库时隐式插匿名库行为（见阶段 2）。

### 阶段 2：后端初始化、仓储与中间件解耦

- **取消强制建默认库并补齐 CRUD**（[catalog.py](../../backend/src/wildstring/library/catalog.py)）：
  - `LibraryCatalog.initialize()` 不再在空库无条件执行 `INSERT ... '默认音乐库'` 与 `library_sources` 插入。
  - 移除 `PUT /api/v1/libraries/{id}` 中 `409 default_library_required` 拦截，允许停用任意音乐库；对无曲目且无导入/intake 记录与迁移中的空库放行 `storage_mode` 原地修改；从 `/api/v1/libraries` 列表/详情响应及卡片标签中移除 `is_default` 字段，列表按创建顺序排列。
  - 实现 `DELETE /api/v1/libraries/{id}`：持有 `library-scan.lock` 并检查托管目录路径安全（不与 `data_dir`、各导入源及其他库根目录重叠）后，在 `BEGIN IMMEDIATE` 内清理 `metadata_history`、`track_credits`、`tracks`、`people`、`scan_errors`、`scan_runs`、`imported_files`、`agent_drafts`、`agent_tasks`、`agent_schedules`、`admin_jobs`、`album_release_locks`、`intake_download_state`、`intake_items`、`intake_settings`、`library_job_owners`、`library_migrations`、`library_preferences`、`library_sources`、`library_trash`、`lyric_scan_batches`、`music_sidecar_states`、`provider_refresh_batches`、`recommendation_*`、`user_library_access`，置空 `playlists.library_id` 后删除 `libraries` 记录，提交后再清理托管目录 `managed_root`（绝不删除只读导入源）。
- **消除隐式建库副作用**（[repository.py](../../backend/src/wildstring/library/repository.py)、[playlists.py](../../backend/src/wildstring/library/playlists.py)、[playback_state.py](../../backend/src/wildstring/playback_state.py)、[recommendations.py](../../backend/src/wildstring/recommendations.py)、[agent_platform.py](../../backend/src/wildstring/agent_platform.py)、[management.py](../../backend/src/wildstring/management.py)、[intake.py](../../backend/src/wildstring/library/intake.py)）：
  - `LibraryRepository.default_library_id()` 仅在确有库时返回 ID，无库时返回 `None`，不再回退调用 `library_id(create=True)` 偷偷建匿名库。
  - `Management.start()` 与 `AgentPlatform.library_id` 移除启动期或访问期 `create=True` 建库调用。
  - `PlaylistStore.ensure_default()` 与 `PlaylistStore.create()` 直接按 `user_id` 创建歌单（`library_id = None`）。
  - `playback_state.get_state()` / `put_state()` 直接按 `user_id` 读写 `playback_states`；当 `track_ids` 非空时校验对应曲目来自当前用户有权限的库。
  - `Recommendations`、`ExternalRecommendations` 与 `AgentPlatform` 在 `repository.library_id()` 为 `None` 时：读取接口返回默认偏好、空列表或 `204`；需要写入/生成库级推荐、导入任务或音乐整理草案的接口明确返回 `409 music_library_required`。
  - 核查所有 `repository.library_id()` 为 `None` 的只读浏览接口（`/tracks`、`/albums`、`/artists`、`/browse-index`、`/listening`、`/favorites`、`/scans` 等），确保全部稳定返回空列表/空分页，不出现 `500` 或 `sqlite3.IntegrityError`。
- **启动与就绪探针解耦**（[main.py](../../backend/src/wildstring/main.py)）：
  - 0 音乐库启动时不预先创建空 `repository.root` 目录，当数据库尚无启用音乐库时 `/health/ready` 的 `checks["music_directory"]` 直接返回 `"ok"`（保持返回结构兼容现有 Docker/探针）。
- **ASGI 作用域中间件解耦**（[library/access.py](../../backend/src/wildstring/library/access.py)）：
  - 将不依附具体音乐库的全局管理接口纳入免音乐库范围，确保 0 音乐库下也能正常工作：
    - `/api/v1/manage/providers`、`/api/v1/manage/providers/network-test`、`/api/v1/manage/providers/sources`
    - `/api/v1/manage/source-plugins` 及其下属导入、导出、删改、启停、测活路由
    - `/api/v1/manage/diagnostics/*`、`/api/v1/manage/transcoding/*`、`/api/v1/lastfm/*`
    - 所有者在 0 音乐库时可访问 `GET /api/v1/manage/overview` 与 `GET /api/v1/manage/jobs` 查看管理页与全局状态。
  - 强依赖具体音乐库的目标写入接口在无可见音乐库时返回明确业务错误（`403 library_access_required` 或 `409 music_library_required`）。

### 阶段 3：Web UI、多端边界与文档契约同步

- **Web 端**：
  - [management.tsx](../../frontend/web/src/management.tsx)：非音乐库管理页签（`libraries`、书库、播客、元数据源、插件、模型、用户、诊断、转码、访问安全）不再阻塞在 `overview` 加载之后；仅音乐库专属页签在 `!overview.library_configured` 时展示平静空态并引导所有者去新建音乐库。
  - [music-libraries.tsx](../../frontend/web/src/music-libraries.tsx)：当 `libraries` 为空时展示平静空态与「新建音乐库」主按钮；在卡片操作菜单与详情页允许停用和删除任意库（带确认弹窗并明确不删除只读导入源，完全移除 `is_default` 类型及兼容分支）。
  - 前台音乐浏览页与播放器（[player.tsx](../../frontend/web/src/player.tsx)）、账号创建页（[accounts.tsx](../../frontend/web/src/accounts.tsx)）：在 0 音乐库时展示引导空态（所有者提供跳转管理页入口，普通用户提示等待管理员分配音乐库），`player.tsx` 在 0 音乐库且存在播客/有效队列时不误清播客。
  - [zh-CN.json](../../frontend/web/src/locales/zh-CN.json) 与 [en.json](../../frontend/web/src/locales/en.json) 同步文案与错误提示。
- **原生端边界核对**：
  - Android：[MusicViewModel.kt](../../frontend/android/app/src/main/java/com/wildstring/app/ui/MusicViewModel.kt)（核对 `libraries` 为空时 `permitted()` 与播客播放队列恢复，避免无音乐库用户进入播客/书架时触发多余状态清理）。
  - iOS & macOS：[BrowseView.swift](../../frontend/ios/WildString/BrowseView.swift)、[ConnectionModel.swift](../../frontend/ios/WildString/ConnectionModel.swift)、[MacRootView.swift](../../frontend/macos/WildStringMac/MacRootView.swift)、[MacSession.swift](../../frontend/macos/WildStringMac/MacSession.swift) 核对 `libraries() -> []` 路径。
- **文档与脚本**：
  - 更新 [contracts/multiple-libraries.md](../../contracts/multiple-libraries.md)、[docs/product/scope.md](../../docs/product/scope.md)、[docs/development.md](../../docs/development.md)、[scripts/local_env.py](../../scripts/local_env.py) 与 [.env.test.example.toml](../../.env.test.example.toml)。

### 阶段 4：受影响测试与回归清单

实施阶段需同步梳理以下已通过搜索定位的测试文件，明确“显式补建测试音乐库”与“新增 0 音乐库冷启动 / 增删改查 / 旧库升级断言”：

- **后端测试**（区分单库夹具与跨库/升级测试）：
  - 基础夹具与迁移：[conftest.py](../../backend/tests/conftest.py)、[migration_support.py](../../backend/tests/migration_support.py)
  - 音乐库管理与导入：[test_multiple_libraries.py](../../backend/tests/test_multiple_libraries.py)、[test_management.py](../../backend/tests/test_management.py)、[test_storage_resources.py](../../backend/tests/test_storage_resources.py)、[test_music_rebind.py](../../backend/tests/test_music_rebind.py)、[test_importer.py](../../backend/tests/test_importer.py)、[test_intake.py](../../backend/tests/test_intake.py)、[test_cover_preview.py](../../backend/tests/test_cover_preview.py)、[test_personal_library.py](../../backend/tests/test_personal_library.py)、[test_local_env.py](../../backend/tests/test_local_env.py)
  - 账号、服务与跨模块：[test_foundation.py](../../backend/tests/test_foundation.py)、[test_auth.py](../../backend/tests/test_auth.py)、[test_users.py](../../backend/tests/test_users.py)、[test_server_settings.py](../../backend/tests/test_server_settings.py)、[test_bookshelf.py](../../backend/tests/test_bookshelf.py)、[test_site_access.py](../../backend/tests/test_site_access.py)、[test_mcp_music.py](../../backend/tests/test_mcp_music.py)、[test_recommendation_connections.py](../../backend/tests/test_recommendation_connections.py)、[test_podcast_progress.py](../../backend/tests/test_podcast_progress.py)
- **Web E2E 与测试服务**：
  - [scripts/serve_web_tests.py](../../scripts/serve_web_tests.py)、[music-libraries.spec.ts](../../frontend/web/tests/music-libraries.spec.ts)、[library-lifecycle.spec.ts](../../frontend/web/tests/library-lifecycle.spec.ts)、[manual-edit-conflict.spec.ts](../../frontend/web/tests/manual-edit-conflict.spec.ts)、[music-rebind.spec.ts](../../frontend/web/tests/music-rebind.spec.ts)、[podcast-search-settings.spec.ts](../../frontend/web/tests/podcast-search-settings.spec.ts)、[track-file-info.spec.ts](../../frontend/web/tests/track-file-info.spec.ts)
  - 新增 Web E2E 用例：0 音乐库冷启动进入管理中心创建 `hardlink`/`copy` 库、停用/删除音乐库、0 音乐库时仅用播客/书库/插件与设置页，以及桌面浅深主题与 390px 移动端抽检截图核验。
- **原生端测试**：
  - Android：[SettingsExperienceTest.kt](../../frontend/android/app/src/androidTest/java/com/wildstring/app/SettingsExperienceTest.kt) 及 `MusicViewModel` 单元测试（0 库播放与权限变更场景）
  - iOS / macOS：[WildstringClientTests.swift](../../frontend/ios/WildStringKit/Tests/CoreNetworkTests/WildstringClientTests.swift)、[MacServerTests.swift](../../frontend/macos/WildStringMacTests/MacServerTests.swift)

## 验收（按 AGENTS.md §3 定级：L3）

1. `make check`（代码风格、安全、i18n、过期测试断言、文档链接与状态检查全通过）。
2. `make ci`（全量后端 pytest，含 Schema 55/56/57/67 → 68 迁移测试与 0 音乐库冷启动及 CRUD 全链路测试，以及 Playwright 桌面浅深主题 + 390px 兜底截图逐张核验）。
3. 若改动原生端代码或测试，按范围执行 `make android-ci`、`make ios-test`、`make macos-test`。
4. 容器冷启动与就绪探针验证：`make docker-up docker-smoke`（确认 0 音乐库下容器健康就绪、管理页可新建音乐库）。

## 风险与回滚

- **SQLite 表重建风险**：Schema 68 涉及 `playlists` 与 `playback_states` 表结构变更，必须在 `BEGIN IMMEDIATE` 事务中完成并校验外键与行数据完整性；回滚时需切回升级前数据库备份文件。
- **既有测试与脚本假设**：大量历史测试和初始化夹具隐含“启动后已有默认音乐库”，修改产品规则前按本清单逐一核对，区分“为测试补建前置库”与“校验零默认库新契约”，防止误掩盖回归。
- **Docker / 新部署体验变化**：全新容器默认启动后不再自动导入挂载的 `./music`，须在 [docs/development.md](../../docs/development.md) 与发布说明中提示用户通过 Web 或 `local-env` 创建音乐库并挂载来源目录。
