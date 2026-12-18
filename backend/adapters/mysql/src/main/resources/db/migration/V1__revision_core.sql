-- 契舟 SpecFerry · 核心版本表（docs/01 §4）
-- 约定：InnoDB、utf8mb4；时间 UTC DATETIME(6)；ID 为 BINARY(16)，存小写规范 UUID v4 的 16 字节。
-- project_line 持有协作线水位；project 与鉴权表见 docs/04，在后续迁移中补充。

CREATE TABLE project_line (
  project_id BINARY(16) NOT NULL, line_id BINARY(16) NOT NULL,
  name VARCHAR(160) COLLATE utf8mb4_bin NOT NULL,
  head_rev BIGINT UNSIGNED NOT NULL DEFAULT 0,
  root_hash BINARY(32) NOT NULL,
  PRIMARY KEY(project_id,line_id), UNIQUE KEY uq_line(project_id,name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE change_set (
  project_id BINARY(16) NOT NULL, line_id BINARY(16) NOT NULL,
  rev BIGINT UNSIGNED NOT NULL, actor_id BINARY(16) NOT NULL,
  source VARCHAR(24) NOT NULL, idem_key BINARY(16) NOT NULL,
  input_hash BINARY(32) NOT NULL, root_hash BINARY(32) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY(project_id,line_id,rev),
  UNIQUE KEY uq_retry(project_id,line_id,actor_id,idem_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE object_version (
  project_id BINARY(16) NOT NULL, line_id BINARY(16) NOT NULL,
  object_id BINARY(16) NOT NULL, rev BIGINT UNSIGNED NOT NULL,
  deleted BOOLEAN NOT NULL, digest BINARY(32) NOT NULL, payload JSON,
  PRIMARY KEY(project_id,line_id,object_id,rev),
  KEY ix_delta(project_id,line_id,rev,object_id),
  FOREIGN KEY(project_id,line_id,rev)
    REFERENCES change_set(project_id,line_id,rev)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE object_head (
  project_id BINARY(16) NOT NULL, line_id BINARY(16) NOT NULL,
  object_id BINARY(16) NOT NULL, rev BIGINT UNSIGNED NOT NULL,
  parent_id BINARY(16), kind VARCHAR(24) NOT NULL,
  title VARCHAR(255), order_key VARBINARY(64), deleted BOOLEAN NOT NULL,
  method VARCHAR(24), route VARCHAR(1024),
  PRIMARY KEY(project_id,line_id,object_id),
  KEY ix_tree(project_id,line_id,parent_id,deleted,order_key),
  KEY ix_route(project_id,line_id,method,route(128)),
  FOREIGN KEY(project_id,line_id,object_id,rev)
    REFERENCES object_version(project_id,line_id,object_id,rev)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
