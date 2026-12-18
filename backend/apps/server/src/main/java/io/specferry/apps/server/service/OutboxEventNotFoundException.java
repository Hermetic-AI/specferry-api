package io.specferry.apps.server.service;

/** outbox 事件不存在（或不属于指定项目）：统一 404。 */
public class OutboxEventNotFoundException extends RuntimeException {

    public OutboxEventNotFoundException(String message) {
        super(message);
    }
}
