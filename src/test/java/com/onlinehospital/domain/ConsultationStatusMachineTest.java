package com.onlinehospital.domain;

import com.onlinehospital.domain.enums.ConsultationStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.onlinehospital.domain.enums.ConsultationStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

class ConsultationStatusMachineTest {

    @Test
    @DisplayName("主流程逐级推进是合法的")
    void happyPath() {
        assertThat(CREATED.canTransitionTo(WAITING)).isTrue();
        assertThat(WAITING.canTransitionTo(IN_PROGRESS)).isTrue();
        assertThat(IN_PROGRESS.canTransitionTo(PENDING_REVIEW)).isTrue();
        assertThat(PENDING_REVIEW.canTransitionTo(FINISHED)).isTrue();
    }

    @Test
    @DisplayName("审方不通过打回 IN_PROGRESS，医生可改方重提")
    void reviewCanSendBackToDoctor() {
        assertThat(PENDING_REVIEW.canTransitionTo(IN_PROGRESS)).isTrue();
    }

    @Test
    @DisplayName("不能跳过审方直接结束")
    void cannotSkipReview() {
        assertThat(IN_PROGRESS.canTransitionTo(FINISHED)).isFalse();
    }

    @Test
    @DisplayName("不能倒着走")
    void cannotGoBackwards() {
        assertThat(IN_PROGRESS.canTransitionTo(WAITING)).isFalse();
        assertThat(WAITING.canTransitionTo(CREATED)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(ConsultationStatus.class)
    @DisplayName("终态不能再去任何地方")
    void terminalStatesAreStuck(ConsultationStatus status) {
        if (!status.isTerminal()) {
            return;
        }
        for (ConsultationStatus target : ConsultationStatus.values()) {
            assertThat(status.canTransitionTo(target)).isFalse();
        }
    }

    @ParameterizedTest
    @EnumSource(ConsultationStatus.class)
    @DisplayName("任何状态都不允许迁移到自己（重复迁移必须被拒）")
    void selfTransitionIsNeverAllowed(ConsultationStatus status) {
        assertThat(status.canTransitionTo(status)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(ConsultationStatus.class)
    @DisplayName("每个状态在迁移表里都有条目 —— 漏一个就等于那个状态可以随便跳")
    void everyStatusIsDeclared(ConsultationStatus status) {
        // 这条覆盖的是「新增状态忘了加进 ALLOWED」：Map.of 的 getOrDefault 会返回空集，
        // 行为上是「哪也去不了」而不是「哪都能去」，方向是安全的，
        // 但这个用例把「你确实想过这个新状态」逼出来。
        assertThat(status.isTerminal() || hasAnyTarget(status)).isTrue();
    }

    private boolean hasAnyTarget(ConsultationStatus status) {
        for (ConsultationStatus target : ConsultationStatus.values()) {
            if (status.canTransitionTo(target)) {
                return true;
            }
        }
        return false;
    }
}
