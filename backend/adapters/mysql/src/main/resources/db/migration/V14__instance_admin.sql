-- 平台层（docs/24 §4.1 第一批）：平台管理员独立于空间角色——空间管理员只管本空间，不能管理平台账号。
-- 约定与 V3 一致：InnoDB、utf8mb4、UTC DATETIME(6)、BINARY(16) 存 UUID v4。

CREATE TABLE instance_admin (
  user_id BINARY(16) NOT NULL,
  granted_by BINARY(16) NULL,          -- 迁移回填或首启创建的为 NULL
  granted_at DATETIME(6) NOT NULL,
  PRIMARY KEY(user_id),
  FOREIGN KEY(user_id) REFERENCES user_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 存量实例：默认空间里的内置 admin 就是事实上的平台管理员，回填一次。
-- 个人空间（slug 前缀 personal-）里自己当 admin 的绑定不算，不回填。
INSERT INTO instance_admin(user_id, granted_by, granted_at)
SELECT DISTINCT rb.subject_id, NULL, UTC_TIMESTAMP(6)
FROM role_binding rb
  JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id
  JOIN workspace w ON w.id = rb.workspace_id
WHERE rb.subject_type = 'user' AND rb.scope_type = 'workspace' AND rb.scope_id = w.id
  AND r.code = 'admin' AND r.builtin = TRUE AND w.slug = 'default';

-- 管理员建号或重置密码后置位，下次登录必须先改密。
ALTER TABLE user_account
  ADD COLUMN must_change_password BOOLEAN NOT NULL DEFAULT FALSE;

-- 平台级设置，键值各一行（auth.allow-register 等）。
CREATE TABLE instance_setting (
  name VARCHAR(64) NOT NULL,
  value VARCHAR(512) NOT NULL,
  updated_by BINARY(16) NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
