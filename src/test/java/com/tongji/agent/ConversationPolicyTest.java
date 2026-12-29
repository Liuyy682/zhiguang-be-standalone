package com.tongji.agent;

import com.tongji.agent.conversation.ConversationAnchor;
import com.tongji.agent.conversation.TopicShiftDetector;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.AgentCommentAccessChecker;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.security.ResourceReferenceExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.*;
import com.tongji.agent.tool.*;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.tongji.agent.security.AccessScope.*;

class ConversationPolicyTest {
    final ObjectMapper mapper = new ObjectMapper();

    @Test void anchoredRunWithoutHistoryProviderUsesEmptyLayers() {
        var builder = AgentContextBuilder.builder(new ToolRegistry(List.of(), mapper)).build();
        var state = AgentRunState.syncBuilder("追问", 1).conversation(UUID.randomUUID(), false).build();
        state.anchor(new ConversationAnchor(4, 0, null, false));
        assertThat(state.hasReadableHistory()).isTrue();
        assertThat(builder.historyAccess(state)).isNull();
        var context = builder.buildTurn(state).context();
        assertThat(context.priorMessages()).isEmpty();
        assertThat(context.reference()).isNull();
    }

    @Test void cleanupFailurePreservesOriginalModelException() {
        var repo = mock(AgentRunRepository.class);
        var model = mock(AgentModel.class);
        var tools = new ToolRegistry(List.of(), mapper);
        var loop = new AgentLoop(model, tools, mock(com.tongji.agent.trace.AgentTracer.class),
                repo, AgentContextBuilder.builder(tools).build());
        var original = new IllegalStateException("模型异常");
        when(model.decide(any())).thenThrow(original);
        doThrow(new IllegalStateException("清理异常")).when(repo).failSyncRun(any(), anyString());
        assertThatThrownBy(() -> loop.runSync(AgentLoop.SyncRunRequest.builder("提问", 1)
                .conversationId(UUID.randomUUID()).build())).isSameAs(original);
        verify(repo).failSyncRun(any(), eq("同步会话运行异常"));
    }

    @Test void topicDetectionUsesOnlyUnambiguousChanges() {
        var known = Set.of("1","123");
        for (String text : List.of("文章 #9","另一个不相关的问题","先不管刚才","新话题","换个话题","重新开始","不说这个了"))
            assertThat(TopicShiftDetector.shifted(false,text,known)).as(text).isTrue();
        for (String text : List.of("对比帖子2","不是文章2","除了笔记3","别看文章9","帖子1和帖子9",
                "大家主要不喜欢什么？","那我下一篇应该怎么改？","文章123","也看笔记4","文章12345678901234567890"))
            assertThat(TopicShiftDetector.shifted(false,text,known)).as(text).isFalse();
        assertThat(TopicShiftDetector.shifted(false,"帖子9",Set.of())).isFalse();
        assertThat(TopicShiftDetector.shifted(true,"继续",Set.of())).isTrue();
    }

    @Test void resourceScopesAndLocalCaching() {
        var posts = mock(KnowPostMapper.class);
        var comments = mock(AgentCommentAccessChecker.class);
        var policy = new PostResourceAccessPolicy(posts, Optional.of(comments));
        var check = policy.check(1);
        assertThat(check.allows(List.of())).isTrue();
        verifyNoInteractions(posts,comments);
        var p = KnowPost.builder().creatorId(1L).status("published").visible("public").build();
        when(posts.findById(2L)).thenReturn(p);
        when(comments.existingCommentIds(2L,Set.of(7L,8L))).thenReturn(Set.of(7L));
        var refs = List.of(new ReferencedResource(2,OWNER_PUBLIC_REPORT,7L),new ReferencedResource(2,PUBLIC_POST,8L));
        assertThat(check.allows(refs)).isFalse();
        assertThat(check.allows(List.of(refs.getFirst()))).isTrue();
        verify(posts).findById(2L);
        verify(comments).existingCommentIds(2L,Set.of(7L,8L));
        assertThat(new PostResourceAccessPolicy(posts,Optional.empty()).check(1).allows(refs)).isFalse();
        p.setVisible("private");
        for (var scope : AccessScope.values()) {
            var r = List.of(new ReferencedResource(2,scope,null));
            assertThat(policy.check(1).allows(r)).isEqualTo(scope==OWNER_PUBLISHED || scope==READ_POST);
            assertThat(policy.check(3).allows(r)).isFalse();
        }
        p.setStatus("deleted");
        assertThat(policy.check(1).allows(List.of(new ReferencedResource(2,READ_POST,null)))).isFalse();
    }

    @Test void toolScopesCommentAndMetricFiltering() {
        var node = mapper.createObjectNode().put("postId","2").put("status","ok");
        var items = node.putArray("items");
        items.addObject().put("postId","2").put("commentId","7");
        items.addObject().put("postId","3").put("commentId","8").put("status","unavailable");
        var obs = ToolRegistry.Observation.builder(node).build();
        Map.of("read_post",READ_POST,"search_post_context",PUBLIC_POST,"get_post_images",PUBLIC_POST,
                "get_post_metrics",OWNER_PUBLISHED,"list_my_posts",OWNER_PUBLISHED,"search_posts",PUBLIC_POST)
                .forEach((tool,scope) -> assertThat(ResourceReferenceExtractor.extract(tool,obs))
                        .containsExactly(new ReferencedResource(2,scope,null)));
        assertThat(ResourceReferenceExtractor.extract("list_post_comments",obs)).containsExactly(
                new ReferencedResource(2,PUBLIC_POST,null),new ReferencedResource(2,PUBLIC_POST,7L),
                new ReferencedResource(2,PUBLIC_POST,8L));
        node.put("status","unavailable");
        assertThat(ResourceReferenceExtractor.extract("list_post_comments",obs)).isEmpty();
    }

    @Test void readHistoryArgumentsAndLegacyCheckpoint() throws Exception {
        var tool = new ReadHistoryTool(mapper);
        assertThat(tool.parseArguments(mapper.createObjectNode())).contains(new ReadHistoryTool.Arguments(Long.MAX_VALUE,6,null));
        for (String invalid : List.of("{\"userId\":1}","{\"conversationId\":1}","{\"limit\":0}","{\"limit\":11}",
                "{\"limit\":2.1}","{\"keyword\":\"\"}","{\"beforeSeq\":0}","{\"beforeSeq\":9223372036854775808}"))
            assertThat(tool.parseArguments((com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(invalid))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("keyword","🌏".repeat(100)))).isPresent();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("keyword","🌏".repeat(101)))).isEmpty();
        var old = mapper.readValue("{\"traceId\":\""+UUID.randomUUID()+"\",\"history\":[]}",AgentCheckpoint.class);
        assertThat(old.conversationAnchor()).isNull();
        assertThat(old.referencedResources()).isEmpty();
        var registry = new ToolRegistry(List.of(tool),mapper);
        var state = AgentRunState.syncBuilder("继续", 1).build();
        assertThat(AgentContextBuilder.builder(registry).build().build(state).toolDefinitions()).isEmpty();
        state.conversation(UUID.randomUUID(),false).anchor(new ConversationAnchor(0,0,null,false));
        assertThat(AgentContextBuilder.builder(registry).build().build(state).toolDefinitions()).isEmpty();
    }
}
