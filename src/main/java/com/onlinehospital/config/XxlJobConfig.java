package com.onlinehospital.config;

import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * XXL-Job 执行器。
 *
 * 条件装配的意义：不配 XXL_JOB_ENABLED=true 时这个 bean 不存在，9999 端口不会被监听，
 * 单测和 CI 都不需要调度中心在场。
 *
 * 但要说清楚代价 —— 「关掉调度」的后果不是「任务少跑几个」，而是**回收链整个不存在**：
 * 延迟队列的排出和 DB 分片扫描都挂在这两个 handler 上，代码里没有任何 @Scheduled 兜底。
 * 所以它默认关（开发期方便），启用才是一个完整的系统。
 */
@Configuration
@ConditionalOnProperty(prefix = "xxl.job", name = "enabled", havingValue = "true")
public class XxlJobConfig {

    private static final Logger log = LoggerFactory.getLogger(XxlJobConfig.class);

    @Bean
    public XxlJobSpringExecutor xxlJobExecutor(
            @Value("${xxl.job.admin.addresses}") String adminAddresses,
            // 与调度中心的 xxl.job.accessToken 必须一致，否则注册被拒。
            // 默认值就是上游的出厂值，真实环境必须换掉。
            @Value("${xxl.job.accessToken:default_token}") String accessToken,
            @Value("${xxl.job.executor.appname}") String appName,
            @Value("${xxl.job.executor.address:}") String address,
            @Value("${xxl.job.executor.ip:}") String ip,
            @Value("${xxl.job.executor.port}") int port,
            @Value("${xxl.job.executor.logpath}") String logPath,
            @Value("${xxl.job.executor.logretentiondays}") int logRetentionDays) {

        XxlJobSpringExecutor executor = new XxlJobSpringExecutor();
        executor.setAdminAddresses(adminAddresses);
        executor.setAccessToken(accessToken);
        executor.setAppname(appName);
        // address 与 ip 留空时由执行器自行探测。多网卡机器（装了 Docker/WSL 的 Windows）
        // 探测到的可能不是调度中心能回连的那张网卡，那时用 XXL_JOB_EXECUTOR_IP 指定。
        executor.setAddress(address);
        executor.setIp(ip);
        executor.setPort(port);
        executor.setLogPath(logPath);
        executor.setLogRetentionDays(logRetentionDays);

        log.info("XXL-Job 执行器已装配 appname={} admin={} port={} ip={}",
                appName, adminAddresses, port, ip.isEmpty() ? "(自动探测)" : ip);
        return executor;
    }
}
