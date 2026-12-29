package com.tongji.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.model.AgentModel.ToolExchange;
import com.tongji.agent.model.AgentModel.UserGuidance;
import com.tongji.agent.tool.ToolDefinition;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;

@Component
public class ContextProjector {
    private final ObjectMapper mapper;

    public ContextProjector(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    ObjectMapper mapper() { return mapper; }

    // 与 HTTP 共用紧凑 JSON，计入消息、附件 URL 和完整工具声明，像素另计。
    public long measureProjectedTextBytes(ContextEnvelope context) {
        return project(context).input().toString().getBytes(StandardCharsets.UTF_8).length;
    }

    public record ProjectedRequest(ObjectNode input, boolean hasImages) {}

    public ObjectNode memoryJson(java.util.List<ContextEnvelope.MemoryEntry> entries) {
        return envelope("memory_context", "REFERENCE").put("precedence", "CURRENT_REQUEST_FIRST")
                .set("memories", mapper.valueToTree(entries));
    }

    public ProjectedRequest project(ContextEnvelope context) {
        var input = mapper.createObjectNode();
        var messages = input.putArray("messages");
        var tail = envelope("runtime_context", "HOST_STATE");
        tail.set("runtime_state", mapper.valueToTree(context.runtimeState()));
        var mode = context.outputContract().mode();
        tail.putObject("output_contract").put("mode", mode.name()).put("instructions",
                mode == ContextEnvelope.Mode.FINAL_ONLY ? "本轮禁止调用工具，请直接给出最终回答。" : "调用一个工具或直接给出最终回答。");

        var prompt = new StringBuilder(context.systemPrompt());
        var skills = context.skillCatalog();
        if (skills != null && !skills.catalog().isEmpty()) {
            prompt.append("\n可用技能目录（CAPABILITY）\n须通过原生工具 read_skill 激活后方可使用对应业务工具。\n");
            for (var skill : skills.catalog()) {
                prompt.append(skill.name()).append(" ").append(skill.description()).append('\n');
            }
        }
        if (skills != null && !skills.activatedSkills().isEmpty()) {
            tail.set("activated_skills", mapper.valueToTree(skills.activatedSkills()));
            var guides = tail.putArray("active_skill_guides");
            for (var guide : skills.activeGuides()) {
                guides.addObject().put("trust", "CAPABILITY").put("name", guide.name())
                        .put("instructions", guide.instructions());
            }
        }
        if (context.catalog() != null) {
            var tools = input.putArray("tools");
            context.toolDefinitions().forEach(tool -> appendSchema(tools, tool));
            input.put("tool_choice", "auto");
            if (!context.catalog().guidelines().isEmpty()) {
                tail.set("guidelines", mapper.valueToTree(context.catalog().guidelines()));
            }
        }
        messages.addObject().put("role", "system").put("content", prompt.toString());
        if (context.memoryContext() != null) user(messages, memoryJson(context.memoryContext().memories()));
        if (context.reference() != null) {
            user(messages, envelope("conversation_summary", "REFERENCE").set("content", mapper.valueToTree(context.reference())));
        }
        for (var m : context.priorMessages()) {
            boolean assistant = m.role().equals("ASSISTANT");
            var content = envelope(assistant ? "conversation_history_assistant" : "conversation_history_user", "CONVERSATION")
                    .put("seq", m.seq()).put("content", m.content());
            messages.addObject().put("role", assistant ? "assistant" : "user").put("content", content.toString());
        }
        if (context.focus() != null) user(messages, envelope("focus", "HOST_STATE")
                .put("summary", context.focus().summary()).put("topicShifted", context.focus().topicShifted()));
        if (context.isProactive()) {
            user(messages, envelope("execution_context", "HOST_STATE").set("content", mapper.valueToTree(context.executionContext())));
            user(messages, envelope("system_trigger", "HOST_STATE").put("content", context.question()));
        } else user(messages, envelope("user_request", "CONVERSATION").put("content", context.question()));
        appendHistory(messages, context.current());
        user(messages, tail);
        return new ProjectedRequest(input, context.imageCount() > 0);
    }

    private static void appendSchema(ArrayNode tools, ToolDefinition tool) {
        var function = tools.addObject().put("type", "function").putObject("function")
                .put("name", tool.name()).put("description", tool.description());
        var schema = function.putObject("parameters").put("type", "object");
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (var parameter : tool.parameters()) {
            var property = properties.putObject(parameter.name()).put("type", parameter.type());
            if (parameter.itemType() != null) property.putObject("items").put("type", parameter.itemType());
            property.put("description", parameter.description());
            if (parameter.required()) required.add(parameter.name());
        }
        schema.put("additionalProperties", false);
    }

    private ObjectNode envelope(String type, String trust) {
        return mapper.createObjectNode().put("type", type).put("trust", trust);
    }

    private static void user(ArrayNode messages, ObjectNode content) {
        messages.addObject().put("role", "user").put("content", content.toString());
    }

    private void appendHistory(ArrayNode messages, ContextEnvelope.CurrentContext current) {
        var ids = new HashSet<String>();
        for (var entry : current.historyView()) {
            if (entry instanceof ToolExchange exchange) {
                String id = exchange.toolCall().callId();
                if (id != null && !ids.add(id)) throw new IllegalArgumentException("历史工具调用 ID 重复");
            }
        }
        int ordinal = 0;
        for (var entry : current.historyView()) {
            if (entry instanceof UserGuidance guidance) {
                user(messages, envelope("user_addition", "CONVERSATION").put("content", guidance.message()));
                continue;
            }
            var exchange = (ToolExchange) entry;
            ordinal++;
            String id = exchange.toolCall().callId();
            if (id == null) {
                String base = String.format(Locale.ROOT, "legacy_call_%02d", ordinal);
                id = base;
                for (int suffix = 1; !ids.add(id); suffix++) id = base + "_" + suffix;
            }
            appendExchange(messages, exchange, id);
        }
    }

    private void appendExchange(ArrayNode messages, ToolExchange exchange, String id) {
        var call = exchange.toolCall();
        messages.addObject().put("role", "assistant").putNull("content").putArray("tool_calls")
                .addObject().put("id", id).put("type", "function").putObject("function")
                .put("name", call.name()).put("arguments", call.arguments().toString());
        var observation = exchange.observation();
        var content = envelope("tool_observation", "REFERENCE");
        content.set("content", observation.data());
        messages.addObject().put("role", "tool").put("tool_call_id", id).put("name", call.name())
                .put("content", content.toString());
        if (observation.images().isEmpty()) return;
        var blocks = messages.addObject().put("role", "user").putArray("content");
        var header = envelope("tool_image_attachments", "REFERENCE").put("toolCallId", id).put("tool", call.name());
        blocks.addObject().put("type", "text").put("text", header.toString());
        for (var image : observation.images()) {
            blocks.addObject().put("type", "text").put("text", "第 " + image.index() + " 张图");
            blocks.addObject().put("type", "image_url").putObject("image_url").put("url", image.url());
        }
    }
}
