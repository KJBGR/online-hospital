package com.onlinehospital.service.consultation;

import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.ConsultationStatus;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 事件流 → 问诊状态。纯函数，不碰数据库，方便单测穷举。
 *
 * 这是「事件是真相源、consultation.status 只是投影」这句话的落点：
 * 同一个状态既能由写侧维护，也能从事件重算出来，两条路算出不一样的就是不一致。
 *
 * <b>这里的 switch 故意不写 default</b>：ConsultationEventType 加一个常量，
 * 编译就断，逼着实现者回答「这个事件把状态推到哪」。写 default 的话
 * 新事件会静默地不改变状态，而那种 bug 在事件溯源里极难发现 ——
 * 投影和重算会一起错，对账也看不出问题。
 */
public final class ConsultationEventReplay {

    private ConsultationEventReplay() {
    }

    /** 一次重算的结果。status 为 null 表示还没有任何改状态的事件。 */
    public record ReplayedState(ConsultationStatus status, long lastSeq, int eventCount) {
    }

    /**
     * 单个事件把状态推到哪。返回 empty 表示这个事件不改状态（如发言）。
     */
    public static Optional<ConsultationStatus> statusAfter(ConsultationEventType type,
                                                           Map<String, Object> payload) {
        return switch (type) {
            case CREATED -> Optional.of(ConsultationStatus.CREATED);
            case ASSIGNED -> Optional.of(ConsultationStatus.WAITING);
            case DOCTOR_JOINED -> Optional.of(ConsultationStatus.IN_PROGRESS);
            case PRESCRIPTION_ISSUED -> Optional.of(ConsultationStatus.PENDING_REVIEW);
            case REVIEW_DONE -> Optional.of(isApproved(payload)
                    ? ConsultationStatus.FINISHED
                    : ConsultationStatus.IN_PROGRESS);
            case MESSAGE_SENT -> Optional.empty();
            case FINISHED -> Optional.of(ConsultationStatus.FINISHED);
            case CANCELLED -> Optional.of(ConsultationStatus.CANCELLED);
        };
    }

    /**
     * 审方结论只认 payload 里显式的 {@code approved=true}。
     *
     * 缺字段、类型不对、值是字符串 "true" —— 一律当作「未通过」。
     * 这个方向是刻意选的：判成未通过只会把问诊打回 IN_PROGRESS，医生重新提交一次即可；
     * 判成通过则会把一个**从未被批准的处方**推进到已结束，且事后无法从事件里分辨。
     * 两者代价不对称，所以默认值必须偏向安全那一侧。
     *
     * 代价是重算依赖 payload 的写法。要不要拆成 REVIEW_APPROVED / REVIEW_REJECTED
     * 两个事件类型，让重算完全不看 payload —— 见类注释末尾的取舍说明。
     */
    private static boolean isApproved(Map<String, Object> payload) {
        return payload != null && Boolean.TRUE.equals(payload.get("approved"));
    }

    /**
     * 从事件流重算状态。
     *
     * 两处**硬失败**（抛异常而不是返回不一致）：这两件事一旦发生，
     * 说明事件表本身坏了，继续算出来的状态没有意义。
     *   1. seq 不连续 —— 中间有事件丢了，后面的状态全部不可信
     *   2. 第一个改状态的事件不是 CREATED —— 事件流的开头就错了
     */
    public static ReplayedState replay(List<ConsultationEvent> events) {
        if (events.isEmpty()) {
            return new ReplayedState(null, 0L, 0);
        }

        ConsultationStatus status = null;
        long expectedSeq = 1L;

        for (ConsultationEvent event : events) {
            if (event.getSeq() == null || event.getSeq() != expectedSeq) {
                throw new IllegalStateException(String.format(
                        "事件序号不连续，问诊 %d 期望 seq=%d 实际 seq=%s —— 中间有事件丢失，重算结果不可信",
                        event.getConsultationId(), expectedSeq, event.getSeq()));
            }
            expectedSeq++;

            Optional<ConsultationStatus> next = statusAfter(event.getEventType(), event.getPayload());
            if (next.isEmpty()) {
                continue;
            }
            if (status == null) {
                if (next.get() != ConsultationStatus.CREATED) {
                    throw new IllegalStateException(String.format(
                            "问诊 %d 的第一个改状态事件是 %s（推出 %s），不是 CREATED —— 事件流起点非法",
                            event.getConsultationId(), event.getEventType(), next.get()));
                }
            } else if (!status.canTransitionTo(next.get())) {
                throw new IllegalStateException(String.format(
                        "问诊 %d 的事件流非法：%s 不能迁移到 %s（seq=%d, %s）",
                        event.getConsultationId(), status, next.get(), event.getSeq(), event.getEventType()));
            }
            status = next.get();
        }

        return new ReplayedState(status, expectedSeq - 1, events.size());
    }
}
