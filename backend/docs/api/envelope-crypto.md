# 主密钥信封加密（P2-02，预留能力）

> **当前状态：仅预留能力，未对任何业务数据启用加密。** 数据库中的业务字段、产物文件与配置均保持现状，
> 不依赖本服务加解密。

## 能力说明

`io.specferry.apps.server.crypto.EnvelopeCryptoService` 提供基于 JDK 自带 AES-256-GCM 的信封加解密：

- 主密钥来源：`specferry.crypto.master-key`（环境变量 `SPECFERRY_CRYPTO_MASTER_KEY`），
  Base64 编码的 32 字节随机数，只经环境变量或 Compose secrets 提供，不落配置文件。
- 密文格式：`v1:<nonceB64>:<ciphertextB64>`
  - `v1`：格式/密钥版本，同时作为 GCM 的 AAD 参与认证；后续轮换可扩展 `v2`。
  - `nonce`：每次加密随机生成的 12 字节，Base64 标准编码。
  - `ciphertext`：AES-256-GCM 密文 + 128 位认证标签（JDK `Cipher` 输出末尾追加 16 字节标签）。
- 接口：
  - `isConfigured()`：主密钥是否已配置（非空文本；格式在首次使用时校验）。
  - `encrypt(byte[] plaintext)`：返回 `v1:<nonceB64>:<ciphertextB64>`。
  - `decrypt(String envelope)`：校验版本、nonce 长度、认证标签后返回明文；篡改、错钥或格式非法抛 `IllegalArgumentException`。
- 未配置主密钥时：`isConfigured()` 返回 `false`，`encrypt` / `decrypt` 抛出
  `IllegalStateException("信封加密主密钥未配置（仅预留）")`，不会静默降级为明文。
- 主密钥格式非法（非 Base64 或解码后不是 32 字节）时抛 `IllegalStateException` 并给出明确原因。

## 测试覆盖

`EnvelopeCryptoServiceTest` 覆盖：文本/二进制/空明文往返、随机 nonce（两次加密结果不同）、
密文篡改失败、错钥失败、格式非法/版本不支持拒绝、未配置提示、密钥长度与 Base64 校验。

## 后续接入（不在本次范围）

待业务确定需要加密落库的字段（如外部集成凭据）后，再在对应存储层接入 `EnvelopeCryptoService`，
并补充密钥轮换（`keyVersion` 分派）与主密钥热更新方案。
