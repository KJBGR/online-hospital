package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.DeadLetter;
import com.onlinehospital.domain.enums.DeadLetterStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;

public interface DeadLetterRepository extends JpaRepository<DeadLetter, Long> {

    Page<DeadLetter> findByStatusOrderByCreatedAtDesc(DeadLetterStatus status, Pageable pageable);

    Page<DeadLetter> findAllByOrderByCreatedAtDesc(Pageable pageable);

    long countByStatus(DeadLetterStatus status);

    /** 人工重投之后改状态。带 status 条件，避免把已经处理过的又改一遍。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DeadLetter d
               SET d.status = :next
             WHERE d.id = :id
               AND d.status = :expected
            """)
    int markStatus(@Param("id") Long id,
                   @Param("expected") DeadLetterStatus expected,
                   @Param("next") DeadLetterStatus next);

    /**
     * 人工重投成功之后改状态。单独一个方法而不是复用 {@link #markStatus}：
     * 重投必须同时写 {@code replayed_at}，而 markStatus 只改 status ——
     * 用它会留下一批「状态是 REPLAYED 但不知道什么时候重投的」记录，
     * 排障时问的第一个问题恰恰是「什么时候重投的、重投之后又失败了没有」。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DeadLetter d
               SET d.status = com.onlinehospital.domain.enums.DeadLetterStatus.REPLAYED,
                   d.replayedAt = :now
             WHERE d.id = :id
               AND d.status = com.onlinehospital.domain.enums.DeadLetterStatus.PENDING
            """)
    int markReplayed(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 死信表也不能无限长：处理完的旧记录定期清掉，PENDING 的永不清。 */
    @Modifying
    @Query("DELETE FROM DeadLetter d WHERE d.status <> com.onlinehospital.domain.enums.DeadLetterStatus.PENDING"
            + " AND d.createdAt < :before")
    int deleteResolvedOlderThan(@Param("before") LocalDateTime before);
}
