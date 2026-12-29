package com.tongji.agent.conversation;

import java.util.Set;
import java.util.regex.Pattern;

public final class TopicShiftDetector {
    private static final Pattern SHIFT = Pattern.compile("换个话题|新话题|不说这个了|先不管刚才|重新开始|另一个不相关的问题");
    private static final Pattern CONTINUE = Pattern.compile("对比|相比|区别|刚才|上一篇|一起|还有|同样|也看|不是|除了|别看|比较|之前|上次|不要|不用");
    private static final Pattern POST = Pattern.compile("(?:帖子|文章|笔记)\\s*#?\\s*([1-9][0-9]{0,18})(?![0-9])");

    public static boolean needsKnownPosts(boolean explicit, String message) {
        return !explicit && !SHIFT.matcher(message).find() && !CONTINUE.matcher(message).find() && POST.matcher(message).find();
    }

    public static boolean shifted(boolean explicit, String message, Set<String> known) {
        if (explicit || SHIFT.matcher(message).find()) return true;
        if (known.isEmpty() || CONTINUE.matcher(message).find()) return false;
        var matcher = POST.matcher(message);
        boolean mentioned = false;
        while (matcher.find()) {
            if (known.contains(matcher.group(1))) return false;
            mentioned = true;
        }
        return mentioned;
    }
}
