package com.tongji.knowpost.comment;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/** Reads comments on publicly visible, published know posts. */
public interface PostCommentService {
    Optional<Page> list(PageRequest request);

    record Comment(String commentId, String content, String createdAt) { }

    record Page(List<Comment> items, String nextCursor) {
        public Page {
            items = List.copyOf(items);
        }
    }

    /** A validated page request. The decoded position stays internal to this package. */
    final class PageRequest {
        private static final int MAX_CURSOR_LENGTH = 74;
        private static final long MAX_MYSQL_DATETIME_EPOCH_MILLIS = 253402300799999L;
        private final long postId;
        private final CursorPosition position;
        private final int limit;

        private PageRequest(long postId, CursorPosition position, int limit) {
            this.postId = postId;
            this.position = position;
            this.limit = limit;
        }

        public static Optional<PageRequest> parse(long postId, String cursor, Integer limit) {
            if (postId <= 0) {
                return Optional.empty();
            }
            int effectiveLimit = limit == null ? 10 : limit;
            if (effectiveLimit < 1 || effectiveLimit > 20) {
                return Optional.empty();
            }
            CursorPosition position = null;
            if (cursor != null) {
                if (cursor.isEmpty() || cursor.length() > MAX_CURSOR_LENGTH
                        || !cursor.matches("[A-Za-z0-9_-]+")) {
                    return Optional.empty();
                }
                try {
                    byte[] decoded = Base64.getUrlDecoder().decode(cursor);
                    String value = new String(decoded, StandardCharsets.US_ASCII);
                    if (!Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(cursor)) {
                        return Optional.empty();
                    }
                    String[] parts = value.split(":", -1);
                    if (parts.length != 3 || !parts[0].matches("[0-9]+")
                            || !parts[1].matches("[0-9]+") || !parts[2].matches("[0-9]+")) {
                        return Optional.empty();
                    }
                    long cursorPostId = Long.parseLong(parts[0]);
                    long epochMillis = Long.parseLong(parts[1]);
                    long commentId = Long.parseLong(parts[2]);
                    if (cursorPostId != postId || cursorPostId <= 0 || commentId <= 0
                            || epochMillis < 0 || epochMillis > MAX_MYSQL_DATETIME_EPOCH_MILLIS
                            || !Long.toString(cursorPostId).equals(parts[0])
                            || !Long.toString(epochMillis).equals(parts[1])
                            || !Long.toString(commentId).equals(parts[2])) {
                        return Optional.empty();
                    }
                    position = new CursorPosition(epochMillis, commentId);
                } catch (IllegalArgumentException ex) {
                    return Optional.empty();
                }
            }
            return Optional.of(new PageRequest(postId, position, effectiveLimit));
        }

        long postId() { return postId; }
        boolean hasCursor() { return position != null; }
        long cursorEpochMillis() { return position.epochMillis(); }
        long cursorCommentId() { return position.commentId(); }
        int limit() { return limit; }

        private record CursorPosition(long epochMillis, long commentId) { }
    }

    static String encodeCursor(long postId, long epochMillis, long commentId) {
        String value = postId + ":" + epochMillis + ":" + commentId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.US_ASCII));
    }
}
