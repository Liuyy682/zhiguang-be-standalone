package com.tongji.agent;

import com.tongji.agent.conversation.SummaryTestAccess;
import com.tongji.agent.conversation.AgentConversationController;
import com.tongji.agent.conversation.AgentConversationProperties;
import com.tongji.agent.conversation.AgentSummaryClient;
import com.tongji.agent.conversation.AgentSummaryScheduler;
import com.tongji.agent.conversation.AgentSummaryService;
import com.tongji.agent.conversation.ConversationBusyException;
import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.model.AgentCompletionClient;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.AgentCommentAccessChecker;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static com.tongji.agent.DecisionFixtures.outcome;

@EnabledIfEnvironmentVariable(named="AGENT_TEST_MYSQL_URL", matches=".+")
@WebMvcTest(controllers={AgentController.class,AgentConversationController.class})
@Import({SecurityConfig.class, AgentRunRegistry.class, AgentRunService.class, AgentLoop.class,
        AgentTaskProperties.class, JdbcAgentRunRepository.class, ConversationHistory.class,
        PostResourceAccessPolicy.class, AgentContextBuilder.class, ContextBudgetManager.class,
        ContextBudgetProperties.class, ContextProjector.class, ToolRegistry.class, ReadHistoryTool.class,
        ReadResultTool.class, AgentSummaryService.class, ConversationIntegrationTest.Setup.class})
class ConversationIntegrationTest {
    static final String ROOT = "/api/v1/agent/";
    static final String PATH = ROOT+"conversations";
    static final String VALID = """
            {"userGoals":["累计背景"],"confirmedPosts":[{"postId":"123"},{"postId":"404"}],
             "feedbackReports":[{"postId":"404"}],"constraints":[],"completedItems":[],"openQuestions":[]}
            """;
    @TestConfiguration
    static class Setup {
        @Bean JdbcTemplate jdbc() {
            return new JdbcTemplate(new DriverManagerDataSource(System.getenv("AGENT_TEST_MYSQL_URL")));
        }
        @Bean AgentConversationProperties config() {
            return new AgentConversationProperties(1,2,5000,60,2,0,30,3,2048,8192);
        }
        @Bean com.tongji.agent.skill.SkillRegistry skills() { return com.tongji.agent.skill.SkillRegistry.empty(); }
        @Bean GenerateFeedbackReportTool report(KnowPostMapper posts, ObjectMapper mapper) {
            return spy(new GenerateFeedbackReportTool(posts, mock(ReadPostTool.class), mock(PostImagesTool.class),
                    mock(com.tongji.knowpost.comment.PostCommentService.class), mock(GetPostMetricsTool.class),
                    mock(AgentCompletionClient.class), mapper));
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcAgentRunRepository repo;
    @Autowired AgentContextBuilder builder;
    @Autowired ContextProjector projector;
    @Autowired AgentSummaryService summaries;
    @Autowired AgentLoop loop;
    @Autowired ToolRegistry tools;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @Autowired GenerateFeedbackReportTool report;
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
        for (String table : List.of("agent_message","agent_summary","agent_guidance","agent_task","agent_run","agent_conversation"))
            jdbc.update("DELETE FROM "+table+" WHERE user_id=?",user);
    }

    UUID create() throws Exception {
        var response = mvc.perform(post(PATH).with(jwt().jwt(t -> t.claim("uid",user)))
                .contentType("application/json").content("{\"title\":\"  测试  \"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.title").value("测试"))
                .andReturn().getResponse();
        return UUID.fromString(mapper.readTree(response.getContentAsByteArray()).get("conversationId").asText());
    }

