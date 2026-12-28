状态：已实施

# 推荐来源扩展

## 目标

用户可主动选择 Apple Music 大陆、香港、台湾合并榜单和 ListenBrainz 相似艺人，保留已有 Last.fm 选项与本地推荐。

## 不碰的边界

不开启默认联网，不上传收听记录、账号或凭据，不要求新密钥。Go 版使用 PostgreSQL，服务端能力和迁移检查见[恢复方案](recommendation-parity.md)。不将艺人关系当成相似歌曲或库外曲目。

## 方案

- 复用推荐偏好、来源缓存、请求限额、来源状态和降级提示。Apple Music 各地区轮流取候选，按归一化艺人名和曲名去重，供本库推荐和库外收藏建议使用。
- 从本地推荐种子取艺人名，查询 MusicBrainz 确认艺人 ID，再请求 ListenBrainz Labs 的相似艺人。只用当前可见曲库的可用曲目，保留本地排序依据和不感兴趣过滤。
- Web 和 Android 在已有来源设置中说明联网范围，逐项标注推荐依据。同步更新[推荐契约](../../contracts/recommendations.md)。

## 验收（按 AGENTS.md §3 定级）

L3。已检索后端推荐连接、多库和翻译测试，Web recommendations-unified 以及 Android RecommendationContractsTest 和 RecommendationExperienceTest。保留 Last.fm 默认值、来源链接和 Pro 限制断言，增加选择、匹配、限额、失败回退与来源解释验证。按仓库分级复测客户端设置与推荐，发布回归由发布流程统一执行。

## 风险与回滚

公共来源可能限流或暂无命中，保留有效地区及本地推荐，报告来源状态。关闭新选项可停用对应请求。
