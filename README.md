# 互联网医院 AI 智能诊疗平台

一个 Spring Boot 单体后端，跑通互联网医院的核心闭环：**挂号号源 → 线上问诊 → 医生开方 → AI 多维审方 → 通知**。号源并发、状态机溯源、异步可靠性与处方审核都在真实的基础设施（MySQL / Redis / Kafka）上跑，不是内存里的模拟。

> 写这份 README 的原则与写代码一致：**能验证的才写「已实测」，没量过的就标「未实测」**。文末有一份明确的清单，包括已知的坑与未完成的验证。

---

## 技术栈

| 层 | 选型 |
|---|---|
| 语言 / 框架 | Java 17、Spring Boot 3.2.0、Spring Security、Spring Data JPA（Hibernate 6.4） |
| 存储 | MySQL 8.0（Flyway 管理表结构，`ddl-auto: validate`）、Redis 7（库存 / 令牌桶 / 幂等）、Kafka 3.7（异步消息 + 死信） |
| 调度 | XXL-Job 2.4.1（号源回收、问诊审计） |
| 模型 | 阿里云百炼 DashScope，OpenAI 兼容端点。文本用 `qwen-plus`（审方），视觉用 `qwen-vl-plus`（处方图片识别） |
| 构建 | Maven |

JPA 只做校验，**表结构一律走手写迁移**（[V1](src/main/resources/db/migration/V1__init_schema.sql) 建表 / [V2](src/main/resources/db/migration/V2__seed_drug_dictionary.sql) 药品字典与相互作用图 / [V3](src/main/resources/db/migration/V3__seed_accounts_and_schedules.sql) 账号与排班 / [V4](src/main/resources/db/migration/V4__notification_and_dead_letter.sql) 通知与死信）。

---

## 核心模块

### 号源并发：Redis 原子扣减 + 预占 + 两级回收
[`service/slot/`](src/main/java/com/onlinehospital/service/slot/)

库存扣减走 Redis Lua 脚本原子完成（[`SlotStockService`](src/main/java/com/onlinehospital/service/slot/SlotStockService.java)），**不碰数据库**。它的结果分成四种而不是两种（`DECREMENTED / SOLD_OUT / NOT_WARMED / UNAVAILABLE`）—— 把「Redis 连不上」和「键没预热」合成一种，会让 Redis 故障被静默降级成 DB 路径，平时看不见，等到 DB 也扛不住才发现限流层早就没了。

超时未支付的号源由两条路回收：延迟队列（主路径）+ 分片扫描（兜底）。两条路共用同一份批量上限，扫描路径不依赖延迟队列的重试延时。

### 问诊状态机与事件溯源
[`domain/enums/ConsultationStatus`](src/main/java/com/onlinehospital/domain/enums/ConsultationStatus.java)、[`service/consultation/`](src/main/java/com/onlinehospital/service/consultation/)

合法迁移写死在一张 `ALLOWED` 表里，业务代码一律走 `canTransitionTo`，不允许各处散装 `if (status == X)` —— 那样加一个状态要改 N 处，且必然漏掉某个分支（漏掉的分支通常是**静默放行**）。状态流转落事件表，回放可用（[`ConsultationEventReplayTest`](src/test/java/com/onlinehospital/service/consultation/ConsultationEventReplayTest.java)）。

### 处方与多维 AI 审方
[`service/review/`](src/main/java/com/onlinehospital/service/review/)

四个维度，前三个是本地确定性判定、第四个走模型（[`ReviewDimension`](src/main/java/com/onlinehospital/domain/enums/ReviewDimension.java) 里把「必需性」写进了枚举）：

| 维度 | 依据 |
|---|---|
| `INTERACTION` | 药物相互作用有向图（MySQL 8 递归 CTE 查可达） |
| `DOSAGE` | 按体重 / 年龄 / 日上限 |
| `INDICATION` | 处方诊断 vs 药品禁忌 |
| `SEMANTIC` | 交给模型做整体合理性判断（覆盖前三者覆盖不到的配伍与用法） |

前三者必需、`SEMANTIC` 非必需：模型挂掉或没配 key 时，语义维度报 `ERROR` 转人工，**不是静默通过**。汇总层因此能区分「这一维通过了」和「这一维没跑成」。

### 处方图片识别（OCR）
[`service/ocr/`](src/main/java/com/onlinehospital/service/ocr/)、[`ai/LlmClient`](src/main/java/com/onlinehospital/ai/LlmClient.java)

上传一张处方照片，模型（Qwen-VL）返回结构化的药品清单，供医生确认后录入 —— **识别结果不写任何处方表，不自动开方、不自动对码入库**。OCR 是会看错字的，而一张开错的处方是发得出去的。

几条刻意的设计：

- **失败绝不降级成空结果。** 模型输出里有一位 `readable` 区分「这张图不是处方 / 糊了」和「读出来了，没有药」；所有失败路径都抛 `OCR_FAILED`（502），而不是返回一个显示「未识别到药品」的 200。
- **`PENDING` 表示「这次尝试没走完」**（进程被杀 / 我们自己的代码抛），`FAILED` 表示「走完了，但没成功」。只有可归因的失败才落 `FAILED`，卡在 `PENDING` 的行是一个可查的信号。
- **全程没有 `@Transactional`**：写 `PENDING`、写终态各是一个短事务，模型往返期间一个数据库连接都不占。
- **对码在读取时现算、不落库**：药品字典会变，把对码结果冻在识别记录里，半年后没人知道它是按哪一版字典对的。
- **图片按内容寻址落盘**：路径完全由 sha256 决定，一个字符都不来自请求（没有路径穿越面）；`image_sha256` 同时是幂等键，同一患者重传同一张图直接命中缓存。
- **缓存只在患者维度内命中**，不做全局 —— 处方照片的相似性本身就是关于那个人的信息。

