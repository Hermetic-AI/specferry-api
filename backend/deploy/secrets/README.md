# Compose secrets

本目录存放部署密钥，内容已被 `.gitignore` 忽略，只提交本说明（docs/04 §4.1）。

## 生成

用操作系统的安全随机源，分别生成两个长数据库密码和 32 字节随机主密钥的 Base64 文本，**都不带末尾换行**：

```sh
umask 077
openssl rand -hex 32            > secrets/db_password
openssl rand -hex 32            > secrets/db_root
printf '%s' "$(openssl rand -base64 32)" > secrets/master_key
```

- 确保这些文件仅部署管理员与容器所需 UID 可读。
- 主密钥另做离线备份：丢失后无法解密已加密的数据密钥。
- 修改这些文件不会自动变更 MySQL 中已创建账号的密码，轮换需单独执行账号变更。
- Compose 把密钥以文件挂载，不替代加密存储。

## 用到的文件

| 文件 | 用途 | 挂载到 |
|---|---|---|
| `db_password` | 应用连接数据库的账号 `sf_app` 的密码 | `db` 容器初始化；`app` 容器 `spring.datasource.password` |
| `db_root` | MySQL root 密码 | 仅 `db` 容器初始化 |
| `master_key` | 服务端数据密钥信封加密的主密钥 | `app` 容器 `specferry.crypto.master-key` |
