package com.onlinehospital.messaging.payload;

/**
 * 「这张处方需要再审一次」。
 *
 * 生产它的场景只有一个：医生开方时审方没能得出结论（某一维异常/超时），
 * 处方停在 PENDING_REVIEW。此前这种处方**没有任何东西会重跑它** ——
 * 只有一条 WARN 日志，然后一直躺着。这个 topic 就是补那个洞。
 *
 * 注意 payload 里没有「重试次数」：重试次数是消费侧的机制（listener 的退避配置 +
 * 消息头里的投递次数），生产者不知道也不该猜。业务字段里混进执行细节，
 * 会让「这条任务是第几次重试」有两个来源。
 */
public record ReviewTask(Long prescriptionId,
                         Long consultationId,
                         String reason) {
}
