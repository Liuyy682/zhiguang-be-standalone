package com.tongji.agent.security;

import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
public class PostResourceAccessPolicy {
    public static final String REDACTED = "[该条历史回复引用的站内资料已删除或当前无权访问，内容已省略]";
    private final KnowPostMapper posts;
    private final AgentCommentAccessChecker comments;

    public PostResourceAccessPolicy(KnowPostMapper posts, Optional<AgentCommentAccessChecker> comments) {
        this.posts = posts;
        this.comments = comments.orElse((id, ids) -> Set.of());
    }

    public Check check(long user) { return new Check(user); }

    public final class Check {
        private final long user;
        private final Map<Long,Optional<KnowPost>> cache = new HashMap<>();
        private final Map<Long,Map<Long,Boolean>> existing = new HashMap<>();

        private Check(long user) { this.user = user; }

        public boolean allows(Collection<ReferencedResource> refs) {
            var missing = new HashMap<Long,Set<Long>>();
            for (var ref : refs) {
                if (ref.commentId() != null && ref.commentId() <= 0) return false;
                var post = cache.computeIfAbsent(ref.postId(), id -> Optional.ofNullable(posts.findById(id)));
                if (post.isEmpty() || !allowed(post.get(), ref.scope())) return false;
                if (ref.commentId() != null && !existing.computeIfAbsent(ref.postId(), k -> new HashMap<>())
                        .containsKey(ref.commentId())) {
                    missing.computeIfAbsent(ref.postId(), k -> new HashSet<>()).add(ref.commentId());
                }
            }
            missing.forEach((id, ids) -> {
                var found = comments.existingCommentIds(id, ids);
                ids.forEach(c -> existing.get(id).put(c, found.contains(c)));
            });
            return refs.stream().allMatch(r -> r.commentId() == null || existing.get(r.postId()).get(r.commentId()));
        }

        private boolean allowed(KnowPost p, AccessScope scope) {
            boolean owner = Objects.equals(p.getCreatorId(), user);
            boolean published = "published".equals(p.getStatus());
            boolean visible = published && "public".equals(p.getVisible());
            return switch (scope) {
                case READ_POST -> !"deleted".equals(p.getStatus()) && (visible || owner);
                case PUBLIC_POST -> visible;
                case OWNER_PUBLISHED -> published && owner;
                case OWNER_PUBLIC_REPORT -> visible && owner;
            };
        }
    }
}
