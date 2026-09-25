package com.onlinehospital.config;

import com.onlinehospital.service.triage.TriageRules;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 分诊规则表的装载。
 *
 * <p>本仓库其余配置都走 {@code @Value("${app.x.y:默认}")} 构造器注入，这里没用它，
 * 原因是那份规则表是一个**嵌套的列表**（科室 → 关键词），{@code @Value} 表达不了 ——
 * 硬塞只能塞成一个 JSON 字符串再自己解析，那比多这一个类难读得多。
 * {@code @ConfigurationProperties} 是 Boot 自带的、零依赖的绑定方式，代价只有下面这一行注册。
 *
 * <p>规则表本体单独放一个 {@code triage-rules.yaml}，由 {@code application.yml} 里的
 * {@code spring.config.import} 引进来 —— 不是 {@code @PropertySource}：
 * 后者**不解析 YAML**（只认 .properties，除非另配一个 PropertySourceFactory）。
 * 单独成文件而不是写进 application.yml 的理由见那份文件的开头
 * （一句话：那些词是可以拿去给医生改的，不是部署参数）。
 *
 * <p>用 {@code spring.config.import} 而不是「读不到就退回一份内置词表」是有意的：
 * 文件被删或被挪走时应用**起不来**。退回默认词表会让「规则表没被读到」表现成
 * 「分诊还能用，只是答得不对」—— 后者没有任何人会发现。
 */
@Configuration
@EnableConfigurationProperties(TriageRules.class)
public class TriageConfig {
}
