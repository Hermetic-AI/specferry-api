# SpecFerry 告警规则建议

本文档只给出基于现有 Micrometer 指标的告警阈值建议与处置动作，不涉及具体监控系统配置。
指标名与口径以 `SpecFerryMetrics` 为准；指标通过 `/actuator/metrics/{name}` 暴露（如开启 Prometheus 导出，则为同名 `specferry_*` 指标）。

## 指标口径说明

- **数据库 Gauge（抓取时实时查询）**：`specferry.outbox.backlog`、`specferry.outbox.failed`、`specferry.docs.queued`、`specferry.docs.building`、`specferry.docs.ready`、`specferry.docs.failed`、`specferry.docs.oldest_queued_age_seconds`、`specferry.docs.overdue_building`。
  这些指标反映的是**数据库全局状态**，多实例部署时每个实例抓到的值相同，应**按实例取最大值或任取一个实例**评估，避免多实例重复触发同一告警。
- **进程内计数（FunctionCounter，静态 AtomicLong）**：`specferry.docs.builds.total`、`specferry.docs.builds.failed`、`specferry.docs.build.duration_seconds_total`、`specferry.revisions.committed`、`specferry.revisions.conflicts`、`specferry.imports.losses.blocked`。
  这些计数是**单实例进程内累计值**，进程重启后归零；多实例部署时需在监控侧按实例聚合（`sum by (instance)`）后再计算速率/失败率。
- 查询异常时业务 Gauge 返回 NaN，表示未知。监控系统应将 NaN 和缺失样本标记为未知，保留现有积压告警，直到重新采到有效值。
- 每个实例按 metric 标签记录 specferry.collection.failures 累计失败次数和 specferry.collection.last.success.seconds 最近成功的 Unix 秒数。时间为 0 表示尚无成功样本。两项均随进程重置。采集器需定期读取业务 Gauge，单独读取采集状态不会执行数据库查询。

## 建议告警规则

| 告警项 | 指标名 | 建议阈值 / 条件 | 严重级别 | 建议处理动作 |
| --- | --- | --- | --- | --- |
| 数据库指标采集异常 | specferry.collection.failures 和 specferry.collection.last.success.seconds | 失败计数增加，或连续两个抓取周期没有成功样本 | P1 | 按实例和 metric 排查连接池、数据库及迁移状态，待该指标重新采集成功后解除 |
| outbox 存在终态失败 | `specferry.outbox.failed` | `> 0` 持续 1 分钟 | P1 | 查询 `outbox` 中 `state='FAILED'` 的事件与 `last_error`；修复下游/数据问题后按运维流程重放或人工确认丢弃；同时查看应用错误日志定位根因 |
| outbox 积压持续增长 | `specferry.outbox.backlog` | 5 分钟均值 `> 100` 且 15 分钟内单调上升（或 5 分钟增量 `> 50`） | P1 | 检查 outbox 投递 worker 是否存活、是否卡在租约中；查看 `outbox` 中 `LEASED` 但 `lease_until` 过期的行；必要时重启实例或调大投递并发 |
| 最老待发布文档等待过久 | `specferry.docs.oldest_queued_age_seconds` | `> 60` 持续 2 分钟 | P1 | 检查文档构建 worker 是否在运行、是否被单条构建阻塞；查看 `doc_release` 中 `QUEUED` 行与 `next_build_at` 退避时间；确认构建超时/重试配置 |
| 存在超期构建（租约过期） | `specferry.docs.overdue_building` | `> 0` 持续 1 分钟 | P1 | 说明有 BUILDING 行租约已过期（worker 崩溃、卡死或时钟异常）。检查对应实例日志与进程存活；确认回收/重试逻辑会把任务重新入队；排查是否有超大版本或死循环构建 |
| 文档构建失败率过高 | `specferry.docs.builds.failed` / `specferry.docs.builds.total` | 5 分钟窗口内 `total >= 5` 且 `failed / total > 0.2` | P2 | 查看失败 `doc_release.error` 摘要与 worker 日志，按错误类型区分：来源根摘要不匹配（版本/发布数据一致性问题）、对象数或产物字节超限（背压限额触发，评估是否放宽 `specferry.docs.max-objects` / `max-artifact-bytes`）、超时（评估 `specferry.docs.build-timeout-seconds`）、渲染/IO 异常 |
| 文档构建耗时异常 | `specferry.docs.build.duration_seconds_total` 与 `specferry.docs.builds.total` | 5 分钟平均单次耗时 `> 30s`（或接近 `build-timeout-seconds` 的 50%） | P2 | 排查大站点/大文档版本、磁盘 IO 与数据库延迟；结合对象数与产物大小评估限额与超时配置 |
| 版本冲突突增 | `specferry.revisions.conflicts` 与 `specferry.revisions.committed` | 5 分钟内冲突增量 `> 10` 且冲突/提交比 `> 0.3` | P2 | 检查是否有客户端未刷新水位就重试提交、自动化脚本并发写同一协作线；核对冲突错误码分布（水位过期、摘要不匹配、幂等键冲突）并引导客户端重新拉取后重试 |
| 数据库连接池耗尽 | `hikaricp.connections.pending`（HikariCP 内置指标） | `> 0` 持续 1 分钟，或 `hikaricp.connections.active / max >= 0.9` 持续 2 分钟 | P1 | 检查慢查询（outbox/doc_release 轮询、大对象加载）、连接泄漏与数据库负载；确认 Gauge 抓取是否因连接获取失败而返回 NaN（结合 `hikaricp.connections.timeout` 计数增长判断） |

## 补充建议

- **告警分组/抑制**：同一数据库类指标在多实例下值相同，建议按“全局”分组只告警一次；进程内计数类指标按实例分组，并在计算速率时使用 `increase()` 类函数处理重启归零。
- **构建失败率口径**：`builds.failed / builds.total` 为累计值比值，不能直接作为瞬时失败率；需按时间窗口求增量后相除。无构建流量（窗口内 `total` 增量小于 5）时不触发，避免除零或噪声。
- **背压限额相关**：若 `failed` 中集中出现“对象数量超过发布上限”或“发布产物字节数超过上限”，说明限额生效而非系统故障，优先评估业务是否需要放宽 `specferry.docs.max-objects`（默认 10000）或 `specferry.docs.max-artifact-bytes`（默认 10485760）。
- **单实例 / 多实例口径**：
  - 单实例：Gauge 直接取当前值；计数器取 `increase(metric[5m])` 计算速率或窗口失败率。
  - 多实例：数据库类 Gauge 各实例相同，按全局聚合（`max` 或任取一实例）；进程内计数器按 `sum by (instance)` 保留实例维度后再聚合求和/求速率；文档构建指标与版本冲突指标均属于后者。
