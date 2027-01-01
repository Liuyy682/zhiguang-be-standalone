package com.tongji.agent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.model.AgentReportClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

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

    @Test void evidenceScopeAndConfig() {
        for (String text : List.of("改为“案例”", "改写为步行", "我今后偏好“步行”")) {
            assertThat(MemoryContentValidator.legacyEvidence(List.of(text), text)).isFalse();
            assertThat(MemoryContentValidator.evidence(List.of("朋友说其他事情", text), text)).isTrue();
            assertThat(MemoryContentValidator.evidence(List.of(text, "别记"), text)).isFalse();
        }
        for (String text : List.of("“我以后都坐地铁”", "把下面这句话改写为第一人称：我以后都坐地铁",
                "请将这段话改写成我喜欢步行的表达", "朋友说步行", "引用步行", "假设步行", "转述步行",
                "帮我改写步行", "不要记步行", "密码123", "> 步行"))
            assertThat(MemoryContentValidator.evidence(List.of(text), text)).isFalse();
        assertThat(MemoryContentValidator.evidence(List.of("步", "行"), "步行")).isFalse();
        assertThat(new AgentMemoryProperties(6,2048,100,5000,60,3,30,17))
                .isEqualTo(new AgentMemoryProperties(6,2048,100,5000,60,3,30,17,true,20,8));
        assertThatThrownBy(() -> new AgentMemoryProperties(1,256,1,1,1,1,0,1,true,0,0))
                .hasMessage("长期记忆配置无效");
        assertThatThrownBy(() -> new AgentMemoryProperties(1,256,1,1,1,1,0,1,true,1,-1))
                .hasMessage("长期记忆配置无效");
    }

    private static final String OP = """
            {"action":"SUPERSEDE","targetRef":"M1","memoryKey":"TRANSPORT_MODE",
             "category":"USER_PREFERENCE","content":"新偏好","evidence":"步行"}
            """;

    private List<AgentMemoryExtractorClient.Operation> extract(String response) {
        when(transport.completeWithin(anyList(),any())).thenReturn(response);
        var row = new AgentMemoryService.ExistingMemoryRef("M1", java.util.UUID.randomUUID(), 1, "GLOBAL",
                MemoryKey.TRANSPORT_MODE, MemoryCategory.USER_PREFERENCE, "地铁",
                java.time.LocalDateTime.now(), MemorySourceType.AUTO);
        return client.extractWithConflictResolution(List.of(new AgentMemoryExtractorClient.InputTurn(
                1,"user_message","步行")), List.of(row));
    }

    @Test void strictOperations() {
        String ok = "{\"operations\":[" + OP + "]}";
        for (String bad : List.of(ok+"{}", ok.replace("M1\"", "M1\",\"extra\":1"),
                ok.replace("\"M1\"", "42"), ok.replace("\"步行\"", "null"),
                "{\"operations\":[],\"operations\":[]}", "{\"operations\":[1,2,3,4,5,6]}",
                "{\"operations\":[],\"extra\":null}", "{\"candidates\":[]}"))
            assertThatThrownBy(() -> extract(bad)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("MEMORY_EXTRACTION_FAILED").hasNoCause();
    }

    @Test void filterAndCoalesce() {
        String add = OP.replace("SUPERSEDE","ADD");
        var result = extract("{\"operations\":[" + String.join(",", OP.replace("M1","M2"),
                OP.replace("TRANSPORT_MODE","BUDGET_LIMIT"), OP.replace("TRANSPORT_MODE","UNKNOWN"),
                add.replace("TRANSPORT_MODE","UNKNOWN"), OP.replace("步行","飞机")) + "]}");
        assertThat(result).containsExactly(new AgentMemoryExtractorClient.Operation(
                MemoryConflictResolver.Action.ADD,null,null,MemoryCategory.USER_PREFERENCE,"新偏好"));
        var latest = extract("{\"operations\":[" + String.join(",", add, OP,
                OP.replace("SUPERSEDE","SKIP").replace("\"TRANSPORT_MODE\"","null")) + "]}");
        assertThat(latest).singleElement().extracting(AgentMemoryExtractorClient.Operation::action)
                .isEqualTo(MemoryConflictResolver.Action.SKIP);
        assertThat(extract("{\"operations\":[" + OP.replace("\"M1\"","null") + "]}")).hasSize(1);
    }

    @Test void switches() {
        assertThat(new AgentMemoryProperties(6,2048,100,1,1,1,0,1).effectiveSceneIsolation()).isTrue();
        assertThat(new AgentMemoryProperties(6,2048,100,1,1,1,0,1,false,20,8).sceneIsolationEnabled()).isFalse();
        for (boolean conflict : List.of(true,false))
            assertThat(new AgentMemoryProperties(6,2048,100,1,1,1,0,1,conflict,20,8,!conflict)
                    .effectiveSceneIsolation()).isFalse();
    }

    private AgentMemoryService.ExistingMemoryRef budget(String ref, String scene) {
        return new AgentMemoryService.ExistingMemoryRef(ref, java.util.UUID.randomUUID(),1,scene,
                MemoryKey.BUDGET_LIMIT, MemoryCategory.USER_PREFERENCE,"预算500",java.time.LocalDateTime.now(),
                MemorySourceType.AUTO);
    }

    @Test void sceneProtocolAndEvidence() {
        var rows = List.of(budget("M1","GLOBAL"),budget("M2","TRAVEL_GUIDE"));
        var inputs = List.of(new AgentMemoryExtractorClient.InputTurn(1,"user_message","以后预算300"));
        String op = OP.replace("TRANSPORT_MODE","BUDGET_LIMIT").replace("步行","预算300").replace("M1","M2");
        String scoped = op.replace("{","{\"sceneKey\":null,");
        for (String bad : List.of(op,scoped.replace("null","42"),scoped.replace("sceneKey","unexpected"))) {
            when(transport.completeWithin(anyList(),any())).thenReturn("{\"operations\":["+bad+"]}");
            assertThatThrownBy(() -> client.extractWithConflictResolution(inputs,rows,null))
                    .hasMessage("MEMORY_EXTRACTION_FAILED").hasNoCause();
        }
        when(transport.completeWithin(anyList(),any())).thenReturn("{\"operations\":["+scoped+"]}");
        assertThat(client.extractWithConflictResolution(inputs,rows,null)).isEmpty();
        assertThat(client.extractWithConflictResolution(inputs,rows,"TRAVEL_GUIDE")).singleElement()
                .extracting(AgentMemoryExtractorClient.Operation::sceneKey).isEqualTo("TRAVEL_GUIDE");
        assertThat(client.extractWithConflictResolution(inputs,rows.subList(1,2),null)).hasSize(1);
        var turns = List.of(new AgentMemoryExtractorClient.InputTurn(1,"user_message","旅游攻略预算300"),
                new AgentMemoryExtractorClient.InputTurn(2,"user_guidance","所有内容预算300，默认500"));
        assertThat(client.extractWithConflictResolution(turns,rows,"TRAVEL_GUIDE")).isEmpty();
        String add = scoped.replace("SUPERSEDE","ADD");
        when(transport.completeWithin(anyList(),any())).thenReturn("{\"operations\":["+add+"]}");
        assertThat(client.extractWithConflictResolution(inputs,rows,null)).isEmpty();
        String local = add.replace("预算300","旅游攻略");
        when(transport.completeWithin(anyList(),any())).thenReturn("{\"operations\":["+local+","+add+","+local+"]}");
        assertThat(client.extractWithConflictResolution(turns,rows,null))
                .extracting(AgentMemoryExtractorClient.Operation::sceneKey).containsExactly("GLOBAL","TRAVEL_GUIDE");
    }

    @Test void promptGuidanceForMemoryKeyAndScene() {
        var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        when(transport.completeWithin(captor.capture(), any())).thenReturn("{\"operations\":[]}");
        var inputs = List.of(new AgentMemoryExtractorClient.InputTurn(1, "user_message", "测试"));
        client.extractWithConflictResolution(inputs, List.of());
        client.extractWithConflictResolution(inputs, List.of(), "TECH_ARTICLE");
        var calls = captor.getAllValues();
        var cPrompt = ((org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage) calls.get(0).getFirst()).content();
        var dPrompt = ((org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage) calls.get(1).getFirst()).content();
        assertThat(cPrompt).startsWith("仅从用户本人").doesNotContain("sceneKey")
                .contains("TRANSPORT_MODE(出行/交通方式)", "CONTENT_STYLE(内容侧重如案例/源码/原理/实战)",
                        "不用于交通方式或内容侧重", "语气/表情优先用对应单值键");
        assertThat(dPrompt).startsWith("仅从用户本人").contains("sceneKey",
                "同一维度的偏好在 GLOBAL 与具体场景下须保持相同的 memoryKey，以支持局部覆盖全局。");
    }
}
