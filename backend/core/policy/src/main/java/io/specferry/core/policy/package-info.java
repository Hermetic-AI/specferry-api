/**
 * 身份、鉴权与审计端口。
 *
 * <p>开源内核只定义端口与值类型；开源默认实现在 {@code adapters.auth-local} 与 {@code adapters.mysql}，
 * 公司发行版以独立 starter 装配 OIDC / LDAP / KMS 等实现（docs/00 §4、docs/04 §2–§3）。
 *
 * <p>授权算法的硬约束：任何适用的 DENY 优先，其次显式 ALLOW 或角色授权，其余拒绝；策略提供方异常时同样拒绝。
 * 公司策略只能追加限制，不能绕过强制边界。
 */
package io.specferry.core.policy;