### 异步与时序可靠性
[`messaging/`](src/main/java/com/onlinehospital/messaging/)

两个业务 topic（[`KafkaTopics`](src/main/java/com/onlinehospital/messaging/KafkaTopics.java)）按**失败代价**拆分，而不是按消息种类：审方失败 = 患者拿不到药（4 次指数退避重试，必须最终成功），通知失败 = 少一条提醒（2 次固定重试）。合成一个 topic 就只能有一份重试配置，两个方向的错都真实存在。

消息 key 一律取业务 id，保证同一处方 / 问诊的事件落进同一分区（Kafka 只保证分区内有序）。消费侧有去重表（唯一键含 consumer group），彻底失败的进 `.DLT`，由归档器落库可查。

### 认证、权限与限流
[`security/`](src/main/java/com/onlinehospital/security/)

JWT（`AuthFilter`）+ 方法级 `@RequireRole` / `@RateLimit`。有一条测试用反射强制**每个控制器方法要么带权限注解、要么在过滤器白名单里**（[`ControllerPermissionCoverageTest`](src/test/java/com/onlinehospital/controller/ControllerPermissionCoverageTest.java)）—— 忘了写注解等于匿名可调，这是唯一能自动发现它的办法。可见性失败一律报 `NOT_FOUND` 而不是 `403`：403 会确认「这个 id 存在，只是不给你看」。

限流是 Redis 令牌桶（Lua 原子），OCR 这类花 token 的接口单独设了更严的额度。

---

## 本地启动

```bash
# 1. 基础设施（MySQL 13306 / Redis 16379 / Kafka 9092 / XXL-Job 8081）
docker-compose up -d

# 2. 环境变量：key 只经 .env，绝不进命令行、绝不入库
cp .env.example .env      # 然后填 DASHSCOPE_API_KEY

# 3. 起服务（默认 18080，见 SERVER_PORT）
mvn spring-boot:run
```

启动后：`curl localhost:18080/actuator/health`。表结构由 Flyway 在启动时自动迁移，药品字典与账号由 V2/V3 种子灌入。

> 本机 `docker-compose` 把 MySQL / Redis 映射到 **13306 / 16379**（避开同机其它项目的 3306 / 6379），`.env.example` 里的值已按这个对齐。

---

## 测试

```bash
mvn -o test          # 418 通过 / 2 skipped
```

- **单元测试**默认全跑，不需要任何基础设施。
- **集成测试**（`src/test/java/com/onlinehospital/integration/`）跑真 MySQL / Redis / Kafka，用 `@EnabledIf("mysqlReachable")` 之类的闸门守卫 —— 基础设施不在时跳过而不是假装通过。
- **两个真模型探针默认不跑**（`mvn test` 里显示为 skipped），它们会真的花 token：

```bash
set -a; . ./.env; set +a
LLM_PROBE=1 mvn -o test -Dtest=SemanticLatencyProbeTest   # 文本：校准 app.llm.timeout-ms
LLM_PROBE=1 mvn -o test -Dtest=OcrModelProbeTest          # 视觉：证明模型真的看见了那张图
```

OCR 探针画的是一张**本地生成、内容已知**的处方图（`PrescriptionImage`），断言模型读出了图上那串编号 —— 这是唯一能证明「它真的看到了这张图」的办法，也是唯一能发现「`app.ocr.model` 填成了纯文本模型」的办法（那种情况下模型会照着提示词编一张处方出来，字段齐全、格式合法，**不会报错**）。

---

## 已知边界（未实测 / 未完成）

这一节是这份 README 里最该看的部分。

| 项 | 状态 |
|---|---|
| **OCR 的真模型验证** | **未完成。** 2026-09-23 跑探针时账号返回 `403 AllocationQuota.FreeTierOnly`（免费额度用尽），一个样本都没拿到。所以「`qwen-vl-plus` 确实是视觉模型、确实能读处方」目前仍是**未验证的假设**。代码路径本身已在真 MySQL 上验证（7 例集成测试），缺的只有模型那一跳。 |
| `app.llm.timeout-ms`（8s） | 按「300 字文本问答」估的，**没有延迟样本**。同一次 403 也让文本探针没跑成。 |
| 带图调用的耗时 | **从未量过。** 图片让请求体大了一到两个数量级（base64 再涨三分之一），8s 这个共享超时对视觉识别可能偏紧 —— 而它的表现是「识别恒定失败」。 |
| `/actuator/health` | 配了 `show-details: always` 且无认证。本地开发用，**上生产前必须收紧**。 |
| OCR 原图回看 | 没有读回图片的端点，只写不读。要加读路径必须先做「规范化后仍在根目录之下」的校验。 |
| xxl-job-admin | 控制台里有两个已停止的历史任务，是调试留下的，与当前代码无关。 |

---

## 仓库约定

- **`.env` 绝不入库**（`.gitignore` 已覆盖 `*.env`）；配置文件里不出现 `api_key` 键，key 只从环境变量读。
- **失败不降级成空结果**：OCR 的 `readable`、审方的 `ERROR` 转人工，都是这条约定的实例。一个「看起来成功但其实是失败」的返回值，比一个错误贵得多。
- **配置键必须有且只有一个读者**：没有读者的配置键是谎话，它让人以为改一下就能生效。
