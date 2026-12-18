-- 契舟 SpecFerry · outbox 事件表（docs/01 §4 配套表）
-- 约定：InnoDB、utf8mb4；时间 UTC DATETIME(6)；ID 为 BINARY(16)，存小写规范 UUID v4 的 16 字节。
-- 版本提交在同一事务内写入待发布事件，投递器按 (state,next_try) 拉取并租约投递；消费者按 event_id 幂等。

CREATE TABLE outbox (
  event_id BINARY(16) NOT NULL,
  project_id BINARY(16) NOT NULL, line_id BINARY(16) NOT NULL,
  rev BIGINT UNSIGNED NOT NULL,
  type VARCHAR(64) NOT NULL, state VARCHAR(16) NOT NULL,
  next_try DATETIME(6) NOT NULL, lease_until DATETIME(6) NULL,
  attempt INT UNSIGNED NOT NULL DEFAULT 0,
  payload JSON NULL,
  PRIMARY KEY(event_id),
  KEY ix_dispatch(state,next_try),
  UNIQUE KEY uq_event(project_id,line_id,rev,type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
