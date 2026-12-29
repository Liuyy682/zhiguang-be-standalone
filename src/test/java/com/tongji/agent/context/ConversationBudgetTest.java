package com.tongji.agent.context;

import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.model.AgentModel;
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
                ToolRegistry.Observation.builder(mapper.createObjectNode().put("text",value)).build());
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
        return ContextEnvelope.builder(new SystemPrompt("策略"), current,
                RuntimeState.builder(3, 1, 0, AgentRunState.Status.RUNNING).build(),
                new OutputContract(Mode.FINAL_ONLY))
                .focus(new FocusContext("焦点",false))
                .reference(new ConversationSummaryPayload(1,2,
                mapper.createObjectNode().put("summary","s".repeat(summarySize)))).build();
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

    @Test
    void refitKeepsEarlierPruningAndReplacesStaleSummary() {
        var previous = fit(input(50), 6000);
        var original = input(50);
        var memory = new MemoryContextPayload(List.of(new MemoryEntry("偏好", "m".repeat(20000))));
        var initial = original.toBuilder().memoryContext(memory).budgetSummary(previous.budgetSummary()).build();
        assertThat(initial.toBuilder().build().parts()).isEqualTo(initial.parts());
        var changed = initial.toBuilder().current(CurrentContext.of("新问题", List.of()))
                .focus(null).reference(null).memoryContext(null).budgetSummary(null).build();
        assertThat(changed.question()).isEqualTo("新问题");
        assertThat(changed.focus()).isNull();
        assertThat(changed.reference()).isNull();
        assertThat(changed.memoryContext()).isNull();
        assertThat(changed.budgetSummary()).isNull();

        var result = fit(initial, 6000);
        assertThat(result.budgetSummary()).isNotSameAs(previous.budgetSummary());
        assertThat(result.budgetSummary().pruningReasons()).containsSubsequence(
                "COMPACT_LARGE_TOOL_RESULTS", "TRIM_CONVERSATION_HISTORY", "TRIM_MEMORY_CONTEXT");
        assertThat(result.priorMessages()).isEmpty();
        assertThat(result.reference()).isNull();
        assertThat(result.memoryContext()).isNull();
        assertThat(result.focus()).isEqualTo(original.focus());
        assertThat(result.history().toString()).contains("补充", "最新证据").doesNotContain("t".repeat(9000));
        assertThat(initial.memoryContext()).isSameAs(memory);
        assertThat(initial.budgetSummary()).isSameAs(previous.budgetSummary());
    }
}
