-- 契舟 SpecFerry · Git 双向同步表（docs/01 §4 配套表、§5 同步协议）
-- 约定：InnoDB、utf8mb4；时间 UTC DATETIME(6)；ID 为 BINARY(16)，存小写规范 UUID v4 的 16 字节。
-- sync_binding 保存上次 ACK 确认的基线 (base_rev, base_root) 与代次 generation，唯一键为实例+ref+子目录；
-- sync_run 以 run_id 为幂等键记录一次应用，每绑定至多一个待确认（PLANNED/DB_APPLIED）run；
-- sync_conflict 只登记冲突摘要三元组与处置结论，冲突正文默认留在本机。

CREATE TABLE sync_binding (
  id BINARY(16) NOT NULL,
  project_id BINARY(16) NOT NULL, line_id BINARY(16) NOT NULL,
  device_id BINARY(16) NULL,
  repo_instance_id VARCHAR(128) NOT NULL,
  ref VARCHAR(255) NOT NULL,
  subdir VARCHAR(255) NOT NULL DEFAULT '',
  base_rev BIGINT UNSIGNED NOT NULL DEFAULT 0,
  base_head VARCHAR(64) NULL,
  base_root BINARY(32) NOT NULL,
  generation BIGINT UNSIGNED NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uq_binding(project_id,line_id,repo_instance_id,ref,subdir),
  KEY ix_binding_line(project_id,line_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE sync_run (
  run_id BINARY(16) NOT NULL,
  binding_id BINARY(16) NOT NULL,
  start_generation BIGINT UNSIGNED NOT NULL,
  plan_token BINARY(32) NOT NULL,
  base_rev BIGINT UNSIGNED NOT NULL,
  local_head VARCHAR(64) NOT NULL,
  expected_rev BIGINT UNSIGNED NOT NULL,
  result_rev BIGINT UNSIGNED NULL,
  result_root BINARY(32) NULL,
  result_head VARCHAR(64) NULL,
  state VARCHAR(16) NOT NULL,
  error VARCHAR(255) NULL,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(run_id),
  KEY ix_run_binding_state(binding_id,state),
  FOREIGN KEY(binding_id) REFERENCES sync_binding(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE sync_conflict (
  run_id BINARY(16) NOT NULL,
  object_id BINARY(16) NOT NULL,
  pointer VARCHAR(512) NOT NULL,
  base_digest BINARY(32) NULL,
  local_digest BINARY(32) NULL,
  remote_digest BINARY(32) NULL,
  resolution VARCHAR(16) NOT NULL,
  resolver VARCHAR(64) NULL,
  PRIMARY KEY(run_id, object_id, pointer(191)),
  FOREIGN KEY(run_id) REFERENCES sync_run(run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
