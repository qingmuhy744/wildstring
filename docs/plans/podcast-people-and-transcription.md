状态：已确认

# 播客人物识别、声纹归档与异地逐字稿转写方案

已实现单集与批量转写、人工审校和跨集人物确认。Web 和 Android 可读取服务端稿件并跟读。Web 支持按组试听、修正身份、主动登记声音样本和跨集回填。协议与授权见[任务契约](../../contracts/compute.md)、[声音确认](../../contracts/podcast-people.md)和[审校草案](../../contracts/agent-platform.md)。服务端与独立节点同步更新，沿用协议 V1。

下文保留部署背景、原型记录和后续设想。尚待评估的能力包括跨年份与未知人物的识别质量、Show Notes 提取、词表建议、新集自动转写规则和人物检索。自动归名和自动改词不在当前实施范围。

## 1. 背景与核心约束

### 1.1 真实物理拓扑与硬件条件
- **服务端（无锡 NAS）**：7×24 小时常驻运行 WildString，CPU 与内存配置较弱，无独立 GPU；家庭宽带上行带宽有限。
- **算力端（上海个人电脑）**：间歇性开机，与无锡 NAS 异地连接，包含：
  - `company-pc`（Ubuntu 24.04，RTX 5060 Laptop 8 GB VRAM，32 GB RAM）
  - 开发机（macOS，Apple M1 Pro 16 GB 统一内存）
  - 潜在 Windows CUDA 台式机/笔记本
- **消费端（多端客户端）**：Web、Android（如骁龙 8 Gen 3 手机）、iOS、macOS 原生客户端。

### 1.2 前期原型实验关键结论（#406 / #407 实测）
基于本地 `MOSS-Transcribe-Diarize` 原型实验，已确认以下事实边界：
1. **转写与分段分离能力**：`MOSS-Transcribe-Diarize 0.9B`（BF16 + SDPA）配合静音切分（`plan_chunks.py`），在 RTX 5060 8 GB 上处理 100 分钟播客耗时约 464 秒（12.9× 实时），显存峰值 3.7～5.0 GB，时间轴覆盖率 97.4%～98.8%。
2. **跨段与跨期身份一致性必须靠声纹**：MOSS 输出的 `[S01]`、`[S02]` 仅在单一切片内有效，跨段会漂移。引入 `speechbrain/spkrec-ecapa-voxceleb`（约 80 MB，输出 192 维向量）提取（切片, 局部说话人）声纹质心后，同一人跨段/跨期余弦相似度稳定在 `0.78～0.94`（阈值 `0.6`）。
3. **Cue 单句声纹播种自动命名**：从转写文本匹配自我介绍（`我是X`、`我叫X`）与主持人介绍（`这位是X` → 绑定 60 秒内下一位开口说话人），**直接截取该句音频提取声纹种子**（避免局部簇混入多人污染质心），再按余弦阈值 `>= 0.6` 传播到全集，在 #407 上实现 **35/35 说话人簇 100% 自动命名一致**。
4. **声纹管「是不是同一个人」，词表管「名字和专名怎么写」**：语音自报姓名常出现同音异字（如 `吴承汉→吴承瀚`、`雅贤→雅娴`）及专业术语误写（如 `脑神部→脑深部`、`光一传→光遗传`）。必须先从单集 Show Notes 提取官方人名与专名词表（`glossary`），作为热词提示与确定性替换基准。
5. **拿掉本地 7B/8B LLM，文字脑力活交由云端 API**：
   - 本地 7B/8B（约 5～6 GB）与 MOSS（5 GB）无法同时驻留 8 GB 显存，且小模型在逐句校对中易发生删减实词、改写语序或截断；
   - 砍掉本地 LLM 后，本地算力节点只需常驻 **MOSS 0.9B + ECAPA（合计 3～4 GB）**，Show Notes 词表提取、疑难专名最小编辑（`edits`）及全文摘要/章节生成统一交由 NAS 已配置的云端大模型 API 处理。

