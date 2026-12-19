# WildString 手动性能基准

需要 Docker cgroup v2、FFmpeg 和已构建的目标镜像。`make bench` 优先使用 `K6_BIN` 或 PATH 中的 k6，缺省使用 `grafana/k6:0.54.0`。比较运行使用同一版本的 k6。

```sh
make bench BENCH_SIZE=small BENCH_OUT=benchmarks/results/before.json
make bench BENCH_SIZE=small BENCH_CACHE=benchmarks/results/cache \
  BENCH_TARGETS='python-1w=wildstring:dev python-2w=wildstring:py-opt go-pg=wildstring:go-pure-v1' \
  BENCH_OUT=benchmarks/results/after.json
make bench-compare BENCH_COMPARE='benchmarks/results/before.json benchmarks/results/after.json'
```

- 目标格式为 `名称=镜像[,sqlite|postgres[,worker 数]]`。`python-2w` 默认两个 worker，`go-pg` 默认 PostgreSQL，其余默认 SQLite 单 worker。SQLite 镜像使用 WildString 的 uvicorn 入口。PostgreSQL 目标使用镜像原生入口与 `WILDSTRING_POSTGRES_DSN`。可用 `BENCH_POSTGRES_IMAGE` 覆盖 `postgres:16-alpine`，用 `K6_IMAGE` 覆盖容器版 k6。
- 每个目标使用独立 bridge 网络和全新命名卷，API 只发布随机回环端口。SQLite 预算为 2 CPU、1024 MiB。PostgreSQL 组合预算相同，应用与数据库各 1 CPU，内存分别为 768 和 256 MiB。合成源以只读方式挂载。退出时清理容器、网络、命名卷及临时源目录。
- `small` 默认 600 首、30 张专辑、20 位艺人，`large` 默认 5000 首。`BENCH_TRACKS` 覆盖轨数。缓存目录专用于合成数据，复用前校验曲库清单和文件摘要。曲库通过建库和导入作业 API 导入。
- 计时场景开始前运行语义门禁，失败时退出非零。门禁覆盖拼音索引、封面 200/304、64 KiB Range、曲库数量，以及单曲匹配「林声」时返回整张专辑的曲数。混合负载结束后复核曲库总数。用 `uv run --frozen --project backend --extra community-sources python benchmarks/run.py --parity-only --tracks 36` 仅验证接线与语义。
- 稳态场景默认每项 20 秒，开环场景默认 100 次迭代/秒。可用 `BENCH_SECONDS`、`BENCH_RATE` 覆盖。开环报告保留 `dropped_iterations`。封面做 24 项批次的冷、热、304 请求，门禁使用另一首曲目。
- 用 `uv run --frozen --project backend --extra community-sources python -m pytest benchmarks/tests -q` 跑轻量测试。

## 指标口径

- 镜像压缩体积是 `docker image save` 流的 gzip 字节数，解压体积累加解压后的层归档字节数。镜像使用单平台导出，支持 gzip 和未压缩层。首次启动从创建应用容器计到就绪，包含应用 schema DDL。重启从启动同一已停止容器计到就绪。PostgreSQL 在应用计时开始前就绪。
- 内存取各服务 `memory.current - inactive_file` 之和，分别于重启就绪、导入结束、k6 退出后采样。CPU 为 k6 前后各服务 `usage_usec` 增量除以 k6 HTTP 请求数，含门禁和结束校验。
- 导入从提交作业计到完成。裸库查询使用同一分页 SQL，预热 10 次、测量 250 次。SQLite 通过容器内只读 WAL 连接提取行，PostgreSQL 在服务端计时。
- 每个 HTTP 场景记录请求数及延迟百分位，吞吐按配置时长折算，封面按三批实际总耗时折算。`Server-Timing` 指标按收到的合法样本统计。报告中的横线表示缺少样本。
