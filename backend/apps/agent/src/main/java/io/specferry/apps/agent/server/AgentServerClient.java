package io.specferry.apps.agent.server;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictRecord;
import io.specferry.core.model.sync.SyncPlan;

import java.util.List;
import java.util.UUID;

/**
 * Agent 与服务端同步协议的客户端（docs/01 §5、docs/02 §1.1）。
 *
 * <p>实现方维持与服务端的会话（登录 Cookie + CSRF 头），把类型映射到真实 REST 形态；
 * 网络或授权失败抛非受检异常，由调用方映射退出码（docs/03 §1.1：3=授权或网络失败）。
 */
public interface AgentServerClient extends AutoCloseable {

    /** 登录并维持会话；重复登录覆盖旧会话。 */
    void login(String username, String password);

    /** 建立或幂等取回同步绑定（服务端 POST /api/v1/sync/bindings）。 */
    SyncBinding bind(ObjectId projectId, ObjectId lineId, String ref, String subdir);

    /** 冻结远端水位并取回基线差量（服务端 POST /api/v1/sync/plan）。 */
    SyncPlan plan(ObjectId projectId, ObjectId lineId);

    /** 提交合并结果（服务端 POST /api/v1/sync/apply；runId 即幂等键）。 */
    ChangeResult apply(ObjectId projectId, ObjectId lineId, UUID runId, long baseRev, long expectedRev,
                       String planToken, long generation, String localHead,
                       List<ChangeOp> ops, List<SyncConflictRecord> conflicts);

    /** 确认基线（服务端 POST /api/v1/sync/ack），返回推进后的绑定。 */
    SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash);

    @Override
    void close();
}
