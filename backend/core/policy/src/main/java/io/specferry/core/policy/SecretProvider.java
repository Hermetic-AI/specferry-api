package io.specferry.core.policy;

/**
 * 密钥提供方端口，按引用解密并核验运行授权。签名来自 docs/04 §3。
 *
 * <p>本机密钥别名绑定允许的目标和用途，脚本不能将其改投其他地址；P0 未启用受管执行器时，
 * 拒绝受严格管理的生产密钥下发到个人 Agent。
 */
@FunctionalInterface
public interface SecretProvider {

    /**
     * 解析密钥引用。
     *
     * @throws SecretDenied 授权不覆盖该密钥或用途、或密钥已撤销时抛出
     */
    SecretLease resolve(SecretRef ref, ExecutionGrant grant);
}
