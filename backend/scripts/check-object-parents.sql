-- 只读检查。结果使用与 API 相同的 UUID 格式，逐项确认后再通过正常变更流程修复。
SELECT BIN_TO_UUID(c.project_id) AS project_id, BIN_TO_UUID(c.line_id) AS line_id,
       BIN_TO_UUID(c.object_id) AS child_id, BIN_TO_UUID(c.parent_id) AS parent_id,
       CASE WHEN p.object_id IS NULL THEN 'missing'
            WHEN p.deleted THEN 'deleted'
            WHEN p.object_id = c.object_id THEN 'self'
            ELSE 'not_folder' END AS problem
FROM object_head c
LEFT JOIN object_head p ON p.project_id = c.project_id AND p.line_id = c.line_id AND p.object_id = c.parent_id
WHERE c.deleted = FALSE AND c.parent_id IS NOT NULL
  AND (p.object_id IS NULL OR p.deleted OR p.kind <> 'folder' OR p.object_id = c.object_id)
ORDER BY c.project_id, c.line_id, c.object_id;
