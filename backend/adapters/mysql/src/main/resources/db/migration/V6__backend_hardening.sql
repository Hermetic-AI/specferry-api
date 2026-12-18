-- 契舟 SpecFerry · 后端正确性与运维加固（对应后端优化清单 P0/P1/P2）
-- 约定沿用前序迁移：InnoDB、utf8mb4、UTC DATETIME(6)、ID 为 BINARY(16)。

-- 项目与协作线生命周期
ALTER TABLE project
  ADD COLUMN display_name VARCHAR(255) NULL AFTER slug,
  ADD COLUMN archived_at DATETIME(6) NULL AFTER state;

ALTER TABLE project_line
  ADD COLUMN archived_at DATETIME(6) NULL AFTER name;

-- 无效果变更也保留幂等回执，避免同键异体在无版本写入时失去冲突判定
CREATE TABLE idempotency_receipt (
  project_id BINARY(16) NOT NULL,
  line_id BINARY(16) NOT NULL,
  actor_id BINARY(16) NOT NULL,
  idem_key BINARY(16) NOT NULL,
  input_hash BINARY(32) NOT NULL,
  rev BIGINT UNSIGNED NOT NULL,
  root_hash BINARY(32) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY(project_id, line_id, actor_id, idem_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 发布顺序意图与构建租约
ALTER TABLE doc_site
  ADD COLUMN publish_seq BIGINT UNSIGNED NOT NULL DEFAULT 0,
  ADD COLUMN target_release_id BINARY(16) NULL;

ALTER TABLE doc_release
  ADD COLUMN source_root_hash BINARY(32) NULL,
  ADD COLUMN publish_seq BIGINT UNSIGNED NOT NULL DEFAULT 0,
  ADD COLUMN lease_until DATETIME(6) NULL,
  ADD COLUMN worker_id VARCHAR(128) NULL,
  ADD COLUMN build_attempt INT UNSIGNED NOT NULL DEFAULT 0,
  ADD COLUMN not_deployed_reason VARCHAR(255) NULL;

CREATE TABLE doc_request_receipt (
  scope VARCHAR(32) NOT NULL,
  actor_id BINARY(16) NOT NULL,
  idem_key BINARY(16) NOT NULL,
  input_hash BINARY(32) NOT NULL,
  result_id BINARY(16) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY(scope, actor_id, idem_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 同步绑定/运行生命周期与操作者归因
ALTER TABLE sync_binding
  ADD COLUMN disabled BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN created_by BINARY(16) NULL;

ALTER TABLE sync_run
  ADD COLUMN input_hash BINARY(32) NULL,
  ADD COLUMN actor_id BINARY(16) NULL;

-- outbox：等待消费者次数与业务重试预算分离；lease token 保证迟到结果不能覆盖新租约
ALTER TABLE outbox
  ADD COLUMN wait_attempt INT UNSIGNED NOT NULL DEFAULT 0,
  ADD COLUMN lease_token BINARY(16) NULL,
  ADD COLUMN handler_name VARCHAR(128) NULL,
  ADD COLUMN last_error VARCHAR(255) NULL;
