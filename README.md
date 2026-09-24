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

JPA 只做校验，**表结构一律走手写迁移**（[V1](src/main/resources/db/migration/V1__init_schema.sql) 建表 / [V2](src/main/resources/db/migration/V2__seed_drug_dictionary.sql) 药品字典与相互作用图 / [V3](src/main/resources/db/migration/V3__seed_accounts_and_schedules.sql) 账号与排班 / [V4](src/main/resources/db/migration/V4__notification_and_dead_letter.sql) 通知与死信 / [V5](src/main/resources/db/migration/V5__appointment_active_patient_uniqueness.sql) 同患者占号唯一键）。

---

## 核心模块

### 号源并发：Redis 原子扣减 + 预占 + 两级回收
[`service/slot/`](src/main/java/com/onlinehospital/service/slot/)

库存扣减走 Redis Lua 脚本原子完成（[`SlotStockService`](src/main/java/com/onlinehospital/service/slot/SlotStockService.java)），**不碰数据库**。它的结果分成四种而不是两种（`DECREMENTED / SOLD_OUT / NOT_WARMED / UNAVAILABLE`）—— 把「Redis 连不上」和「键没预热」合成一种，会让 Redis 故障被静默降级成 DB 路径，平时看不见，等到 DB 也扛不住才发现限流层早就没了。

「不超卖」这个结论是量出来的，不是读代码读出来的（[`SlotStockRedisTest`](src/test/java/com/onlinehospital/service/slot/SlotStockRedisTest.java)：真 Redis + 真 Lua + `CyclicBarrier`）：

| 同一套 100 线程抢 10 个号的形状 | 自称抢到 | 键最终值 |
|---|---|---|
| 两段 Lua（`slot_reserve` / `slot_release`） | **10** | **0** |
| 客户端「GET → 判断 → DECRBY」三步 | **100** | **-90** |

差值就是原子性本身。右边那一列是阴性对照：换成非原子写法，100 个线程全都读到了同一份库存。绿测试不等于有牙齿 —— 所以这条对照跑过一次，跑完即删。

并发要防的也不止超卖。下面两条是**真库上量出来的**（[`ReservationConcurrencyIntegrationTest`](src/test/java/com/onlinehospital/integration/ReservationConcurrencyIntegrationTest.java)：40 线程抢 20 个号，真 MySQL + 真 Redis 走完 `book` 全链），共同点是**都不报错**，只表现为「数字对不上」：

| 缺陷 | 实测症状 | 根因 | 修法 |
|---|---|---|---|
| 每个排班永久少卖一个号 | 卖出 **19** 个，DB 剩 1、Redis 剩 1，状态却已是 `FULL` | `tryConsumeSlot` 里判状态的 `CASE` 写在扣减之后，而 MySQL 的多列 `SET` 从左往右求值 —— 它看到的已经是扣完的值，于是「剩 2 个」也判成了「减 1 等于 0」；`WHERE status = 'OPEN'` 又是并列条件，最后一个号从此再也扣不动 | 判状态提到最前，判扣减**前**的值（[`ScheduleRepository`](src/main/java/com/onlinehospital/repository/ScheduleRepository.java)） |
| 同一个患者占满整个排班 | 同一患者 40 次并发，落 **20** 张单 | `book` 里那句 `existsBy...` 是先查后插，并发下两个请求同时查到「没有」 | V5 迁移加生成列 `active_patient_id` + 唯一键：只有占号状态才有值，NULL 之间不算重复，所以取消过的人仍然能再约 |

第二条的冲突翻译还连带量出第三个坑：`saveAndFlush` 撞唯一键之后 Hibernate 会把这个 Session 标成不可用，紧接着任何 JPA 查询（包括派生查询）都会抛 `AssertionFailure: don't flush the Session after an exception occurs` —— 真正的原因被这层断言盖住；而事务跑在 REPEATABLE READ 下，普通 `SELECT` 也看不见刚提交的赢家。所以探测走 JDBC + `FOR UPDATE`（[`AppointmentConflictProbe`](src/main/java/com/onlinehospital/repository/AppointmentConflictProbe.java)），并有 [`AppointmentActiveSlotConstraintTest`](src/test/java/com/onlinehospital/integration/AppointmentActiveSlotConstraintTest.java) 逐个状态盯着 SQL 生成列与 `AppointmentStatus.holdsSlot()` 是否一致 —— 那是同一份规则的两个副本，不一致时没有任何信号。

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
mvn -o test          # Tests run: 461, Failures: 0, Errors: 0, Skipped: 5
                     # → 456 通过 / 5 skipped（2026-09-24，Docker 基础设施全在线）
