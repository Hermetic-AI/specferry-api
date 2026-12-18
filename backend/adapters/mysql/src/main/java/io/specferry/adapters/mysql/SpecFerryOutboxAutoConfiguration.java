package io.specferry.adapters.mysql;

import io.specferry.core.model.revision.OutboxHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * outbox 投递自动配置：装配 {@link JdbcOutboxDispatcher} 轮询投递与默认兜底 {@link LogOutboxHandler}。
 *
 * <p>配置键（默认值取自 {@link JdbcOutboxDispatcher} 常量）：
 * <ul>
 *   <li>{@code specferry.outbox.enabled}：总开关，默认开启；</li>
 *   <li>{@code specferry.outbox.poll-delay-ms}：轮询间隔（毫秒），默认 2000；</li>
 *   <li>{@code specferry.outbox.batch-size}：单批认领条数，默认 20；</li>
 *   <li>{@code specferry.outbox.max-attempts}：最大投递尝试次数，默认 10。</li>
 * </ul>
 *
 * <p>本配置自带 {@code @EnableScheduling}：仅引入 adapters:mysql 的宿主也能开箱获得轮询；
 * apps/server 主类已开启调度，重复启用无副作用。装配前提与 {@link SpecFerryMysqlAutoConfiguration}
 * 一致：容器存在 {@link JdbcTemplate}（上下文排除数据源自动配置时随之跳过，不产生无法工作的 bean）。
 */
@AutoConfiguration(after = JdbcTemplateAutoConfiguration.class)
@ConditionalOnBean(JdbcTemplate.class)
@ConditionalOnProperty(name = "specferry.outbox.enabled", havingValue = "true", matchIfMissing = true)
@EnableScheduling
public class SpecFerryOutboxAutoConfiguration {

    /**
     * 投递器：注册表经 {@link ObjectProvider} 收集容器内全部 {@link OutboxHandler}（可为空），
     * 批次与尝试上限来自配置键；事务边界基于容器事务管理器构造。
     */
    @Bean
    public JdbcOutboxDispatcher outboxDispatcher(JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager, ObjectProvider<List<OutboxHandler>> handlers,
            @Value("${specferry.outbox.batch-size:" + JdbcOutboxDispatcher.DEFAULT_BATCH_SIZE + "}") int batchSize,
            @Value("${specferry.outbox.max-attempts:" + JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS + "}") int maxAttempts) {
        return new JdbcOutboxDispatcher(jdbcTemplate, new TransactionTemplate(transactionManager),
                handlers.getIfAvailable(List::of), batchSize, maxAttempts);
    }

    /**
     * 默认兜底 handler：仅观察 change.applied 事件流转（observational=true，成功置 OBSERVED 而非
     * DISPATCHED；Git 同步等真实业务消费者接入前保证事件不滞留 PENDING）。
     */
    @Bean
    public LogOutboxHandler logOutboxHandler() {
        return new LogOutboxHandler();
    }
}
