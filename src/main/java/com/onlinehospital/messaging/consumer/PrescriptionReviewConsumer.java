package com.onlinehospital.messaging.consumer;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.messaging.ConsumeDedup;
import com.onlinehospital.messaging.DomainMessageHeaders;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.payload.ReviewTask;
import com.onlinehospital.service.prescription.PrescriptionService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 消费「这张处方需要再审一次」。
 *
 * 存在的理由是一个**真实存在过的空洞**：审方里有任何一维异常时，
 * 处方会停在 PENDING_REVIEW，而在此之前没有任何东西会重跑它 ——
 * 代码里只有一条 WARN 日志。现在这条消息补的就是它。
 *
 * <b>失败时释放去重键。</b> 这是本类唯一一处容易写错、且错了很难发现的地方：
 * 不释放的话，重试进来会看到自己上一轮留下的键，判定「已处理」，直接返回 ——
 * 每一次重试都「成功」，而处方一次都没被审过。所以在 try 里做业务、
 * 在 catch 里先 release 再 rethrow，让释放这件事只有一条路径。
 */
@Component
public class PrescriptionReviewConsumer {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionReviewConsumer.class);

    private final ConsumeDedup dedup;
    private final PrescriptionService prescriptionService;

    public PrescriptionReviewConsumer(ConsumeDedup dedup, PrescriptionService prescriptionService) {
        this.dedup = dedup;
        this.prescriptionService = prescriptionService;
    }

    @KafkaListener(topics = KafkaTopics.PRESCRIPTION_REVIEW, containerFactory = "reviewListenerFactory")
    public void onReviewTask(ConsumerRecord<String, ReviewTask> record) {
        ReviewTask task = record.value();
        if (task == null || task.prescriptionId() == null) {
            // 没有处方 id 的任务重试多少次都是一样的结果。抛出去让错误处理器直接送死信，
            // 而不是安静地 ack 掉 —— 那会把一条本来就有问题的消息变成「处理成功」。
            throw new IllegalStateException("重审任务缺少 prescriptionId, key=" + record.key());
        }

        String messageId = DomainMessageHeaders.string(record.headers(), DomainMessageHeaders.MESSAGE_ID);
        if (!dedup.acquire(KafkaTopics.PRESCRIPTION_REVIEW, KafkaTopics.GROUP_REVIEW, messageId)) {
            return;
        }

        try {
            prescriptionService.reReview(task.prescriptionId());
            dedup.markConsumed(KafkaTopics.PRESCRIPTION_REVIEW, KafkaTopics.GROUP_REVIEW, messageId);
        } catch (RuntimeException ex) {
            if (alreadyDone(ex)) {
                // 目标已经达成：这张处方已经不在待审了（药师先手动审了、或者另一条重复消息先到的）。
                // 这条任务要的结果是「处方有结论」，而它已经有了 —— 所以这是成功，不是失败。
                //
                // 不当成功处理的后果很具体：每一条重复/过期消息都会走满 4 次退避然后进死信，
                // 于是死信表里堆的全是「本来就不需要做任何事」的记录，
                // 真正需要人看的那些被淹在里面。
                log.info("重审任务的目标已达成，按成功处理 prescriptionId={} 原因={}",
                        task.prescriptionId(), ex.getMessage());
                dedup.markConsumed(KafkaTopics.PRESCRIPTION_REVIEW, KafkaTopics.GROUP_REVIEW, messageId);
                return;
            }
            // 失败的路径上必须把第一层的键还回去，否则重试会被自己挡住（见类注释）。
            dedup.release(KafkaTopics.PRESCRIPTION_REVIEW, KafkaTopics.GROUP_REVIEW, messageId);
            throw ex;
        }
    }

    private boolean alreadyDone(RuntimeException ex) {
        return ex instanceof BizException biz && biz.errorCode() == ErrorCode.ILLEGAL_STATE_TRANSITION;
    }
}
