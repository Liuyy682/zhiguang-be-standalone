package com.tongji.knowpost.comment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.tongji.knowpost.comment.PostCommentService.Comment;
import static com.tongji.knowpost.comment.PostCommentService.Page;
import static com.tongji.knowpost.comment.PostCommentService.PageRequest;

@Service
public class JdbcPostCommentService implements PostCommentService {
    private static final String PUBLIC_POST = "p.status = 'published' AND p.visible = 'public'";

    private final JdbcTemplate jdbc;

    public JdbcPostCommentService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Page> list(PageRequest request) {
        StringBuilder sql = new StringBuilder("""
                SELECT c.id AS comment_id, c.content, c.created_at
                FROM know_posts p
                LEFT JOIN know_post_comments c ON c.post_id = p.id
                """);
        List<Object> args = new ArrayList<>();
        if (request.hasCursor()) {
            sql.append(" AND (c.created_at < ? OR (c.created_at = ? AND c.id < ?))");
            LocalDateTime cursorTime = LocalDateTime.ofInstant(
                    Instant.ofEpochMilli(request.cursorEpochMillis()), ZoneOffset.UTC);
            args.add(cursorTime);
            args.add(cursorTime);
            args.add(request.cursorCommentId());
        }
        args.add(request.postId());
        sql.append(" WHERE p.id = ? AND ").append(PUBLIC_POST)
                .append(" ORDER BY c.created_at DESC, c.id DESC LIMIT ?");
        args.add(request.limit() + 1);

        List<CommentRow> rows = jdbc.query(sql.toString(), this::mapComment, args.toArray());
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        List<CommentRow> comments = rows.stream().filter(row -> row.id() != null).toList();
        boolean hasMore = comments.size() > request.limit();
        List<CommentRow> selected = hasMore ? comments.subList(0, request.limit()) : comments;
        List<Comment> items = selected.stream().map(CommentRow::comment).toList();
        String nextCursor = null;
        if (hasMore) {
            CommentRow last = selected.get(selected.size() - 1);
            nextCursor = PostCommentService.encodeCursor(request.postId(), last.createdAt().toInstant(ZoneOffset.UTC).toEpochMilli(), last.id());
        }
        return Optional.of(new Page(items, nextCursor));
    }

    private CommentRow mapComment(ResultSet rs, int rowNum) throws SQLException {
        Long id = rs.getObject("comment_id", Long.class);
        if (id == null) {
            return new CommentRow(null, null, null);
        }
        LocalDateTime createdAt = rs.getObject("created_at", LocalDateTime.class);
        return new CommentRow(id, rs.getString("content"), createdAt);
    }

    private record CommentRow(Long id, String content, LocalDateTime createdAt) {
        Comment comment() {
            return new Comment(Long.toString(id), content, createdAt.toInstant(ZoneOffset.UTC).toString());
        }
    }
}
