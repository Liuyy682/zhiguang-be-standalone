package com.tongji.agent;

final class DecisionFixtures {
    static AgentModel.DecisionOutcome outcome(AgentModel.Decision decision) {
        return new AgentModel.DecisionOutcome(decision, new AgentModel.UsageMetrics(null, null, null));
    }
}
