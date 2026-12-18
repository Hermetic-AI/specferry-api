package io.specferry.core.policy;

/**
 * 授权判定端口。签名来自 docs/04 §3。
 *
 * <p>调用前须已完成强制校验：主体有效、空间成员或受限服务账号有效、项目状态、租户归属、令牌 scope、
 * 资源级别和必需审批。任何适用 DENY 优先，其次显式 ALLOW 或角色授权，其余拒绝。
 */
@FunctionalInterface
public interface PolicyProvider {

    Decision decide(PrincipalRef actor, Action action, ResourceRef resource, PolicyContext context);
}