### 1.3 客户端端侧运行可行性评估结论
| 运行目标 | 硬件规格 | 评估结论 | 原因说明 |
| :--- | :--- | :--- | :--- |
| **Ubuntu / Windows PC** | NVIDIA GPU (>= 6 GB VRAM) | **主力推荐** | PyTorch CUDA + BF16/FP16 + SDPA 原生支持，100 分钟播客约 7～11 分钟跑完。 |
| **Apple Silicon Mac** | M1 Pro (16 GB 统一内存) | **完全可行（伴侣 Worker）** | 去掉本地 7B 后，MOSS FP16（1.8 GB 权重）+ ECAPA（80 MB）在 240～300 秒切片下峰值内存约 2.8～3.5 GB；通过 PyTorch `mps` 后端即可直接运行（约 4×～6× 实时，60 分钟播客约 10～15 分钟）。作为本机后台 Python Worker 运行，不打包进轻量 Swift 客户端包体。 |
| **Android 手机** | 骁龙 8 Gen 3 (12/16 GB) | **不建议塞入 App** | 1. **工程阻碍**：MOSS 为 `WhisperEncoder + 4x time_merge + VQAdaptor + masked_scatter + Qwen3` 自定义拼接图，外加 SpeechBrain ECAPA，缺乏现成移动端 C++/GGUF/ONNX 推理管线；INT4 量化易损坏时间戳与 `[Sxx]` 标签。<br/>2. **发热与掉电**：单集长播客需连续解码 3 万+ Token、满载运行 20 分钟以上，必触发手机温控降频、单集掉电 15%～25%，且切后台极易被 Android LMKD/PhantomProcess 杀进程。 |

---

## 2. 总体架构：双轨识别 + 异地零带宽压力协同

### 2.1 双轨识别机制（保证 PC 未开机时也有完整基础体验）

```mermaid
flowchart TB
    subgraph Track1["第一轨：轻量文本轨（无锡 NAS 随时执行 · 秒级 · 零音频开销）"]
        R1["RSS 单集入库 / 更新"] --> R2["确定性规则解析<br/>Podcasting 2.0 标签 + 原生时间轴正则"]
        R2 --> R3["云端 API 轻量提取 Show Notes<br/>① 主播/嘉宾标准姓名与角色<br/>② 专名词表 (glossary) 与热词<br/>③ 一句话简介、话题标签、提及歌曲"]
        R3 --> R4["写入 NAS 数据库<br/>客户端立即展示人物胶囊与章节导读"]
    end

    subgraph Track2["第二轨：深度音频轨（上海 PC / Mac Worker 按需认领 · 异步补齐）"]
        W1["用户在客户端点击「生成逐字稿」<br/>或关注节目开启「新集自动转写」"] --> W2["NAS 创建 queued 任务<br/>附带 audio_url + NAS 兜底流 + 热词词表"]
        W2 --> W3["上海 Worker (Ubuntu / Win / Mac) 认领任务<br/>优先直连播客公网 CDN 拉取音频"]
        W3 --> W4["本地跑 MOSS 0.9B 转写 + ECAPA 192维声纹<br/>回传 200KB JSON（分段 + 簇声纹 + Cue 种子声纹）"]
        W4 --> W5["NAS 端声纹库比对 + 自我介绍同音字对齐<br/>+ 词表替换 + 可选云端 API 最小校对与章节总结"]
    end

    R4 -. "提供官方人名与专名词表" .-> W2
```

### 2.2 无锡 NAS ↔ 上海电脑 ↔ 手机的音频流与收藏设计

为了解决**「无锡 NAS 异地上行带宽小」**与**「重要播客需要在 NAS 本地永久收藏防下架」**的双重需求，播放、收藏与转写采用以下双通道策略：

#### 1. 手机/网页日常播放与 NAS 收藏（完全保留现有能力并优化）
- **NAS 本地收藏优先**：
  - 用户对单集点击「保存到服务器」（`POST /api/v1/podcasts/episodes/{id}/download`）或对节目配置自动下载保留（`keep`）后，音频持久保存在无锡 NAS 硬盘并建立个人引用（`resource_saved = true`），**零引用自动清理绝不删除手动收藏单集**。
  - 播放时（`GET /api/v1/podcasts/episodes/{id}/stream`），只要 NAS 硬盘已有该音频，直接从无锡 NAS 串流（即使源站全网删稿仍可播放）。
- **未收藏单集的公网直连与代理兜底**：
  - 未在 NAS 收藏的普通单集，客户端可优先尝试直连播客源站公开 CDN（`audio_url`），秒开且不占无锡 NAS 上行带宽；若源站跨域受限或为需代理的海外源，则无缝走 NAS `stream?proxy=1` 代理串流。

