-- 旧链接保留原有效期。内部版本与对象 ID 独立于可匿名读取的文档。
ALTER TABLE doc_share
    ADD COLUMN source_json JSON NULL,
    ADD COLUMN expires_at DATETIME(6) NULL,
    ADD KEY ix_doc_share_project (project_id, created_at);
