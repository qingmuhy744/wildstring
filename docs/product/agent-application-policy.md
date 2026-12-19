# 用户选择整理方式

## 使用方式

- Web：助手设置 → 整理方式。
- Android：撒野助手 → AI 连接 → 整理方式。
- 默认“审核后应用”：打开差异与来源后，点击一次“接受并应用”。服务端在同一事务内批准当前版本并保存修改；无需再点应用。
- 可选择“自动整理”，再勾选允许的类型：本人歌单，以及管理员可用的单曲信息、专辑批量信息、封面、单曲歌词候选选用、导入整理。拥有书目编辑权限的账号还可分别选择书目整理和[有声书逐字稿校对](../../contracts/agent-platform.md#有声书逐字稿校对)。节目管理员还可单独授权播客校对。书目整理授权不会代替校对授权。通用工具创建的草案按授权直接应用，未授权类型与固定人工确认的草案（`lyrics_batch`、`lyrics_revision`、`book_curation_batch`、`book_rule`）仍待确认。Web 单书 AI 整理生成的草案先进入待确认。工具演进与设计规范见 [MCP 设计规范](../architecture/mcp-design.md)。
- 设置属于当前账号，不代表对其他用户或整个实例授权。MCP 可读取设置，不能修改设置或替用户接受；凭据同时需要 `drafts:apply` 才会自动应用。
- 开启设置不会追溯执行已有待确认草案。关闭设置后，不再自动批准新的或尚未批准的修改。旧客户端的批准、应用接口继续兼容。

## 一致性与留痕

自动和手动使用同一应用事务，校验角色、对象所有权、元数据版本、专辑成员和图片快照。整批任一曲冲突则整批回滚，人工接受失败也不会留下仅批准状态。重试沿用幂等键，不重复改动或重复发出成功事件。

自动应用失败时保留待确认草案与 `result.automatic_error`；只有 `status=applied` 表示完成。成功结果记录 `application_mode`，自动应用另记 `policy_version`，与修改前快照、逐曲历史、审计及通知关联。支持针对已应用草案的原子撤销：单条及同一运行的批量整批撤销（`metadata`、`metadata_batch`、`cover`、`lyrics`、`lyrics_batch`、`lyrics_revision`、`podcast_transcript_review`、`book_transcript_review`、`playlist`）可在 Web 的通知及处理记录中一键回滚（自动整理模式下 Web 整理页默认直接进入处理记录；Android 在已应用的通知与处理记录中展示只读变更摘要，并为单条可逆记录提供确认撤销，复杂编辑与整批撤销仍在 Web 处理）；`intake` 与书目整理暂不支持一键撤销。

资料覆盖保存在数据库，封面采用创建草案时缓存的图片；歌词候选按版本校验。[歌词文字修订](../../contracts/agent-platform.md#歌词文字修订)核对来源摘要和原唱行，仅限站内人工确认、应用和撤销。导入安排原有复制流程，不写回标签、不移动或修改导入源。

## 接口

- 服务端另支持管理员独立授权 `album_metadata`（专辑简介），不继承逐曲或批量资料授权。该类型可原子撤销，规则见[草案契约](../../contracts/agent-platform.md)。
- `GET /api/v1/agent/application-policy`：`mode`、`kinds`、`version`、`allowed_kinds`。
- `PUT` 同地址：仅登录会话；传 `mode`、`kinds`、当前 `version`，冲突返回 409。其他通知及助手设置合并保存，不覆盖整理授权。
- `POST /api/v1/agent/drafts/{id}/accept`：仅登录会话，传当前 `version`、稳定的 `idempotency_key`；封面、专辑简介、专辑批量信息、批量歌词、歌词文字修订、播客逐字稿审校、有声书逐字稿校对与书目整理还需 `preview_digest`。
- `POST /api/v1/agent/drafts/{id}/revert`：仅登录会话，传当前 `version`，原子撤销单条可逆已应用草案；目标变化返回 409（含 `conflicts`）。
- `POST /api/v1/agent/drafts/revert-batch`：仅登录会话，传 1–50 个 `draft_ids`，按单事务逆序全成全败撤销。
- [播客逐字稿审校](../../contracts/agent-platform.md#播客逐字稿审校)需要节目管理权限。两种逐字稿校对均可按授权自动应用。MCP 经授权可应用已批准的草案或在七天内撤销本人可逆记录。
- MCP `get_application_policy` 只读；`create_draft` 可能直接返回 applied，调用者须读实际状态。`apply_draft` 可消费人工批准或当前自动授权，但不允许 rejected 草案，不接受伪造的批准或设置字段；`revert_draft` 仅限具备 `drafts:apply` 与对应权限的 7 天内本人可逆白名单草案（不含 `lyrics_batch`和 `lyrics_revision`），不回传内部回滚快照。

设置保存在账号偏好 JSON。模型调用与来源查询频率沿用原设置，授权自动应用本身不会启动整库抓取或调用模型。
