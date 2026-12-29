package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.approval.AgentApprovalProperties;
import com.tongji.agent.context.AgentContextBuilder;
import com.tongji.agent.context.ContextBudgetManager;
import com.tongji.agent.conversation.AgentConversationProperties;
import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.memory.AgentMemoryService;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.skill.SkillRegistry;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.UnsatisfiedDependencyException;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.getField;

class AgentWiringTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolRegistry tools = new ToolRegistry(List.of(), mapper);
    private final JdbcTemplate jdbc = new JdbcTemplate(mock(DataSource.class));
    private final AgentTaskProperties tasks = new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5);
    private final AgentConversationProperties config = new AgentConversationProperties(1, 7, 5000, 60, 2, 0, 30, 3, 2048, 8192);

    @ParameterizedTest
    @CsvSource({"false,false,false", "true,false,false", "false,true,true", "true,true,true",
            "true,true,false", "true,false,true"})
    void springGroupsServicesWithPermissions(boolean permission, boolean history, boolean memory) {
        var beans = new DefaultListableBeanFactory();
        var policy = mock(PostResourceAccessPolicy.class);
        var conversations = mock(ConversationHistory.class);
        var memories = mock(AgentMemoryService.class);
        if (permission) beans.registerSingleton("policy", policy);
        if (history) beans.registerSingleton("history", conversations);
        if (memory) beans.registerSingleton("memory", memories);
        var skills = mock(SkillRegistry.class);
        when(skills.enabled()).thenReturn(true);
        var context = new AgentContextBuilder(tools, mock(ContextBudgetManager.class), skills,
                beans.getBeanProvider(ConversationHistory.class), beans.getBeanProvider(AgentMemoryService.class),
                beans.getBeanProvider(PostResourceAccessPolicy.class));
        assertThat(getField(context, "permissions")).isSameAs(permission && (history || memory) ? policy : null);
        assertThat(getField(context, "conversations")).isSameAs(permission && history ? conversations : null);
        assertThat(getField(context, "memories")).isSameAs(permission && memory ? memories : null);
        verify(skills).validate(tools.definitions());
    }

    @Test
    void contextDefaultsAndExplicitServices() {
        var context = AgentContextBuilder.builder(tools).build();
        assertThat(context.build(AgentRunState.syncBuilder("请求", 1).build()).toolDefinitions()).isEmpty();
        assertThat(((SkillRegistry) getField(context, "skills")).enabled()).isFalse();
        var policy = mock(PostResourceAccessPolicy.class);
        var skills = mock(SkillRegistry.class);
        var custom = AgentContextBuilder.builder(tools).skills(skills).permissions(policy).build();
        assertThat(getField(custom, "permissions")).isSameAs(policy);
        verify(skills, never()).validate(any());
        when(skills.enabled()).thenReturn(true);
        AgentContextBuilder.builder(tools).skills(skills).build();
        verify(skills).validate(tools.definitions());
    }

    @Test
    void rejectsMissingContextDependencies() {
        assertThatIllegalArgumentException().isThrownBy(() -> AgentContextBuilder.builder(null));
        assertThatIllegalArgumentException().isThrownBy(() -> AgentContextBuilder.builder(tools).skills(null));
        assertThatIllegalArgumentException().isThrownBy(() -> AgentContextBuilder.builder(tools).budgetManager(null));
        for (var builder : List.of(AgentContextBuilder.builder(tools).memories(mock(AgentMemoryService.class)),
                AgentContextBuilder.builder(tools).conversations(mock(ConversationHistory.class)))) {
            assertThatIllegalArgumentException().isThrownBy(builder::build)
                    .withMessage("启用会话或记忆上下文时必须提供权限策略");
        }
    }

    private AnnotationConfigApplicationContext repositoryContext() {
        var context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("jdbc", jdbc);
        context.getBeanFactory().registerSingleton("mapper", mapper);
        context.getBeanFactory().registerSingleton("tasks", tasks);
        context.register(JdbcAgentRunRepository.class);
        return context;
    }

    @Test
    void springRequiresConversationConfig() {
        try (var context = repositoryContext()) {
            assertThatThrownBy(context::refresh).isInstanceOf(UnsatisfiedDependencyException.class)
                    .hasMessageContaining("AgentConversationProperties");
        }
    }

    @Test
    void springConfigAndFallbacks() {
        try (var context = repositoryContext()) {
            context.getBeanFactory().registerSingleton("config", config);
            context.refresh();
            var repo = context.getBean(JdbcAgentRunRepository.class);
            assertThat(getField(repo, "summaryTriggerTurns")).isEqualTo(7);
            assertDefaults(repo);
        }
    }

    @Test
    void springUsesProvidedCollaborators() {
        try (var context = repositoryContext()) {
            var beans = context.getBeanFactory();
            var manager = mock(PlatformTransactionManager.class);
            var memories = mock(AgentMemoryService.class);
            var permissions = mock(PostResourceAccessPolicy.class);
            beans.registerSingleton("config", config);
            beans.registerSingleton("approval", new AgentApprovalProperties(21));
            beans.registerSingleton("manager", manager);
            beans.registerSingleton("memories", memories);
            beans.registerSingleton("permissions", permissions);
            context.refresh();
            var repo = context.getBean(JdbcAgentRunRepository.class);
            assertThat(getField(repo, "approvalTimeoutSeconds")).isEqualTo(21);
            assertThat(getField(repo, "memories")).isSameAs(memories);
            assertThat(getField(repo, "permissions")).isSameAs(permissions);
            assertTransactions(repo, manager);
        }
    }

    @Test
    void repositoryDefaultsAndOverrides() {
        var repo = JdbcAgentRunRepository.builder(jdbc, mapper, tasks)
                .transactionManager(null).memories(null).permissions(null).build();
        assertThat(getField(repo, "summaryTriggerTurns")).isEqualTo(4);
        assertDefaults(repo);
        var manager = mock(PlatformTransactionManager.class);
        var custom = JdbcAgentRunRepository.builder(new JdbcTemplate(), mapper, tasks)
                .transactionManager(manager).conversationProperties(config)
                .approvalProperties(new AgentApprovalProperties(42)).build();
        assertThat(getField(custom, "summaryTriggerTurns")).isEqualTo(7);
        assertThat(getField(custom, "approvalTimeoutSeconds")).isEqualTo(42);
        assertTransactions(custom, manager);
    }

    private void assertDefaults(JdbcAgentRunRepository repo) {
        assertThat(getField(repo, "approvalTimeoutSeconds")).isEqualTo(600);
        var tx = (TransactionTemplate) getField(repo, "transaction");
        var manager = (DataSourceTransactionManager) tx.getTransactionManager();
        assertThat(manager.getDataSource()).isSameAs(jdbc.getDataSource());
        assertTransactions(repo, manager);
    }

    private void assertTransactions(JdbcAgentRunRepository repo, PlatformTransactionManager manager) {
        var tx = (TransactionTemplate) getField(repo, "transaction");
        var snapshot = (TransactionTemplate) getField(repo, "snapshotTransaction");
        for (var template : List.of(tx, snapshot)) {
            assertThat(template.getTransactionManager()).isSameAs(manager);
            assertThat(template.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
        assertThat(snapshot.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Test
    void rejectsMissingRepositoryDependencies() {
        assertThatIllegalArgumentException().isThrownBy(() -> JdbcAgentRunRepository.builder(null, mapper, tasks));
        assertThatIllegalArgumentException().isThrownBy(() -> JdbcAgentRunRepository.builder(jdbc, null, tasks));
        assertThatIllegalArgumentException().isThrownBy(() -> JdbcAgentRunRepository.builder(jdbc, mapper, null));
        var builder = JdbcAgentRunRepository.builder(jdbc, mapper, tasks);
        assertThatIllegalArgumentException().isThrownBy(() -> builder.approvalProperties(null));
        assertThatIllegalArgumentException().isThrownBy(() -> builder.conversationProperties(null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                JdbcAgentRunRepository.builder(new JdbcTemplate(), mapper, tasks).build())
                .withMessage("AgentRunRepository 需要配置数据源");
    }
}
