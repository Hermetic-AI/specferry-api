-- 旧发布保留 NULL，读取原 release 目录。新构建在 READY 事务提交独立产物目录标识。
ALTER TABLE doc_release ADD COLUMN artifact_id BINARY(16) NULL;
