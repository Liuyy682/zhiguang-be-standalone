package com.tongji.agent.memory;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.tongji.agent.memory.MemorySourceType.MANUAL;
import static com.tongji.agent.memory.MemoryStatus.ACTIVE;
import static com.tongji.agent.memory.MemoryStatus.DELETED;
import static com.tongji.agent.memory.MemoryStatus.PAUSED;

public final class MemoryConflictResolver {
    private MemoryConflictResolver() {}

    public enum Action { ADD, SUPERSEDE, SKIP }

    public enum SkipReason {
        NONE,
        DUPLICATE_RECONFIRMED,
        STALE_EVENT_TIME,
        MANUAL_PROTECTED,
        PAUSED_PROTECTED,
        DELETED_TOMBSTONE,
        LIMIT_REACHED,
        INVALID_TARGET
    }

    public record ExistingRecord(
            UUID memoryId,
            String sceneKey,
            MemoryKey memoryKey,
            MemoryCategory category,
            String content,
            String normalizedKey,
            MemoryStatus status,
            int version,
            LocalDateTime eventTime,
            MemorySourceType sourceType) {}

    public record Command(
            Action requestedAction,
            String sceneKey,
            MemoryKey memoryKey,
            MemoryCategory category,
            String content,
            String normalizedKey,
            LocalDateTime eventTime,
            UUID targetMemoryId,
            Integer expectedTargetVersion,
            MemorySourceType sourceType) {}

    public record Resolution(
            Action action,
            UUID targetMemoryId,
            Integer expectedTargetVersion,
            SkipReason reason,
            boolean advanceEventTime) {}

    static Resolution resolve(Command cmd,
                              List<ExistingRecord> sameNormalizedKeyRows,
                              List<ExistingRecord> sameSlotRows,
                              ExistingRecord explicitTarget,
                              int activeCount,
                              int maxActiveMemoriesPerUser) {
        var eventTime = cmd.eventTime();
        if (cmd.targetMemoryId() != null) {
            if (explicitTarget == null || explicitTarget.status() != ACTIVE
                    || !cmd.targetMemoryId().equals(explicitTarget.memoryId())
                    || !explicitTarget.sceneKey().equals(cmd.sceneKey()) || cmd.requestedAction() == Action.ADD)
                return skip(null, SkipReason.INVALID_TARGET);
            boolean confirm = cmd.requestedAction() == Action.SKIP;
            if (!confirm && explicitTarget.sourceType() == MANUAL)
                return skip(explicitTarget, SkipReason.MANUAL_PROTECTED);
            if (cmd.expectedTargetVersion() != null && !cmd.expectedTargetVersion().equals(explicitTarget.version()))
                return skip(explicitTarget, SkipReason.INVALID_TARGET);
            if (explicitTarget.memoryKey() != null && (!confirm || cmd.memoryKey() != null)
                    && explicitTarget.memoryKey() != cmd.memoryKey())
                return skip(explicitTarget, SkipReason.INVALID_TARGET);
            if (eventTime.isBefore(explicitTarget.eventTime()))
                return skip(explicitTarget, SkipReason.STALE_EVENT_TIME);
            if (cmd.memoryKey() != null && cmd.memoryKey().singleValue()) {
                for (var slot : sameSlotRows) {
                    if (slot.status() == PAUSED) return skip(slot, SkipReason.PAUSED_PROTECTED);
                    if (slot.status() == ACTIVE && !slot.memoryId().equals(cmd.targetMemoryId()))
                        return skip(explicitTarget, SkipReason.INVALID_TARGET);
                }
            }
            if (confirm) return new Resolution(Action.SKIP, explicitTarget.memoryId(), explicitTarget.version(),
                    SkipReason.DUPLICATE_RECONFIRMED, eventTime.isAfter(explicitTarget.eventTime()));
        } else if (cmd.requestedAction() == Action.SKIP) {
            return skip(null, SkipReason.NONE);
        }

        // 精确去重与墓碑检查：仅拦截 ACTIVE / PAUSED / DELETED；SUPERSEDED 与 INVALIDATED 不拦截。
        ExistingRecord dupActive = null;
        boolean hasPaused = false;
        boolean hasDeleted = false;
        for (var row : sameNormalizedKeyRows) {
            if (row.status() == ACTIVE && dupActive == null) dupActive = row;
            else if (row.status() == PAUSED) hasPaused = true;
            else if (row.status() == DELETED) hasDeleted = true;
        }
        if (dupActive != null) {
            if (cmd.targetMemoryId() != null && (!cmd.targetMemoryId().equals(dupActive.memoryId())
                    || cmd.expectedTargetVersion() != null && !cmd.expectedTargetVersion().equals(dupActive.version())))
                return skip(dupActive, SkipReason.INVALID_TARGET);
            if (eventTime.isBefore(dupActive.eventTime())) {
                return new Resolution(Action.SKIP, dupActive.memoryId(), dupActive.version(),
                        SkipReason.STALE_EVENT_TIME, false);
            }
            return new Resolution(Action.SKIP, dupActive.memoryId(), dupActive.version(),
                    SkipReason.DUPLICATE_RECONFIRMED, eventTime.isAfter(dupActive.eventTime()));
        }
        if (hasPaused) {
            return new Resolution(Action.SKIP, null, null, SkipReason.PAUSED_PROTECTED, false);
        }
        if (hasDeleted) {
            return new Resolution(Action.SKIP, null, null, SkipReason.DELETED_TOMBSTONE, false);
        }

        if (cmd.targetMemoryId() != null)
            return new Resolution(Action.SUPERSEDE, explicitTarget.memoryId(), explicitTarget.version(),
                    SkipReason.NONE, false);

        // 单值槽位裁决：同 (user_id, scene_key, memory_key) 下最多一条 ACTIVE。
        if (cmd.memoryKey() != null && cmd.memoryKey().singleValue()) {
            ExistingRecord slotActive = null;
            for (var row : sameSlotRows) {
                if (row.status() == PAUSED) {
                    return new Resolution(Action.SKIP, null, null, SkipReason.PAUSED_PROTECTED, false);
                }
                if (row.status() == ACTIVE && slotActive == null) {
                    slotActive = row;
                }
            }
            if (slotActive != null) {
                if (slotActive.sourceType() == MANUAL) {
                    return new Resolution(Action.SKIP, slotActive.memoryId(), slotActive.version(),
                            SkipReason.MANUAL_PROTECTED, false);
                }
                if (eventTime.isBefore(slotActive.eventTime())) {
                    return new Resolution(Action.SKIP, slotActive.memoryId(), slotActive.version(),
                            SkipReason.STALE_EVENT_TIME, false);
                }
                return new Resolution(Action.SUPERSEDE, slotActive.memoryId(), slotActive.version(),
                        SkipReason.NONE, false);
            }
        } else if (cmd.requestedAction() == Action.SUPERSEDE) {
            return skip(null, SkipReason.INVALID_TARGET);
        }
        return resolveAdd(activeCount, maxActiveMemoriesPerUser);
    }

    private static Resolution skip(ExistingRecord row, SkipReason reason) {
        return new Resolution(Action.SKIP, row == null ? null : row.memoryId(),
                row == null ? null : row.version(), reason, false);
    }

    private static Resolution resolveAdd(int activeCount, int maxActiveMemoriesPerUser) {
        if (activeCount >= maxActiveMemoriesPerUser) {
            return new Resolution(Action.SKIP, null, null, SkipReason.LIMIT_REACHED, false);
        }
        return new Resolution(Action.ADD, null, null, SkipReason.NONE, false);
    }
}