#### 2. 上海 Worker 获取音频的双源回退（零占无锡带宽 + 收藏兜底）
```mermaid
sequenceDiagram
    participant NAS as 🏠 无锡 NAS (WildString)
    participant Worker as 💻 上海 Worker (PC / M1 Pro)
    participant CDN as 🌐 播客官方源站 CDN

    Worker->>NAS: 1. POST /transcription-jobs/claim (仅 ~3 KB：含 audio_url、nas_stream_url、hotwords)
    alt 源站 CDN 正常可访问（95% 场景）
        Worker->>CDN: 2a. 上海本地宽带直连源站 CDN 高速下载音频（消耗无锡 NAS 流量 = 0）
    else 源站已 404 下架 或 需走 NAS 代理
        Worker->>NAS: 2b. 回退拉取 NAS 本地收藏音频 (/episodes/{id}/stream?download=1&compact=1)
        Note over NAS,Worker: 可选转码为 16kHz 单声道 32kbps Opus（100分钟仅 ~22MB）
    end
    Note over Worker: 3. 静音切分 → MOSS 0.9B 转写 → ECAPA 提声纹
    Worker->>NAS: 4. POST /transcription-jobs/{id}/complete (仅 ~200 KB JSON：分段文本 + 192维声纹)
```

---

## 3. 核心算法与业务流水线拆分

将原型验证过的流水线按 **「重算力（上海 Worker）」** 与 **「轻逻辑/状态管理（无锡 NAS）」** 拆解：

### 3.1 第一步：NAS 端 Show Notes 预解析（入库时或转写前）
1. **确定性提取**：
   - 解析 RSS `<podcast:person>`、`<podcast:chapters>`、`<podcast:transcript>`；
   - 正则提取 Show Notes 中的时间戳行（如 `02:15 为什么...`）与书名号实体（`《...》`）。
2. **云端 API 结构化提取（JSON Schema）**：
   - 输入：节目名称、常驻主播、单集标题、Show Notes 纯文本。
   - 输出：
     ```json
     {
       "people": [
         {"name": "徐涛", "role": "host", "aliases": []},
         {"name": "吴承瀚", "role": "guest", "aliases": [], "bio": "斯坦福大学博士后"},
         {"name": "雅娴", "role": "cohost", "aliases": []}
       ],
       "glossary": {
         "卡尔·戴瑟罗斯": "Karl Deisseroth",
         "光遗传学": "光遗传学",
         "照亮破碎之心": "《照亮破碎之心》"
       },
       "hotwords": ["徐涛", "吴承瀚", "雅娴", "声东击西", "Karl Deisseroth", "光遗传学"],
       "summary": "本期探讨光遗传学与脑深部电刺激在精神疾病治疗中的突破...",
       "topics": ["神经科学", "脑机接口", "抑郁症"],
       "mentioned_music": []
     }
     ```

### 3.2 第二步：上海 Worker 端音频推理（无状态纯 Python CLI）
Worker 接收音频与 `hotwords` 后，在本地依次执行：
1. **静音切分（`plan_chunks`）**：
   - 使用 `ffmpeg silencedetect`（`-32dB`, `0.5s`）在停顿处切分，重叠区 `overlap = 15s`。
   - **切片时长自适应**：CUDA 默认目标 `540s`（9 分钟）；macOS `mps` 默认目标 `270s`（4.5 分钟），动态计算 `max_new_tokens = min(32768, ceil(dur * 14) + 512)`。
2. **MOSS 0.9B 逐段转写与接缝去重**：
   - 将 `hotwords` 拼入默认提示词尾部（`热词提示：...`）。
   - 相邻切片在重叠区中点切分，并对边界处满足「时间重叠 + 文本包含/高相似度」的碎片去重。
3. **ECAPA 声纹提取（两类向量）**：
   - **簇质心向量（`cluster_embeddings`）**：对每个 `(chunk_index, local_speaker)` 筛选时长 `>= 0.7s` 的最长前 12 个片段，按时长加权平均并 L2 归一化，得到 192 维向量。
   - **Cue 单句种子向量（`cue_seeds`）**：用正则扫描转写文本中的自我介绍（`我是X`、`我叫X`）与他介（`这位是X` → 60 秒内下一位不同说话人），**仅截取触发线索的那一句音频**提取独立的 192 维声纹向量，防止局部簇混入他人声音污染种子。

### 3.3 服务端人物与审校

单集本地线索采用相同模型、维度及不同人名前两名的分差筛选。跨集归名只提供有证据的候选，管理者试听后选定。自我介绍、节目信息和词表可供人工核对，不能独立授权入库或覆盖原文。后续研究按同一节目、跨节目及无注册样本三类评估误认、漏认和覆盖率。

## 4. 跨平台 Worker 适配方案（Ubuntu / Windows / macOS）

在 `MOSS-Transcribe-Diarize` 中封装统一的 `mtd-worker` 命令行入口，消除平台差异：

