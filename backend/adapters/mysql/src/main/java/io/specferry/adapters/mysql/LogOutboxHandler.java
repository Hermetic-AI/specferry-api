package io.specferry.adapters.mysql;

import io.specferry.core.model.revision.OutboxHandler;
import io.specferry.core.model.revision.OutboxMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认 outbox 兜底处理器：仅以 INFO 日志确认事件到达，不产生副作用。
 *
 * <p>事件类型与 {@link JdbcRevisionStore} 提交事务内写入的 {@code change.applied} 一致
 * （docs/01 §4：outbox 初始事件）。Git 同步消费者（docs/01 §5）接入前的占位实现——
 * 没有它，新写入的事件会因无 handler 而一直滞留 PENDING。同类型业务 handler 注册后，
 * 投递器按注册顺序取第一个，本实现可随之移除。
 *
 * <p>本处理器是<b>仅观察型</b>（{@link #observational()} 为 true）：成功投递只把事件置为
 * OBSERVED 终态，表示事件已被观察到，并不代表 Git 同步、协作通知或索引更新等业务副作用已完成；
 * 真实业务消费者成功投递才置 DISPATCHED。
 */
public class LogOutboxHandler implements OutboxHandler {

    private static final Logger log = LoggerFactory.getLogger(LogOutboxHandler.class);

    /** 兜底消费的事件类型：变更已应用。 */
    public static final String TYPE = "change.applied";

    /** 处理器名称：写入 outbox.handler_name，便于区分仅观察与真实业务投递。 */
    public static final String NAME = "log";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean observational() {
        return true;
    }

    @Override
    public void handle(OutboxMessage message) {
        log.info("outbox 事件流转确认（默认日志 handler，仅观察）：eventId={}, rev={}, project={}, line={}",
                message.eventId(), message.rev(), message.projectId().value(), message.lineId().value());
    }
}
