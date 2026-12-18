-- 契舟 SpecFerry · 文档发布表（docs/03 §4.2 发布事务）
-- 约定：InnoDB、utf8mb4；时间 UTC DATETIME(6)；ID 为 BINARY(16)，存小写规范 UUID v4 的 16 字节。
-- doc_site 以 lock_version 做乐观并发：建发布（CAS +1）、构建成功切 current_release_id（CAS +1）、
-- 回滚（CAS +1）都要求匹配版本号；doc_release 状态机 QUEUED → BUILDING → READY/FAILED，
-- 只有 READY 可作为 current_release_id 与回滚目标；release_resource 登记构建时参与的对象版本
-- 与产物摘要，供后续校验与追溯。外链分享（share_grant）属 P1，不在本迁移。
-- doc_site.current_release_id 不加外键（doc_release 反向依赖 doc_site，循环引用不建）。

CREATE TABLE doc_site (
  site_id BINARY(16) NOT NULL,
  project_id BINARY(16) NOT NULL,
  slug VARCHAR(160) COLLATE utf8mb4_bin NOT NULL,
  audience VARCHAR(32) NOT NULL,
  current_release_id BINARY(16) NULL,
  lock_version BIGINT UNSIGNED NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(site_id),
  UNIQUE KEY uq_site_project_slug(project_id,slug)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE doc_release (
  release_id BINARY(16) NOT NULL,
  site_id BINARY(16) NOT NULL,
  project_id BINARY(16) NOT NULL,
  line_id BINARY(16) NOT NULL,
  rev BIGINT UNSIGNED NOT NULL,
  audience VARCHAR(32) NOT NULL,
  theme_version VARCHAR(32) NOT NULL DEFAULT 'p0',
  manifest_hash BINARY(32) NULL,
  state VARCHAR(16) NOT NULL,
  error VARCHAR(255) NULL,
  creator BINARY(16) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(release_id),
  KEY ix_release_site_state(site_id,state),
  KEY ix_release_state(state),
  FOREIGN KEY(site_id) REFERENCES doc_site(site_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE release_resource (
  release_id BINARY(16) NOT NULL,
  object_id BINARY(16) NOT NULL,
  object_rev BIGINT UNSIGNED NOT NULL,
  asset_key VARCHAR(255) NOT NULL,
  digest BINARY(32) NOT NULL,
  PRIMARY KEY(release_id,object_id,asset_key(191)),
  FOREIGN KEY(release_id) REFERENCES doc_release(release_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