1. **计算设备与精度自动选择**：
   ```python
   def resolve_worker_runtime(preferred_device: str = "auto"):
       if preferred_device == "auto":
           if torch.cuda.is_available():
               return torch.device("cuda:0"), torch.bfloat16, 540.0
           if hasattr(torch.backends, "mps") and torch.backends.mps.is_available():
               return torch.device("mps"), torch.float16, 270.0
           return torch.device("cpu"), torch.float32, 180.0
   ```
2. **三大平台兼容细节**：
   - **Ubuntu (`company-pc`)**：使用 `cuda:0` + `bfloat16` + `sdpa`（或 `flash_attention_2`），切片 540 秒。
   - **macOS (`M1 Pro 16GB`)**：使用 `mps` + `float16` + `sdpa`，切片自动缩至 270 秒，每个切片推理后调用 `torch.mps.empty_cache()` 保持统一内存平稳。
   - **Windows (`CUDA`)**：
     - 废除 `.sh` 脚本，全部逻辑（静音切分、逐段推理、声纹提取、HTTP 上报）收拢到纯 Python 进程，文件路径统一使用 `pathlib.Path` 与 `encoding="utf-8"`；
     - `SpeechBrain` 加载 `spkrec-ecapa-voxceleb` 时显式传入 `local_strategy=LocalStrategy.COPY`，避免 Windows 非管理员权限下创建 symlink 报错。
3. **运行模式**：
   - **守护轮询模式**：`mtd-worker --server https://nas.example.com --token <worker_token> --poll-interval 30`（开机后台静默运行，有任务自动认领，无任务零占显存）。
   - **单次清空模式**：`mtd-worker --server ... --once`（跑完当前队列即退出并释放显存）。

---

## 5. 后续接口设想

已落地的接口和数据库结构以[任务契约](../../contracts/compute.md)和[人物契约](../../contracts/podcast-people.md)为准。后续再评估单集导读、词表和人物检索的存储与授权。新增 MCP 工具前单独进行准入评审。

## 6. 客户端与 AI 助手体验设计（吸收 `demo-407.html` 原型）

已实施范围为 Web 与 Android 播放页的「简介 / 逐字稿」入口。Android 窄屏另有封面标签，宽屏保留封面与阅读并排。逐字稿页提供去重后的 RSS 时间轴和本地打开 MOSS 文件的入口。时间列、说话人、原文、当前句高亮与跟读使用服务端逐字稿或本机选择的分段数据，详见[单集播放契约](../../contracts/podcast-progress.md)。跨集人物归档、识别与内容理解仍属后续范围。

接入单集转写接口后，逐字稿按时间排序，每段显示起止时间、说话人和原文。无法确认姓名时使用本集内稳定的「说话人 1」等名称。跟随播放高亮，手动滚动后暂停跟随并提供「回到当前」操作。点按段落跳到起点，投放设备不支持定位时保留阅读并停用跳转。分别显示未生成、排队、处理中、加载失败及权限不足，仅在具备权限和转写能力时显示生成或重试操作。生成过程中仍可阅读简介。

1. **单集详情页增强（Web / Android / iOS / macOS）**：
   - **出场人物栏**：展示 `主播 · 徐涛`、`嘉宾 · 吴承瀚` 等胶囊，附带发言占比；点击人物胶囊可筛选只看 TA 的发言，或进入该人物的跨节目档案页。
   - **章节导读与音乐卡片**：展示 Show Notes 或转写提炼的章节时间轴，点击直接跳转播放进度；若本期提及了本服曲库中的歌曲，直接展示可一键播放/加歌单的曲目卡片。
   - **交互式逐字稿面板（复刻并升级 `demo-407.html`）**：
     - 播放时自动高亮当前 `[start, end]` 段落并平滑跟随，点击任意段落直接 Seek；
     - 支持关键词搜索、按说话人过滤 Chips、`词表 / AI校对` 徽章展示及「显示校对前原文」开关；
     - 网页端提供轻量复核入口：对 `未知` 说话人点一下即可指定名字并注册声纹；对拦截的可疑修改可一键采纳或退回。
2. **AI 助手与 MCP 工具联动**：
   - 按人物与主题检索属于后续设计。按集分页审校使用已落地的 `get_podcast_transcript`。
   - 支持自然语言指令，例如：*“找一下吴承瀚做客的那期播客”*、*“把《声东击西》第 407 期里聊到脑机接口的那几段找出来”*。

---

## 7. 后续顺序

先用独立标注样本评估跨集识别。再评估 Show Notes 词表辅助审校、按人检索和新集自动转写。节点的观测与调优见[节点负载契约](../../contracts/compute.md#节点负载)。
