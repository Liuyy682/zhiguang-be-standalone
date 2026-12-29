package com.tongji.agent.tool;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.storage.config.OssProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

@Component
public class PostImagesTool implements AgentTool<PostImagesTool.Arguments, PostImagesTool.Observation> {

    private static final int MAX_IMAGES = 20;
    private static final int MAX_URL_LENGTH = 8192;
    private static final Pattern POST_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "get_post_images",
            "为指定的已发布公开帖子提供图片附件。只使用配置的对象存储或 CDN 的 HTTPS 地址；"
                    + "按实际收到的图片回答，并说明不可用的图号。",
            List.of(
                    new ToolParameter("postId", "string",
                            "用户提供或 list_my_posts、search_posts 返回的十进制正整数帖子 ID，必须用字符串表示且在 Long 范围内。",
                            true),
                    new ToolParameter("imageIndexes", "array",
                            "可选的 1-based 图片序号数组，序号必须唯一且为 1 到 20 的整数；省略时读取全部图片。",
                            false, "integer")));

    private final KnowPostMapper knowPostMapper;
    private final ObjectMapper objectMapper;
    private final List<UrlScope> trustedScopes;

    public PostImagesTool(KnowPostMapper knowPostMapper, ObjectMapper objectMapper, OssProperties ossProperties) {
        this.knowPostMapper = knowPostMapper;
        this.objectMapper = objectMapper;
        this.trustedScopes = trustedScopes(ossProperties);
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null || !rawArgs.has("postId")) {
            return Optional.empty();
        }
        var fields = rawArgs.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!"postId".equals(name) && !"imageIndexes".equals(name)) {
                return Optional.empty();
            }
        }

        var postIdNode = rawArgs.get("postId");
        if (!postIdNode.isTextual() || !POST_ID.matcher(postIdNode.textValue()).matches()) {
            return Optional.empty();
        }
        long postId;
        try {
            postId = Long.parseLong(postIdNode.textValue());
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }

        List<Integer> indexes = null;
        if (rawArgs.has("imageIndexes")) {
            JsonNode indexNode = rawArgs.get("imageIndexes");
            if (!indexNode.isArray() || indexNode.isEmpty() || indexNode.size() > MAX_IMAGES) {
                return Optional.empty();
            }
            indexes = new ArrayList<>(indexNode.size());
            Set<Integer> unique = new HashSet<>();
            for (JsonNode value : indexNode) {
                if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                    return Optional.empty();
                }
                int index = value.intValue();
                if (index < 1 || index > MAX_IMAGES || !unique.add(index)) {
                    return Optional.empty();
                }
                indexes.add(index);
            }
            indexes = List.copyOf(indexes);
        }
        return Optional.of(new Arguments(postId, indexes));
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        return Optional.empty();
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        String postId = Long.toString(arguments.postId());
        KnowPost post = knowPostMapper.findById(arguments.postId());
        if (post == null || !"published".equals(post.getStatus()) || !"public".equals(post.getVisible())) {
            return emptyObservation(postId, "unavailable", "帖子不存在或不可公开读取。");
        }

        String storedImages = post.getImgUrls();
        if (storedImages == null || storedImages.isBlank()) {
            return emptyObservation(postId, "no_images", "帖子没有声明图片。");
        }
        JsonNode declaredUrls;
        try {
            declaredUrls = objectMapper.readTree(storedImages);
        } catch (JsonProcessingException exception) {
            return emptyObservation(postId, "invalid_images", "帖子图片元数据格式无效。");
        }
        if (declaredUrls == null || !declaredUrls.isArray() || declaredUrls.size() > MAX_IMAGES) {
            return emptyObservation(postId, "invalid_images", "帖子图片元数据格式无效。");
        }

        int totalImages = declaredUrls.size();
        if (totalImages == 0) {
            return emptyObservation(postId, "no_images", "帖子没有声明图片。");
        }

        List<Image> images = new ArrayList<>();
        List<Integer> unavailableIndexes = new ArrayList<>();
        List<Integer> candidates = arguments.imageIndexes() == null
                ? IntStream.rangeClosed(1, totalImages).boxed().toList()
                : arguments.imageIndexes().stream().sorted().toList();

        for (int index : candidates) {
            String url = index <= totalImages ? declaredUrls.get(index - 1).textValue() : null;
            if (isTrustedImageUrl(url)) {
                images.add(new Image(index, url));
            } else {
                unavailableIndexes.add(index);
            }
        }

        String status = unavailableIndexes.isEmpty() ? "ok"
                : images.isEmpty() ? "unavailable" : "partial";
        String detail = switch (status) {
            case "ok" -> "已提供所选图片链接。";
            case "partial" -> "部分图片链接不可用；unavailableIndexes 列出对应序号。";
            default -> "所选图片链接均不可用；unavailableIndexes 列出对应序号。";
        };
        return new Observation(postId, status, detail, totalImages,
                images.stream().map(Image::index).toList(), unavailableIndexes, images);
    }

    private static Observation emptyObservation(String postId, String status, String detail) {
        return new Observation(postId, status, detail, 0, List.of(), List.of(), List.of());
    }

    private boolean isTrustedImageUrl(String value) {
        if (value == null || value.length() > MAX_URL_LENGTH) {
            return false;
        }
        URI uri = httpsUri(value);
        return uri != null && trustedScopes.stream().anyMatch(scope -> scope.matches(uri));
    }

    private static URI httpsUri(String value) {
        try {
            URI uri = new URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                    || uri.getHost() == null || uri.getRawFragment() != null || hasTraversal(uri.getRawPath())) {
                return null;
            }
            return uri;
        } catch (URISyntaxException exception) {
            return null;
        }
    }

    private static boolean hasTraversal(String rawPath) {
        if (rawPath == null) {
            return false;
        }
        String normalized = rawPath.toLowerCase(Locale.ROOT);
        if (normalized.contains("%2e") || normalized.contains("%2f") || normalized.contains("%5c")) {
            return true;
        }
        for (String segment : rawPath.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static List<UrlScope> trustedScopes(OssProperties properties) {
        List<UrlScope> scopes = new ArrayList<>(2);
        URI endpoint = configuredUri(properties.getEndpoint());
        String bucket = properties.getBucket();
        if (endpoint != null && bucket != null && !bucket.isBlank()
                && (endpoint.getRawPath().isEmpty() || "/".equals(endpoint.getRawPath()))) {
            scopes.add(new UrlScope(bucket + "." + endpoint.getHost(), httpsPort(endpoint), ""));
        }
        URI cdn = configuredUri(properties.getPublicDomain());
        if (cdn != null) {
            scopes.add(new UrlScope(cdn.getHost(), httpsPort(cdn), cdn.getRawPath().replaceFirst("/+$", "")));
        }
        return List.copyOf(scopes);
    }

    private static URI configuredUri(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        URI uri = httpsUri(value.contains("://") ? value : "https://" + value);
        return uri != null && uri.getRawQuery() == null ? uri : null;
    }

    private static int httpsPort(URI uri) {
        return uri.getPort() == -1 ? 443 : uri.getPort();
    }

    public record Arguments(long postId, List<Integer> imageIndexes) {
    }

    public record Observation(String postId, String status, String detail, int totalImages,
                              List<Integer> availableIndexes, List<Integer> unavailableIndexes,
                              @JsonIgnore List<Image> images) {
        public Observation {
            availableIndexes = List.copyOf(availableIndexes);
            unavailableIndexes = List.copyOf(unavailableIndexes);
            images = List.copyOf(images);
        }
    }

    public record Image(int index, String url) {
    }

    private record UrlScope(String host, int port, String pathPrefix) {
        private boolean matches(URI uri) {
            String path = uri.getRawPath();
            return host.equalsIgnoreCase(uri.getHost()) && port == httpsPort(uri)
                    && (pathPrefix.isEmpty() || path.equals(pathPrefix) || path.startsWith(pathPrefix + "/"));
        }
    }

    @Override
    public List<Image> extractImages(Observation observation) {
        return observation.images();
    }
}
