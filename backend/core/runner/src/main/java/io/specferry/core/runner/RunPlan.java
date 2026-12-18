package io.specferry.core.runner;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;

import java.util.Objects;
import java.util.UUID;

/**
 * 不可变的运行计划：对象版本、输入快照、协议配置和限额（docs/02 §2）。
 *
 * <p>点发送即冻结环境 ID 与版本、变量源、当前时钟和随机种子；中途切换环境不改变正在运行的请求。
 * Jackson 节点本身可变，构造后请勿再改写。
 *
 * @param runId          运行 ID
 * @param objectId       接口对象 ID
 * @param objectRev      接口对象版本
 * @param inputSnapshot  输入快照：变量求值后的请求模板
 * @param protocolConfig 协议配置，如 HTTP 方法与目标、WS 子协议、stdio profile 别名
 * @param limits         限额
 */
public record RunPlan(
        UUID runId,
        ObjectId objectId,
        long objectRev,
        ObjectNode inputSnapshot,
        ObjectNode protocolConfig,
        RunLimits limits) {

    public RunPlan {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(objectId, "objectId must not be null");
        Objects.requireNonNull(inputSnapshot, "inputSnapshot must not be null");
        Objects.requireNonNull(protocolConfig, "protocolConfig must not be null");
        limits = limits == null ? RunLimits.defaults() : limits;
    }
}
