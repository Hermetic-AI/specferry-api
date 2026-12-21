-- 三层角色拆分（docs/24 §4.1 第二批，V15）：kind 区分角色属于哪一层——
-- SPACE 只能含空间权限，PROJECT 只能含项目权限；project_id 非空表示只属于该项目的专属角色。
-- display_name / description 供界面显示（界面只出现中文名，不出现角色编码）。
-- 迁移只加列；存量数据回填（每个空间补内置「空间管理员」、给存量空间管理员补绑定）由启动时的
-- 幂等 ApplicationRunner 完成（角色行 ID 必须是 UUID v4，不能在 SQL 里用 UUID()）。
ALTER TABLE role
  ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'PROJECT',
  ADD COLUMN display_name VARCHAR(64) NULL,
  ADD COLUMN description VARCHAR(255) NULL,
  ADD COLUMN project_id BINARY(16) NULL;
