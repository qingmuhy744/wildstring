状态：已实施

# 播客暂停后原位续播

## 目标

保留跨设备书签检查，消除 Web 暂停后重复出声，避免 Android 同集原位续播重复定位。

## 不碰的边界

不改变服务端、Worker、投放、手动定位、选集和冲突规则。实时推送仅评估可行性。

## 方案

- Web 在原音源仍可用时保留同一整秒内的本机小数位置。需要定位时等定位完成才播放，取消后不能自动出声。
- Android 仅在同一集已准备好、主动恢复且没有明确定位时省略同秒 seekTo。

## 验收（按 AGENTS.md §3 定级）

L3 跨端。反查 Web podcast-progress、cast-output 与 Android PodcastProgress、PodcastResumeService、PodcastResumeUi 等用例。原有接续目标不变，补测同秒不重定位、跨秒先定位再播放，核对中途暂停、超时与显式定位。使用隔离媒体检查 Web 和 Android，比较 Web 播放基准。

## 风险与回滚

重点检查等待定位时的取消和换源。两端可独立撤回播放器修改，无需数据迁移。