```

> Surefire 的 `Tests run` **含 skipped**，所以通过数是 461 − 5 = 456。
> 那 5 个 skip 是：2 个真模型探针（`LLM_PROBE=1` 才跑）+ 3 个容量压测（`BENCH=1` 才跑）。
> 基础设施在线与否会改变**通过数**：集成测试的闸门守卫在 Docker 没起时把它们跳过，
> 报数前先确认 `Skipped` 只有上面那 5 个。

- **单元测试**默认全跑，不需要任何基础设施。
- **集成测试**跑真 MySQL / Redis / Kafka，用 `@EnabledIf("mysqlReachable")` 之类的闸门守卫 —— 基础设施不在时跳过而不是假装通过。跨模块的放 `src/test/java/com/onlinehospital/integration/`；只依赖一种基础设施、且跟被测类贴得很近的（[`SlotStockRedisTest`](src/test/java/com/onlinehospital/service/slot/SlotStockRedisTest.java)、[`TokenBucketRateLimiterRedisTest`](src/test/java/com/onlinehospital/service/ratelimit/TokenBucketRateLimiterRedisTest.java)）就放在被测包旁边。
- **跑全量套件时不要有应用实例活着**。Kafka 消费组与 Redis 都是跨进程共享的：留在 `18080` / `28080` 上的那个实例会跟 `KafkaPipelineIntegrationTest` 抢 `oh-review-worker` / `oh-notify-worker` 的分区，表现为那两条用例 30 秒超时红（2026-09-24 实测：停掉应用后 6/6 绿）。这类红**不是代码缺陷**，先 `netstat` 看有没有实例在跑，别去改代码。
- **Redis 里的 `oh:slot:*` 是跨库共享的**，而 `schedule.id` 是各个库自己的自增 —— 两个 id 空间独立地发同一批小整数。某行排班删掉后键还活着（`STOCK_TTL` = 2 天），换一个库拿同一个 id 就会撞上。2026-09-24 实测：dev 库活着的排班是 2..129，Redis 里躺着的正是这段里缺掉的 45 个 id。
- **两个真模型探针默认不跑**（`mvn test` 里显示为 skipped），它们会真的花 token：

```bash
set -a; . ./.env; set +a
LLM_PROBE=1 mvn -o test -Dtest=SemanticLatencyProbeTest   # 文本：校准 app.llm.timeout-ms
LLM_PROBE=1 mvn -o test -Dtest=OcrModelProbeTest          # 视觉：证明模型真的看见了那张图
```

- **容量压测默认不跑**（3 例 skipped），它按定义要打满 CPU 和 Redis，不该混在日常回归里：

```bash
BENCH=1 mvn -o test -Dtest=SlotStockContentionBenchmarkTest
```

它的结论与「为什么主机侧吞吐不能作为结论」写在 [`docs/实测数据记录.md`](docs/实测数据记录.md)。

OCR 探针画的是一张**本地生成、内容已知**的处方图（`PrescriptionImage`），断言模型读出了图上那串编号 —— 这是唯一能证明「它真的看到了这张图」的办法，也是唯一能发现「`app.ocr.model` 填成了纯文本模型」的办法（那种情况下模型会照着提示词编一张处方出来，字段齐全、格式合法，**不会报错**）。

### HTTP 契约层

在此之前，9 个 controller 里只有 1 个是真打 HTTP 验的（[`AuthHttpIntegrationTest`](src/test/java/com/onlinehospital/integration/AuthHttpIntegrationTest.java)），其余 8 个直接调 service。那一层看不见**路径写错、动词不对、DTO 字段改名、参数绑定失败**——而前端只认 HTTP。补齐后 8/9 个 controller 有 HTTP 行为断言，唯一没打的是 `/api/prescriptions/ocr/*`。

| 测试类 | 例 | 管什么 |
|---|---|---|
| [`ApiRouteTableTest`](src/test/java/com/onlinehospital/integration/ApiRouteTableTest.java) | 2 | 路由表**恰好**是 41 条（多一条少一条都红），且两条防「空转通过」的自检 |
| [`ApiErrorMappingHttpTest`](src/test/java/com/onlinehospital/integration/ApiErrorMappingHttpTest.java) | 7 | 未知路径 404 / 方法不支持 405 / 坏 JSON 400 / 缺参数 400 / 坏令牌与无令牌同形 |
| [`ApiReadSurfaceHttpTest`](src/test/java/com/onlinehospital/integration/ApiReadSurfaceHttpTest.java) | 10 | 药品、通知、死信、号源的信封与**逐个字段名**，四个列表页各自的可见性，取消退号 |
| [`PrescriptionHttpChainIntegrationTest`](src/test/java/com/onlinehospital/integration/PrescriptionHttpChainIntegrationTest.java) | 5 | 挂号→付款→问诊→接诊→对话→开方→审方→发药全链，含取消问诊与三个审方结论（放行 / WARN / BLOCK） |
| [`EntityTimestampHydrationTest`](src/test/java/com/onlinehospital/domain/entity/EntityTimestampHydrationTest.java) | 1 | 反射守卫：17 个实体、22 个时间列，缺 `@Generated` 就红 |

两条容易踩的机制，写在 [DevInfraHttpSupport](src/test/java/com/onlinehospital/integration/DevInfraHttpSupport.java) 里：

- **`@EnabledIf` 不被继承**（JUnit 源码明写 *this annotation is not @Inherited*）。闸门写在基类上等于没写，每个子类都必须自己再写一遍。
- **每个用例前必须清 `oh:rl:bucket:*`**。限流桶在 Redis 里跨进程共享，而 MockMvc 的所有请求共用同一个 `remoteAddr` —— 不清的话这一层会随「之前跑过多少遍」随机变红，且红得完全没有规律。

仍然**没有** HTTP 断言的端点（诚实清单，不是遗漏的清单）：

| 端点 | 为什么没打 |
|---|---|
| `/api/prescriptions/ocr/*`（3 个） | 本次显式跳过（见「已知边界」） |
| `POST /api/dead-letters/{id}/replay` `/discard` | 要先造一条死信行，且 replay 会真的重投 Kafka |
| `POST /api/prescriptions/{id}/review` | 需要一条停在 `PENDING_REVIEW` 的处方，那要求语义维度降级 —— 与运行环境的模型配置耦合 |

这三个仍由 service 层测试兜着，但**它们的路由与 DTO 形状没有断言**：改个字段名，测试不会红，前端的运维页会空。

### 真服务 smoke（2026-09-24）

MockMvc 走的是同一套 DispatcherServlet + 过滤器链，但它**不经过 Tomcat**。所以除了上面那个测试层，还起了一次真服务（`mvn spring-boot:run` → `18080`），从真 socket 上打了一遍：

```
/actuator/health          → UP（db UP / redis 7.4.9 / llm disabled）
POST /api/auth/login      → 200，拿到真 JWT（73 字符）
GET  /api/drugs?keyword=%E9%98%BF%E5%8F%B8%E5%8C%B9%E6%9E%97
                          → 200，items[0].name=阿司匹林肠溶片   ← 真 URI 解码
GET  /api/nope/nothing    → 404 {"code":404,"message":"接口不存在：/api/nope/nothing"}
DELETE /api/drugs         → 405 {"code":405,"message":"该接口不支持 DELETE，支持 [GET]"}
GET  /api/schedules       → 400 {"code":400,"message":"缺少必填参数 departmentId"}
POST /api/auth/login (半截 JSON) → 400 {"code":400,"message":"请求体不是合法的 JSON"}
GET  /api/drugs/1         → 200
GET  /api/drugs/999999999 → 404 {"code":404,"message":"药品不存在"}
GET  /api/schedules/999999999 → 404 {"code":404,"message":"排班不存在"}
GET  /api/drugs（无令牌）  → 401 {"code":401,"message":"请先登录"}
```

**中文查询串这一条是 MockMvc 唯一验不了的**（它在测试里的注释就写着这个保留），所以它必须在真容器上过一遍。9 项全中。全链（挂号→开方→发药）没有再在真服务上重打一遍——那条由 `PrescriptionHttpChainIntegrationTest` 可重复地覆盖，而它和真服务之间差的只有 Tomcat 的解码与状态行，上面这 9 项已经把那段路走过了。

### 七条缺陷各自的守卫

| # | 缺陷 | 守卫 |
|---|---|---|
| A | 开方恒定 500 | `PrescriptionHttpChainIntegrationTest` —— 链路里断言 `prescriptionNo` 既匹配 `RX\d{14}` 又 ≤ 32 字符 |
| B | 未知路径 500 | `ApiErrorMappingHttpTest.unknownPathIsNotFoundNotServerError` + `ApiRouteTableTest` |
| C | 方法不支持 500 | `ApiErrorMappingHttpTest.wrongMethodIsMethodNotAllowed` |
| D | 坏 JSON 500 | `ApiErrorMappingHttpTest.unreadableBodyIsBadRequest`（还断言 message 里不含类名） |
| G | 缺必填参数 500 | `ApiErrorMappingHttpTest` 两条（缺参 / 类型不对）+ `ApiReadSurfaceHttpTest` 的非法枚举值 |
| E | `createdAt` 恒 null | `EntityTimestampHydrationTest`（反射，全库扫）+ 链路测试逐处断言创建响应的 `createdAt` 非空 |
| F | `expiresAt` 纳秒被四舍五入 | 链路测试：断言响应值精度不细于毫秒，**且与紧接着 `GET` 到的值相等** |

---

## 起真服务打出来的缺陷（2026-09-24）

测试层全绿、`mvn test` 全过，然后把服务真正起起来、拿令牌把 41 个端点按真实顺序打了一遍 —— 挖出 7 个缺陷。**7 个全都只在「路由 + 参数绑定 + 序列化 + 数据库往返」这一层存在**，Service 层测试原理上测不到它们。

| # | 缺陷 | 症状 | 根因 |
|---|---|---|---|
| **A** | **开方从未成功过一次** | `POST /api/prescriptions` → 500 | 占位处方号是 `"PENDING-" + UUID` = 44 字符，而 `prescription_no` 是 `VARCHAR(32)`：每一条开方都撞 `Data too long for column`。`issue()` 零测试覆盖，所以从上线起没人发现 |
| **B** | 未知路径 → 500 | `GET /api/nope/nothing` | `NoResourceFoundException` 掉进 `@ExceptionHandler(Exception.class)` 兜底 |
| **C** | 方法不支持 → 500 | `DELETE /api/drugs` | 同上，`HttpRequestMethodNotSupportedException` |
| **D** | 请求体不是 JSON → 500 | 半截 body 打 `/api/auth/login` | 同上，`HttpMessageNotReadableException` |
| **G** | 缺必填参数 → 500 | `GET /api/schedules` 不带 `departmentId` | 同上，`MissingServletRequestParameterException` |
| **E** | 创建类响应里 `createdAt` 恒为 `null` | 挂号 / 发消息 / 开方的响应里时间是空的，紧接着 `GET` 又有值 | **17 个实体**的时间列写着 `insertable = false` 却没配 `@Generated`，Hibernate 插入后不回读 |
| **F** | `expiresAt` 出网值与库里存的不是同一个 | 响应 `...0948936`、库里 `...095` | `LocalDateTime.now()` 带纳秒，列是 `DATETIME(3)`，MySQL 四舍五入 —— 而客户端正是照响应里的值倒计时的 |

B/C/D/G 是**同一个成因**的四次现身，所以修的是族（接 `ServletRequestBindingException` 父类，而不是逐个类接）—— 第五种绑定失败不会再变成一次「服务器内部错误」。E/F 由 [`EntityTimestampHydrationTest`](src/test/java/com/onlinehospital/domain/entity/EntityTimestampHydrationTest.java)（反射守卫：17 个实体、22 个时间列，缺 `@Generated` 就红）和链路测试全程盯住。

七条现在都有守卫，逐条对应见 [`测试`](#七条缺陷各自的守卫)。

---

## 已知边界（未实测 / 未完成）

这一节是这份 README 里最该看的部分。

| 项 | 状态 |
|---|---|
| **OCR 的真模型验证** | **只在硅基流动上验过，配置里那个模型仍未验。** 2026-09-24 用 `DASHSCOPE_BASE_URL=https://api.siliconflow.cn/v1` + `OCR_MODEL=Qwen/Qwen3-VL-32B-Instruct` 重跑 `OcrModelProbeTest`：**3/3 次读出了图上那串编号**（`RX-7731-QZ`）—— 视觉链路、图片编码、提示词、结构化解析这一段是真的通的。但百炼账号仍返回 `403 AllocationQuota.FreeTierOnly`，所以**默认配置里的 `qwen-vl-plus` 一个样本都没拿到**，那仍是未验证的假设。要闭合只有一条路：换回百炼、充值、重跑同一个探针。 |
| `app.llm.timeout-ms`（8s） | 文本那条**仍然没有样本**（百炼的 403 让文本探针也没跑成）。带图那条已量到，而且结论是**不够用**，见下一行。 |
| 带图调用的耗时 | **已量到，8s 这个共享超时对视觉识别不够用。** n=3，硅基流动 `Qwen/Qwen3-VL-32B-Instruct`：**5081 / 17862 / 48992 ms**，三次全部超过 8s。它的表现不是「慢」，是「识别恒定失败」。跑探针要显式放宽：`LLM_TIMEOUT_MS=60000`（探针读的就是这个环境变量，与 `application.yml` 的 `${LLM_TIMEOUT_MS:8000}` 同一份契约 —— 量出来的余量才对得上线上真的会用多少秒）。 |
| `/actuator/health` | 配了 `show-details: always` 且无认证。本地开发用，**上生产前必须收紧**。 |
| OCR 原图回看 | **没有读回图片的端点，只写不读**（`GET /api/prescriptions/ocr/{id}/image` 也不在路由表里，所以它不是「坏了」而是「没有」）。补齐它要做的三件事是明确的：路径规范化后仍必须落在根目录之下、按**内容** sniff `Content-Type`（不信客户端传的）、文件缺失答 `NOT_FOUND` 而不是 500。本次显式跳过，`/api/prescriptions/ocr/*` 因此也是唯一没有 HTTP 行为断言的 controller。 |
| 幂等键的**并发**重复提交 | 同一个幂等键同时到达两次时，后到的那次答 `409 请勿重复预约`，而不是返回赢家那一单（200）。因为撞键之后 Session 已经不可用、事务又是 RR 快照、读不到刚提交的赢家，要还原 200 得另开一个事务去读（那会多占一个连接，而失败方正是成批出现的）。客户端重试会走 `book` 开头的早检查拿到 200 —— **只有「两份同时在飞」这一种形状会看到 409**。 |
| 序号兜底路径 | `allocateSeqNo` 在 Redis 不可用时退回 `max+1`，并发下会撞 `uk_appt_schedule_seq`；这条路径**没有重试**，直接 500。此前注释写着「撞了就重试，重试到上限才失败」，与代码不符 —— 已按代码改正。只有 Redis 挂掉时才可达。 |
| xxl-job-admin | 控制台里有两个已停止的历史任务，是调试留下的，与当前代码无关。 |

---

## 仓库约定

- **`.env` 绝不入库**（`.gitignore` 已覆盖 `*.env`）；配置文件里不出现 `api_key` 键，key 只从环境变量读。
- **失败不降级成空结果**：OCR 的 `readable`、审方的 `ERROR` 转人工，都是这条约定的实例。一个「看起来成功但其实是失败」的返回值，比一个错误贵得多。
- **配置键必须有且只有一个读者**：没有读者的配置键是谎话，它让人以为改一下就能生效。
