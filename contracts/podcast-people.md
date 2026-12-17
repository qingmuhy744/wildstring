# 播客人物与声音确认

路径相对于 `/api/v1/podcasts`，沿用[服务端逐字稿](podcast-progress.md#服务端逐字稿)的登录会话。写操作和预览还需客户端标头。人物是节目共享资料。仅节目管理者可查看候选、管理声音样本、预览、应用和撤销。听众可读自己有权收听的出场记录。没有可见出场的陌生人物和无权访问的单集均返回 404。没有管理权限的操作返回 403。所有接口均不返回向量、音频 URL 或私有恢复数据。

## 单集

`GET /episodes/{episode_id}/speakers` 返回 `transcript_version`、可选人物 `people` 与说话人组 `speakers`。默认只使用当前节目的样本和人物，显式传 `cross_podcast=true` 才会扩展到其他节目。每组包含本版 `speaker_id`、显示名、发言时长、试听区间 `clip`、分段索引与短摘、单段覆盖名、已关联的 `person_id`、是否登记样本及是否可登记。客户端仅在用户点击试听后通过原单集串流读取对应区间，独立播放，不改待播和个人进度。

`candidates` 最多给出两位人物、余弦相似度、依据类型及来源节目和单集 ID。以完整的 `embedding_model`（含模型版本，换权重须更换标识）和向量维度划分可比样本，沿用兼容的历史向量。每人取最佳样本，再比较不同人物的前两名。有效语音按分段累计时长和节点提供的样本时长取较小值。当前试用门槛为有效语音至少 3 秒、第一名相似度至少 0.75、与第二名差值至少 0.05。门槛只用于筛选建议。近似并列时保留未知，供人试听。没有合适候选时 `reason` 区分语音过短、缺少声纹、无样本、模型不兼容、已排除、相似度低和人工修正。只在向量缺失或不兼容时提供 `POST /episodes/{episode_id}/transcribe` 的 `voiceprint_only` 入口。真实跨年份、跨节目及未登记嘉宾的独立评测仍需另做。

`PATCH /episodes/{episode_id}/speakers` 传 `transcript_version`、可选 `cross_podcast` 和非空 `changes`。所有变更在一个事务中完成，成功后返回更新的说话人列表。每项传本版的 `speaker_id`，用 `action` 指定操作。同一次提交不能重复修改同一组，合并目标也算在内。

| action | 附加字段 | 结果 |
| --- | --- | --- |
| rename | name | 只改本集名称，解除该组旧关联及其声音样本 |
| create | name、可选 remember | 新建人物并关联该组 |
| bind | person_id、可选 remember | 关联已有的人物 |
| reject | person_id | 排除这组的指定候选，原名不变 |
| split | name、segment_indices | 用从零开始的原稿索引选出该组的非空真子集，拆为新的本集说话人 |
| merge | target_speaker_id | 合并到本集另一组，沿用目标组名称和人物 |

只有 `create` 或 `bind` 明确传 `remember=true` 才会登记该组的可信声音样本。重新绑定时取消勾选即移除原登记。候选、批量确认和自动生成的本集名称均不会成为样本。拆分、合并时清除受影响组的旧质心和登记样本，保留逐字稿原文、时间、人工文字修订、单段说话人覆盖及审校状态。完整重转写使旧组、对应登记和否认失效。补提取仅更新向量，不改变人工确认。错误目标、非法拆并或不可登记的样本返回 422，版本过期返回 409，重新读取再确认。

## 出场与回填

- `GET /people/{person_id}` 返回标准名和按单集去重的可见出场 `appearances`。节目管理者还可看到未撤销的 `batches`。
- `POST /people/{person_id}/matches/preview` 传起点 `episode_id`，默认在该节目其余单集中查找。显式传 `cross_podcast=true` 可查其他节目。跳过已审校的单集、人工认领或改名的组、有单段说话人覆盖的组，以及证据不足或并列的候选。返回 `preview_digest` 与 `matches`，逐项包含当前名称、节目与单集、说话人 ID、逐字稿版本、试听区间、分值和样本来源。预览不改名。
- `POST /people/{person_id}/matches/apply` 传相同范围、摘要和勾选的非空 `matches`，各项只传 `episode_id`、`speaker_id`、`transcript_version`。服务端重算预览并验证选中项，摘要失效、重复或越界选择均返回 409，整批不生效。成功返回 `batch_id`、确认组数和涉及单集。每集只增加一次版本。
- `POST /people/{person_id}/matches/{batch_id}/undo` 按组恢复原名。后续人工更改和完整重转写优先。返回恢复与跳过的组数及涉及单集。已撤销的批次不可重复撤销。
