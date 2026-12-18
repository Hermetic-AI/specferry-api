package io.specferry.core.policy;

/**
 * 目录同步端口，按游标读取差量。签名来自 docs/00 §4 与 docs/04 §3。
 *
 * <p>开源版不接入外部目录，返回空页；公司发行版接入 LDAP 等目录。
 */
@FunctionalInterface
public interface DirectorySync {

    DirectoryPage changes(String cursor);
}
