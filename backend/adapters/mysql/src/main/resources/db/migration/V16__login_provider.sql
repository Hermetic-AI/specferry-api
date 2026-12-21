-- 登录方式（docs/25 §4.1）：开源仓库只提供「入口」——内置两种类型（CUSTOM_HTTP 自定义登录接口、
-- OIDC），全部用配置描述；平台管理员在页面上添加一种登录方式即可用，不改代码、不重新发版。
-- 具体接哪一套系统是这个实例上的一条配置（开源仓库不含任何公司专用的地址、字段或凭据）。
-- 约定与 V3 一致：InnoDB、utf8mb4、UTC DATETIME(6)、BINARY(16) 存 UUID v4。
-- identity / user_account 不用改：第三方身份只是换一个签发方（provider:<code>），password_hash 留空；
-- 审计沿用 audit_event。

CREATE TABLE login_provider (
  id BINARY(16) NOT NULL,
  code VARCHAR(32) COLLATE utf8mb4_bin NOT NULL,   -- 路径里的标识，如 corp；创建后不可改
  kind VARCHAR(16) NOT NULL,                       -- CUSTOM_HTTP 自定义登录接口 / OIDC
  display_name VARCHAR(64) NOT NULL,               -- 登录页按钮上的文字
  enabled BOOLEAN NOT NULL DEFAULT FALSE,          -- 停用只影响后续登录，已登录会话不受影响
  sort_order INT NOT NULL DEFAULT 0,               -- 登录页入口排序
  config_json TEXT NOT NULL,                       -- 接口配置（docs/25 §3.2 / §3.3），非敏感
  secret_enc TEXT NULL,                            -- 客户端密钥等，经信封加密（AES-256-GCM）的密文；读取只回「已设置」
  provision_json TEXT NOT NULL,                    -- 新用户默认设置：自动建号、加入空间与角色、资料同步
  managed_by VARCHAR(16) NOT NULL DEFAULT 'PAGE',  -- PAGE 页面维护；FILE 由部署配置预置（只能停用/启用）
  created_by BINARY(16) NULL,
  created_at DATETIME(6) NOT NULL,
  updated_by BINARY(16) NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uk_login_provider_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
