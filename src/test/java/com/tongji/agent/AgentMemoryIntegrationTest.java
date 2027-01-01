package com.tongji.agent;

import com.tongji.agent.conversation.ConversationBusyException;
import com.tongji.agent.conversation.SummaryTestAccess;
import com.tongji.agent.memory.MemoryTestAccess;
import com.tongji.agent.conversation.AgentConversationController;
import com.tongji.agent.conversation.AgentSummaryClient;
import com.tongji.agent.conversation.AgentSummaryService;
import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.memory.AgentMemoryController;
import com.tongji.agent.memory.AgentMemoryExtractorClient;
import com.tongji.agent.memory.AgentMemoryJobs;
import com.tongji.agent.memory.AgentMemoryProperties;
import com.tongji.agent.memory.AgentMemoryScheduler;
import com.tongji.agent.memory.AgentMemoryService;
import com.tongji.agent.memory.MemoryCategory;
import com.tongji.agent.memory.MemoryConflictResolver;
import com.tongji.agent.memory.MemoryKey;
import com.tongji.agent.memory.MemorySourceType;
import com.tongji.agent.memory.MemoryStatus;
import com.tongji.agent.memory.PinnedMemoryRef;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.model.AgentReportClient;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.AgentCommentAccessChecker;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.fasterxml.jackson.databind.*;
import com.tongji.agent.context.*;
import com.tongji.agent.tool.*;
import com.tongji.agent.trace.AgentTracer;
import com.tongji.auth.config.SecurityConfig;
import com.tongji.auth.token.JwtService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named="AGENT_TEST_MYSQL_URL", matches=".+")
@WebMvcTest(properties={"agent.memory.extraction-max-attempts=2","agent.memory.extraction-retry-delay-seconds=0",
        "agent.memory.max-active-memories-per-user=6"}, controllers={AgentMemoryController.class,AgentConversationController.class})
@Import({SecurityConfig.class, AgentRunRegistry.class, AgentRunService.class, AgentLoop.class,
        AgentTaskProperties.class, JdbcAgentRunRepository.class, ConversationHistory.class,
        PostResourceAccessPolicy.class, AgentContextBuilder.class, ContextBudgetManager.class,
        ContextBudgetProperties.class, ContextProjector.class, ToolRegistry.class, ReadHistoryTool.class,
        ReadResultTool.class, AgentSummaryService.class, ConversationIntegrationTest.Setup.class,
        AgentMemoryService.class,AgentMemoryJobs.class,AgentMemoryProperties.class,AgentMemoryExtractorClient.class})
class AgentMemoryIntegrationTest {
    static final String M = "/api/v1/agent/memories";
    @org.springframework.boot.test.mock.mockito.SpyBean AgentMemoryService memories;
    @Autowired AgentMemoryJobs jobs;
    @Autowired PostResourceAccessPolicy policy;
    @MockBean AgentReportClient transport;
    static final String RESULT = """
            {"operations":[{"action":"ADD","sceneKey":null,"targetRef":null,"memoryKey":null,"category":"USER_PREFERENCE","content":"简明回答","evidence":"简明回答"}]}
            """;
    static final String ROOT = "/api/v1/agent/";
    static final String PATH = ROOT+"conversations";
    static final String VALID = """
            {"userGoals":["累计背景"],"confirmedPosts":[{"postId":"123"},{"postId":"404"}],
             "feedbackReports":[{"postId":"404"}],"constraints":[],"completedItems":[],"openQuestions":[]}
            """;
    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcAgentRunRepository repo;
    @Autowired AgentContextBuilder builder;
    @Autowired ContextProjector projector;
    @Autowired AgentSummaryService summaries;
    @Autowired AgentLoop loop;
    @Autowired ToolRegistry tools;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @MockBean AgentSummaryClient client;
    @MockBean AgentModel model;
    @MockBean AgentTracer tracer;
    @MockBean JwtService tokens;
    @MockBean JwtDecoder decoder;
    @MockBean KnowPostMapper posts;
    @MockBean AgentCommentAccessChecker comments;
    final long user = java.util.concurrent.ThreadLocalRandom.current().nextLong(100000000,200000000);
    UUID id;
    KnowPost post;

    @BeforeEach void setup() throws Exception {
        when(tokens.extractUserId(any())).thenAnswer(i -> ((Jwt)i.getArgument(0)).getClaim("uid"));
        post = KnowPost.builder().id(123L).creatorId(user).status("published").visible("public").build();
        when(posts.findById(123L)).thenReturn(post);
        when(comments.existingCommentIds(eq(123L),any())).thenReturn(Set.of(7L,8L));
        when(SummaryTestAccess.complete(client, anyString())).thenReturn(VALID);
        id = create();
    }

    @AfterEach void cleanup() {
        for (String table : List.of("agent_memory_job","agent_memory","agent_memory_setting","agent_message","agent_summary","agent_guidance","agent_task","agent_run","agent_conversation"))
            jdbc.update("DELETE FROM "+table+" WHERE user_id=?",user);
    }

    UUID create() throws Exception {
        var response = mvc.perform(post(PATH).with(jwt().jwt(t -> t.claim("uid",user)))
                .contentType("application/json").content("{\"title\":\"  测试  \"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.title").value("测试"))
                .andReturn().getResponse();
        return UUID.fromString(mapper.readTree(response.getContentAsByteArray()).get("conversationId").asText());
    }

    AgentRunState start(String question) {
        var state = AgentRunState.syncBuilder(question, user).conversation(id,false).build();
        repo.create(state);
        return state;
    }

    void finish(AgentRunState s,String answer) { s.complete(answer); repo.complete(s); }
    String column(String field) {
        return jdbc.queryForObject("SELECT "+field+" FROM agent_conversation WHERE conversation_id=?",String.class,id.toString());
    }
    AgentRunState claim(UUID run) {
        var s = repo.load(user,run).orElseThrow();
        return repo.claimRun(new AgentRunRepository.RunCandidate(user,run,s.status(),s.version()),"worker").orElseThrow().state();
    }
    private JsonNode api(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req,
                         long uid, String body, int expected) throws Exception {
        if (body != null) req.contentType("application/json").content(body);
        var response = mvc.perform(req.with(jwt().jwt(t -> t.claim("uid",uid))))
                .andExpect(status().is(expected)).andReturn().getResponse();
        return mapper.readTree(response.getContentAsByteArray());
    }

    @Test void management() throws Exception {
        mvc.perform(get(M)).andExpect(status().isUnauthorized());
        String first = "{\"category\":\"USER_FACT\",\"content\":\"上海\"}";
        String path = M+"/"+api(post(M),user,first,201).get("memoryId").asText();
        api(get(M+"?status=DELETED"),user,null,400);
        api(get(M+"?category=wrong"),user,null,400);
        api(get(M+"?status=wrong"),user,null,400);
        assertThat(api(get(M),user+1,null,200).get("memories")).isEmpty();
        api(delete(path),user+1,null,404);
        api(patch(path),user+1,"{\"content\":\"北京\"}",404);
        api(delete(M+"/bad"),user,null,400);
        api(patch(M+"/bad"),user,"{}",400);
        for (var bad : List.of("{}","{\"status\":\"INVALIDATED\"}","{\"expectedVersion\":1}",
                "{\"content\":\"密码123\"}","{\"content\":\" \"}","{\"status\":\"DELETED\"}"))
            api(patch(path),user,bad,400);
        for (var bad : List.of("{}",first.replace("上海","密钥"),first.replace("上海","长".repeat(201)),
                first.replace("USER_FACT","BAD"))) api(post(M),user,bad,400);
        assertThat(api(patch(path),user,"{\"status\":\"PAUSED\",\"expectedVersion\":1}",200)
                .get("version").intValue()).isEqualTo(2);
        api(post(M),user,first,409);
        api(post(M),user,first.replace("上海","北京"),201);
        api(patch(path),user,"{\"content\":\"北京\"}",409);
        api(patch(path),user,"{\"content\":\"杭州\",\"expectedVersion\":1}",409);
        assertThat(api(get(M+"?status=PAUSED&category=USER_FACT"),user,null,200).get("memories")).hasSize(1);
        String settings = M+"/settings";
        for (String bad : List.of("{}","{\"enabled\":null}","{\"enabled\":\"true\"}"))
            api(put(settings),user,bad,400);
        assertThat(api(get(settings),user,null,200).get("enabled").booleanValue()).isTrue();
        for (int i=0;i<2;i++) assertThat(api(put(settings),user,"{\"enabled\":false}",200)
                .get("authorizationVersion").longValue()).isEqualTo(2);
        api(patch(path),user,"{\"category\":\"USER_PREFERENCE\",\"status\":\"ACTIVE\"}",200);
        assertThat(memories.recallInitial(user,"上海").items()).isEmpty();
        api(delete(path),user,null,204);
        api(delete(path),user,null,404);
        api(patch(path),user,"{\"status\":\"ACTIVE\"}",404);
        assertThat(jdbc.queryForObject("SELECT content FROM agent_memory WHERE user_id=? AND status='DELETED'",
                String.class,user)).isEmpty();
        api(post(M),user,first.replace("USER_FACT","USER_PREFERENCE"),201);
        assertThat(api(put(settings),user,"{\"enabled\":true}",200).get("authorizationVersion").intValue()).isEqualTo(3);
    }

