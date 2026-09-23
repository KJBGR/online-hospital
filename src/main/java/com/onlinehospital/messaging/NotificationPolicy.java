package com.onlinehospital.messaging;

import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.NotificationCategory;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 问诊事件 → 站内通知的路由表。**生产者与消费者共用这一张表。**
 *
 * 之所以强调「共用」：如果生产端自己写一份「哪些事件要投」的判断、消费端再写一份
 * 「投出来的事件通知给谁」，两份判断迟早分叉 —— 典型形态是生产端投了一个消费端不认识的事件，
 * 于是每条消息都走完重试、进死信，而两边代码看着都对。
 * 这里让「投不投」直接由「有没有路由」决定（{@link #publishable}），分叉在结构上就不存在。
 *
 * <b>没有出现在这张表里的事件就是不通知的</b>，目前两个：
 * <ul>
 *   <li>{@code MESSAGE_SENT} —— 聊天里每说一句话推一条站内通知是噪音，
 *       而消息本身就在对话里，收件人打开就看到。</li>
 *   <li>{@code CREATED} —— 问诊是自己发起的，通知自己没有意义；
 *       医生那侧要看的是 {@code ASSIGNED}。</li>
 * </ul>
 * 这两个不是「还没来得及做」，是决定不做。加回表里等于改产品行为，不是补功能。
 *
 * 代价说清楚：把「投不投」绑在「有没有路由」上，意味着将来若出现「要投给别的系统消费、
 * 但不发站内通知」的事件，这张表就不够用了，得再引入一个标志位。目前没有这种事件，
 * 提前加一个恒为 false 的开关只会是又一个没人读的配置。
 */
public final class NotificationPolicy {

    /** {@code notification.source_type} 目前唯一的值。 */
    public static final String SOURCE_CONSULTATION_EVENT = "CONSULTATION_EVENT";

    /** 点进去看问诊详情。 */
    public static final String TARGET_CONSULTATION = "CONSULTATION";

    /** 点进去看处方详情。 */
    public static final String TARGET_PRESCRIPTION = "PRESCRIPTION";

    /**
     * 一条通知该怎么落库。字段顺序跟着 {@code notification} 表的列走。
     *
     * {@code sourceType} 不在这里：所有通知的来源都是 {@code consultation_event} 行，
     * 它是常量，每个 Recipe 都带一份只会让人以为它可以是别的值。
     */
    public record Recipe(Long recipientId,
                         UserRole recipientRole,
                         NotificationCategory category,
                         String eventType,
                         Long sourceId,
                         String targetType,
                         Long targetId,
                         String title,
                         String content) {
    }

    /**
     * 路由表。key 是事件类型，value 是「怎么把这条事件变成通知」。
     *
     * 收件人全部**显式**写出来，没有一个地方用「谁不是发起人就是收件人」这类推导：
     * 系统事件（审方结论）的 actorId 是 NULL，那种推法在那一条上会静默地谁都不发。
     */
    private static final Map<ConsultationEventType, Function<ConsultationNotificationEvent, Optional<Recipe>>> ROUTES =
            Map.of(
                    ConsultationEventType.ASSIGNED,
                    e -> Optional.of(consultation(e, UserRole.DOCTOR, e.doctorId(),
                            "新的问诊待接诊", "有一位患者正在等待接诊")),

                    ConsultationEventType.DOCTOR_JOINED,
                    e -> Optional.of(consultation(e, UserRole.PATIENT, e.patientId(),
                            "医生已接诊", "医生已进入问诊，可以开始描述病情了")),

                    ConsultationEventType.PRESCRIPTION_ISSUED,
                    e -> Optional.of(prescription(e, UserRole.PATIENT, e.patientId(),
                            "处方已开具", "医生已开具处方，正在等待药师审核")),

                    ConsultationEventType.REVIEW_DONE,
                    NotificationPolicy::reviewDone,

                    ConsultationEventType.FINISHED,
                    e -> Optional.of(consultation(e, UserRole.PATIENT, e.patientId(),
                            "问诊已结束", "本次问诊已结束，可在历史记录里查看处方")),

                    ConsultationEventType.CANCELLED,
                    NotificationPolicy::cancelled);

    private NotificationPolicy() {
    }

    /**
     * 这条事件该不该投到通知 topic。
     *
     * 判据就是「路由表里有没有它」—— 与消费端用的是同一张表，见类注释。
     */
    public static boolean publishable(ConsultationEventType eventType) {
        return ROUTES.containsKey(eventType);
    }

    /**
     * 把一条事件变成一条通知。空表示「投出来了但不通知」—— 这是合法结论，不是错误。
     *
     * 三种返回空的情形：事件类型不在表里、收件人为空（问诊还没有医生）、
     * payload 里没有可措辞的结论（REVIEW_DONE 的 approved 既不是 true 也不是 false）。
     *
     * 这个方法是纯的，不写日志：判断和上报分开，它才能被单测直接调用而不产生噪音。
     * 消费侧遇到空会打一条带事件类型的 debug，需要排查时对着表看即可。
     *
     * @throws IllegalStateException 事件类型根本不是一个已知的枚举值 ——
     *         那意味着生产者与消费者的版本不一致，当失败处理（重试后进死信），不要静默跳过
     */
    public static Optional<Recipe> route(ConsultationNotificationEvent event) {
        ConsultationEventType type = parse(event.eventType());
        Function<ConsultationNotificationEvent, Optional<Recipe>> rule = ROUTES.get(type);
        if (rule == null) {
            // 走到这里说明生产端投了一个本表不认识的事件 —— 要么表被改窄了，
            // 要么消息来自另一个版本的生产者。说清楚而不是静默返回空。
            return Optional.empty();
        }
        Optional<Recipe> recipe = rule.apply(event);
        if (recipe.isEmpty()) {
            return Optional.empty();
        }
        if (recipe.get().recipientId() == null) {
            // 收件人不存在的典型场景：ASSIGNED 的时候 consultation.doctor_id 还是空的。
            // 这时候该做的是不通知，而不是插一条 recipient_id 为 NULL 的通知 —— 那一列的
            // NOT NULL 约束会拦住，但拦出来的是一句「插入失败」，看不出真实原因。
            return Optional.empty();
        }
        return recipe;
    }

    private static Optional<Recipe> reviewDone(ConsultationNotificationEvent event) {
        // approved 的值来自 JSON，是 Boolean。既不是 true 也不是 false 时拒发 ——
        // 与 ConsultationEventReplay 对 REVIEW_DONE 的处理同一个口径：
        // 写不出的结论不许当成通过。
        Object approved = event.eventPayload() == null ? null : event.eventPayload().get("approved");
        if (Boolean.TRUE.equals(approved)) {
            return Optional.of(prescription(event, UserRole.PATIENT, event.patientId(),
                    "处方审核通过", "处方已通过药师审核，可以取药了"));
        }
        if (Boolean.FALSE.equals(approved)) {
            return Optional.of(prescription(event, UserRole.DOCTOR, event.doctorId(),
                    "处方被驳回", "药师驳回了处方，请修改后重新开具"));
        }
        return Optional.empty();
    }

    private static Optional<Recipe> cancelled(ConsultationNotificationEvent event) {
        // 取消的收件人是「另一方的当事人」，不是发起人 —— 发起人自己知道发生了什么。
        // 判据用 actorId 与患者 id 的比较，而不是角色：同一个 userId 在一张问诊里
        // 只能是患者或医生之一，比查一次角色更直接。
        //
        // actorId 为 NULL（超时自动关闭那类系统事件）时落到 else 分支发给患者 ——
        // 这是有意的：系统关掉一张问诊时，患者是最需要知道的那一方。
        boolean byPatient = event.actorId() != null && event.actorId().equals(event.patientId());
        Long recipientId = byPatient ? event.doctorId() : event.patientId();
        UserRole role = byPatient ? UserRole.DOCTOR : UserRole.PATIENT;
        return Optional.of(new Recipe(recipientId, role, NotificationCategory.CONSULTATION,
                event.eventType(), event.eventId(),
                TARGET_CONSULTATION, event.consultationId(),
                "问诊已取消", "本次问诊已被取消"));
    }

    private static Recipe consultation(ConsultationNotificationEvent event,
                                       UserRole role,
                                       Long recipientId,
                                       String title,
                                       String content) {
        return new Recipe(recipientId, role, NotificationCategory.CONSULTATION,
                event.eventType(), event.eventId(),
                TARGET_CONSULTATION, event.consultationId(),
                title, content);
    }

    private static Recipe prescription(ConsultationNotificationEvent event,
                                       UserRole role,
                                       Long recipientId,
                                       String title,
                                       String content) {
        return new Recipe(recipientId, role, NotificationCategory.PRESCRIPTION,
                event.eventType(), event.eventId(),
                TARGET_PRESCRIPTION, prescriptionIdOf(event),
                title, content);
    }

    /**
     * 处方类通知的跳转目标取 payload 里的 prescriptionId。
     *
     * 取不到时返回 null，让 target 为空 —— 不退回 consultationId：
     * 那会让客户端以为「点进去能看处方」，结果打开的是问诊页。
     * 跳不动是一个能看出来的小毛病，跳错地方是一个看不出来的毛病。
     */
    private static Long prescriptionIdOf(ConsultationNotificationEvent event) {
        Object value = event.eventPayload() == null ? null : event.eventPayload().get("prescriptionId");
        return value instanceof Number number ? number.longValue() : null;
    }

    private static ConsultationEventType parse(String eventType) {
        try {
            return ConsultationEventType.valueOf(eventType);
        } catch (IllegalArgumentException | NullPointerException ex) {
            // 不认识的事件类型当失败处理：重试两次后进死信。
            // 这与「静默跳过」的差别是，生产者与消费者版本不一致时会有人发现。
            throw new IllegalStateException("未知的问诊事件类型: " + eventType, ex);
        }
    }
}
