package com.tongji.agent.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

final class MemoryContentValidator {
    static final String DEFAULT_SCENE = "GLOBAL";
    private static final Pattern SCENE_KEY = Pattern.compile("^[A-Z][A-Z0-9_]{0,31}$");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)密码|口令|密钥|私钥|令牌|身份证|password|passwd|secret|api[-_ ]?key|token|bearer|sk-[\\w-]{8,}"
            + "|1[3-9][0-9]{9}|[0-9]{17}[0-9x]|[0-9]{15}|[^\\s@]{1,64}@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern LEGACY_INDIRECT = Pattern.compile(
            "(?i)引用|转述|示例|举例|例如|比如|改写|假设|假如|扮演|不要记|别记|不许记|不要保存|"
            + "他说|她说|朋友说|同事说|原文|[“”「」『』\"《》]|(?:^|\\n)\\s*>|do not remember|don't remember|example|pretend");

    private static final Pattern OPT_OUT = Pattern.compile(
            "(?i)不要记|别记|不许记|不要保存|do not remember|don't remember");
    private static final Pattern INDIRECT = Pattern.compile(
            "(?i)引用|转述|示例|举例|例如|比如|改写(?!为|成)|(?:把|将)?(?:下面|以下|上面|这段|这句|该段|该句|原文|文案).{0,12}改写[为成]"
            + "|假设|假如|扮演|他说|她说|朋友说|同事说|原文|(?:^|\\n)\\s*>|example|pretend");
    private static final Pattern WHOLE_QUOTED = Pattern.compile("^\\s*[“\"「『].*[”\"」』]\\s*$", Pattern.DOTALL);

    static boolean evidence(List<String> inputs, String quote) {
        return inputs != null && quote != null && !quote.isBlank() && !sensitive(quote)
                && inputs.stream().noneMatch(t -> t != null && OPT_OUT.matcher(t).find())
                && inputs.stream().anyMatch(t -> t != null && t.contains(quote)
                        && !INDIRECT.matcher(t).find() && !WHOLE_QUOTED.matcher(t).matches());
    }

    static boolean legacyEvidence(List<String> inputs, String quote) {
        return !quote.isBlank() && inputs.stream().noneMatch(t -> LEGACY_INDIRECT.matcher(t).find())
                && inputs.stream().anyMatch(t -> t.contains(quote)) && !sensitive(quote);
    }

    private static boolean sensitive(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return SENSITIVE.matcher(normalized).find() || SENSITIVE.matcher(normalized
                .replaceAll("(?U)[\\s\\p{Cf}()\\-]", "")).find();
    }

    static String normalizeSceneKey(String sceneKey) {
        if (sceneKey == null || sceneKey.isBlank()) return DEFAULT_SCENE;
        String value = sceneKey.strip().toUpperCase(Locale.ROOT);
        if (!SCENE_KEY.matcher(value).matches()) throw new IllegalArgumentException("记忆场景无效");
        return value;
    }

    static String validate(String content) {
        if (content == null) throw new IllegalArgumentException("记忆内容无效");
        String value = content.strip();
        if (value.codePointCount(0, value.length()) > 200 || sensitive(value)
                || normalize(value).isBlank() || value.matches("(?s).*\\p{Cs}.*"))
            throw new IllegalArgumentException("记忆内容无效");
        return value;
    }

    private static String normalize(String content) {
        return Normalizer.normalize(content, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "")
                .replaceAll("(?U)\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    static String key(MemoryCategory category, String content) {
        try {
            var bytes = (category.name() + "\n" + normalize(content)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final Pattern WORD = Pattern.compile("\\p{IsHan}+|[\\p{L}\\p{N}&&[^\\p{IsHan}]]{2,}");
    private static final Set<String> STOP = Set.of("我的","我是","喜欢","帮我","一下","一个","可以","希望","怎么",
            "什么","想要","请问","之前","以后","经常","用户","自己","关于","了解","the","and","for","you","with","like");

    static Set<String> tokens(String text) {
        var words = new HashSet<String>();
        var matcher = WORD.matcher(normalize(text));
        while (matcher.find()) {
            String token = matcher.group();
            if (Character.UnicodeScript.of(token.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] points = token.codePoints().toArray();
                for (int i = 1; i < points.length; i++) words.add(new String(points, i - 1, 2));
            } else words.add(token);
        }
        words.removeAll(STOP);
        return words;
    }
}
