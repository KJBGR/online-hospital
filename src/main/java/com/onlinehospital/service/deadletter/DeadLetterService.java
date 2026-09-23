package com.onlinehospital.service.deadletter;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.DeadLetter;
import com.onlinehospital.domain.enums.DeadLetterStatus;
import com.onlinehospital.messaging.EventPublisher;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.repository.DeadLetterRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/**
 * 死信的查看与处置。
 *
 * <b>这个类存在的理由是「一个没人读的 DLT 等于一个更隐蔽的丢弃点」这句话的另一半。</b>
 * 归档到表里已经让消息可查了，但「可查」离「能处置」还差一步：
 * 排障的人看到一条 PENDING 之后，需要的是把它重投出去或者确认丢弃，
 * 而不是自己去连数据库执行 UPDATE —— 那种操作既没有状态校验，也不会留下时间戳。
 *
 * 两个动作都带状态条件（CAS），并且**重复调用返回 false 而不是报错**：
 * 与「标记已读」同一口径 —— 重复点一次不是错误，但「点了没反应」和
 * 「确实改了状态」要能分得出来，所以返回值仍然是有意义的。
 */
@Service
public class DeadLetterService {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterService.class);

    private final DeadLetterRepository deadLetterRepository;
    private final EventPublisher eventPublisher;

    public DeadLetterService(DeadLetterRepository deadLetterRepository, EventPublisher eventPublisher) {
        this.deadLetterRepository = deadLetterRepository;
        this.eventPublisher = eventPublisher;
    }

    /** {@code status} 为 null = 不筛，看全部。「默认只看 PENDING」会把已处置的记录藏起来，排障时反而找不到。 */
    @Transactional(readOnly = true)
    public Page<DeadLetter> list(DeadLetterStatus status, Pageable pageable) {
        return status == null
                ? deadLetterRepository.findAllByOrderByCreatedAtDesc(pageable)
                : deadLetterRepository.findByStatusOrderByCreatedAtDesc(status, pageable);
    }

    /**
     * 三个状态各有多少条。
     *
     * 单独一个接口而不是让客户端翻页去数：排障时第一个要回答的问题是
     * 「现在积压了多少条没人管的」，而那个数只能从全表统计得来。
     */
    @Transactional(readOnly = true)
    public Map<DeadLetterStatus, Long> counts() {
        Map<DeadLetterStatus, Long> counts = new EnumMap<>(DeadLetterStatus.class);
        for (DeadLetterStatus status : DeadLetterStatus.values()) {
            counts.put(status, deadLetterRepository.countByStatus(status));
        }
        return counts;
    }

    /**
     * 把一条死信按原样重新投回它原来的 topic。
     *
     * <b>复用归档里的 messageId，不换新的。</b> 三层去重的键就是它，而「重投一条其实已经成功的消息」
     * 必须被唯一键挡成一次无声的成功 —— 换新 id 会让那样一条消息真的再跑一遍业务，
     * 对审方链来说就是重复审方、重复写事件。归档里没存到 id 才新生成一个
     * （那种消息本来就没有去重能力，至少不要往去重表里塞 null）。
     *
     * <b>顺序是先投递、后改状态。</b> 反过来一旦投递失败，消息就丢了，
     * 而那一行还写着「已重投」—— 与 {@code ConsumeDedup} 那条
     * 「去重记录绝不能早于业务结果」是同一条纪律。先投后改的最坏结果是
     * 「投出去了但状态没改成」，那条记录会继续显示 PENDING、可以被再投一次，
     * 而重复投递被去重层挡着，是无害的。
     *
     * <b>已知的洞：投递成功指的是「broker 收下了」，不是「消费成功了」。</b>
     * {@code EventPublisher.publish} 是异步的，发送失败只在日志里留一条 ERROR
     * （见该类的 dual-write 说明）。所以更新后的 REPLAYED 表示「已经重投出去」，
     * 不代表问题解决了 —— 要确认得回去看这条业务消息有没有产生新的死信。
     *
     * @return true = 确实重投了；false = 这行不是 PENDING（已经处置过）
     * @throws BizException 记录不存在
     */
    @Transactional
    public boolean replay(Long id) {
        DeadLetter dead = deadLetterRepository.findById(id)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "死信不存在: " + id));

        if (dead.getStatus() != DeadLetterStatus.PENDING) {
            return false;
        }

        String topic = dead.getTopic();
        // topic 是从库里读出来的字符串，直接拿它投递等于开了一条「往任意 topic 写消息」的通道。
        // consumerGroupOf 对没登记的 topic 抛异常，正好是那份登记表可以直接复用 ——
        // 不再单独维护一份白名单，两份名单迟早分叉。
        // 认不出来时让它抛（而不是包成 409）：topic 没登记是代码/配置缺陷，不是用户操作错了，
        // 500 配着那句「新增 topic 时忘了在这里登记」才是正确的信号。
        KafkaTopics.consumerGroupOf(topic);

        String messageId = dead.getMessageId() == null || dead.getMessageId().isBlank()
                ? UUID.randomUUID().toString()
                : dead.getMessageId();

        eventPublisher.publish(topic, keyOf(dead), messageId, dead.getPayload());

        boolean changed = deadLetterRepository.markReplayed(id, LocalDateTime.now()) > 0;
        log.info("死信重投 id={} topic={} key={} messageId={} 状态已更新={}",
                id, topic, dead.getMessageKey(), messageId, changed);
        return changed;
    }

    /**
     * 确认丢弃。用于「业务上已经不需要了」——比如处方早就被别的路径审过、
     * 那张审方任务重投多少次都不会成功。
     *
     * 只改状态、不删除：**死信表的价值在于它记录了「曾经出过什么事」**，
     * 删掉等于把这段历史抹了。真正要清理的是
     * {@link DeadLetterRepository#deleteResolvedOlderThan} 那个按保留期跑的清理任务。
     */
    @Transactional
    public boolean discard(Long id) {
        boolean changed = deadLetterRepository.markStatus(
                id, DeadLetterStatus.PENDING, DeadLetterStatus.DISCARDED) > 0;
        if (changed) {
            log.info("死信已丢弃 id={}", id);
        }
        return changed;
    }

    /**
     * 重投时的 message key。
     *
     * 优先用原消息的 key（业务 id）：它决定分区，同一业务对象的消息必须落进同一个分区
     * 才有顺序可言。归档里没存到 key 时退回这一行的 id —— 至少是个确定值，
     * 比 null 强（null 会让分区随机，每次重投落在哪儿都不一样）。
     */
    private String keyOf(DeadLetter dead) {
        String key = dead.getMessageKey();
        return key == null || key.isBlank() ? "dead-letter-" + dead.getId() : key;
    }
}
