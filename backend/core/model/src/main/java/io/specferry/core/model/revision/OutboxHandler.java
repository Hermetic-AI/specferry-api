package io.specferry.core.model.revision;

/**
 * outbox 事件处理器端口（docs/01 §4：消费者按事件 ID 幂等）。
 *
 * <p>实现方约定：
 * <ul>
 *   <li><b>必须按 {@link OutboxMessage#eventId() eventId} 幂等</b>——同一事件可能因重试、租约过期
 *       回收或多实例竞争被重复投递，重复处理不得产生二次副作用；</li>
 *   <li>{@link #handle} 抛出任何异常即视为本次投递失败，投递器按指数退避重试，
 *       超过上限后事件置 FAILED 终态；</li>
 *   <li>处理在数据库事务之外执行，不得依赖调用方事务。</li>
 * </ul>
 */
public interface OutboxHandler {

    /** 本处理器消费的事件类型（如 {@code change.applied}）；同一类型注册多个实现时投递器按注册顺序取第一个。 */
    String type();

    /**
     * 处理器名称，写入 outbox.handler_name 便于诊断（默认取实现类的完整类名）。
     *
     * @return 处理器名称；实现方应返回稳定、简短且可辨识的名称
     */
    default String name() {
        return getClass().getName();
    }

    /**
     * 是否仅观察型处理器：{@code true} 表示只记录/观察事件而不产生真实业务副作用，
     * 投递成功后事件置 OBSERVED（终态，表示仅观察）；默认 {@code false} 为真实业务消费者，
     * 投递成功后事件置 DISPATCHED。
     *
     * @return true 表示仅观察，不把事件标记为业务已投递
     */
    default boolean observational() {
        return false;
    }

    /** 处理一条事件；正常返回即投递成功，抛出异常即视为失败。 */
    void handle(OutboxMessage message);
}
