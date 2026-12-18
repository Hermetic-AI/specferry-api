package io.specferry.core.model.revision;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;

import java.util.Objects;
import java.util.UUID;

/**
 * outbox 待投递事件（docs/01 §4 配套表 outbox 的领域视图）。
 *
 * <p>事件由版本提交事务写入，由投递器按 {@code (state, next_try)} 拉取并以租约投递；同一事件可能因
 * 重试、租约过期回收或多实例竞争而重复到达，<b>消费者必须按 {@code eventId} 幂等</b>。
 *
 * <p>载荷语义：{@code payload == null} 表示事件不携带载荷，消费者以 {@code (projectId, lineId, rev)}
 * 回查版本存储获取权威内容；非 null 时为事件附带的 JSON 对象（允许空节点），仅作参考信息，
 * 不承载权威状态。载荷缺失或非法不影响事件投递。
 *
 * @param eventId   事件 ID，outbox 主键（BINARY(16)）
 * @param projectId 项目
 * @param lineId    协作线
 * @param rev       触发事件的 revision
 * @param type      事件类型（如 {@code change.applied}），投递器据此路由到 {@link OutboxHandler}
 * @param payload   可空载荷：null 表示无载荷；非 null 为参考用 JSON 对象，可为空节点
 */
public record OutboxMessage(UUID eventId, ObjectId projectId, ObjectId lineId, long rev, String type,
                            ObjectNode payload) {

    public OutboxMessage {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        // payload 允许为 null：语义见类注释「载荷语义」
    }
}