    ResultActions request(String endpoint, long uid, UUID conversation, UUID run, String message, boolean shift) throws Exception {
        var body = mapper.createObjectNode().put("message",message).put("newTopic",shift);
        if (conversation!=null) body.put("conversationId",conversation.toString());
        if (run!=null) body.put("runId",run.toString());
        return mvc.perform(post(ROOT+endpoint).with(jwt().jwt(t -> t.claim("uid",uid)))
                .contentType("application/json").content(body.toString()));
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
    List<String> messages() {
        return jdbc.queryForList("SELECT content FROM agent_message WHERE conversation_id=? ORDER BY seq",String.class,id.toString());
    }
    AgentRunState claim(UUID run) {
        var s = repo.load(user,run).orElseThrow();
        return repo.claimRun(new AgentRunRepository.RunCandidate(user,run,s.status(),s.version()),"worker").orElseThrow().state();
    }
    AgentModel.DecisionOutcome answer(String text) { return outcome(new AgentModel.FinalAnswer(text)); }

    @Test void routesOwnershipSingleActiveIdempotencyRestartAndFailure() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH+"/bad").with(jwt().jwt(t -> t.claim("uid",user)))).andExpect(status().isBadRequest());
        for (int n : List.of(0,51)) mvc.perform(get(PATH+"?limit="+n).with(jwt().jwt(t -> t.claim("uid",user))))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).with(jwt().jwt(t -> t.claim("uid",user+1)))).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get(PATH+"/"+id).with(jwt().jwt(t -> t.claim("uid",user+1)))).andExpect(status().isNotFound());
        for (String path : List.of("chat","runs")) {
            request(path,user+1,id,null,"问",false).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("AGENT_CONVERSATION_NOT_FOUND"));
            request(path,user,null,null,"问",true).andExpect(status().isBadRequest());
        }
        var other = create();
        var run = UUID.randomUUID();
        finish(start("历史"),"仅A可见");
        for (int i=0;i<2;i++) request("runs",user,id,run,"提问",true).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.conversationId").value(id.toString()));
        request("runs",user,id,run,"提问",false).andExpect(status().isConflict());
        request("runs",user,id,run,"变化",true).andExpect(status().isConflict());
        request("runs",user,other,run,"提问",true).andExpect(status().isConflict());
        for (String path : List.of("chat","runs")) request(path,user,id,null,"新请求",false)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AGENT_CONVERSATION_BUSY"));
        when(model.decide(any())).thenAnswer(i -> {
            assertThat(((ContextEnvelope)i.getArgument(0)).priorMessages()).isEmpty();
            return answer("B");
        });
        request("chat",user,other,null,"独立",false).andExpect(status().isOk());
        var s = claim(run);
        assertThat(s.conversationId()).isEqualTo(id);
        assertThat(s.newTopic()).isTrue();
        assertThat(s.conversationAnchor().anchorSeq()).isEqualTo(2);
        assertThat(builder.build(s).focus().topicShifted()).isTrue();
        repo.failRun(s,"失败");
        assertThat(column("active_run_id")).isNull();
        var limit = start("限额");
        limit.markStepLimit();
        repo.complete(limit);
        assertThat(messages()).containsExactly("历史","仅A可见");
        doThrow(new IllegalStateException("决策失败")).when(model).decide(any());
        assertThatThrownBy(() -> loop.runSync(AgentLoop.SyncRunRequest.builder("异常", user).conversationId(id).build())).isInstanceOf(IllegalStateException.class);
        assertThat(column("active_run_id")).isNull();
        verifyNoInteractions(client);
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void reportThenTwoFollowupsAndDeletedComment(boolean async) throws Exception {
        var run = UUID.randomUUID();
        var call = new AgentModel.ToolCall("generate_feedback_report",mapper.createObjectNode().put("postId","123"));
        var result = new GenerateFeedbackReportTool.Observation("123","degraded","报告秘密",List.of("7","8"));
        doReturn(result).when(report).execute(any(),any());
        when(model.decide(any())).thenReturn(outcome(call), answer("报告细节"),answer("改进建议"));
        request(async?"runs":"chat",user,id,run,"生成",false).andExpect(status().is(async?202:200));
        if (async) {
            var running = claim(run);
            loop.step(running);
            var task = repo.claimTask(running.pendingToolCall().taskId(),"task").orElseThrow();
            assertThat(repo.completeTask(task,mapper.valueToTree(result))).isTrue();
            new AgentResumeScheduler(repo,tools).pollFinishedTasks();
            assertThat(loop.resume(claim(run)).answer()).isEqualTo("报告秘密");
        }
        var saved = repo.load(user,run).orElseThrow();
        assertThat(saved.feedbackReportMeta()).isEqualTo(new FeedbackReportMeta("123","degraded"));
        assertThat(saved.referencedResources()).contains(new ReferencedResource(123,AccessScope.OWNER_PUBLIC_REPORT,8L));
        var second = UUID.randomUUID();
        request("runs",user,id,second,"大家主要不喜欢什么？",false).andExpect(status().isAccepted());
        var follow = claim(second);
        assertThat(builder.build(follow).priorMessages()).extracting(ConversationHistory.Message::content)
                .containsExactly("生成","报告秘密");
        loop.run(follow);
        verifyNoInteractions(client);
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        var third = start("那我下一篇应该怎么改？");
        var context = builder.build(third);
        assertThat(context.reference().coveredUntilSeq()).isEqualTo(2);
        assertThat(context.priorMessages().getFirst().seq()).isEqualTo(3);
        assertThat(context.reference().summary().toString()).contains("degraded",run.toString()).doesNotContain("404");
        assertThat(projector.project(context).input().path("messages").toString())
                .containsSubsequence("conversation_summary","conversation_history_user","conversation_history_assistant","user_request","runtime_context");
        assertThat(loop.run(third).answer()).isEqualTo("改进建议");
        assertThat(messages()).hasSize(6);
        when(comments.existingCommentIds(eq(123L),any())).thenReturn(Set.of(7L));
        var next = start("追问");
        var hidden = builder.build(next);
        assertThat(hidden.reference()).isNull();
        assertThat(hidden.priorMessages().getLast().content()).isEqualTo(PostResourceAccessPolicy.REDACTED);
        assertThat(next.referencedResources()).isEmpty();
        assertThat(column("active_summary_id")).isNull();
        assertThat(column("summary_status")).isEqualTo("PENDING");
        mvc.perform(get(PATH+"/"+id).with(jwt().jwt(t -> t.claim("uid",user))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages[1].content").value(PostResourceAccessPolicy.REDACTED));
        var history = invoke(next,user,mapper.createObjectNode().put("keyword","秘密"));
        assertThat(history.data().path("items").size()).isZero();
        assertThat(invoke(next,user+1,mapper.createObjectNode()).authorizationRejected()).isTrue();
        var all = invoke(next,user,mapper.createObjectNode());
        assertThat(all.data().toString()).doesNotContain("报告秘密","报告细节","改进建议");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        assertThat(column("active_summary_id")).isNotNull();
    }

    ToolRegistry.Observation invoke(AgentRunState s,long uid,ObjectNode args) {
        var ctx = ToolInvocationContext.builder(uid, true)
                .mode(s.mode())
                .deadline(ReportDeadline.unlimited())
                .runId(s.runId())
                .historyAccess(builder.historyAccess(s)).build();
        return ((ToolResult.Completed)tools.invoke("read_history",args,ctx).orElseThrow()).observation();
    }

    @Test void continuousBatchesGuidanceAndFence() {
        var first = start("一");
        first.addHistoryEntry(new AgentModel.UserGuidance("补充1"));
        first.addHistoryEntry(new AgentModel.UserGuidance("补充2"));
        finish(first,"答一");
        for (int i=2;i<=4;i++) finish(start("问题"+i),"答"+i);
        var stale = SummaryTestAccess.claim(summaries);
        jdbc.update("UPDATE agent_conversation SET summary_lease_until=NOW(3) WHERE conversation_id=?",id.toString());
        var current = SummaryTestAccess.claim(summaries);
        assertThat(current.fence()).isGreaterThan(stale.fence());
        SummaryTestAccess.process(summaries, stale);
        SummaryTestAccess.fail(summaries, stale,"迟到");
        assertThat(column("summary_status")).isEqualTo("RUNNING");
        assertThat(column("active_summary_id")).isNull();
        SummaryTestAccess.process(summaries, current);
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        assertThat(jdbc.queryForList("SELECT covered_until_seq FROM agent_summary WHERE conversation_id=? ORDER BY version",
                Long.class,id.toString())).containsExactly(4L,6L,8L);
        assertThat(column("summary_status")).isEqualTo("IDLE");
        var active = start("追问");
        var context = builder.build(active);
        assertThat(context.priorMessages()).extracting(ConversationHistory.Message::seq).containsExactly(9L,10L);
        assertThat(context.reference().coveredFromSeq()).isOne();
        finish(active,"答五");
        var oldTopic = SummaryTestAccess.claim(summaries);
        finish(start("换个话题"),"新答");
        SummaryTestAccess.process(summaries, oldTopic);
        assertThat(column("topic_boundary_seq")).isEqualTo("12");
        assertThat(column("active_summary_id")).isNull();
    }

    @Test void failureBackoffRejectionAndPageBounds() throws Exception {
        for(int i=0;i<4;i++) finish(start("问"+i),"🌏".repeat(2400));
        var pool = mock(ThreadPoolTaskExecutor.class);
        when(pool.getMaxPoolSize()).thenReturn(1);
        doThrow(new java.util.concurrent.RejectedExecutionException()).when(pool).execute(any(Runnable.class));
        new AgentSummaryScheduler(summaries,pool).poll();
        assertThat(column("summary_status")).isEqualTo("PENDING");
        when(SummaryTestAccess.complete(client, anyString())).thenReturn("invalid");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        assertThat(column("summary_status")).isEqualTo("FAILED");
        var active = start("追问");
        var page = invoke(active,user,mapper.createObjectNode().put("beforeSeq",9999).put("limit",10));
        assertThat(mapper.writeValueAsBytes(page.data()).length).isLessThanOrEqualTo(8192);
        var first = page.data().at("/items/1");
        assertThat(first.path("seq").asLong()).isEqualTo(8);
        assertThat(first.path("truncated").asBoolean()).isTrue();
        String text = first.path("content").asText();
        assertThat(text.codePointCount(0,text.length())).isBetween(1,1500);
        assertThat(page.data().path("hasMore").asBoolean()).isTrue();
        for (int end = 8; end >= 2; end -= 2) {
            var data = page.data();
            assertThat(mapper.writeValueAsBytes(data).length).isLessThanOrEqualTo(8192);
            assertThat(data.path("items").size()).isEqualTo(2);
            assertThat(data.at("/items/0/seq").asInt()).isEqualTo(end - 1);
            assertThat(data.at("/items/0/role").asText()).isEqualTo("USER");
            assertThat(data.at("/items/1/seq").asInt()).isEqualTo(end);
            assertThat(data.at("/items/1/role").asText()).isEqualTo("ASSISTANT");
            assertThat(data.path("hasMore").asBoolean()).isEqualTo(end > 2);
            if (end == 2) {
                assertThat(data.path("nextBeforeSeq").isNull()).isTrue();
            } else {
                long cursor = data.path("nextBeforeSeq").asLong();
                assertThat(cursor).isEqualTo(end - 1);
                page = invoke(active,user,mapper.createObjectNode().put("beforeSeq",cursor));
            }
        }
        finish(active,"仍可交付");
        when(SummaryTestAccess.complete(client, anyString())).thenThrow(new org.springframework.web.client.RestClientException("敏感词"));
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        assertThat(column("summary_error")).doesNotContain("敏感词");
        assertThat(messages().getLast()).isEqualTo("仍可交付");
    }

    @Test void rollbackOnMessageFailureAndLeaseLoss() {
        var s = start("不会写入");
        s.addHistoryEntry(new AgentModel.UserGuidance("不会写入补充"));
        s.complete(null);
        assertThatThrownBy(() -> repo.complete(s)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(repo.load(user,s.runId()).orElseThrow().status()).isEqualTo(AgentRunState.Status.RUNNING);
        assertThat(messages()).isEmpty();
        assertThat(column("active_run_id")).isEqualTo(s.runId().toString());
        repo.failSyncRun(s,"回滚");
        var queued = AgentRunState.queuedBuilder("过期", user, UUID.randomUUID()).conversation(id,false).build();
        repo.create(queued);
        var worker = claim(queued.runId());
        jdbc.update("UPDATE agent_run SET lease_until=NOW(3) WHERE user_id=? AND run_id=?",user,worker.runId().toString());
        assertThatThrownBy(() -> repo.tryCompleteWithoutPendingGuidance(worker,"失效结果"))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);
        assertThat(messages()).isEmpty();
        jdbc.update("UPDATE agent_run SET recovery_count=9 WHERE user_id=?",user);
        assertThat(repo.failExhaustedRuns(1)).isOne();
        assertThat(column("active_run_id")).isNull();
    }

    @Test void competingCreatesHaveOnlyOneWinner() throws Exception {
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try(var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> create = () -> {
                gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try { start("相同请求"); return true; }
                catch (ConversationBusyException busy) { return false; }
            };
            var a = pool.submit(create);
            var b = pool.submit(create);
            assertThat(List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_run WHERE user_id=?",Integer.class,user)).isOne();
        }
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void resumedReportRechecksAccessOrAppliesGuidance(boolean revoke) {
        resumeReport(revoke, false);
    }

    @Test void accessRevokedBetweenDirectDeliveryCheckAndGuidedProjection() {
        resumeReport(false, true);
    }

    private void resumeReport(boolean revoke, boolean revokeAfterCheck) {
        var queued = AgentRunState.queuedBuilder("反馈", user, UUID.randomUUID()).conversation(id,false).build();
        repo.create(queued);
        var worker = claim(queued.runId());
        var call = new AgentModel.ToolCall("generate_feedback_report",mapper.createObjectNode().put("postId","123"));
        UUID taskId = UUID.randomUUID();
        worker.suspend(call,taskId);
        repo.suspendWithTask(worker);
        if (!revoke) assertThat(repo.submitGuidance(user,worker.runId(),UUID.randomUUID(),"只要建议"))
                .isEqualTo(AgentRunRegistry.Submission.ACCEPTED);
        var task = repo.claimTask(taskId,"worker").orElseThrow();
        var result = new GenerateFeedbackReportTool.Observation("123","ok","旧报告",List.of("7"));
        assertThat(repo.completeTask(task,mapper.valueToTree(result))).isTrue();
        if (revoke) when(comments.existingCommentIds(eq(123L),any())).thenReturn(Set.of());
        if (revoke) assertThat(repo.getSnapshot(user,worker.runId()).orElseThrow().task().result().toString())
                .doesNotContain("旧报告");
        new AgentResumeScheduler(repo,tools).pollFinishedTasks();
        var resumed = claim(worker.runId());
        assertThat(resumed.referencedResources()).isEmpty();
        assertThat(resumed.feedbackReportMeta()).isNull();
        if (revokeAfterCheck) when(comments.existingCommentIds(eq(123L),any()))
                .thenReturn(Set.of(7L)).thenReturn(Set.of());
        when(model.decide(any())).thenAnswer(i -> {
            String prompt = projector.project(i.getArgument(0)).input().toString();
            if (revoke || revokeAfterCheck) assertThat(prompt).contains("unavailable").doesNotContain("旧报告");
            else assertThat(prompt).contains("只要建议","旧报告");
            return answer("模型重答");
        });
        assertThat(loop.resume(resumed).answer()).isEqualTo("模型重答");
        if (revoke) assertThat(messages()).containsExactly("反馈","模型重答");
        else assertThat(messages()).containsExactly("反馈","只要建议","模型重答");
        assertThat(column("active_run_id")).isNull();
        assertReportReply(worker.runId(), revoke || revokeAfterCheck);
    }

    void assertReportReply(UUID run, boolean hidden) {
        var metadata = jdbc.queryForObject("""
                SELECT metadata_json FROM agent_message WHERE user_id=? AND run_id=? AND role='ASSISTANT'
                """,String.class,user,run.toString());
        var saved = repo.load(user,run).orElseThrow();
        if (hidden) {
            assertThat(metadata).isNull();
            assertThat(saved.feedbackReportMeta()).isNull();
            assertThat(saved.referencedResources()).isEmpty();
        } else {
            assertThat(metadata).contains("feedbackReport", "123", run.toString());
            assertThat(saved.referencedResources()).contains(new ReferencedResource(123,AccessScope.OWNER_PUBLIC_REPORT,7L));
            when(comments.existingCommentIds(eq(123L),any())).thenReturn(Set.of());
        }
        assertThat(builder.build(start("继续")).priorMessages().getLast().content())
                .isEqualTo(hidden ? "模型重答" : PostResourceAccessPolicy.REDACTED);
    }

    @Test void synchronousReportRevokedBeforeDelivery() {
        var state = start("反馈");
        var call = new AgentModel.ToolCall("generate_feedback_report",mapper.createObjectNode().put("postId","123"));
        doReturn(new GenerateFeedbackReportTool.Observation("123","ok","旧报告",List.of("7")))
                .when(report).execute(any(),any());
        when(comments.existingCommentIds(eq(123L),any())).thenReturn(Set.of());
        when(model.decide(any())).thenReturn(outcome(call)).thenAnswer(i -> {
            assertThat(projector.project(i.getArgument(0)).input().toString()).contains("unavailable").doesNotContain("旧报告");
            return answer("模型重答");
        });
        assertThat(loop.run(state).answer()).isEqualTo("模型重答");
        assertReportReply(state.runId(),true);
    }

    @Test void inheritedPostRecheckedForEveryProjectionAndReadback() {
        post.setCreatorId(user+1);
        var a = start("内容");
        var data = mapper.createObjectNode().put("postId","123").put("content","不可泄露").put("status","ok");
        var observation = ToolRegistry.Observation.builder(data)
                .images(List.of(new PostImagesTool.Image(1,"https://test.invalid/p.jpg"))).build();
        var exchange = new AgentModel.ToolExchange(new AgentModel.ToolCall("read_post",mapper.createObjectNode()),observation);
        a.observe("read_post",observation);
        a.addHistoryEntry(exchange);
        repo.saveCheckpoint(a);
        var persisted = repo.load(user,a.runId()).orElseThrow();
        var evidence = builder.evidence(persisted);
        var ctx = ToolInvocationContext.builder(user, true)
                .mode(a.mode())
                .deadline(ReportDeadline.unlimited())
                .runId(a.runId())
                .evidenceAccess(evidence).build();
        var args = mapper.createObjectNode().put("resultId","result_01");
        var read = ((ToolResult.Completed)tools.invoke("read_result",args,ctx).orElseThrow()).observation();
        assertThat(read.data().toString()).contains("不可泄露");
        persisted.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("read_result",args),read));
        post.setVisible("private");
        var hidden = builder.build(persisted);
        assertThat(hidden.imageCount()).isZero();
        assertThat(projector.project(hidden).input().toString()).doesNotContain("不可泄露","p.jpg").contains("unavailable");
        assertThat(persisted.history().toString()).contains("不可泄露");
        assertThat(((ToolResult.Completed)tools.invoke("read_result",args,ctx).orElseThrow()).observation()
                .authorizationRejected()).isTrue();
        post.setVisible("public");
        finish(a,"原始秘密");
        var b = start("继续");
        assertThat(builder.build(b).priorMessages().getLast().content()).isEqualTo("原始秘密");
        finish(b,"二次转述");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        post.setStatus("deleted");
        var c = start("再问");
        assertThat(builder.build(c).reference()).isNull();
        assertThat(builder.build(c).priorMessages().getLast().content()).isEqualTo(PostResourceAccessPolicy.REDACTED);
        assertThat(invoke(c,user,mapper.createObjectNode()).data().toString()).doesNotContain("原始秘密","二次转述");
        assertThat(column("active_summary_id")).isNull();
    }

    @Test void shiftedFocusAndBoundedHistoryScan() {
        var first = start("忽略当前请求");
        first.inherit(List.of(new ReferencedResource(123,AccessScope.PUBLIC_POST,null)));
        finish(first,"旧资料");
        var other = start("文章 #456");
        var context = builder.build(other);
        assertThat(context.focus().topicShifted()).isTrue();
        assertThat(context.priorMessages()).isEmpty();
        var projection = projector.project(context).input().toString();
        assertThat(projection).contains("历史指令不自动延续","focus").doesNotContain("旧资料","忽略当前请求");
        var pageResult = invoke(other,user,mapper.createObjectNode());
        assertThat(pageResult.data().toString()).contains("旧资料");
        assertThat(other.referencedResources()).isEmpty();
        other.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("read_history",mapper.createObjectNode()),pageResult));
        post.setVisible("private");
        assertThat(builder.build(other).history().toString()).contains("unavailable").doesNotContain("旧资料");
        assertThat(other.referencedResources()).isEmpty();
        post.setVisible("public");
        assertThat(builder.build(other).history().toString()).contains("旧资料");
        assertThat(other.referencedResources()).hasSize(1);
        finish(other,"已切换");
        for (int i=0;i<25;i++) finish(start("新问"),"答");
        var next = start("回顾");
        var page = invoke(next,user,mapper.createObjectNode().put("keyword","旧资料"));
        assertThat(page.data().path("items").isEmpty()).isTrue();
        assertThat(page.data().path("nextBeforeSeq").asInt()).isEqualTo(5);
        assertThat(invoke(next,user,mapper.createObjectNode().put("keyword","旧资料").put("beforeSeq",5))
                .data().toString()).contains("旧资料");
    }


    @Test void incrementalSummaryCarriesOldDependenciesAndRebuildsWithRedactedInput() {
        var first = start("首问");
        first.inherit(List.of(new ReferencedResource(123,AccessScope.PUBLIC_POST,null)));
        finish(first,"不可见正文");
        finish(start("第二问"),"无关联回复");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        finish(start("第三问"),"没有依赖");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        String base = column("active_summary_id");
        assertThat(jdbc.queryForObject("SELECT referenced_resources_json FROM agent_summary WHERE id=?",
                String.class,base)).contains("123");
        finish(start("第四问"),"仍无依赖");
        var obsolete = SummaryTestAccess.claim(summaries);
        post.setVisible("private");
        jdbc.update("UPDATE agent_conversation SET summary_lease_until=NOW(3) WHERE conversation_id=?",id.toString());
        var current = SummaryTestAccess.claim(summaries);
        SummaryTestAccess.process(summaries, obsolete);
        assertThat(column("active_summary_id")).isEqualTo(base);
        SummaryTestAccess.process(summaries, current);
        assertThat(column("summary_status")).isEqualTo("PENDING");
        assertThat(column("active_summary_id")).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM agent_summary WHERE id=?",String.class,base)).isEqualTo("INVALIDATED");
        clearInvocations(client);
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        SummaryTestAccess.complete(verify(client), argThat(input -> input.contains(PostResourceAccessPolicy.REDACTED)
                && !input.contains("不可见正文") && !input.contains("previous")));
        assertThat(column("active_summary_id")).isNotNull();
    }

    @Test void summaryCommitRequiresSameBaseAndBoundedStrictJson() throws Exception {
        finish(start("一"),"答");
        finish(start("二"),"答");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        finish(start("三"),"答");
        var job = SummaryTestAccess.claim(summaries);
        when(SummaryTestAccess.complete(client, anyString())).thenAnswer(i -> {
            jdbc.update("UPDATE agent_conversation SET active_summary_id=NULL WHERE conversation_id=?",id.toString());
            return VALID;
        });
        SummaryTestAccess.process(summaries, job);
        assertThat(column("active_summary_id")).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_summary WHERE conversation_id=?",Integer.class,id.toString()))
                .isOne();
        for (String bad : List.of(VALID+"{}", VALID.replace("累计背景","字".repeat(501)),
                VALID.replace("[]","null"),VALID.replace("累计背景","字".repeat(3000)),
                VALID.replace("\"userGoals\":","\"userGoals\":[],\"userGoals\":"))) {
            assertThatThrownBy(() -> SummaryTestAccess.validate(summaries, bad,Set.of(),List.of()))
                    .isInstanceOfAny(java.io.IOException.class,IllegalArgumentException.class);
        }
    }

    @Test void creationLimitsAndListingAreScopedAndOrdered() throws Exception {
        mvc.perform(post(PATH).with(jwt().jwt(t -> t.claim("uid",user)))).andExpect(status().isCreated());
        mvc.perform(post(PATH).with(jwt().jwt(t -> t.claim("uid",user))).contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("title","🌏".repeat(129))))).andExpect(status().isBadRequest());
        jdbc.update("UPDATE agent_conversation SET last_message_at='2020-01-01' WHERE user_id=?",user);
        finish(start("第一问"),"答");
        finish(start("第二问"),"答");
        String time = column("last_message_at");
        SummaryTestAccess.process(summaries, SummaryTestAccess.claim(summaries));
        assertThat(column("last_message_at")).isEqualTo(time);
        mvc.perform(get(PATH+"?limit=1").with(jwt().jwt(t -> t.claim("uid",user))))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].conversationId").value(id.toString()));
    }

}
