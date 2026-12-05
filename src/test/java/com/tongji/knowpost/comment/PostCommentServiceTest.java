package com.tongji.knowpost.comment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostCommentServiceTest {
    @Test
    void parsesDefaultsAndOpaqueCursorForSamePost() {
        String cursor = PostCommentService.encodeCursor(42, 1_765_000_000_123L, 987);

        var request = PostCommentService.PageRequest.parse(42, cursor, null);

        assertTrue(request.isPresent());
        assertEquals(42, request.get().postId());
        assertEquals(10, request.get().limit());
        assertEquals(1_765_000_000_123L, request.get().cursorEpochMillis());
        assertEquals(987, request.get().cursorCommentId());
    }

    @Test
    void rejectsInvalidLimitsAndCursors() {
        String otherPostCursor = PostCommentService.encodeCursor(43, 1_765_000_000_123L, 987);
        String tooFarFuture = PostCommentService.encodeCursor(42, Long.MAX_VALUE, 987);

        assertFalse(PostCommentService.PageRequest.parse(42, null, 0).isPresent());
        assertFalse(PostCommentService.PageRequest.parse(42, null, 21).isPresent());
        assertFalse(PostCommentService.PageRequest.parse(42, "", 10).isPresent());
        assertFalse(PostCommentService.PageRequest.parse(42, "bad-cursor", 10).isPresent());
        assertFalse(PostCommentService.PageRequest.parse(42, otherPostCursor, 10).isPresent());
        assertFalse(PostCommentService.PageRequest.parse(42, tooFarFuture, 10).isPresent());
        assertFalse(PostCommentService.PageRequest.parse(42, "A".repeat(75), 10).isPresent());
    }
}
