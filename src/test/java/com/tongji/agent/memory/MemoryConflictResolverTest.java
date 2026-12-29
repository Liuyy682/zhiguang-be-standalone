package com.tongji.agent.memory;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.tongji.agent.memory.MemoryCategory.CREATION_PREFERENCE;
import static com.tongji.agent.memory.MemoryCategory.USER_PREFERENCE;
import static com.tongji.agent.memory.MemoryConflictResolver.Action.ADD;
import static com.tongji.agent.memory.MemoryConflictResolver.Action.SKIP;
import static com.tongji.agent.memory.MemoryConflictResolver.Action.SUPERSEDE;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.DELETED_TOMBSTONE;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.DUPLICATE_RECONFIRMED;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.INVALID_TARGET;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.LIMIT_REACHED;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.MANUAL_PROTECTED;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.NONE;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.PAUSED_PROTECTED;
import static com.tongji.agent.memory.MemoryConflictResolver.SkipReason.STALE_EVENT_TIME;
import static com.tongji.agent.memory.MemoryKey.BUDGET_LIMIT;
import static com.tongji.agent.memory.MemoryKey.REQUIRED_SECTION;
import static com.tongji.agent.memory.MemorySourceType.AUTO;
import static com.tongji.agent.memory.MemorySourceType.MANUAL;
import static com.tongji.agent.memory.MemoryStatus.ACTIVE;
import static com.tongji.agent.memory.MemoryStatus.DELETED;
import static com.tongji.agent.memory.MemoryStatus.INVALIDATED;
import static com.tongji.agent.memory.MemoryStatus.PAUSED;
import static com.tongji.agent.memory.MemoryStatus.SUPERSEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MemoryConflictResolverTest {
    private static final LocalDateTime T1 = LocalDateTime.of(2026, 12, 29, 10, 0, 0);
    private static final LocalDateTime T2 = T1.plusMinutes(5);
    private static final LocalDateTime T3 = T2.plusMinutes(5);

    private static MemoryConflictResolver.ExistingRecord record(
            UUID id, String scene, MemoryKey key, MemoryCategory cat, String content,
            MemoryStatus status, int version, LocalDateTime time, MemorySourceType source) {
        return new MemoryConflictResolver.ExistingRecord(id, scene, key, cat, content,
                MemoryContentValidator.key(cat, content), status, version, time, source);
    }

    private static MemoryConflictResolver.Command cmd(
            MemoryConflictResolver.Action action, String scene, MemoryKey key, MemoryCategory cat,
            String content, LocalDateTime time, UUID targetId, Integer expectedVersion) {
        return new MemoryConflictResolver.Command(action, scene, key, cat, content,
                MemoryContentValidator.key(cat, content), time, targetId, expectedVersion, AUTO);
    }

    @Test
    void sceneKeyNormalizationAndMemoryKeyParsing() {
        assertThat(MemoryContentValidator.normalizeSceneKey(null)).isEqualTo("GLOBAL");
        assertThat(MemoryContentValidator.normalizeSceneKey("  ")).isEqualTo("GLOBAL");
        assertThat(MemoryContentValidator.normalizeSceneKey(" travel_guide ")).isEqualTo("TRAVEL_GUIDE");
        assertThatThrownBy(() -> MemoryContentValidator.normalizeSceneKey("bad-scene"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("记忆场景无效");
        assertThatThrownBy(() -> MemoryContentValidator.normalizeSceneKey("1ABC"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("记忆场景无效");
        assertThat(MemoryKey.parseNullable(null)).isNull();
        assertThat(MemoryKey.parseNullable(" ")).isNull();
        assertThat(MemoryKey.parseNullable("budget_limit")).isEqualTo(BUDGET_LIMIT);
        assertThat(BUDGET_LIMIT.singleValue()).isTrue();
        assertThat(REQUIRED_SECTION.singleValue()).isFalse();
    }

    @Test
    void singleValueAddAutoUpgradesToSupersedeAndIgnoresCategoryDifference() {
        UUID oldId = UUID.randomUUID();
        var old = record(oldId, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元", ACTIVE, 1, T1, AUTO);
        var res = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, CREATION_PREFERENCE, "预算300元", T2, null, null),
                List.of(), List.of(old), null, 100, 100);
        assertThat(res.action()).isEqualTo(SUPERSEDE);
        assertThat(res.targetMemoryId()).isEqualTo(oldId);
        assertThat(res.expectedTargetVersion()).isEqualTo(1);
        assertThat(res.reason()).isEqualTo(NONE);
    }

    @Test
    void multiValueSlotCoexistsAndHonorsCapacityLimit() {
        var existing = record(UUID.randomUUID(), "GLOBAL", REQUIRED_SECTION, USER_PREFERENCE, "包含交通",
                ACTIVE, 1, T1, AUTO);
        var ok = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", REQUIRED_SECTION, USER_PREFERENCE, "包含住宿", T2, null, null),
                List.of(), List.of(existing), null, 5, 6);
        assertThat(ok.action()).isEqualTo(ADD);
        var full = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", REQUIRED_SECTION, USER_PREFERENCE, "包含住宿", T2, null, null),
                List.of(), List.of(existing), null, 6, 6);
        assertThat(full.action()).isEqualTo(SKIP);
        assertThat(full.reason()).isEqualTo(LIMIT_REACHED);
    }

    @Test
    void outOfOrderRejectedAndSameTimestampAllowed() {
        UUID oldId = UUID.randomUUID();
        var existing = record(oldId, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算300元", ACTIVE, 2, T2, AUTO);
        var stale = MemoryConflictResolver.resolve(
                cmd(SUPERSEDE, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元", T1, oldId, 2),
                List.of(), List.of(existing), existing, 1, 6);
        assertThat(stale.action()).isEqualTo(SKIP);
        assertThat(stale.reason()).isEqualTo(STALE_EVENT_TIME);

        var sameTime = MemoryConflictResolver.resolve(
                cmd(SUPERSEDE, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元", T2, oldId, 2),
                List.of(), List.of(existing), existing, 1, 6);
        assertThat(sameTime.action()).isEqualTo(SUPERSEDE);
        assertThat(sameTime.targetMemoryId()).isEqualTo(oldId);
    }

    @Test
    void duplicateReconfirmedAdvancesEventTimeOnlyWhenNewer() {
        UUID id = UUID.randomUUID();
        var existing = record(id, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算200元", ACTIVE, 1, T2, AUTO);

        var newer = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算200元", T3, null, null),
                List.of(existing), List.of(existing), null, 1, 6);
        assertThat(newer.action()).isEqualTo(SKIP);
        assertThat(newer.reason()).isEqualTo(DUPLICATE_RECONFIRMED);
        assertThat(newer.advanceEventTime()).isTrue();
        assertThat(newer.targetMemoryId()).isEqualTo(id);

        var same = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算200元", T2, null, null),
                List.of(existing), List.of(existing), null, 1, 6);
        assertThat(same.action()).isEqualTo(SKIP);
        assertThat(same.reason()).isEqualTo(DUPLICATE_RECONFIRMED);
        assertThat(same.advanceEventTime()).isFalse();

        var older = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算200元", T1, null, null),
                List.of(existing), List.of(existing), null, 1, 6);
        assertThat(older.action()).isEqualTo(SKIP);
        assertThat(older.reason()).isEqualTo(STALE_EVENT_TIME);
        assertThat(older.advanceEventTime()).isFalse();
    }

    @Test
    void skipActionAdvancesEventTimeForActiveExplicitTarget() {
        UUID id = UUID.randomUUID();
        var existing = record(id, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算200元", ACTIVE, 1, T1, AUTO);
        var res = MemoryConflictResolver.resolve(
                cmd(SKIP, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算200元", T2, id, 1),
                List.of(), List.of(), existing, 1, 6);
        assertThat(res.action()).isEqualTo(SKIP);
        assertThat(res.reason()).isEqualTo(DUPLICATE_RECONFIRMED);
        assertThat(res.advanceEventTime()).isTrue();
        assertThat(res.targetMemoryId()).isEqualTo(id);
    }

    @Test
    void manualPausedDeletedAndSupersededBoundaries() {
        UUID manualId = UUID.randomUUID();
        var manual = record(manualId, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元", ACTIVE, 1, T1, MANUAL);
        assertThat(MemoryConflictResolver.resolve(
                cmd(SUPERSEDE, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算300元", T3, manualId, 1),
                List.of(), List.of(manual), manual, 1, 6).reason()).isEqualTo(MANUAL_PROTECTED);

        var pausedSlot = record(UUID.randomUUID(), "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元",
                PAUSED, 2, T1, AUTO);
        assertThat(MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算300元", T3, null, null),
                List.of(), List.of(pausedSlot), null, 1, 6).reason()).isEqualTo(PAUSED_PROTECTED);

        var pausedSame = record(UUID.randomUUID(), "GLOBAL", null, USER_PREFERENCE, "不用表情",
                PAUSED, 2, T1, AUTO);
        assertThat(MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", null, USER_PREFERENCE, "不用表情", T3, null, null),
                List.of(pausedSame), List.of(), null, 1, 6).reason()).isEqualTo(PAUSED_PROTECTED);

        var deletedSame = record(UUID.randomUUID(), "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元",
                DELETED, 2, T1, AUTO);
        assertThat(MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元", T3, null, null),
                List.of(deletedSame), List.of(), null, 1, 6).reason()).isEqualTo(DELETED_TOMBSTONE);
        assertThat(MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算300元", T3, null, null),
                List.of(), List.of(), null, 1, 6).action()).isEqualTo(ADD);

        var supersededA = record(UUID.randomUUID(), "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元",
                SUPERSEDED, 2, T1, AUTO);
        var activeB = record(UUID.randomUUID(), "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算300元",
                ACTIVE, 1, T2, AUTO);
        var rollback = MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", BUDGET_LIMIT, USER_PREFERENCE, "预算500元", T3, null, null),
                List.of(supersededA), List.of(activeB), null, 6, 6);
        assertThat(rollback.action()).isEqualTo(SUPERSEDE);
        assertThat(rollback.targetMemoryId()).isEqualTo(activeB.memoryId());

        var invalidated = record(UUID.randomUUID(), "GLOBAL", null, USER_PREFERENCE, "简明回答",
                INVALIDATED, 2, T1, AUTO);
        assertThat(MemoryConflictResolver.resolve(
                cmd(ADD, "GLOBAL", null, USER_PREFERENCE, "简明回答", T3, null, null),
                List.of(invalidated), List.of(), null, 0, 6).action()).isEqualTo(ADD);
    }

    @Test
    void freeTextSupersedeChecksTargetStatusVersionAndManual() {
        UUID targetId = UUID.randomUUID();
        var active = record(targetId, "GLOBAL", null, USER_PREFERENCE, "回答简明", ACTIVE, 2, T1, AUTO);
        var badVersion = MemoryConflictResolver.resolve(
                cmd(SUPERSEDE, "GLOBAL", null, USER_PREFERENCE, "回答详细", T2, targetId, 1),
                List.of(), List.of(), active, 6, 6);
        assertThat(badVersion.action()).isEqualTo(SKIP);
        assertThat(badVersion.reason()).isEqualTo(INVALID_TARGET);

        var ok = MemoryConflictResolver.resolve(
                cmd(SUPERSEDE, "GLOBAL", null, USER_PREFERENCE, "回答详细", T2, targetId, 2),
                List.of(), List.of(), active, 6, 6);
        assertThat(ok.action()).isEqualTo(SUPERSEDE);
        assertThat(ok.targetMemoryId()).isEqualTo(targetId);

        var missing = MemoryConflictResolver.resolve(
                cmd(SUPERSEDE, "GLOBAL", null, USER_PREFERENCE, "回答详细", T2, targetId, 2),
                List.of(), List.of(), null, 1, 6);
        assertThat(missing.action()).isEqualTo(SKIP);
        assertThat(missing.reason()).isEqualTo(INVALID_TARGET);
    }

    @Test void explicitTargetCannotRedirectOrReconfirmStaleVersion() {
        var id = UUID.randomUUID();
        var target = record(id,"GLOBAL",BUDGET_LIMIT,USER_PREFERENCE,"预算",ACTIVE,2,T1,AUTO);
        for (var action : List.of(SKIP,SUPERSEDE)) {
            for (var request : List.of(cmd(action,"OTHER",BUDGET_LIMIT,USER_PREFERENCE,"预算",T2,id,2),
                    cmd(action,"GLOBAL",BUDGET_LIMIT,USER_PREFERENCE,"预算",T2,id,1),
                    cmd(action,"GLOBAL",MemoryKey.TITLE_STYLE,USER_PREFERENCE,"预算",T2,id,2))) {
                var result = MemoryConflictResolver.resolve(request,List.of(target),List.of(target),target,1,6);
                assertThat(result.reason()).isEqualTo(INVALID_TARGET);
                assertThat(result.advanceEventTime()).isFalse();
            }
        }
        assertThat(MemoryConflictResolver.resolve(cmd(SUPERSEDE,"GLOBAL",null,USER_PREFERENCE,"新",T2,id,2),
                List.of(),List.of(),target,1,6).reason()).isEqualTo(INVALID_TARGET);
        var free = record(UUID.randomUUID(),"GLOBAL",null,USER_PREFERENCE,"旧",ACTIVE,1,T1,AUTO);
        var upgrade = cmd(SUPERSEDE,"GLOBAL",BUDGET_LIMIT,USER_PREFERENCE,"新",T2,free.memoryId(),1);
        assertThat(MemoryConflictResolver.resolve(upgrade,List.of(),List.of(),free,1,6).action()).isEqualTo(SUPERSEDE);
        assertThat(MemoryConflictResolver.resolve(upgrade,List.of(),List.of(target),free,1,6).reason())
                .isEqualTo(INVALID_TARGET);
        var paused = record(id,"GLOBAL",BUDGET_LIMIT,USER_PREFERENCE,"预算",PAUSED,2,T1,AUTO);
        assertThat(MemoryConflictResolver.resolve(upgrade,List.of(),List.of(paused),free,1,6).reason())
                .isEqualTo(PAUSED_PROTECTED);
    }
}
