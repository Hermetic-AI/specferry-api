-- 只保存公开文档快照和令牌摘要。project_id 为 NULL 时属于创建者的本地分享。
CREATE TABLE doc_share (
  id BINARY(16) NOT NULL PRIMARY KEY,
  token_hash BINARY(32) NOT NULL UNIQUE,
  project_id BINARY(16) NULL,
  created_by BINARY(16) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  title VARCHAR(200) NOT NULL,
  document_count INT NOT NULL,
  snapshot_json LONGBLOB NOT NULL,
  KEY ix_doc_share_owner (created_by, project_id, created_at),
  FOREIGN KEY (project_id) REFERENCES project(id) ON DELETE CASCADE,
  FOREIGN KEY (created_by) REFERENCES user_account(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
