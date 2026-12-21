-- 联系邮箱仅用于个人资料，不作为登录凭据或身份标识。
ALTER TABLE user_account
    ADD COLUMN contact_email VARCHAR(254) NULL,
    ADD COLUMN avatar VARCHAR(16) NOT NULL DEFAULT 'portrait';
