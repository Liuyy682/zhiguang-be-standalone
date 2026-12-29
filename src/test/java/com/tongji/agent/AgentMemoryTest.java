package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Duration;
import com.tongji.agent.context.*;
import com.tongji.agent.tool.ToolRegistry;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentMemoryTest {
    private final AgentReportClient transport = mock(AgentReportClient.class);
    private final AgentMemoryExtractorClient client = new AgentMemoryExtractorClient(transport,
            new AgentMemoryProperties(6,2048,100,5000,60,3,30,17),new ObjectMapper());

    @ParameterizedTest
    @ValueSource(strings={"密码123","密钥abc","Bearer xxx","api_key=xxx","Token 123","138-0013-8000",
            "11010119900101123X","me@example.com","sk-12345678","　"," \n ","\u200b"})
    void invalid(String value) {
        assertThatThrownBy(() -> MemoryContentValidator.validate(value))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("记忆内容无效");
    }

    @Test void boundaries() {
        String value = "🎨".repeat(200);
        assertThat(MemoryContentValidator.validate(value)).isEqualTo(value);
        assertThatThrownBy(() -> MemoryContentValidator.validate(value+"a")).isInstanceOf(IllegalArgumentException.class);
        assertThat(MemoryContentValidator.key(MemoryCategory.USER_FACT,"Ａ  b"))
                .matches("[a-f0-9]{64}").isEqualTo(MemoryContentValidator.key(MemoryCategory.USER_FACT,"a\tB"))
                .isNotEqualTo(MemoryContentValidator.key(MemoryCategory.USER_PREFERENCE,"a b"));
        assertThatThrownBy(() -> new AgentMemoryProperties(1,255,1,1,1,1,0,1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void evidenceAndStructure() {
        String valid = """
                {"candidates":[{"category":"USER_FACT","content":"住在上海","evidence":"住在上海"},
                {"category":"USER_FACT","content":"密钥abc","evidence":"上海"},
                {"category":"USER_FACT","content":"爱旅游","evidence":"旅游"},
                {"category":"UNKNOWN","content":"未知","evidence":"上海"}]}
                """;
        when(transport.completeWithin(anyList(),eq(Duration.ofSeconds(17)))).thenReturn(valid);
        assertThat(client.extract(List.of("我住在上海"))).containsExactly(
                new AgentMemoryExtractorClient.Candidate(MemoryCategory.USER_FACT,"住在上海"));
        for (var text : List.of("朋友说我住在上海","引用“住在上海”","不要记住我住在上海","假设我住在上海",
                "转述我住在上海","帮我改写我住在上海","我住在","上海"))
            assertThat(client.extract(List.of(text))).isEmpty();
        for (String bad : List.of("原文秘密",valid+"{}",valid.replace("上海\"}","上海\",\"postId\":1}"),
                "{\"candidates\":[],\"candidates\":[]}","{\"candidates\":[1,2,3,4,5,6]}")) {
            when(transport.completeWithin(anyList(),any())).thenReturn(bad);
            assertThatThrownBy(() -> client.extract(List.of("原文秘密"))).hasMessage("MEMORY_EXTRACTION_FAILED")
                    .hasNoCause();
        }
    }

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
        var plain = new AgentContextBuilder(registry).build(state);
        long base = projector.measureProjectedTextBytes(plain)-9000+200;
        var budget = new ContextBudgetProperties(base+1,1,base,base,512,0,0,100);
        var builder = new AgentContextBuilder(registry,new ContextBudgetManager(budget,projector));
        builder.conversations(history,policy);
        builder.memories(service,policy);
        var fitted = builder.build(state);
        assertThat(fitted.memoryContext()).isNull();
        assertThat(state.referencedResources()).isEmpty();
        assertThat(fitted.budgetSummary().pruningReasons()).containsSubsequence(
                "COMPACT_LARGE_TOOL_RESULTS","TRIM_CONVERSATION_HISTORY","TRIM_MEMORY_CONTEXT");
        verify(service).resolveForTurn(eq(1L),isNull(),any(),eq(false));
    }
}
