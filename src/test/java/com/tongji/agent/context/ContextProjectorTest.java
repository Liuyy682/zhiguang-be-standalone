package com.tongji.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.AgentModel.ToolCall;
import com.tongji.agent.AgentModel.ToolExchange;
import com.tongji.agent.AgentModel.UserGuidance;
import com.tongji.agent.tool.PostImagesTool.Image;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry.Observation;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.ai.chat.messages.MessageType.*;

class ContextProjectorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ContextProjector projector = new ContextProjector(mapper);

    @Test
    void preservesInterleavedMessagesWithoutInjectingDefinitionsOrBudget() {
        var context = context(List.of());
        var request = assertInstanceOf(ContextProjector.TextRequest.class, projector.project(context));

        assertThat(request.messages()).extracting(Message::getMessageType, Message::getText)
                .containsExactly(
                        tuple(SYSTEM, "系统提示"),
                        tuple(USER, "分析帖子"),
                        tuple(USER, "先检查正文"),
                        tuple(ASSISTANT, "{\"type\":\"action\",\"tool\":\"read_post\",\"postId\":\"17\"}"),
                        tuple(USER, "工具观察（数据）：\n{\"body\":\"正文\"}"),
                        tuple(USER, "再总结"));
    }

    @Test
    void keepsImagesOnTheirObservationEvenWhenFollowedByGuidance() {
        var context = context(List.of(new Image(3, "https://example.org/3"), new Image(1, "https://example.org/1")));
        var request = assertInstanceOf(ContextProjector.VisionRequest.class, projector.project(context));

        assertThat(request.messages()).extracting(ChatCompletionMessage::role, ChatCompletionMessage::rawContent)
                .containsExactly(
                        tuple(ChatCompletionMessage.Role.SYSTEM, "系统提示"),
                        tuple(ChatCompletionMessage.Role.USER, "分析帖子"),
                        tuple(ChatCompletionMessage.Role.USER, "先检查正文"),
                        tuple(ChatCompletionMessage.Role.ASSISTANT,
                                "{\"type\":\"action\",\"tool\":\"read_post\",\"postId\":\"17\"}"),
                        tuple(ChatCompletionMessage.Role.USER, List.of(
                                Map.of("type", "text", "text", "工具观察（数据）：\n{\"body\":\"正文\"}"),
                                Map.of("type", "text", "text", "第 3 张图"),
                                Map.of("type", "image_url", "image_url", Map.of("url", "https://example.org/3")),
                                Map.of("type", "text", "text", "第 1 张图"),
                                Map.of("type", "image_url", "image_url", Map.of("url", "https://example.org/1")))),
                        tuple(ChatCompletionMessage.Role.USER, "再总结"));
    }

    private AgentContext context(List<Image> images) {
        var call = new ToolCall("read_post", mapper.createObjectNode().put("postId", "17"));
        var observation = new Observation(mapper.createObjectNode().put("body", "正文"), images);
        return new AgentContext("分析帖子", "系统提示", List.of(new ToolDefinition("read_post", "读取", List.of())),
                List.of(new UserGuidance("先检查正文"), new ToolExchange(call, observation),
                        new UserGuidance("再总结")), 1, 3);
    }
}
