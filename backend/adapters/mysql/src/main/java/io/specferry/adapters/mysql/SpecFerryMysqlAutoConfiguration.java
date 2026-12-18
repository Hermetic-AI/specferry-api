package io.specferry.adapters.mysql;

import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.sync.SyncStore;
import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.PolicyProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MySQL 适配的 Spring Boot 自动配置（docs/00 §4：适配器实现 core 端口）。
 *
 * <p>apps/server 的组件扫描只覆盖 {@code io.specferry.apps.server}，本模块的 bean 一律经自动配置暴露，
 * 注册文件见 {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}。
 *
 * <p>以 {@link JdbcTemplate} 的存在为装配前提：本存储完全依赖 JDBC 事务。上下文排除了数据源自动配置时
 * （如 apps/server 的免库启动测试），{@link JdbcTemplateAutoConfiguration} 回退，本配置随之不生效，
 * 避免在这些上下文里创建无法工作的 {@link JdbcRevisionStore}。
 */
@AutoConfiguration(after = JdbcTemplateAutoConfiguration.class)
@ConditionalOnBean(JdbcTemplate.class)
public class SpecFerryMysqlAutoConfiguration {

    /**
     * 版本存储：JdbcTemplate 执行 SQL，事务模板在内部基于容器事务管理器构造（通常为 DataSourceTransactionManager）。
     */
    @Bean
    public RevisionStore revisionStore(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        return new JdbcRevisionStore(jdbcTemplate, new TransactionTemplate(transactionManager));
    }

    /**
     * Git 双向同步存储（docs/01 §5）：与 {@link JdbcRevisionStore} 共用同一事务管理器构造的
     * {@link TransactionTemplate}，applySync 的版本写入以 REQUIRED 传播并入同事务。
     */
    @Bean
    public SyncStore syncStore(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
            RevisionStore revisionStore) {
        return new JdbcSyncStore(jdbcTemplate, new TransactionTemplate(transactionManager), revisionStore);
    }

    /**
     * 授权判定（docs/04 §2.2）：从 {@code role_binding}/{@code role_action} 汇总权限码后给出结论。
     */
    @Bean
    public PolicyProvider policyProvider(JdbcTemplate jdbcTemplate) {
        return new JdbcPolicyProvider(jdbcTemplate);
    }

    /**
     * 文档发布存储（docs/03 §4.2）：与 {@link JdbcRevisionStore} 共用同一事务管理器构造的
     * {@link TransactionTemplate}，建发布与构建回填的多步写以 REQUIRED 传播并入单事务。
     */
    @Bean
    public DocStore docStore(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        return new JdbcDocStore(jdbcTemplate, new TransactionTemplate(transactionManager));
    }

    /**
     * 审计出口（docs/04 §3）：独立事务追加 {@code audit_event}，失败不阻断主流程。
     */
    @Bean
    public AuditSink auditSink(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        return new JdbcAuditSink(jdbcTemplate, transactionManager);
    }
}
