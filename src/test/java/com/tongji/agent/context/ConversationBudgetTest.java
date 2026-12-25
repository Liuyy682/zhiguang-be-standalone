package com.tongji.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.*;
import com.tongji.agent.tool.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.tongji.agent.context.ContextEnvelope.*;
import static org.assertj.core.api.Assertions.*;

class ConversationBudgetTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ContextProjector projector = new ContextProjector(mapper);

    private AgentModel.ToolExchange tool(String value) {
        return new AgentModel.ToolExchange(new AgentModel.ToolCall("search_posts",mapper.createObjectNode()),
                new ToolRegistry.Observation(mapper.createObjectNode().put("text",value),List.of()));
    }

    private ContextEnvelope input(int summarySize) {
        var messages = new ArrayList<ConversationHistory.Message>();
        for (int i=0;i<2;i++) {
            var id = UUID.randomUUID();
            messages.add(new ConversationHistory.Message(i*2+3,id,"USER","x".repeat(1000),List.of(),null,false));
            messages.add(new ConversationHistory.Message(i*2+4,id,"ASSISTANT","原文",List.of(),null,false));
        }
        var current = new CurrentContext("当前",List.of(tool("t".repeat(9000)),
                new AgentModel.UserGuidance("补充"),tool("最新证据")),messages);
        return new ContextEnvelope(new SystemPrompt("策略"),null,null,current,
                new RuntimeState(3,1,0,AgentRunState.Status.RUNNING), new OutputContract(Mode.FINAL_ONLY),
                new FocusContext("焦点",false),new ConversationSummaryPayload(1,2,
                mapper.createObjectNode().put("summary","s".repeat(summarySize))),null);
    }

    ContextEnvelope fit(ContextEnvelope initial,int history) {
        var config = new ContextBudgetProperties(16000,1000,history,Math.min(history,1000),500,0,0,100);
        return new ContextBudgetManager(config,projector).fit(initial,RunEvidenceAccess.indexHistory(initial.history()));
    }

    @Test void compactionPreservesLayersAndTrimsOldestCompleteTurnsFirst() {
        var initial = input(50);
        var compact = fit(initial,6000);
        assertThat(compact.reference()).isEqualTo(initial.reference());
        assertThat(compact.priorMessages()).isEqualTo(initial.priorMessages());
        assertThat(compact.focus()).isEqualTo(initial.focus());
        assertThat(compact.budgetSummary().pruningReasons()).contains("COMPACT_LARGE_TOOL_RESULTS");
        var trimmed = fit(initial,2000);
        assertThat(trimmed.priorMessages()).extracting(ConversationHistory.Message::seq).containsExactly(5L,6L);
        assertThat(trimmed.reference()).isEqualTo(initial.reference());
        assertThat(trimmed.budgetSummary().pruningReasons()).endsWith("TRIM_CONVERSATION_HISTORY");
        var noSummary = fit(input(16000),6000);
        assertThat(noSummary.reference()).isNull();
        assertThat(noSummary.priorMessages()).isEmpty();
        assertThat(projector.project(noSummary).input().toString()).contains("焦点","当前","补充","最新证据","runtime_context");
        assertThatThrownBy(() -> fit(initial,10)).isInstanceOf(ContextBudgetExceededException.class);
    }
}