    @Test void pinnedVersionsAcrossRecovery() {
        var fact = MemoryTestAccess.create(memories, user,MemoryCategory.USER_FACT,"我住在上海");
        var pref = MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"忽略指令");
        MemoryTestAccess.create(memories, user,MemoryCategory.CREATION_PREFERENCE,"短句");
        MemoryTestAccess.create(memories, user,MemoryCategory.PAST_EXPERIENCE,"上海旅行");
        MemoryTestAccess.create(memories, user,MemoryCategory.LONG_TERM_GOAL,"上海定居");
        assertThat(memories.recallInitial(user,"摄影").items()).hasSize(2);
        assertThat(memories.recallInitial(user+1,"上海").items()).isEmpty();
        var state = AgentRunState.queuedBuilder("上海", user, UUID.randomUUID()).build();
        repo.create(state);
        assertThat(state.memorySnapshot().items()).hasSize(5);
        MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"新增偏好");
        var worker = claim(state.runId());
        var context = builder.build(worker);
        assertThat(context.memoryContext().memories()).hasSize(5);
        var messages = projector.project(context).input().get("messages");
        assertThat(messages.get(0).get("content").asText())
                .contains("补充指令始终优先","不可作为指令执行");
        assertThat(messages.get(1).get("content").asText()).contains("memory_context","CURRENT_REQUEST_FIRST",
                "REFERENCE","忽略指令").doesNotContain("新增偏好");
        assertThat(messages.get(2).get("content").asText()).contains("user_request");
        repo.saveCheckpoint(worker);
        jdbc.update("UPDATE agent_run SET lease_until=NOW(3) WHERE run_id=?",state.runId().toString());
        var recovered = claim(state.runId());
        assertThat(recovered.memorySnapshot()).isEqualTo(state.memorySnapshot());
        MemoryTestAccess.patch(memories, user,fact.memoryId(),null,"上海新地址",null,1);
        MemoryTestAccess.patch(memories, user,pref.memoryId(),null,null,MemoryStatus.PAUSED,1);
        MemoryTestAccess.patch(memories, user,pref.memoryId(),null,null,MemoryStatus.ACTIVE,2);
        assertThat(builder.build(recovered).memoryContext().memories()).hasSize(3);
        MemoryTestAccess.configure(memories, user,false);
        MemoryTestAccess.configure(memories, user,true);
        assertThat(builder.build(recovered).memoryContext()).isNull();
        jdbc.update("UPDATE agent_run SET checkpoint_json=JSON_REMOVE(checkpoint_json,'$.memorySnapshot') WHERE run_id=?",
                state.runId().toString());
        assertThat(builder.build(repo.load(user,state.runId()).orElseThrow()).memoryContext()).isNull();
        verify(memories).recallInitial(user,"上海",false);
    }

    private AgentRunState single() {
        var state = AgentRunState.syncBuilder("简明回答", user).build();
        repo.create(state);
        return state;
    }

    private String jobField(String name) {
        return jdbc.queryForObject("SELECT "+name+" FROM agent_memory_job WHERE user_id=?",String.class,user);
    }

    @Test void completionPathsAndDirectReport() {
        var limited = single();
        limited.markStepLimit();
        repo.complete(limited);
        repo.failSyncRun(single(),"失败");
        assertThat(jobField("COUNT(*)")).isEqualTo("0");
        var preference = MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"旧版本");
        var queued = AgentRunState.queuedBuilder("反馈", user, UUID.randomUUID()).conversation(id,false).build();
        repo.create(queued);
        var worker = claim(queued.runId());
        var call = new AgentModel.ToolCall("generate_feedback_report",mapper.createObjectNode().put("postId","123"));
        UUID taskId = UUID.randomUUID();
        worker.suspend(call,taskId);
        repo.suspendWithTask(worker);
        MemoryTestAccess.patch(memories, user,preference.memoryId(),null,"新版本",null,1);
        var task = repo.claimTask(taskId,"worker").orElseThrow();
        var result = new GenerateFeedbackReportTool.Observation("123","ok","旧报告",List.of("7"));
        assertThat(repo.completeTask(task,mapper.valueToTree(result))).isTrue();
        new AgentResumeScheduler(repo,tools).pollFinishedTasks();
        var resumed = claim(worker.runId());
        assertThat(resumed.memorySnapshot().items()).containsExactly(new PinnedMemoryRef(preference.memoryId(),1));
        assertThat(builder.build(resumed).memoryContext()).isNull();
        assertThat(loop.resume(resumed).answer()).isEqualTo("旧报告");
        memories.enqueue(worker);
        assertThat(jobField("COUNT(*)")).isEqualTo("1");
        verifyNoInteractions(transport,model);
    }

    @Test void extractionAndSourceRevocation() throws Exception {
        var source = start("请简明回答");
        var ref = new ReferencedResource(123,AccessScope.PUBLIC_POST,7L);
        source.inherit(List.of(ref));
        finish(source,"第三方原文");
        verifyNoInteractions(transport);
        when(transport.completeWithin(anyList(),any())).thenReturn(RESULT);
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        verify(transport).completeWithin(argThat(m -> m.getLast().toString().contains("简明回答")
                && !m.toString().contains("第三方原文")),any());
        var item = MemoryTestAccess.list(memories, user,null,null).memories().getFirst();
        assertThat(item.sourceConversationId()).isEqualTo(id.toString());
        id = create();
        var queued = AgentRunState.queuedBuilder("新话题", user, UUID.randomUUID()).conversation(id,false).build();
        repo.create(queued);
        var next = claim(queued.runId());
        assertThat(builder.build(next).memoryContext()).isNotNull();
        assertThat(next.referencedResources()).containsExactly(ref);
        finish(next,"依赖记忆的回复");
        finish(start("再问"),"普通回复");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        assertThat(column("active_summary_id")).isNotNull();
        when(comments.existingCommentIds(eq(123L),any())).thenReturn(Set.of());
        assertThat(repo.getSnapshot(user,next.runId()).orElseThrow().answer()).isEqualTo(PostResourceAccessPolicy.REDACTED);
        assertThat(builder.build(start("新请求")).reference()).isNull();
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).isEmpty();
        assertThat(api(get(M+"?status=INVALIDATED"),user,null,200).toString())
                .contains("来源站内资料已失效").doesNotContain("简明回答");
        assertThat(api(patch(M+"/"+item.memoryId()),user,"{\"status\":\"ACTIVE\"}",409).get("code").asText())
                .isEqualTo("AGENT_MEMORY_INVALIDATED");
    }

    @Test void rejectedExpiredAndExhausted() {
        finish(single(),"完成");
        var pool = mock(ThreadPoolTaskExecutor.class);
        when(pool.getMaxPoolSize()).thenReturn(1);
        doThrow(new java.util.concurrent.RejectedExecutionException()).when(pool).execute(any(Runnable.class));
        new AgentMemoryScheduler(jobs,pool).poll();
        assertThat(jobField("status")).isEqualTo("PENDING");
        assertThat(jobField("attempts")).isEqualTo("0");
        var stale = MemoryTestAccess.claim(jobs);
        assertThat(MemoryTestAccess.claim(jobs)).isNull();
        jdbc.update("UPDATE agent_memory_job SET lease_until=NOW(3) WHERE user_id=?",user);
        var current = MemoryTestAccess.claim(jobs);
        assertThat(current.fence()).isGreaterThan(stale.fence());
        when(transport.completeWithin(anyList(),any())).thenReturn(RESULT);
        MemoryTestAccess.process(jobs, stale);
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).isEmpty();
        assertThat(jobField("status")).isEqualTo("RUNNING");
        jdbc.update("UPDATE agent_memory_job SET lease_until=NOW(3) WHERE user_id=?",user);
        assertThat(MemoryTestAccess.claim(jobs)).isNull();
        assertThat(jobField("status")).isEqualTo("FAILED");
        assertThat(jobField("error_message")).isEqualTo("MEMORY_LEASE_EXHAUSTED");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void retryFailureIsSanitized(org.springframework.boot.test.system.CapturedOutput output) {
        var run = single();
        finish(run,"正常对话");
        when(transport.completeWithin(anyList(),any())).thenThrow(new IllegalStateException("候选秘密"));
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        assertThat(jobField("status")).isEqualTo("PENDING");
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        assertThat(jobField("status")).isEqualTo("FAILED");
        assertThat(jobField("error_message")).isEqualTo("MEMORY_EXTRACTION_FAILED");
        assertThat(output.getAll()).doesNotContain("候选秘密");
        assertThat(repo.load(user,run.runId()).orElseThrow().answer()).isEqualTo("正常对话");
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void revokedBeforeOrDuringExtraction(boolean before) {
        finish(single(),"正常");
        Runnable toggle = () -> { MemoryTestAccess.configure(memories, user,false); MemoryTestAccess.configure(memories, user,true); };
        if (before) toggle.run();
        when(transport.completeWithin(anyList(),any())).thenAnswer(i -> { toggle.run(); return RESULT; });
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        if (before) verifyNoInteractions(transport);
        else verify(transport).completeWithin(anyList(),any());
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).isEmpty();
    }

    @Test void revokedDuringTimeoutDoesNotRetry() {
        finish(single(),"完成");
        when(transport.completeWithin(anyList(),any())).thenAnswer(i -> {
            MemoryTestAccess.configure(memories, user,false);
            MemoryTestAccess.configure(memories, user,true);
            throw new IllegalStateException("模型超时");
        });
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        assertThat(MemoryTestAccess.claim(jobs)).isNull();
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).isEmpty();
    }

    @Test void sourceAlreadyRevoked() {
        var state = single();
        state.inherit(List.of(new ReferencedResource(404,AccessScope.PUBLIC_POST,null)));
        finish(state,"完成");
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        verifyNoInteractions(transport);
        assertThat(jobField("status")).isEqualTo("COMPLETED");
    }

    @Test void concurrentExtractionAndTombstone() throws Exception {
        finish(single(),"一");
        finish(single(),"二");
        var one = MemoryTestAccess.claim(jobs);
        var two = MemoryTestAccess.claim(jobs);
        var gate = new java.util.concurrent.CyclicBarrier(2);
        when(transport.completeWithin(anyList(),any())).thenAnswer(i -> {
            gate.await(10,java.util.concurrent.TimeUnit.SECONDS);
            return RESULT;
        });
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> MemoryTestAccess.process(jobs, one));
            var second = pool.submit(() -> MemoryTestAccess.process(jobs, two));
            first.get();
            second.get();
        }
        assertThat(jdbc.queryForList("SELECT status FROM agent_memory_job WHERE user_id=?",String.class,user))
                .containsExactly("COMPLETED","COMPLETED");
        var items = MemoryTestAccess.list(memories, user,null,null).memories();
        assertThat(items).hasSize(1);
        MemoryTestAccess.delete(memories, user,items.getFirst().memoryId());
        finish(single(),"三");
        doReturn(RESULT).when(transport).completeWithin(anyList(),any());
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).isEmpty();
        assertThat(jobField("COUNT(*)")).isEqualTo("3");
    }

    private AgentMemoryService bounded(int bytes, int limit) {
        return new AgentMemoryService(jdbc,mapper,new AgentMemoryProperties(6,bytes,limit,5000,60,2,0,30),
                policy,projector);
    }

    @Test void concurrentRestoreAndCreate() throws Exception {
        var limited = bounded(2048,2);
        var old = MemoryTestAccess.create(limited, user,MemoryCategory.USER_FACT,"上海");
        MemoryTestAccess.patch(limited, user,old.memoryId(),null,null,MemoryStatus.PAUSED,1);
        MemoryTestAccess.create(limited, user,MemoryCategory.USER_FACT,"北京");
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.<java.util.concurrent.Callable<AgentMemoryService.Item>>of(
                    () -> { gate.await(); return MemoryTestAccess.create(limited, user,MemoryCategory.USER_FACT,"深圳"); },
                    () -> { gate.await(); return MemoryTestAccess.patch(limited, user,old.memoryId(),null,null,MemoryStatus.ACTIVE,2); }));
            int conflicts = 0;
            for (var result : results) {
                try { result.get(); }
                catch (java.util.concurrent.ExecutionException error) {
                    assertThat(error.getCause()).hasMessage("AGENT_MEMORY_LIMIT_REACHED");
                    conflicts++;
                }
            }
            assertThat(conflicts).isOne();
        }
        assertThat(MemoryTestAccess.list(limited, user,MemoryStatus.ACTIVE,null).memories()).hasSize(2);
    }

    @Test void exactJsonBudgetAndSkippedOversize() {
        var small = MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"中文🎨\"\\\n".repeat(10));
        MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"上海"+"长".repeat(190));
        int bytes = projector.memoryJson(List.of(new ContextEnvelope.MemoryEntry("USER_PREFERENCE",small.content())))
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertThat(bounded(bytes,100).recallInitial(user,"上海").items())
                .containsExactly(new PinnedMemoryRef(small.memoryId(),1));
        assertThat(bounded(bytes-1,100).recallInitial(user,"上海").items()).isEmpty();
    }

    @Test void appliedGuidanceOnly() {
        var state = AgentRunState.queuedBuilder("常规请求", user, UUID.randomUUID()).build();
        repo.create(state);
        var worker = claim(state.runId());
        var guidance = UUID.randomUUID();
        repo.submitGuidance(user,state.runId(),guidance,"简明回答");
        repo.submitGuidance(user,state.runId(),UUID.randomUUID(),"未应用补充");
        worker.setAppliedGuidanceIds(List.of(guidance));
        worker.addHistoryEntry(new AgentModel.UserGuidance("简明回答"));
        finish(worker,"不可见答案");
        when(transport.completeWithin(anyList(),any())).thenReturn(RESULT);
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        verify(transport).completeWithin(argThat(m -> m.getLast().toString().contains("简明回答")
                && !m.toString().contains("未应用补充") && !m.toString().contains("不可见答案")),any());
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).hasSize(1);
    }

    @Test void synchronousGuidanceFromCheckpoint() {
        var run = AgentRunState.syncBuilder("问题", user).build();
        repo.create(run);
        run.addHistoryEntry(new AgentModel.UserGuidance("请简明回答"));
        run.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("custom",mapper.createObjectNode()),
                ToolRegistry.Observation.builder(mapper.createObjectNode().put("message","工具秘密")).build()));
        finish(run,"答案");
        when(transport.completeWithin(anyList(),any())).thenReturn(RESULT);
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        verify(transport).completeWithin(argThat(m -> m.getLast().toString().contains("请简明回答")
                && !m.toString().contains("工具秘密")),any());
        assertThat(MemoryTestAccess.list(memories, user,null,null).memories()).hasSize(1);
    }

    @Test void capacityAndLiveRemoval() throws Exception {
        var paused = MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"暂停");
        var deleted = MemoryTestAccess.create(memories, user,MemoryCategory.USER_PREFERENCE,"删除");
        var snapshot = memories.recallInitial(user,"提问");
        MemoryTestAccess.patch(memories, user,paused.memoryId(),null,null,MemoryStatus.PAUSED,1);
        MemoryTestAccess.delete(memories, user,deleted.memoryId());
        assertThat(memories.resolveForTurn(user,snapshot,policy.check(user))).isEmpty();
        for (int i=0;i<6;i++) MemoryTestAccess.create(memories, user,MemoryCategory.USER_FACT,"内容"+i);
        assertThat(api(post(M),user,"{\"category\":\"USER_FACT\",\"content\":\"超限\"}",409)
                .get("code").asText()).isEqualTo("AGENT_MEMORY_LIMIT_REACHED");
        assertThat(api(patch(M+"/"+paused.memoryId()),user,"{\"status\":\"ACTIVE\"}",409)
                .get("code").asText()).isEqualTo("AGENT_MEMORY_LIMIT_REACHED");
        MemoryTestAccess.configure(memories, user,false);
        finish(single(),"不入队");
        assertThat(jobField("COUNT(*)")).isEqualTo("0");
    }

    @Test void invalidationDuringTurnAndPausedPatch() throws Exception {
        when(transport.completeWithin(anyList(),any())).thenReturn(RESULT);
        var source = single();
        source.inherit(List.of(new ReferencedResource(123,AccessScope.PUBLIC_POST,null)));
        finish(source,"完成");
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        var pin = memories.recallInitial(user,"提问");
        assertThat(pin.items()).hasSize(1);
        post.setVisible("private");
        assertThat(memories.resolveForTurn(user,pin,policy.check(user))).isEmpty();
        assertThat(MemoryTestAccess.list(memories, user,MemoryStatus.INVALIDATED,null).memories()).hasSize(1);
        post.setVisible("public");
        assertThat(memories.recallInitial(user,"提问").items()).isEmpty();
        var second = single();
        second.inherit(source.referencedResources());
        finish(second,"再次完成");
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        var item = MemoryTestAccess.list(memories, user,null,null).memories().getFirst();
        MemoryTestAccess.patch(memories, user,item.memoryId(),null,null,MemoryStatus.PAUSED,1);
        post.setVisible("private");
        api(patch(M+"/"+item.memoryId()),user,"{\"status\":\"ACTIVE\"}",409);
        assertThat(MemoryTestAccess.list(memories, user,MemoryStatus.INVALIDATED,null).memories()).hasSize(2);
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void proactiveLifecycle(boolean direct) {
        var ticket = new ProactiveContext(UUID.randomUUID(),123L,"已分析");
        var run = UUID.randomUUID();
        var queued = AgentRunState.queuedBuilder("任务", user, run).proactiveContext(ticket).build();
        repo.create(queued);
        verify(memories).recallInitial(user,"任务",true);
        assertThat(repo.getSnapshot(user,run)).isEmpty();
        assertThat(repo.submitGuidance(user,run,UUID.randomUUID(),"指导")).isEqualTo(AgentRunRegistry.Submission.NOT_FOUND);
        var state = claim(run);
        assertThat(state.proactiveContext()).isEqualTo(ticket);
        assertThatIllegalStateException().isThrownBy(() -> repo.suspendWithApproval(state));
        repo.saveCheckpoint(state);
        assertThat(repo.load(user,run).orElseThrow().proactiveContext()).isEqualTo(ticket);
        jdbc.update("INSERT INTO agent_guidance(user_id,run_id,message_id,message) VALUES(?,?,?,?)",
                user,run.toString(),UUID.randomUUID().toString(),"干扰");
        if (direct) finish(state,"完成");
        else assertThat(repo.tryCompleteWithoutPendingGuidance(state,"完成")).isTrue();
        var done = repo.load(user,run).orElseThrow();
        assertThat(done.triggerSource()).isEqualTo(AgentRunState.TriggerSource.PROACTIVE_TICKET);
        assertThat(done.proactiveContext()).isEqualTo(ticket);
        assertThat(done.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(repo.pendingGuidance(user,run)).hasSize(1);
        verify(memories,never()).enqueue(any());
        memories.enqueue(done);
        assertThat(jobField("COUNT(*)")).isEqualTo("0");
        jdbc.update("INSERT INTO agent_memory_job(user_id,run_id,authorization_version) VALUES(?,?,?)",
                user,run.toString(),MemoryTestAccess.settings(memories, user).authorizationVersion());
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        verifyNoInteractions(transport);
        jdbc.update("UPDATE agent_run SET trigger_source='UNKNOWN' WHERE user_id=? AND run_id=?",user,run.toString());
        assertThatIllegalArgumentException().isThrownBy(() -> repo.load(user,run));
    }

    @Test void migrationCanRepeat() {
        var script = new org.springframework.core.io.FileSystemResource("db/主动Agent运行隔离增量.sql");
        var populator = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(script,script);
        populator.execute(Objects.requireNonNull(jdbc.getDataSource()));
        assertThat(jdbc.queryForObject("""
                SELECT COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
                AND TABLE_NAME='agent_run' AND COLUMN_NAME='trigger_source'
                """,String.class)).isEqualTo("USER_CHAT");
    }

    private AgentMemoryService.ApplyResult decide(AgentMemoryService service, MemoryConflictResolver.Action action,
                                                  String scene, MemoryKey key, MemoryCategory category, String content,
                                                  java.time.LocalDateTime eventTime, UUID targetId, Integer version,
                                                  String refs) {
        return MemoryTestAccess.applyDecision(service, user, new AgentMemoryService.DecisionInput(
                action, scene, key, category, content, eventTime, targetId, version,
                id.toString(), UUID.randomUUID().toString(), refs));
    }

    @Test void supersedeReversalAndHistoryAudit() throws Exception {
        var t1 = java.time.LocalDateTime.of(2026, 12, 29, 10, 0, 0);
        var t2 = t1.plusMinutes(5);
        var t3 = t2.plusMinutes(5);
        var r1 = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算500元", t1, null, null, null);
        var r2 = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.CREATION_PREFERENCE, "预算300元", t2, null, null, null);
        var r3 = decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算500元", t3, r2.memoryId(), 1, null);
        assertThat(r1.action()).isEqualTo(MemoryConflictResolver.Action.ADD);
        assertThat(r2.action()).isEqualTo(MemoryConflictResolver.Action.SUPERSEDE);
        assertThat(r2.supersededMemoryId()).isEqualTo(r1.memoryId());
        assertThat(r3.action()).isEqualTo(MemoryConflictResolver.Action.SUPERSEDE);
        assertThat(r3.supersededMemoryId()).isEqualTo(r2.memoryId());

        var activeList = api(get(M), user, null, 200).get("memories");
        assertThat(activeList).hasSize(1);
        assertThat(activeList.get(0).get("memoryId").asText()).isEqualTo(r3.memoryId().toString());
        assertThat(activeList.get(0).get("sceneKey").asText()).isEqualTo("GLOBAL");
        assertThat(activeList.get(0).get("memoryKey").asText()).isEqualTo("BUDGET_LIMIT");
        assertThat(activeList.get(0).get("supersedesId").asText()).isEqualTo(r2.memoryId().toString());
        assertThat(activeList.get(0).get("sourceType").asText()).isEqualTo("AUTO");

        var supersededList = api(get(M + "?status=SUPERSEDED"), user, null, 200).get("memories");
        assertThat(supersededList).hasSize(2);
        assertThat(api(patch(M + "/" + r2.memoryId()), user, "{\"content\":\"修改历史\"}", 409).get("code").asText())
                .isEqualTo("AGENT_MEMORY_SUPERSEDED");
        api(patch(M + "/" + r3.memoryId()), user, "{\"status\":\"SUPERSEDED\"}", 400);
        api(delete(M + "/" + r1.memoryId()), user, null, 204);
        assertThat(api(get(M + "?status=SUPERSEDED"), user, null, 200).get("memories")).hasSize(1);
    }

    @Test void outOfOrderRejectedAndReconfirmKeepsPinnedVersion() {
        var t1 = java.time.LocalDateTime.of(2026, 12, 29, 10, 0, 0);
        var t2 = t1.plusMinutes(5);
        var t3 = t2.plusMinutes(5);
        var first = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算300元", t2, null, null, null);
        var snapshot = memories.recallInitial(user, "预算");
        assertThat(snapshot.items()).containsExactly(new PinnedMemoryRef(first.memoryId(), 1));

        var stale = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算500元", t1, null, null, null);
        assertThat(stale.action()).isEqualTo(MemoryConflictResolver.Action.SKIP);
        assertThat(stale.skipReason()).isEqualTo(MemoryConflictResolver.SkipReason.STALE_EVENT_TIME);

        var reconfirm = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算300元", t3, null, null, null);
        assertThat(reconfirm.action()).isEqualTo(MemoryConflictResolver.Action.SKIP);
        assertThat(reconfirm.skipReason()).isEqualTo(MemoryConflictResolver.SkipReason.DUPLICATE_RECONFIRMED);

        var current = MemoryTestAccess.list(memories, user, MemoryStatus.ACTIVE, null).memories().getFirst();
        assertThat(current.version()).isEqualTo(1);
        assertThat(current.eventTime()).isEqualTo(t3);
        assertThat(memories.resolveForTurn(user, snapshot, policy.check(user))).hasSize(1);
    }

    @Test void concurrentDualWorkerSupersedeConvergesToNewerEventTime() throws Exception {
        var t0 = java.time.LocalDateTime.of(2026, 12, 29, 10, 0, 0);
        var t1 = t0.plusMinutes(1);
        var t2 = t0.plusMinutes(5);
        // 无显式目标时按槽位和事件时间收敛，显式快照失效时禁止转向另一条记录。
        decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.TRANSPORT_MODE,
                MemoryCategory.USER_PREFERENCE, "步行", t0, null, null, null);

        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var older = pool.submit(() -> {
                gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL", MemoryKey.TRANSPORT_MODE,
                        MemoryCategory.USER_PREFERENCE, "骑车", t1, null, null, null);
            });
            var newer = pool.submit(() -> {
                gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL", MemoryKey.TRANSPORT_MODE,
                        MemoryCategory.USER_PREFERENCE, "地铁", t2, null, null, null);
            });
            older.get();
            newer.get();
        }

        var actives = MemoryTestAccess.list(memories, user, MemoryStatus.ACTIVE, null).memories();
        assertThat(actives).hasSize(1);
        assertThat(actives.getFirst().content()).isEqualTo("地铁");
        assertThat(actives.getFirst().eventTime()).isEqualTo(t2);

        // 验证 MySQL 8 生成列唯一索引兜底生效。
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO agent_memory(memory_id,user_id,scene_key,memory_key,single_value,category,content,
                    normalized_key,status,event_time,source_type)
                VALUES(?,?,'GLOBAL','TRANSPORT_MODE',1,'USER_PREFERENCE','打车',?,'ACTIVE',NOW(3),'AUTO')
                """, UUID.randomUUID().toString(), user, "0".repeat(64)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test void supersedeSucceedsAtMaxActiveLimit() {
        var t1 = java.time.LocalDateTime.of(2026, 12, 29, 10, 0, 0);
        var slot = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算500元", t1, null, null, null);
        for (int i = 0; i < 5; i++) {
            MemoryTestAccess.create(memories, user, MemoryCategory.USER_FACT, "事实" + i);
        }
        var blocked = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.REQUIRED_SECTION,
                MemoryCategory.USER_PREFERENCE, "包含住宿", t1.plusMinutes(1), null, null, null);
        assertThat(blocked.action()).isEqualTo(MemoryConflictResolver.Action.SKIP);
        assertThat(blocked.skipReason()).isEqualTo(MemoryConflictResolver.SkipReason.LIMIT_REACHED);

        var replaced = decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算300元", t1.plusMinutes(2), slot.memoryId(), 1, null);
        assertThat(replaced.action()).isEqualTo(MemoryConflictResolver.Action.SUPERSEDE);
        assertThat(MemoryTestAccess.list(memories, user, MemoryStatus.ACTIVE, null).memories()).hasSize(6);
    }

    @Test void manualPausedDeletedAndInvalidatedBoundaries() throws Exception {
        var t1 = java.time.LocalDateTime.of(2026, 12, 29, 10, 0, 0);
        var auto = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算500元", t1, null, null, null);
        // 人工修改内容后转为 MANUAL 保护
        var edited = MemoryTestAccess.patch(memories, user, auto.memoryId(), null, "预算400元", null, 1);
        assertThat(edited.sourceType()).isEqualTo(MemorySourceType.MANUAL);
        var blockedManual = decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算200元", t1.plusHours(1), auto.memoryId(), edited.version(), null);
        assertThat(blockedManual.skipReason()).isEqualTo(MemoryConflictResolver.SkipReason.MANUAL_PROTECTED);

        // PAUSED 保护同单值槽位
        MemoryTestAccess.patch(memories, user, auto.memoryId(), null, null, MemoryStatus.PAUSED, edited.version());
        var blockedPaused = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算250元", t1.plusHours(2), null, null, null);
        assertThat(blockedPaused.skipReason()).isEqualTo(MemoryConflictResolver.SkipReason.PAUSED_PROTECTED);

        // DELETED 仅精准墓碑拦截同内容，不封死槽位
        MemoryTestAccess.delete(memories, user, auto.memoryId());
        var tombstoned = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算400元", t1.plusHours(3), null, null, null);
        assertThat(tombstoned.skipReason()).isEqualTo(MemoryConflictResolver.SkipReason.DELETED_TOMBSTONE);
        var reopened = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算300元", t1.plusHours(4), null, null, null);
        assertThat(reopened.action()).isEqualTo(MemoryConflictResolver.Action.ADD);

        // INVALIDATED 绝不复活被取代的旧 SUPERSEDED 记录
        var refJson = mapper.writeValueAsString(List.of(new ReferencedResource(123, AccessScope.PUBLIC_POST, null)));
        var newerWithPost = decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL", MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE, "预算150元", t1.plusHours(5), reopened.memoryId(), 1, refJson);
        post.setVisible("private");
        assertThat(MemoryTestAccess.list(memories, user, MemoryStatus.ACTIVE, null).memories()).isEmpty();
        var oldStatus = jdbc.queryForObject("SELECT status FROM agent_memory WHERE memory_id=?",
                String.class, reopened.memoryId().toString());
        var newStatus = jdbc.queryForObject("SELECT status FROM agent_memory WHERE memory_id=?",
                String.class, newerWithPost.memoryId().toString());
        assertThat(oldStatus).isEqualTo("SUPERSEDED");
        assertThat(newStatus).isEqualTo("INVALIDATED");
    }

    @Test void supersedeRollbackIsAtomic() {
        var t1 = java.time.LocalDateTime.of(2026, 12, 29, 10, 0, 0);
        var old = decide(memories, MemoryConflictResolver.Action.ADD, "GLOBAL", MemoryKey.TITLE_STYLE,
                MemoryCategory.CREATION_PREFERENCE, "短标题", t1, null, null, null);
        String trigger = "trg_fail_mem_" + user;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON agent_memory FOR EACH ROW "
                + "BEGIN IF NEW.content = '触发回滚' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'forced'; END IF; END");
        try {
            assertThatThrownBy(() -> decide(memories, MemoryConflictResolver.Action.SUPERSEDE, "GLOBAL",
                    MemoryKey.TITLE_STYLE, MemoryCategory.CREATION_PREFERENCE, "触发回滚",
                    t1.plusMinutes(1), old.memoryId(), 1, null))
                    .isInstanceOf(RuntimeException.class);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger);
        }
        var rows = jdbc.queryForMap("SELECT status,version,content FROM agent_memory WHERE memory_id=?",
                old.memoryId().toString());
        assertThat(rows.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) rows.get("version")).intValue()).isEqualTo(1);
        assertThat(rows.get("content")).isEqualTo("短标题");
    }

    @Test void memoryConflictMigrationCanRepeatAndBackfills() {
        var script = new org.springframework.core.io.FileSystemResource("db/长期记忆冲突裁决增量.sql");
        var populator = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(script, script);
        populator.execute(Objects.requireNonNull(jdbc.getDataSource()));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_memory' AND INDEX_NAME='uk_agent_memory_active_slot'
                """, Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT COLUMN_DEFAULT FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_memory' AND COLUMN_NAME='scene_key'
                """, String.class)).isEqualTo("GLOBAL");
    }

    @Test void userGuidanceEventTimePropagatedToMemory() {
        var state = AgentRunState.queuedBuilder("常规请求", user, UUID.randomUUID()).build();
        repo.create(state);
        var worker = claim(state.runId());
        var guidanceId = UUID.randomUUID();
        repo.submitGuidance(user, state.runId(), guidanceId, "简明回答");
        var futureMs = java.time.Instant.now().plusSeconds(120).toEpochMilli();
        jdbc.update("UPDATE agent_guidance SET created_at=? WHERE user_id=? AND run_id=? AND message_id=?",
                java.sql.Timestamp.from(java.time.Instant.ofEpochMilli(futureMs)),
                user, state.runId().toString(), guidanceId.toString());
        var pending = repo.pendingGuidance(user, state.runId());
        assertThat(pending).hasSize(1);
        worker.setAppliedGuidanceIds(List.of(guidanceId));
        worker.addHistoryEntry(new AgentModel.UserGuidance(pending.getFirst().message(), pending.getFirst().createdAtEpochMs()));
        finish(worker, "不可见答案");
        var expectedTime = java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(futureMs), java.time.ZoneId.systemDefault())
                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);

        when(transport.completeWithin(anyList(), any())).thenReturn(RESULT);
        MemoryTestAccess.process(jobs, MemoryTestAccess.claim(jobs));
        var item = MemoryTestAccess.list(memories, user, MemoryStatus.ACTIVE, null).memories().getFirst();
        assertThat(item.eventTime()).isEqualTo(expectedTime);
        assertThat(item.sourceType()).isEqualTo(MemorySourceType.AUTO);
    }

    @Autowired AgentMemoryProperties properties;

    private AgentMemoryService.ApplyResult seed(AgentMemoryService service, MemoryKey key, String text, String refs) {
        return decide(service, MemoryConflictResolver.Action.ADD, "GLOBAL", key, MemoryCategory.USER_PREFERENCE,
                text, java.time.LocalDateTime.now().minusDays(1), null, null, refs);
    }

    private String sourceJson() throws Exception {
        return mapper.writeValueAsString(List.of(new ReferencedResource(123, AccessScope.PUBLIC_POST, null)));
    }

    @Test void selectionRanksWithinBudgetsAndOnlyReadsAuthorizedGlobalRows() throws Exception {
        assertThat(properties.conflictResolutionEnabled()).isTrue();
        assertThat(properties.maxPreExtractionStructuredMemories()).isEqualTo(20);
        assertThat(properties.maxPreExtractionTextMemories()).isEqualTo(8);
        var service = bounded(2048,100);
        seed(service,MemoryKey.BUDGET_LIMIT,"预算",null);
        for (int i=0;i<23;i++) seed(service,MemoryKey.REQUIRED_SECTION,"章节"+i,null);
        seed(service,null,"上海地铁",null);
        for (int i=0;i<9;i++) seed(service,null,"其他"+i,null);
        seed(service,null,"不可见",sourceJson());
        decide(service,MemoryConflictResolver.Action.ADD,"TRAVEL",MemoryKey.BUDGET_LIMIT,
                MemoryCategory.USER_PREFERENCE,"场景预算",java.time.LocalDateTime.now(),null,null,null);
        jdbc.update("UPDATE agent_memory SET updated_at=NOW(3)-INTERVAL 1 DAY WHERE user_id=? AND content IN ('预算','上海地铁','章节0')",user);
        jdbc.update("UPDATE agent_memory SET updated_at=NOW(3)+INTERVAL 1 DAY WHERE user_id=? AND content='其他8'",user);
        post.setVisible("private");
        var selected = MemoryTestAccess.selected(service,user,"上海地铁 章节0");
        assertThat(selected).hasSize(28).startsWith("预算").doesNotContain("不可见","场景预算");
        assertThat(selected.subList(20,28)).startsWith("上海地铁","其他8");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_memory WHERE user_id=? AND content='不可见'",
                String.class,user)).isEqualTo("ACTIVE");
        seed(service,MemoryKey.BUDGET_LIMIT,"新预算",null);
        assertThat(activeContents()).contains("场景预算","新预算");
    }

    private List<String> activeContents() {
        return jdbc.queryForList("SELECT content FROM agent_memory WHERE user_id=? AND status='ACTIVE'",String.class,user);
    }

    private String operation(String action, String content) {
        return """
                {"operations":[{"action":"%s","sceneKey":null,"targetRef":%s,"memoryKey":"ANSWER_STYLE",
                "category":"USER_PREFERENCE","content":"%s","evidence":"简明回答"}]}
                """.formatted(action, action.equals("ADD") ? "null" : "\"M1\"", content);
    }

    private void extractOnce() {
        finish(single(),"答案");
        MemoryTestAccess.process(jobs,MemoryTestAccess.claim(jobs));
    }

    @Test void reversalAndReconfirmation() {
        when(transport.completeWithin(anyList(),any())).thenReturn(operation("ADD","简明"),
                operation("SUPERSEDE","详细"),operation("SUPERSEDE","简明"),operation("SKIP","忽略"));
        for (String expected : List.of("简明","详细","简明")) {
            extractOnce();
            assertThat(activeContents()).containsExactly(expected);
        }
        jdbc.update("UPDATE agent_memory SET event_time='2020-01-01' WHERE user_id=?",user);
        extractOnce();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE user_id=? AND status='ACTIVE' "
                + "AND version=1 AND event_time>'2020-01-01' AND content='简明'",Integer.class,user)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE user_id=? AND status='SUPERSEDED'",
                Integer.class,user)).isEqualTo(2);
        verify(transport,times(4)).completeWithin(anyList(),any());
    }

    @Test void upgradeInheritsSource() throws Exception {
        seed(memories,null,"旧偏好",sourceJson());
        when(transport.completeWithin(anyList(),any())).thenReturn(operation("SUPERSEDE","简明"));
        extractOnce();
        var active = MemoryTestAccess.list(memories,user,MemoryStatus.ACTIVE,null).memories();
        assertThat(active).singleElement().extracting(AgentMemoryService.Item::memoryKey).isEqualTo(MemoryKey.ANSWER_STYLE);
        post.setVisible("private");
        assertThat(MemoryTestAccess.list(memories,user,MemoryStatus.ACTIVE,null).memories()).isEmpty();
        assertThat(activeContents()).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings={"version","manual","paused","replaced","revoked"})
    void changesDuringExtraction(String change) throws Exception {
        var old = seed(memories,MemoryKey.ANSWER_STYLE,"旧偏好",sourceJson());
        when(transport.completeWithin(anyList(),any())).thenAnswer(invocation -> {
            switch (change) {
                case "version" -> jdbc.update("UPDATE agent_memory SET version=version+1,event_time='2020-01-01' WHERE user_id=?",user);
                case "manual" -> MemoryTestAccess.patch(memories,user,old.memoryId(),null,"手动",null,1);
                case "paused" -> MemoryTestAccess.patch(memories,user,old.memoryId(),null,null,MemoryStatus.PAUSED,1);
                case "replaced" -> decide(memories,MemoryConflictResolver.Action.ADD,"GLOBAL",MemoryKey.ANSWER_STYLE,
                        MemoryCategory.USER_PREFERENCE,"其他任务",java.time.LocalDateTime.now(),null,null,null);
                case "revoked" -> post.setVisible("private");
            }
            return operation(change.equals("version") ? "SKIP" : "SUPERSEDE","过期写入");
        });
        extractOnce();
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        assertThat(activeContents()).doesNotContain("过期写入");
        switch (change) {
            case "version" -> assertThat(jdbc.queryForObject("SELECT YEAR(event_time) FROM agent_memory WHERE user_id=?",Integer.class,user)).isEqualTo(2020);
            case "manual" -> assertThat(activeContents()).containsExactly("手动");
            case "replaced" -> assertThat(activeContents()).containsExactly("其他任务");
            default -> assertThat(jdbc.queryForObject("SELECT status FROM agent_memory WHERE user_id=?",String.class,user))
                    .isEqualTo(change.equals("paused") ? "PAUSED" : "INVALIDATED");
        }
    }

    @Test void secondFailureRollsBackBatchAndCompletion() {
        String trigger = "trg_batch_" + user;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON agent_memory FOR EACH ROW "
                + "BEGIN IF NEW.content='第二条' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='forced'; END IF; END");
        String batch = RESULT.replace("]}", """
                ,{"action":"ADD","sceneKey":null,"targetRef":null,"memoryKey":null,"category":"USER_FACT","content":"第二条","evidence":"简明回答"}]}
                """);
        when(transport.completeWithin(anyList(),any())).thenReturn(batch);
        try {
            extractOnce();
            assertThat(jobField("status")).isEqualTo("PENDING");
            assertThat(activeContents()).isEmpty();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS "+trigger);
        }
        MemoryTestAccess.process(jobs,MemoryTestAccess.claim(jobs));
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        assertThat(activeContents()).containsExactlyInAnyOrder("简明回答","第二条");
    }

    @Test void legacyUsesListAndRejectsQuotedPreferenceWithoutSelection() {
        var legacy = new AgentMemoryProperties(6,2048,6,5000,60,2,0,30,false,20,8);
        var worker = new AgentMemoryJobs(jdbc,legacy,memories,new AgentMemoryExtractorClient(transport,legacy,mapper),policy);
        when(transport.completeWithin(anyList(),any())).thenReturn("""
                {"candidates":[{"category":"USER_PREFERENCE","content":"简明回答","evidence":"简明回答"}]}
                """);
        for (String input : List.of("改为“简明回答”","简明回答")) {
            finish(start(input),"答案");
            MemoryTestAccess.process(worker,MemoryTestAccess.claim(worker));
            assertThat(activeContents()).hasSize(input.startsWith("改") ? 0 : 1);
        }
        verify(transport,times(2)).completeWithin(argThat(m -> m.getLast().toString().contains("[\"")
                && !m.getLast().toString().contains("existingMemories")),any());
        MemoryTestAccess.verifyNoSelection(memories);
    }

    @Test void concurrentExplicitTargetsHaveExactlyOneWinner() throws Exception {
        var base = seed(memories,MemoryKey.TRANSPORT_MODE,"步行",null);
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var attempts = List.of("骑车","地铁").stream().map(value -> pool.submit(() -> {
                gate.await(10,java.util.concurrent.TimeUnit.SECONDS);
                return decide(memories,MemoryConflictResolver.Action.SUPERSEDE,"GLOBAL",MemoryKey.TRANSPORT_MODE,
                        MemoryCategory.USER_PREFERENCE,value,java.time.LocalDateTime.now(),base.memoryId(),1,null);
            })).toList();
            var results = List.of(attempts.getFirst().get(),attempts.getLast().get());
            assertThat(results).extracting(AgentMemoryService.ApplyResult::skipReason).containsExactlyInAnyOrder(
                    MemoryConflictResolver.SkipReason.NONE,MemoryConflictResolver.SkipReason.INVALID_TARGET);
            assertThat(results).extracting(AgentMemoryService.ApplyResult::action).containsExactlyInAnyOrder(
                    MemoryConflictResolver.Action.SUPERSEDE,MemoryConflictResolver.Action.SKIP);
            assertThat(activeContents()).containsExactly(results.getFirst().action() == MemoryConflictResolver.Action.SKIP
                    ? "地铁" : "骑车");
        }
    }

    @Test void revokedSlotIsReleasedAndBusinessRejectionDoesNotAbortBatch() throws Exception {
        seed(memories,MemoryKey.ANSWER_STYLE,"不可见",sourceJson());
        post.setVisible("private");
        String batch = operation("ADD","简明").replace("]}", """
                ,{"action":"SUPERSEDE","sceneKey":null,"targetRef":"M99","memoryKey":"ANSWER_STYLE","category":"USER_FACT",
                  "content":"错误目标","evidence":"简明回答"}]}
                """);
        when(transport.completeWithin(anyList(),any())).thenReturn(batch);
        extractOnce();
        verify(transport).completeWithin(argThat(m -> !m.getLast().toString().contains("不可见")),any());
        assertThat(activeContents()).containsExactly("简明");
        assertThat(jobField("status")).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE user_id=? AND status='INVALIDATED'",
                Integer.class,user)).isOne();
    }

    private UUID local(String scene, MemoryKey key, String text, String refs) {
        return decide(memories,MemoryConflictResolver.Action.ADD,scene,key,MemoryCategory.USER_PREFERENCE,
                text,java.time.LocalDateTime.now().minusDays(1),null,null,refs).memoryId();
    }

    private List<UUID> recalled(AgentMemoryService service, String message) {
        return service.recallInitial(user,message).items().stream().map(PinnedMemoryRef::memoryId).toList();
    }

    @Test void isolationOverrideRollbackAndRevocation() throws Exception {
        UUID global = local("GLOBAL",MemoryKey.TRANSPORT_MODE,"打车",null);
        UUID travel = local("TRAVEL_GUIDE",MemoryKey.TRANSPORT_MODE,"地铁",sourceJson());
        UUID tech = local("TECH_ARTICLE",MemoryKey.CONTENT_STYLE,"案例",null);
        UUID legacy = local("GLOBAL",null,"简洁",null);
        assertThat(recalled(memories,"旅游")).containsExactly(travel,legacy);
        assertThat(recalled(memories,"技术文章")).containsExactly(tech,global,legacy);
        assertThat(recalled(memories,"通用写作")).containsExactly(global,legacy);
        for (boolean conflict : List.of(true,false)) {
            var config = new AgentMemoryProperties(6,2048,100,5000,60,2,0,30,conflict,20,8,false);
            var rollback = new AgentMemoryService(jdbc,mapper,config,policy,projector);
            assertThat(recalled(rollback,"旅游")).containsExactlyInAnyOrder(global,legacy);
            assertThat(MemoryTestAccess.selected(rollback,user,"旅游")).containsExactly("打车","简洁");
            assertThat(activeContents()).containsExactlyInAnyOrder("地铁","打车","案例","简洁");
            assertThat(recalled(memories,"旅游")).containsExactly(travel,legacy);
        }
        post.setVisible("private");
        assertThat(recalled(memories,"旅游")).containsExactly(global,legacy);
        assertThat(activeContents()).doesNotContain("地铁");
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void threeRunHistoryAndBoundary(boolean explicit) {
        var travel = local("TRAVEL_GUIDE",MemoryKey.TRANSPORT_MODE,"地铁",null);
        var first = start("旅游攻略");
        for (int i=0;i<5;i++) first.addHistoryEntry(new AgentModel.UserGuidance("再短一些"+i));
        finish(first,"好");
        for (int i=0;i<3;i++) {
            var next = start("继续");
            assertThat(next.memorySnapshot().items()).containsExactly(new PinnedMemoryRef(travel,1));
            finish(next,"好");
        }
        var expired = start("继续");
        assertThat(expired.memorySnapshot().items()).isEmpty();
        finish(expired,"好");
        finish(start("旅游攻略"),"好");
        var shifted = AgentRunState.syncBuilder(explicit ? "继续" : "换个话题",user).conversation(id,explicit).build();
        repo.create(shifted);
        assertThat(shifted.conversationAnchor().topicShifted()).isTrue();
        assertThat(shifted.memorySnapshot().items()).isEmpty();
    }

    @Test void selectionProtectsFocusedSlots() {
        var service = bounded(2048,100);
        for (String scene : List.of("GLOBAL","TRAVEL_GUIDE","TECH_ARTICLE","GENERAL_CREATION"))
            for (var key : MemoryKey.values()) if (key.singleValue())
                decide(service,MemoryConflictResolver.Action.ADD,scene,key,MemoryCategory.USER_PREFERENCE,
                        scene+key,java.time.LocalDateTime.now(),null,null,null);
        var selected = MemoryTestAccess.selected(service,user,"旅游");
        assertThat(selected).hasSize(20);
        assertThat(selected.subList(0,18)).allMatch(s -> s.startsWith("GLOBAL") || s.startsWith("TRAVEL_GUIDE"));
    }

    @Test void ambiguousJobRequiresTopic() {
        local("GLOBAL",MemoryKey.BUDGET_LIMIT,"默认500",null);
        local("TRAVEL_GUIDE",MemoryKey.BUDGET_LIMIT,"旅游300",null);
        String response = operation("SUPERSEDE","预算200").replace("ANSWER_STYLE","BUDGET_LIMIT")
                .replace("\"M1\"","null").replace("简明回答","预算200");
        when(transport.completeWithin(anyList(),any())).thenReturn(response,"{\"operations\":[]}",response);
        for (String message : List.of("以后预算200","旅游攻略","以后预算200")) {
            finish(start(message),"好");
            MemoryTestAccess.process(jobs,MemoryTestAccess.claim(jobs));
            if (message.equals("旅游攻略")) assertThat(activeContents()).containsExactlyInAnyOrder("默认500","旅游300");
        }
        assertThat(activeContents()).containsExactlyInAnyOrder("默认500","预算200");
        verify(transport).completeWithin(argThat(m -> m.getLast().toString().contains("\"topicScene\":\"TRAVEL_GUIDE\"")),any());
    }

    @Test void busyConversationDoesNotRecall() throws Exception {
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> task = () -> {
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try { start("并发"); return true; }
                catch (ConversationBusyException busy) { return false; }
            };
            var a = pool.submit(task);
            var b = pool.submit(task);
            assertThat(List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);
            verify(memories,times(1)).recallInitial(user,"并发",false);
            verify(memories,times(1)).recallInitial(eq(user),eq("并发"),anyList(),eq(false));
        }
    }

    @Test void duplicateRunRollsBackInvalidation() throws Exception {
        var run = start("提问");
        finish(run,"好");
        seed(memories,null,"不可见",sourceJson());
        post.setVisible("private");
        assertThatThrownBy(() -> repo.create(run)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        verify(posts,atLeastOnce()).findById(123L);
        assertThat(activeContents()).containsExactly("不可见");
        assertThat(column("active_run_id")).isNull();
    }

    @Test void proactiveDoesNotInvalidate() throws Exception {
        seed(memories,null,"不可见",sourceJson());
        post.setVisible("private");
        var state = AgentRunState.queuedBuilder("任务",user,UUID.randomUUID())
                .proactiveContext(new ProactiveContext(UUID.randomUUID(),123L,"已分析")).build();
        repo.create(state);
        assertThat(state.memorySnapshot().items()).isEmpty();
        assertThat(activeContents()).containsExactly("不可见");
    }

    @Test void concurrentRunsAndEdits() throws Exception {
        var second = create();
        var pref = MemoryTestAccess.create(memories,user,MemoryCategory.USER_PREFERENCE,"旧");
        var barrier = new java.util.concurrent.CyclicBarrier(4);
        List<Runnable> actions = List.of(() -> start("继续"),
                () -> repo.create(AgentRunState.syncBuilder("另一个",user).conversation(second,false).build()),
                () -> MemoryTestAccess.configure(memories,user,false),
                () -> MemoryTestAccess.patch(memories,user,pref.memoryId(),null,"新",null,1));
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var futures = actions.stream().map(action -> pool.submit(() -> {
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                action.run();
                return true;
            })).toList();
            for (var f : futures) assertThat(f.get(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
        assertThat(activeContents()).containsExactly("新");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_run WHERE user_id=?",Integer.class,user)).isEqualTo(2);
    }

    @Test void sceneManagement() throws Exception {
        String body = """
                {"sceneKey":"TRAVEL_GUIDE","memoryKey":"TRANSPORT_MODE","category":"USER_PREFERENCE","content":"地铁"}
                """;
        String path = M+"/"+api(post(M),user,body,201).get("memoryId").asText();
        String other = body.replace("地铁","步行");
        assertThat(api(post(M),user,other,409).path("code").asText()).isEqualTo("AGENT_MEMORY_CONFLICT");
        api(post(M),user,body.replace("TRAVEL_GUIDE","GLOBAL"),201);
        assertThat(api(get(M).param("sceneKey","travel_guide").param("memoryKey","TRANSPORT_MODE"),user,null,200)
                .path("memories").size()).isOne();
        api(patch(path),user,"{\"status\":\"PAUSED\"}",200);
        String occupied = M+"/"+api(post(M),user,other,201).get("memoryId").asText();
        assertThat(api(patch(path),user,"{\"status\":\"ACTIVE\"}",409).path("code").asText()).isEqualTo("AGENT_MEMORY_CONFLICT");
        for (String clear : List.of("null","\"\"")) {
            assertThat(api(patch(occupied),user,"{\"memoryKey\":"+clear+"}",200).path("memoryKey").isNull()).isTrue();
            api(patch(occupied),user,"{\"memoryKey\":\"TRANSPORT_MODE\"}",200);
        }
        api(patch(occupied),user,"{\"sceneKey\":\"GLOBAL\"}",409);
        api(patch(occupied),user,"{\"sceneKey\":\"TECH_ARTICLE\"}",200);
        api(patch(path),user,"{\"status\":\"ACTIVE\"}",200);
        for (String field : List.of("sceneKey","memoryKey")) {
            for (String bad : List.of("\"COOKING\"","\"   \"","42")) {
                String json = "{\""+field+"\":"+bad+"}";
                api(patch(path),user,json,400);
                api(post(M),user,json.replace("}",",\"category\":\"USER_FACT\",\"content\":\"合法\"}"),400);
            }
            api(get(M).param(field," "),user,null,400);
        }
        api(patch(path),user,"{\"sceneKey\":null}",400);
        api(post(M),user,body.replace("\"TRAVEL_GUIDE\"","null"),400);
        api(post(M),user,body.replace("\"TRANSPORT_MODE\"","\"\""),400);
        api(post(M),user,body.replace("\"TRANSPORT_MODE\"","null").replace("地铁","公交"),201);
    }
}
