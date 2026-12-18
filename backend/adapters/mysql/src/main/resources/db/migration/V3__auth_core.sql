-- 契舟 SpecFerry · 权限核心表（docs/04 §2 P0 子集）
-- 约定：InnoDB、utf8mb4；时间 UTC DATETIME(6)；ID 为 BINARY(16)，存小写规范 UUID v4 的 16 字节。
-- P0 只有用户主体与内置角色（组绑定、目录同步与对象级例外在 P1 于相同表上启用）；
-- 审计只存摘要、资源 ID、结果与必要元数据，Cookie/Authorization/URL 查询串不进入审计（docs/04 §3）。

CREATE TABLE user_account (
  id BINARY(16) NOT NULL,
  display_name VARCHAR(255) NOT NULL,
  state VARCHAR(16) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE identity (
  user_id BINARY(16) NOT NULL,
  issuer VARCHAR(128) NOT NULL,
  subject VARCHAR(160) COLLATE utf8mb4_bin NOT NULL,
  password_hash VARCHAR(255) NULL,
  PRIMARY KEY(user_id, issuer, subject),
  UNIQUE KEY uq_identity(issuer, subject),
  FOREIGN KEY(user_id) REFERENCES user_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE workspace (
  id BINARY(16) NOT NULL,
  slug VARCHAR(160) COLLATE utf8mb4_bin NOT NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY(id), UNIQUE KEY uq_workspace(slug)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE workspace_member (
  workspace_id BINARY(16) NOT NULL, user_id BINARY(16) NOT NULL,
  state VARCHAR(16) NOT NULL, joined_at DATETIME(6) NOT NULL,
  PRIMARY KEY(workspace_id, user_id),
  FOREIGN KEY(workspace_id) REFERENCES workspace(id),
  FOREIGN KEY(user_id) REFERENCES user_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE project (
  id BINARY(16) NOT NULL,
  workspace_id BINARY(16) NOT NULL,
  slug VARCHAR(160) COLLATE utf8mb4_bin NOT NULL,
  state VARCHAR(16) NOT NULL,
  owner_id BINARY(16) NOT NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uq_project(workspace_id, slug),
  FOREIGN KEY(workspace_id) REFERENCES workspace(id),
  FOREIGN KEY(owner_id) REFERENCES user_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE role (
  workspace_id BINARY(16) NOT NULL, id BINARY(16) NOT NULL,
  code VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
  builtin BOOLEAN NOT NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uq_role(workspace_id, code),
  FOREIGN KEY(workspace_id) REFERENCES workspace(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE role_action (
  role_id BINARY(16) NOT NULL,
  action VARCHAR(64) NOT NULL,
  PRIMARY KEY(role_id, action),
  FOREIGN KEY(role_id) REFERENCES role(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE role_binding (
  workspace_id BINARY(16) NOT NULL,
  subject_type VARCHAR(16) NOT NULL, subject_id BINARY(16) NOT NULL,
  scope_type VARCHAR(16) NOT NULL, scope_id BINARY(16) NOT NULL,
  role_id BINARY(16) NOT NULL,
  expires_at DATETIME(6) NULL,
  PRIMARY KEY(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id),
  KEY ix_binding_scope(workspace_id, scope_type, scope_id),
  FOREIGN KEY(workspace_id) REFERENCES workspace(id),
  FOREIGN KEY(role_id) REFERENCES role(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE audit_event (
  event_id BINARY(16) NOT NULL,
  workspace_id BINARY(16) NOT NULL, project_id BINARY(16) NULL,
  actor_type VARCHAR(16) NOT NULL, actor_id BINARY(16) NOT NULL,
  action VARCHAR(64) NOT NULL,
  resource_type VARCHAR(32) NULL, resource_id BINARY(16) NULL,
  decision VARCHAR(8) NOT NULL, reason_code VARCHAR(64) NOT NULL,
  trace_id VARCHAR(32) NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY(event_id),
  KEY ix_audit_workspace_time(workspace_id, created_at),
  KEY ix_audit_actor_time(actor_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 单行语义：至多一行待兑换引导码，由写入方（AdminTool 生成、BootstrapService 兑换）保证；
-- 重新签发时先清后插，兑换成功写 used_at。docs/04 §1：一次性、短期、仅在尚无实例管理员时生成。
CREATE TABLE instance_bootstrap (
  code_hash BINARY(32) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  used_at DATETIME(6) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
