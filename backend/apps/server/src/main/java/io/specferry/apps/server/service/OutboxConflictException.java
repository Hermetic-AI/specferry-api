package io.specferry.apps.server.service;

/** outbox 事件状态不允许当前操作（如重放非 FAILED 事件）：统一 409。 */
public class OutboxConflictException extends RuntimeException {

    public OutboxConflictException(String message) {
        super(message);
    }
}
