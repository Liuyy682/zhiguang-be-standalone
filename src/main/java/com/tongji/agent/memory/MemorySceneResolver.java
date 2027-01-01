package com.tongji.agent.memory;

import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

public final class MemorySceneResolver {
    private MemorySceneResolver() {}
    static final String GLOBAL = MemoryContentValidator.DEFAULT_SCENE;
    static final String TRAVEL_GUIDE = "TRAVEL_GUIDE";
    static final String TECH_ARTICLE = "TECH_ARTICLE";
    static final String GENERAL_CREATION = "GENERAL_CREATION";
    static final Set<String> CONTROLLED_SCENES = Set.of(GLOBAL, TRAVEL_GUIDE, TECH_ARTICLE, GENERAL_CREATION);
    enum Kind { EXPLICIT_SCENE, EXPLICIT_GLOBAL, UNKNOWN, CONFLICT }
    record Result(Kind kind, String sceneKey) {}
    private static final Result UNKNOWN = new Result(Kind.UNKNOWN, GLOBAL);
    private static final Result CONFLICT = new Result(Kind.CONFLICT, GLOBAL);
    private static final Pattern ALL = Pattern.compile("所有内容|全部内容|所有文章|全部文章|任何内容|通用规则|全局偏好|全局规则|通用写作|通用偏好|不限场景");
    private static final String TRAVEL_SCOPE = "旅游攻略|旅行攻略|旅行指南|出游攻略|旅游指南";
    private static final String TECH_SCOPE = "技术文章|技术解析|技术博客|架构文章|代码解析";
    private static final Pattern SCOPE = Pattern.compile(TRAVEL_SCOPE + "|" + TECH_SCOPE);
    private static final Pattern TRAVEL = Pattern.compile(TRAVEL_SCOPE + "|旅游|旅行|出游|两日游|三日游|一日游|行程安排|行程规划|景点|景区|西湖|古城|老街|民宿|自驾游");
    private static final Pattern TECH = Pattern.compile(TECH_SCOPE + "|线程池|分布式锁|缓存穿透|消息队列|数据库事务|数据库调优|数据库|垃圾回收|网络协议|微服务|并发|索引|容器|Redis|MySQL|JVM|缓存架构|架构", Pattern.CASE_INSENSITIVE);
    private static final Pattern CREATION = Pattern.compile("写文案|写帖子|写笔记|发帖子|写作风格|草稿");

    static boolean isControlledScene(String scene) {
        return scene != null && CONTROLLED_SCENES.contains(scene);
    }

    static String resolveKnownSceneOrNull(String raw) {
        String scene = raw == null ? null : raw.strip().toUpperCase(Locale.ROOT);
        return isControlledScene(scene) ? scene : null;
    }

    static String requireControlledScene(String raw) {
        var scene = resolveKnownSceneOrNull(raw);
        if (scene == null) throw new IllegalArgumentException("记忆场景无效");
        return scene;
    }

    static Result analyze(String text) {
        if (text == null || text.isBlank()) return UNKNOWN;
        if (ALL.matcher(text).find())
            return SCOPE.matcher(text).find() ? CONFLICT : new Result(Kind.EXPLICIT_GLOBAL, GLOBAL);
        boolean travel = TRAVEL.matcher(text).find();
        boolean tech = TECH.matcher(text).find();
        if (travel && tech) return CONFLICT;
        if (travel) return new Result(Kind.EXPLICIT_SCENE, TRAVEL_GUIDE);
        if (tech) return new Result(Kind.EXPLICIT_SCENE, TECH_ARTICLE);
        if (CREATION.matcher(text).find()) return new Result(Kind.EXPLICIT_SCENE, GENERAL_CREATION);
        return UNKNOWN;
    }

    static Result resolveDetailed(String message, List<String> recent) {
        var result = analyze(message);
        if (recent != null && result.kind == Kind.UNKNOWN) {
            for (String turn : recent) {
                result = analyze(turn);
                if (result.kind != Kind.UNKNOWN) break;
            }
        }
        return result;
    }

    static String resolve(String message, List<String> recent) {
        return resolveDetailed(message, recent).sceneKey;
    }

    static Result resolveFromInputs(List<String> inputs) {
        return resolveDetailed(null, inputs.reversed());
    }

    public static List<String> recentTurns(JdbcTemplate jdbc, long user, String conversation,
                                           long boundary, long anchor, boolean shifted) {
        if (shifted || anchor <= boundary) return List.of();
        return jdbc.queryForList("""
                WITH turns AS (
                    SELECT run_id,seq,content FROM agent_message
                    WHERE user_id=? AND conversation_id=? AND seq>? AND seq<=?
                    AND role IN ('USER','USER_GUIDANCE')
                ), recent AS (SELECT run_id FROM turns GROUP BY run_id ORDER BY MAX(seq) DESC LIMIT 3)
                SELECT m.content FROM turns m JOIN recent USING(run_id) ORDER BY m.seq DESC
                """, String.class, user, conversation, boundary, anchor);
    }
}
