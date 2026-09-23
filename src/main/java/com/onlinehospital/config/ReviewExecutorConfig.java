package com.onlinehospital.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 审方各维度并行用的线程池。**本地维度与语义维度共用它，但两批之间不重叠**
 * （本地批全部返回之后才提交语义批），所以占用是 3 个槽（本地）或 1 个槽（语义），不是 4 个。
 *
 * <b>{@code app.review.max-concurrency} 是「同时在跑的审核维度数」这个全局预算</b>，
 * 不是「同时在审的处方数」。一次审方最多占 3 个槽（本地三维同跑那一段），
 * 所以 8 个槽实际支撑约 2 张处方真并行 —— 把它读成后者会让并发上限虚高 3 倍。
 *
 * <b>队列无界，不做拒绝。</b>瓶颈在数据库连接池（20），不在这个池；
 * 排队任务由各自的预算兜底（本地 {@code app.review.parallel-timeout-ms}、
 * 语义 {@code app.review.semantic-timeout-ms}）—— 超时产出的是 ERROR，
 * 不是静默通过，所以「池不够用」的后果是审方转人工而不是错误放行。
 * 边界要说清：高负载下表现为维度超时（ERROR）增多，不是请求被拒。
 *
 * 语义批占的槽少、但要等模型，属于「占着槽不占 CPU」；池子只有 8 个槽时，
 * 若干个卡在模型上的语义批会把本地批挤到排队 —— 那时本地批会撞上它自己 1.5 秒的预算。
 * 这是 8 这个默认值偏小的真实后果，不是推演。
 */
@Configuration
public class ReviewExecutorConfig {

    @Bean(name = "reviewExecutor", destroyMethod = "shutdown")
    public ExecutorService reviewExecutor(@Value("${app.review.max-concurrency:8}") int maxConcurrency) {
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("app.review.max-concurrency 必须 >= 1，实际为 " + maxConcurrency
                    + " —— 0 或负数会让审方永久卡在超时上，且看起来像「基础设施慢」");
        }
        // 线程名带上维度归属看不出，但至少能一眼认出是审方的池
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "prescription-review-" + seq.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
        };
        return Executors.newFixedThreadPool(maxConcurrency, factory);
    }
}
