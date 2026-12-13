package com.tongji.agent;

import java.util.Optional;
import java.util.UUID;

/** Agent 运行状态的持久化入口。 */
public interface AgentRunRepository {

    void create(AgentRunState state);

    void saveCheckpoint(AgentRunState state);

    void complete(AgentRunState state);

    Optional<AgentRunState> load(long userId, UUID runId);
}
