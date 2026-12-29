package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.*;
import com.tongji.agent.conversation.ConversationAnchor;
import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.memory.AgentMemoryService;
import com.tongji.agent.memory.MemoryCategory;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentMemoryBudgetTest {
    @Test void trimsToolsThenConversationThenMemoryWithoutInheritingDroppedRefs() {
        var mapper = new ObjectMapper();
        var registry = new ToolRegistry(List.of(),mapper);
        var policy = new PostResourceAccessPolicy(mock(com.tongji.knowpost.mapper.KnowPostMapper.class),Optional.empty());
        var service = mock(AgentMemoryService.class);
        var history = mock(ConversationHistory.class);
        var ref = new ReferencedResource(99,AccessScope.PUBLIC_POST,null);
        var state = AgentRunState.syncBuilder("请求", 1).conversation(UUID.randomUUID(),false).build();
        state.anchor(new ConversationAnchor(2,0,null,false));
        for (int size : List.of(3000,1)) {
            state.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("custom",mapper.createObjectNode()),
                    ToolRegistry.Observation.builder(mapper.createObjectNode().put("description","文".repeat(size))).build()));
        }
        var prior = new ConversationHistory.Message(1,UUID.randomUUID(),"USER","旧问".repeat(500),List.of(),null,false);
        when(history.load(eq(state),any())).thenReturn(new ConversationHistory.Layers(null,List.of(prior)));
        when(service.resolveForTurn(eq(1L),isNull(),any(),eq(false))).thenReturn(List.of(
                new AgentMemoryService.ResolvedMemory(UUID.randomUUID(),MemoryCategory.USER_FACT,"记".repeat(200),List.of(ref))));
        var projector = new ContextProjector(mapper);
        var plain = AgentContextBuilder.builder(registry).build().build(state);
        long base = projector.measureProjectedTextBytes(plain)-9000+200;
        var budget = new ContextBudgetProperties(base+1,1,base,base,512,0,0,100);
        var builder = AgentContextBuilder.builder(registry)
                .budgetManager(new ContextBudgetManager(budget,projector))
                .conversations(history).memories(service).permissions(policy).build();
        var fitted = builder.build(state);
        assertThat(fitted.memoryContext()).isNull();
        assertThat(state.referencedResources()).isEmpty();
        assertThat(fitted.budgetSummary().pruningReasons()).containsSubsequence(
                "COMPACT_LARGE_TOOL_RESULTS","TRIM_CONVERSATION_HISTORY","TRIM_MEMORY_CONTEXT");
        verify(service).resolveForTurn(eq(1L),isNull(),any(),eq(false));
    }
}
