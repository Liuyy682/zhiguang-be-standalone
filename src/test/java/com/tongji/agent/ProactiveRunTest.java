package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.*;
import com.tongji.agent.conversation.ConversationAnchor;
import com.tongji.agent.memory.AgentMemoryExtractorClient;
import com.tongji.agent.memory.AgentMemoryJobs;
import com.tongji.agent.memory.AgentMemoryProperties;
import com.tongji.agent.memory.AgentMemoryService;
import com.tongji.agent.memory.MemoryCategory;
import com.tongji.agent.memory.MemorySnapshot;
import com.tongji.agent.memory.MemoryTestAccess;
import com.tongji.agent.memory.PinnedMemoryRef;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.skill.*;
import com.tongji.agent.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.*;

import static com.tongji.agent.AgentRunState.Mode.*;
import static com.tongji.agent.AgentRunState.Status.*;
import static com.tongji.agent.AgentRunState.TriggerSource.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProactiveRunTest {
    final ObjectMapper mapper = new ObjectMapper();
    final UUID id = UUID.randomUUID();
    final ProactiveContext ticket = new ProactiveContext(id, 5L, "进度");
    final AgentModel.ToolCall call = new AgentModel.ToolCall("lookup", mapper.createObjectNode());
    final AgentRunState queued = AgentRunState.queuedBuilder("任务", 1, id).proactiveContext(ticket).build();

    AgentRunState running() {
        return AgentRunState.restoreBuilder(id, 1, "任务", RUNNING, 0, 1, queued.checkpoint(), ASYNC)
                .triggerSource(PROACTIVE_TICKET).build();
    }

    @ParameterizedTest
    @ValueSource(strings={"sync","anchor","guidance","approval","waiting","missing","chat","null"})
    void corruptRestore(String fault) {
        var approval = new AgentCheckpoint.PendingApproval(id, call, mapper.createObjectNode());
        var cp = AgentCheckpoint.builder(id,
                fault.equals("guidance") ? List.of(new AgentModel.UserGuidance("追加")) : List.of())
                .businessToolCallCount(0)
                .skillLoadCount(0)
                .conversationAnchor(fault.equals("anchor") ? new ConversationAnchor(1,0,null,false) : null)
                .pendingApproval(fault.equals("approval") ? approval : null)
                .proactiveContext(fault.equals("missing") ? null : ticket).build();
        assertThatIllegalArgumentException().isThrownBy(() -> AgentRunState.restoreBuilder(id, 1, "任务",
                Set.of("waiting","approval").contains(fault) ? WAITING_APPROVAL : RUNNING, 0,
                1, cp, fault.equals("sync") ? SYNC : ASYNC)
                .triggerSource(fault.equals("chat") ? USER_CHAT : fault.equals("null") ? null : PROACTIVE_TICKET).build());
    }

    @Test void guards() {
        var s = running();
        assertThat(s.conversation(null,false)).isSameAs(s);
        assertThatIllegalArgumentException().isThrownBy(() -> s.conversation(id,false));
        assertThatIllegalArgumentException().isThrownBy(() -> s.conversation(null,true));
        assertThatIllegalArgumentException().isThrownBy(() -> s.anchor(new ConversationAnchor(1,0,null,false)));
        assertThatIllegalStateException().isThrownBy(() -> s.suspendForApproval(call,id,mapper.createObjectNode()));
        assertThatIllegalArgumentException().isThrownBy(() -> s.addHistoryEntry(new AgentModel.UserGuidance("追加")));
        assertThatIllegalArgumentException().isThrownBy(() -> AgentRunState.queuedBuilder("任务", 1, id).proactiveContext(null).build());
        assertThatIllegalArgumentException().isThrownBy(() -> new ProactiveContext(null,1L,null));
        for (Long post : Arrays.asList(null,0L,-1L))
            assertThatIllegalArgumentException().isThrownBy(() -> new ProactiveContext(id,post,null));
        assertThat(new ProactiveContext(id,1L,"  ").progressSummary()).isNull();
        assertThat(new ProactiveContext(id,1L,"a".repeat(2000)).progressSummary()).hasSize(2000);
        assertThatIllegalArgumentException().isThrownBy(() -> new ProactiveContext(id,1L,"a".repeat(2001)));
        assertThatIllegalArgumentException().isThrownBy(() -> ToolInvocationContext.builder(1, true)
                .mode(ASYNC)
                .deadline(ReportDeadline.unlimited())
                .runId(id)
                .triggerSource(null).build());
        assertThatIllegalArgumentException().isThrownBy(() -> AgentRunRepository.Task.builder(id, 1, id, "lookup", call.arguments(), "owner", 1, 1,
                ReportDeadline.unlimited()).triggerSource(null).build());
    }

    @Test void checkpointCompatibility() throws Exception {
        String json = """
                {"traceId":"10000000-0000-0000-0000-000000000001","history":[],"pendingToolCall":null,
                "activatedSkills":["post"],"businessToolCallCount":1,"skillLoadCount":1,"allowedTools":["read_post"],
                "conversationAnchor":null,"referencedResources":[],"feedbackReportMeta":null,"memorySnapshot":null}
                """;
        var old = mapper.readValue(json,AgentCheckpoint.class);
        assertThat(old.proactiveContext()).isNull();
        assertThat(mapper.readTree(mapper.writeValueAsBytes(old))).isEqualTo(mapper.readTree(json));
        assertThat(mapper.readValue(mapper.writeValueAsBytes(queued.checkpoint()),AgentCheckpoint.class).proactiveContext())
                .isEqualTo(ticket);
    }

    @Test void skillsAndAllowList() {
        var writes = List.of("create_post_draft","update_post_metadata");
        var skills = SkillRegistry.of(List.of(new SkillDefinition("content-creation","创作",writes,"写入")),
                Set.of("read_skill","read_post"));
        var definitions = List.of(new ToolDefinition(writes.getFirst(),"新增",List.of(),true),
                new ToolDefinition(writes.getLast(),"更新",List.of(),true),
                new ToolDefinition("read_skill","加载",List.of()),new ToolDefinition("read_post","读取",List.of()));
        for (var state : List.of(running(), AgentRunState.queuedBuilder("任务", 1, id)
                .proactiveContext(ticket)
                .allowedTools(Set.of()).build())) {
            var policy = SkillPolicy.resolve(skills,definitions,state,true,AgentRunState.ExecutionBudget.remaining(state,true));
            assertThat(policy.access()).isEmpty();
            assertThat(policy.catalog() == null || policy.catalog().catalog().isEmpty()).isTrue();
            assertThat(policy.tools().stream().map(ToolDefinition::name).toList())
                    .isEqualTo(state.allowedTools() == null ? List.of("read_post") : List.of());
        }
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void rejectBeforeAuthorization(boolean background) {
        var tool = mock(GenerateFeedbackReportTool.class);
        when(tool.definition()).thenReturn(new ToolDefinition("write","写入",List.of(),true));
        when(tool.requiresApproval()).thenReturn(true);
        when(tool.supportsBackgroundExecution()).thenReturn(background);
        when(tool.parseArguments(any())).thenReturn(Optional.of(new GenerateFeedbackReportTool.Arguments(5L,null)));
        var registry = new ToolRegistry(List.of(tool),mapper);
        var context = ToolInvocationContext.builder(1, true)
                .mode(ASYNC)
                .deadline(ReportDeadline.unlimited())
                .runId(id)
                .triggerSource(PROACTIVE_TICKET).build();
        var result = (ToolResult.Completed) registry.invoke("write",call.arguments(),context).orElseThrow();
        assertThat(result.observation().authorizationRejected()).isTrue();
        verify(tool,never()).authorizationRejection(any(),any());
        verify(tool,never()).supportsBackgroundExecution();
        verify(tool,never()).execute(any(),any());
    }

    @Test void ignoresGuidance() {
        var repo = mock(AgentRunRepository.class);
        var model = mock(AgentModel.class);
        var tools = new ToolRegistry(List.of(),mapper);
        when(repo.pendingGuidance(1,id)).thenReturn(List.of(new AgentRunRegistry.Guidance(id,"干扰")));
        when(model.decide(any())).thenReturn(DecisionFixtures.outcome(new AgentModel.FinalAnswer("完成")));
        var state = running();
        state.attachLease(new AgentRunRepository.RunLease(1,id,"test",1));
        var loop = new AgentLoop(model,tools,event -> {},repo,AgentContextBuilder.builder(tools).build());
        assertThat(loop.run(state).answer()).isEqualTo("完成");
        assertThat(state.history()).isEmpty();
        verify(repo,never()).pendingGuidance(anyLong(),any());
        verify(repo).complete(state);
    }

    @ParameterizedTest @ValueSource(ints={60000,6000,500})
    void projectionAndBudget(int limit) throws Exception {
        var state = running();
        for (int size : List.of(12000,1))
            state.addHistoryEntry(new AgentModel.ToolExchange(call,ToolRegistry.Observation.builder(mapper.createObjectNode().put("description","x".repeat(size))).build()));
        var projector = new ContextProjector(mapper);
        var budget = new ContextBudgetProperties(limit+1,1,limit,limit,512,0,0,100);
        var config = AgentContextBuilder.builder(new ToolRegistry(List.of(),mapper))
                .budgetManager(new ContextBudgetManager(budget,projector));
        var service = mock(AgentMemoryService.class);
        when(service.resolveForTurn(eq(1L),isNull(),any(),eq(true))).thenReturn(List.of(
                new AgentMemoryService.ResolvedMemory(id,MemoryCategory.USER_FACT,"m".repeat(6500),List.of())));
        var builder = config.memories(service).permissions(mock(PostResourceAccessPolicy.class)).build();
        if (limit == 500) {
            assertThatThrownBy(() -> builder.build(state)).isInstanceOf(ContextBudgetExceededException.class);
            return;
        }
        var context = builder.build(state);
        assertThat(context.isProactive()).isTrue();
        assertThat(context.executionContext()).isEqualTo(new ContextEnvelope.ExecutionContextPayload(
                "PROACTIVE_TICKET",id,5L,"进度"));
        assertThat(context.systemPrompt()).contains("execution_context","system_trigger","只读")
                .doesNotContain("read_post","action","可用工具","反馈报告","先查正文");
        var messages = projector.project(context).input().path("messages");
        int index = 1;
        if (limit == 60000) {
            assertThat(context.budgetSummary().pruningReasons()).isEmpty();
            assertThat(messages.get(index++).path("content").asText()).contains("memory_context");
        } else {
            assertThat(context.budgetSummary().pruningReasons()).containsSubsequence("COMPACT_LARGE_TOOL_RESULTS","TRIM_MEMORY_CONTEXT");
            assertThat(context.memoryContext()).isNull();
        }
        for (String type : List.of("execution_context","system_trigger")) {
            var message = mapper.readTree(messages.get(index++).path("content").asText());
            assertThat(message.path("type").asText()).isEqualTo(type);
            assertThat(message.path("trust").asText()).isEqualTo("HOST_STATE");
            if (type.equals("execution_context")) assertThat(message.path("content").path("ticketId").asText()).isEqualTo(id.toString());
            else assertThat(message.path("content").asText()).isEqualTo("任务");
        }
        assertThat(messages.get(index).path("role").asText()).isEqualTo("assistant");
        for (int i=1;i<messages.size();i++) assertThat(messages.get(i).path("content").asText()).doesNotContain("user_request");
    }

    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final AgentMemoryProperties config = new AgentMemoryProperties(6,2048,100,5000,60,3,30,17);

    @Test void revokedMemoryIsFilteredWithoutInvalidation() throws Exception {
        var posts = mock(com.tongji.knowpost.mapper.KnowPostMapper.class);
        var policy = new PostResourceAccessPolicy(posts,Optional.empty());
        when(jdbc.getDataSource()).thenReturn(mock(javax.sql.DataSource.class));
        var service = spy(new AgentMemoryService(jdbc,mapper,config,policy,new ContextProjector(mapper)));
        MemoryTestAccess.settings(doReturn(new AgentMemoryService.Settings(true,1)).when(service), 1);
        var row = mock(ResultSet.class);
        when(row.getString("memory_id")).thenReturn(id.toString());
        when(row.getString("status")).thenReturn("ACTIVE");
        when(row.getString("scene_key")).thenReturn("GLOBAL");
        when(row.getString("source_type")).thenReturn("AUTO");
        when(row.getString("category")).thenReturn("USER_PREFERENCE");
        when(row.getString("content")).thenReturn("已撤销");
        when(row.getInt("version")).thenReturn(1);
        when(row.getString("source_resources_json")).thenReturn(mapper.writeValueAsString(
                List.of(new ReferencedResource(5,AccessScope.PUBLIC_POST,null))));
        doAnswer(i -> List.of(i.<RowMapper<?>>getArgument(1).mapRow(row,0)))
                .when(jdbc).query(contains("FROM agent_memory "),any(RowMapper.class),any(Object[].class));
        assertThat(service.recallInitial(1,"已撤销",true).items()).isEmpty();
        var snapshot = new MemorySnapshot(1,List.of(new PinnedMemoryRef(id,1)));
        assertThat(service.resolveForTurn(1,snapshot,policy.check(1),true)).isEmpty();
        verify(posts,times(2)).findById(5L);
        service.enqueue(running());
        MemoryTestAccess.verifyNeverLocked(service);
        verify(jdbc,never()).update(anyString(),any(Object[].class));
    }

    @ParameterizedTest @ValueSource(strings={"PROACTIVE_TICKET","UNKNOWN"})
    void forgedJobCompletesWithoutExtraction(String source) throws Exception {
        when(jdbc.getDataSource()).thenReturn(mock(javax.sql.DataSource.class));
        var service = mock(AgentMemoryService.class);
        when(MemoryTestAccess.settings(service, 1)).thenReturn(new AgentMemoryService.Settings(true,1));
        var extractor = mock(AgentMemoryExtractorClient.class);
        var jobs = new AgentMemoryJobs(jdbc,config,service,extractor,mock(PostResourceAccessPolicy.class));
        var row = mock(ResultSet.class);
        when(row.getString(2)).thenReturn(source);
        doAnswer(i -> i.<RowMapper<?>>getArgument(1).mapRow(row,0)).when(jdbc)
                .queryForObject(contains("trigger_source"),any(RowMapper.class),eq(1L),eq(id.toString()));
        MemoryTestAccess.processWorkerJob(jobs, id);
        verify(jdbc).update(contains("UPDATE agent_memory_job"),eq("COMPLETED"),isNull(),eq(0),eq(0),
                eq(1L),eq(id.toString()),eq("worker"),eq(1L));
        verifyNoInteractions(extractor);
        MemoryTestAccess.settings(verify(service), 1);
        verifyNoMoreInteractions(service);
    }

    @ParameterizedTest @ValueSource(strings={"UNKNOWN","PROACTIVE_TICKET","USER_CHAT"})
    void jdbcLoadChecksSource(String source) throws Exception {
        when(jdbc.getDataSource()).thenReturn(mock(javax.sql.DataSource.class));
        var repo = JdbcAgentRunRepository.builder(jdbc,mapper,mock(AgentTaskProperties.class)).build();
        var row = mock(ResultSet.class);
        when(row.getString("trigger_source")).thenReturn(source);
        when(row.getString("run_id")).thenReturn(id.toString());
        when(row.getString("message")).thenReturn("任务");
        when(row.getString("status")).thenReturn("QUEUED");
        when(row.getString("execution_mode")).thenReturn("ASYNC");
        when(row.getString("checkpoint_json")).thenReturn(mapper.writeValueAsString(queued.checkpoint()));
        doAnswer(i -> List.of(i.<RowMapper<?>>getArgument(1).mapRow(row,0))).when(jdbc)
                .query(contains("trigger_source"),any(RowMapper.class),eq(1L),eq(id.toString()));
        if ("PROACTIVE_TICKET".equals(source)) assertThat(repo.load(1,id).orElseThrow().proactiveContext()).isEqualTo(ticket);
        else assertThatIllegalArgumentException().isThrownBy(() -> repo.load(1,id));
    }
}
