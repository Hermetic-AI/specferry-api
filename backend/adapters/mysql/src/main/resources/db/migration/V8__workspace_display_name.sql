-- 旧空间保留 slug 作为展示名，首次编辑后独立命名。
ALTER TABLE workspace ADD COLUMN display_name VARCHAR(255) NULL;
