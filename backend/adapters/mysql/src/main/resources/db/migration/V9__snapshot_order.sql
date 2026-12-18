-- 分页先从索引取指定版本下的页内对象键，再关联正文。
ALTER TABLE object_version
  ADD COLUMN snapshot_order VARBINARY(64)
    GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload, '$.orderKey'))) VIRTUAL,
  ADD INDEX ix_snapshot_order(project_id, line_id, deleted, snapshot_order, object_id, rev);
