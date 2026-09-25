# 互联网医院 AI 智能诊疗平台

一个 Spring Boot 单体后端 + 一个 Vue 3 前端，跑通互联网医院的核心闭环：**挂号号源 → 线上问诊 → 医生开方 → AI 多维审方 → 通知**。号源并发、状态机溯源、异步可靠性与处方审核都在真实的基础设施（MySQL / Redis / Kafka）上跑，不是内存里的模拟。

> 写这份 README 的原则与写代码一致：**能验证的才写「已实测」，没量过的就标「未实测」**。文末有一份明确的清单，包括已知的坑与未完成的验证。

---

## 技术栈

| 层 | 选型 |
|---|---|
| 语言 / 框架 | Java 17、Spring Boot 3.2.0、Spring Security、Spring Data JPA（Hibernate 6.4） |
| 存储 | MySQL 8.0（Flyway 管理表结构，`ddl-auto: validate`）、Redis 7（库存 / 令牌桶 / 幂等）、Kafka 3.7（异步消息 + 死信） |
| 调度 | XXL-Job 2.4.1（号源回收、问诊审计） |
| 模型 | 阿里云百炼 DashScope，OpenAI 兼容端点。文本用 `qwen-plus`（审方），视觉用 `qwen-vl-plus`（处方图片识别） |
| 前端 | Vue 3 + Vite + TypeScript、Element Plus、Pinia + Vue Router、axios（见[前端](#前端vue-3--typescript)） |
| 构建 | Maven（后端）、npm / Vite（前端）、Playwright（端到端） |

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

### 分诊：症状 → 科室 → 可约医生
[`service/triage/`](src/main/java/com/onlinehospital/service/triage/)、[`triage-rules.yaml`](src/main/resources/triage-rules.yaml)

`GET /api/triage/suggestion?symptom=…` 把一段自述变成「建议科室 + 该科室近 7 天可约的医生」。三级串行：**归一化 → 规则表 / 模型 → 医生推荐**。

- **规则优先，模型只做兜底。** 关键词表命中就直接返回，**一次模型都不调、一次 Redis 都不碰**（`TriageServiceTest` 用 `verifyNoInteractions` 钉住这点）。表的语义只有一条：**命中词数多者胜，并列时文件里靠上的胜** —— 所以那份 YAML 的顺序是判定的一部分，「胸闷」在心内与呼吸两科都出现，靠顺序分胜负。
- **表外置成 YAML 而不是一张数据库表**：`department` 目录由 Flyway 维护，规则表只**引用**已存在的 code。为这几十行词加一个实体加一次迁移，换来的只是「改一个词要走一次发版」。代价是 code 写错不会在启动期报错，由 [`TriageTop1IntegrationTest.everyRuleDepartmentActuallyExists`](src/test/java/com/onlinehospital/integration/TriageTop1IntegrationTest.java) 守住。
- **模型只能从现有科室里挑一个**，不自创科室：返回的 code 不在库里就判 `NONE`，**且不写缓存**（否则一次胡编会被缓存 24 小时）。提示词里的科室清单是**现查**的，不写死。
- **缓存只缓存模型那条路的结论**（`oh:triage:symptom:{sha256}`，24 小时）。所以「热症状零 LLM」的准确含义是**同一症状第二次不再花 token**，不是「从不调模型」—— 规则命中的结果本来零成本，缓存它只会多一次 Redis 往返和一个失效面。缓存键与匹配共用同一套归一化，`肚子、不太舒服！` 与 ` 肚子不太舒服  ` 命中同一条。
- **`LLM_ENABLED=false`（默认）时不是报错**：如实返回 `NONE` + 「规则表没覆盖」，与语义审方的 `SKIPPED` 同一套语义 —— 按设计没跑 ≠ 调挂了。
- **它不建任何东西**：不挂号、不创建问诊、不写表。所以「没匹配到」是正常反馈，前端不该拿它挡住挂号入口。

实测（2026-09-25，n 都写在数字旁边）：

| 指标 | 口径 | 结果 |
|---|---|---|
| 科室命中 Top-1 | 规则表覆盖的标注样本 | **1.0000（n=28）** |
| 表外样本无结论 | 「失眠」「皮疹」这类规则表够不到的 | 8/8 如实说没匹配到（n=8） |

> **Top-1 这个数说的是「对的有多对」，不是「覆盖有多广」。** 那 28 条都落在关键词上，测的是**人写的每个词归类得对不对**（归类错了就是内容 bug）；真实患者不会按关键词表说话 —— 「心里发慌」不含「心慌」、「往上返酸水」不含「反酸」，这两条都在表外样本里。所以引用时必须**带着 n**，也不能拿它当覆盖率。样本集同时是那份 YAML 的回归测试。

### 处方与多维 AI 审方
[`service/review/`](src/main/java/com/onlinehospital/service/review/)

四个维度，前三个是本地确定性判定、第四个走模型（[`ReviewDimension`](src/main/java/com/onlinehospital/domain/enums/ReviewDimension.java) 里把「必需性」写进了枚举）：

| 维度 | 依据 |
|---|---|
| `INTERACTION` | 药物相互作用有向图（MySQL 8 递归 CTE 查可达） |
| `DOSAGE` | 按体重 / 年龄 / 日上限 |
| `INDICATION` | 处方诊断 vs 药品禁忌 |
| `SEMANTIC` | 交给模型做整体合理性判断（覆盖前三者覆盖不到的配伍与用法） |

前三者必需、`SEMANTIC` 非必需：模型挂掉或没配 key 时，语义维度**先跑一次本地保守兜底**（[`SemanticReviewer.conservativeFallback`](src/main/java/com/onlinehospital/service/review/SemanticReviewer.java)），兜底也出不了确定结论才报 `ERROR` 转人工，**不是静默通过**。汇总层因此能区分「这一维通过了」和「这一维没跑成」。

**收敛式降级的意思是这个降级只加严、不放行**：兜底那条路上可能产出的取值只有 `BLOCK` 与 `ERROR` 两种（结构上保证 —— 兜底方法返回 `Optional`，调用方只有「BLOCK」和「ERROR」两支可走）。它查的是处方内 **MAJOR / CONTRAINDICATED 的多跳可达路径**，也就是 `INTERACTION` 维在 `UNLESS_ALREADY_DECIDED` 之后唯一不再有人看的那块缝（直接边决定结论，多跳只做提示）。诚实边界写在类注释里：能走到语义维说明本地三维没有 BLOCK/ERROR，再往下还要恰好存在那样一条路径，所以**它绝大多数时候仍然落到 `ERROR` 转人工** —— 它的价值是让 fail-closed 的阶梯完整，不是「降级后仍能拦住大部分风险」。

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
- **图片可以回读**：`GET /api/prescriptions/ocr/{id}/image` 把原图发回去（`PrescriptionOcrService.findImage`）。三条要求都在：[`LocalImageStore.read`](src/main/java/com/onlinehospital/service/ocr/LocalImageStore.java) 先 `normalize()` 再校验 `startsWith(root)`（写下的第一版注释就这么要求的）；`Content-Type` 按**字节嗅探**得出，不信 `image_ref` 的后缀（存储目录里混进不是本应用写的东西时，该听的是字节）；文件缺失答 `404` 而不是 `500`。可见性与元数据接口完全一致 —— 图片更敏感，不因为是「只是张图」而放宽。

> **这是全仓唯一一个不返回 `Result<T>` 的接口**，它返回 `ResponseEntity<byte[]>`。要发真实二进制 + 真实 `Content-Type` 就只能这样；塞 base64 进 `data` 会让 5 MB 的图撑成 ~6.7 MB 的 JSON。所以这不是漏网之鱼，`PrescriptionOcrController` 的类注释里写明了它是刻意的。响应头必须带 `Cache-Control: private` —— URL 里只有一个自增 id，共享缓存按 URL 缓存会把 A 患者的处方照片发给 B 患者，这一条是隐私边界，不是性能配置。

### 异步与时序可靠性
[`messaging/`](src/main/java/com/onlinehospital/messaging/)

两个业务 topic（[`KafkaTopics`](src/main/java/com/onlinehospital/messaging/KafkaTopics.java)）按**失败代价**拆分，而不是按消息种类：审方失败 = 患者拿不到药（4 次指数退避重试，必须最终成功），通知失败 = 少一条提醒（2 次固定重试）。合成一个 topic 就只能有一份重试配置，两个方向的错都真实存在。

消息 key 一律取业务 id，保证同一处方 / 问诊的事件落进同一分区（Kafka 只保证分区内有序）。消费侧有去重表（唯一键含 consumer group），彻底失败的进 `.DLT`，由归档器落库可查。

### 认证、权限与限流
[`security/`](src/main/java/com/onlinehospital/security/)

**自研无状态令牌**（`TokenService`，`v1.<payload>.<hmac>`，HMAC-SHA256）+ 方法级 `@RequireRole` / `@RateLimit`。**没有引 JWT 库，也没有 Spring Security** —— 这里需要的只是「服务端签发、服务端校验、不可伪造」，一个 HMAC 就够了（别在文档或简历里写成 JWT，面试会问是哪个库）。有一条测试用反射强制**每个控制器方法要么带权限注解、要么在过滤器白名单里**（[`ControllerPermissionCoverageTest`](src/test/java/com/onlinehospital/controller/ControllerPermissionCoverageTest.java)）—— 忘了写注解等于匿名可调，这是唯一能自动发现它的办法。可见性失败一律报 `NOT_FOUND` 而不是 `403`：403 会确认「这个 id 存在，只是不给你看」。

限流是 Redis 令牌桶（Lua 原子），OCR 这类花 token 的接口单独设了更严的额度。

---

## 本地启动

```bash
# 1. 基础设施（MySQL 13306 / Redis 16379 / Kafka 9092 / XXL-Job 8081）
docker-compose up -d

# 2. 环境变量：key 只经 .env，绝不进命令行、绝不入库
cp .env.example .env      # 然后填 DASHSCOPE_API_KEY

# 3. 把 .env 灌进当前 shell —— **这一步不能省**
set -a; . ./.env; set +a

# 4. 起服务（默认 18080，见 SERVER_PORT）
mvn spring-boot:run
```

> **`set -a; . ./.env; set +a` 是必需的，不是可选的。** Spring Boot 不读 `.env`（仓库里没有 dotenv 集成），
> 少了这步不会报「找不到配置文件」，而是**静默退回 `application.yml` 里的默认值**
> —— 其中 `MYSQL_PORT` 的默认是 `3306`，本机那里坐着的是**另一个项目的 MySQL**，
> 于是启动失败在一句 `Unknown database 'online_hospital'` 上。错误信息完全指不到真正的原因。
> 测试同理：`mvn -o test` 也需要先 `set -a; . ./.env; set +a`。

启动后：`curl localhost:18080/actuator/health`。表结构由 Flyway 在启动时自动迁移，药品字典与账号由 V2/V3 种子灌入。

> 本机 `docker-compose` 把 MySQL / Redis 映射到 **13306 / 16379**（避开同机其它项目的 3306 / 6379），`.env.example` 里的值已按这个对齐。

---

## 前端（Vue 3 + TypeScript）

[`frontend/`](frontend/) 是一个 Vue 3 + Vite + Element Plus 工程，用真接口跑通主线：**患者挂号 → 付款 → 发起问诊 → 医生接诊 → 对话 → 开方 → AI 审方 → 药师复核 → 发药**。

```bash
# 后端（照上一节的 1–3 步先起好 Docker 与 .env）；必须在 28080：
# 18080 落在 Windows 保留端口区间 18057–18156 内，bind 会报 already in use 而 netstat 查不到
set -a; . ./.env; set +a
SERVER_PORT=28080 mvn -o spring-boot:run

# 前端（另开一个终端）
cd frontend
npm install
npm run dev          # 5173
```

打开 `http://localhost:5173`，用 `patient1 / Patient@123`（或 `doctor1`、`pharmacist`，口令见 V3 种子）登录。

**为什么必须走代理**：后端**一处 CORS 都没配**，浏览器直连 `localhost:28080` 会被同源策略拦掉。`vite.config.ts` 的 `proxy` 把 `/api` 转给后端，于是浏览器眼里只有 `5173` 一个源 —— 这也是唯一不改后端代码就能连通的办法。

前端不引入任何**写死的 id**（科室、医生、药品都是从接口现查）。挂号列表里「医生」显示为 `医生 #12` 这种形态，是因为 `ScheduleView` / `AppointmentView` 里只有 `doctorId`，**没有医生姓名字段** —— 补这个要动那两个 DTO 和它们的 HTTP 断言，本次没做；**分诊页的医生列表是例外**，它的 DTO 是新的（`TriageSuggestion.DoctorPick`），姓名 join 的是 `sys_user.real_name`，所以那一页显示真名。

患者侧的菜单是「分诊建议 → 预约挂号 → 我的挂号 → 我的问诊」。**分诊不是挂号的替代入口**：它只产出推荐，不建任何东西，患者仍要在挂号页选定医生 —— 所以「去这个科室挂号」那一跳带上 `?departmentId=`，挂号页只认**科室列表里真的存在**的那个 id（从聊天记录点进来的链接可能带着一个早已停用的科室，那时按「没带参数」处理）。

| 命令 | 作用 |
|---|---|
| `npm run dev` | 开发服务器（5173，带 `/api` 代理） |
| `npm run build` | `vue-tsc` 类型检查 + 打包。**接口字段名写错在这里就报**，不必等运行时 |
| `npm run type-check` | 只跑类型检查（连 `e2e/` 一起查） |
| `npm run e2e` | Playwright 端到端（见下） |

CI 里前端是**独立的一个 job**（[`ci.yml`](.github/workflows/ci.yml) 的 `frontend`），跑 `npm ci` + `npm run build`，与后端那个 job 并行 —— 它一行基础设施都不需要，塞进后端 job 只会让那个 25 分钟的 job 再上一个 npm 安装，而两者的失败原因毫无关系。

> **E2E 故意不在 CI 里**。它要一个真跑在 28080 上的后端，而本仓库的约定是后端由人显式起（见下一节的理由）。这条链目前只在开发机上跑，所以「界面点了能用」这件事的证据是**本地的一次绿**，不是 CI 上的一个 check —— 别把它当成已经守住的东西。

### 端到端测试

```bash
cd frontend
npx playwright install chromium   # 首次
npm run e2e
```

E2E 只负责**启动前端**（`playwright.config.ts` 里的 `webServer`），后端要**你自己先起着**（28080，命令同上）。这不是偷懒：`mvn spring-boot:run` 会 fork 一个 JVM，Playwright 在测试结束时杀掉的是 Maven 进程，fork 出来的那个活得好好的 —— 下次跑就会撞端口，报一个和测试毫无关系的错。

三个文件，覆盖主线、两条边界与分诊：

- [`01-main-flow.spec.ts`](frontend/e2e/01-main-flow.spec.ts) —— 主线点一遍。**准备数据走接口，被测步骤全走界面**：注册新患者、发一个「今天 + 8」的号源、事后取处方 id 用接口（这些是「环境和前置」）；点科室、点挂号、点付款、发起问诊、接诊、发消息、开方、发药，以及每一步之后的**界面文案断言**，全部走界面。
  - 号源日期**必须是今天 + 8，不能是「明天」**。`POST /api/schedules` 对 `(医生, 日期, 时段)` 是 **upsert**，而 V3 种子的号源窗口是 `[V3 执行日 + 1, V3 执行日 + 7]`，且 `V3 执行日 ≤ 今天` —— 所以「明天」几乎必然落在窗口里，发布就等于**改写种子那 42 行的 `total_slots`**。实测过一次：把 doctor1 明天上下午两行从 20 改成 50 之后，`V3SeedIntegrationTest`（断言窗口内 `total_slots = 20`）多出一条与前端毫无关系的红。今天 + 8 则恒在窗口之外（`今天 + 8 ≥ V3 执行日 + 8 > V3 执行日 + 7`）。
- [`02-boundaries.spec.ts`](frontend/e2e/02-boundaries.spec.ts) —— 两条后端明确会拒的路径，界面要**把它当正常反馈显示出来**，而不是白屏：
  - 相互作用阻断（阿司匹林 + 华法林，种子里是 MAJOR 直接边）→ 处方是 `REJECTED`，药师页面上**根本不出现「发药」按钮**，而不是点了才报错；
  - 连续快速登录 → 出「请 N 秒后重试」（后端**没有 `Retry-After` 头**，秒数只在 `message` 里），且登录页结构完好、输入框还在。
- [`03-triage.spec.ts`](frontend/e2e/03-triage.spec.ts) —— 分诊那两个方向都要在界面上成立：**命中关键词**时显示科室名（期望值从 `/api/departments` 按 code 查回来，不写死名字 —— 写死就是抄一遍种子数据）并「去这个科室挂号」跳过去带着正确的 `departmentId`；**表外症状**（「最近总是失眠」）必须如实显示「没有匹配到合适的科室」，且**不出现**挂号按钮（出现就等于编了一个科室出来）。它不断言医生列表有几行 —— 那取决于别的用例有没有发布排班，断言它会把这两条用例的执行顺序绑在一起。

> 顺序有名堂：限流那条打的是**按 IP 计的登录桶**，必须放最后 —— 它前面的用例还要登录。

三处与最初设想不同、实测改掉的写法，如实记在这里（都是跑出来才发现的）：

- **429 走的是登录接口，不是挂号**。挂号成功会跳走，同一个按钮点不出第二次。
- **限流的桶是「并发打空 + 点击期间按住」**，不是「连点 25 次登录按钮」。`el-button :loading` 会把自己置成 disabled，Playwright 的 `click()` 因此被串行化成「等上一发请求回来」—— 实测 25 次用了 38 秒，桶（10 突发 + 1/s）补了 38 个令牌，**根本抽不干**。改成并发打空后仍不行：`click()` 的可操作性检查有几百毫秒，足以补出一个令牌，那次登录被正常处理成 401。最终写法是**点的时候持续并发补刀把桶按在 0**。被测的仍是「界面把后端那句提示原样显示出来」。
- **重复接诊的 409 用同一医生上下文里的第二个陈旧队列页触发**（接诊成功后按钮就消失，单页面点不出第二次）。断言的是界面实际显示的 `不允许因 DOCTOR_JOINED 迁移`，**不是** `ErrorCode` 的泛化文案「当前状态不允许该操作」—— 拦截器取的是响应里的 `message`，那是状态机的具体那句。

跑完的时间：主线 28.2s、两条边界 10.3s / 5.5s、分诊 7.5s，整轮约 1.1 分钟（2026-09-25，后端 28080、Docker 全在线）。主线比最初慢了几秒，是因为它现在多一步「把天数从 7 天切到 14 天」—— 号源发在今天 + 8，7 天的窗口里根本看不到它。

### 界面上的三处后端缺口（不是 bug，是接口没有）

这三条都是「后端确实没提供」而不是「前端写错了」，遇到别去改前端：

| 缺口 | 表现 | 前端的处理 |
|---|---|---|
| **医生没有「进行中问诊」列表** | `GET /api/consultations/doctor-queue` **只回 `WAITING`**，而 `/mine` 是 `@RequireRole(PATIENT)` —— 医生 `join` 之后刷新页面，没有任何接口能列出他手上的问诊 | 接诊成功后把 consultation id 存进 localStorage，医生页的「进行中」由这份本地列表渲染，并逐条 `GET /{id}` 回源校验（404 的条目自动剔除）。页面上有一条提示说明这份列表是**本机的** |
| **药师没有「已通过待发药」列表** | `GET /api/prescriptions/pending` **只回 `PENDING_REVIEW`**，而干净处方在开方那一刻就已经是 `APPROVED` 了 —— 队列里**看不到它** | 药师页如实显示空态「没有待审处方」（这是设计如此，不是队列坏了），要发药得从处方链接直达详情页。E2E 里用接口拿到的 id 拼 URL，原因写在该用例的注释里 |
| **没有医生姓名** | 各处只能显示 `医生 #12` | 不补后端 DTO，如实显示 id |

### 两个必须知道的后端行为

- **后端一重启，所有 token 失效。** `TOKEN_SECRET` 默认空 → 每次启动生成随机密钥 → 12 小时 TTL 变得没有意义。前端把 401 统一处理成「登录已失效，请重新登录」并踢回登录页 —— 这是**既有行为**，前端适配它，没有去改后端。
- **`LLM_ENABLED=false`（默认）时语义审方那一维是 `SKIPPED`，不是「转人工」。** `ReviewAggregator` 里 `SKIPPED` **对结论没有任何影响**，所以一张干净处方是 `APPROVED` + `NONE`，**不进药师队列**。界面上如实写「语义审方未启用，这一维没有跑」，但处方状态就是**已通过** —— 把它写成「转人工」等于把后端特意没做的静默降级，在前端补了一遍。

---

## 测试

```bash
mvn -o test          # Tests run: 515, Failures: 0, Errors: 0, Skipped: 5
                     # → 510 通过 / 5 skipped（2026-09-25，Docker 基础设施全在线）
```

> Surefire 的 `Tests run` **含 skipped**，所以通过数是 515 − 5 = 510。
> 那 5 个 skip 是：2 个真模型探针（`LLM_PROBE=1` 才跑）+ 3 个容量压测（`BENCH=1` 才跑）。
> 基础设施在线与否会改变**通过数**：集成测试的闸门守卫在 Docker 没起时把它们跳过，
> 报数前先确认 `Skipped` 只有上面那 5 个。2026-09-25 实测过一次反面：
> Docker Desktop 没启动的那一轮是 **515 例 / Skipped 101** —— 同一个套件、同一个数字，
> 只有 `Skipped` 会说谎。**CI 那条「skip 恰好 5」的断言卡的就是这件事。**

- **单元测试**默认全跑，不需要任何基础设施。
- **集成测试**跑真 MySQL / Redis / Kafka，用 `@EnabledIf("mysqlReachable")` 之类的闸门守卫 —— 基础设施不在时跳过而不是假装通过。跨模块的放 `src/test/java/com/onlinehospital/integration/`；只依赖一种基础设施、且跟被测类贴得很近的（[`SlotStockRedisTest`](src/test/java/com/onlinehospital/service/slot/SlotStockRedisTest.java)、[`TokenBucketRateLimiterRedisTest`](src/test/java/com/onlinehospital/service/ratelimit/TokenBucketRateLimiterRedisTest.java)）就放在被测包旁边。
- **跑全量套件时不要有应用实例活着**。Kafka 消费组与 Redis 都是跨进程共享的：留在 `18080` / `28080` 上的那个实例会跟 `KafkaPipelineIntegrationTest` 抢 `oh-review-worker` / `oh-notify-worker` 的分区，表现为那两条用例 30 秒超时红（2026-09-24 实测：停掉应用后 6/6 绿）。这类红**不是代码缺陷**，先 `netstat` 看有没有实例在跑，别去改代码。
- **Redis 里的 `oh:slot:*` 是跨库共享的**，而 `schedule.id` 是各个库自己的自增 —— 两个 id 空间独立地发同一批小整数。某行排班删掉后键还活着（`STOCK_TTL` = 2 天），换一个库拿同一个 id 就会撞上。2026-09-24 实测：dev 库活着的排班是 2..129，Redis 里躺着的正是这段里缺掉的 45 个 id。
- **测试造的数据要按「自己的标记」整批删，不能只删「最后那一条」。** [`PrescriptionReviewReplaySetTest`](src/test/java/com/onlinehospital/integration/PrescriptionReviewReplaySetTest.java) 一个方法要跑完 17 个用例，`prescriptionId` 每次被下一次覆盖 —— 只删最后一条等于每跑一遍往开发库里漏 16 张处方。2026-09-25 实测漏到 **224 张 + 224 条 consultation**，**而先红的不是它自己，是前端 E2E**：那条用例断言药师队列是空的。一个测试的垃圾在另一个测试里报错，排查方向会完全跑偏。修法是按本类独有的处方号前缀 `RX-RS-%` sweep（幂等、顺带扫掉以前漏的）；修完实测一轮跑下来 `RX-RS-%` 与合成 consultation 都剩 0 行。
- **两个真模型探针默认不跑**（`mvn test` 里显示为 skipped），它们会真的花 token：

```bash
set -a; . ./.env; set +a
LLM_PROBE=1 mvn -o test -Dtest=SemanticLatencyProbeTest   # 文本：校准 app.llm.timeout-ms
LLM_PROBE=1 mvn -o test -Dtest=OcrModelProbeTest          # 视觉：证明模型真的看见了那张图
```

- **审方回放集的 LLM 口径**同样要带真 key 手动跑（它不在 CI 里，会真的花 token）：

```bash
set -a; . ./.env; set +a
LLM_ENABLED=true LLM_TIMEOUT_MS=25000 LLM_MAX_RETRIES=0 REVIEW_SEMANTIC_TIMEOUT_MS=60000 \
  mvn -o test -Dtest=PrescriptionReviewReplaySetTest
```

> 必须显式放宽这两个超时：**默认的 8s 单次 + 10s 维度预算下模型几乎答不完**（实测 12 例只答完 3 例）。`REVIEW_SEMANTIC_TIMEOUT_MS` 必须 ≥ `LLM_TIMEOUT_MS`，否则启动期校验就会拒绝。数字与口径见 [docs/实测数据记录.md](docs/实测数据记录.md)。

- **容量压测默认不跑**（3 例 skipped），它按定义要打满 CPU 和 Redis，不该混在日常回归里：

```bash
BENCH=1 mvn -o test -Dtest=SlotStockContentionBenchmarkTest
```

它的结论与「为什么主机侧吞吐不能作为结论」写在 [`docs/实测数据记录.md`](docs/实测数据记录.md)。

OCR 探针画的是一张**本地生成、内容已知**的处方图（`PrescriptionImage`），断言模型读出了图上那串编号 —— 这是唯一能证明「它真的看到了这张图」的办法，也是唯一能发现「`app.ocr.model` 填成了纯文本模型」的办法（那种情况下模型会照着提示词编一张处方出来，字段齐全、格式合法，**不会报错**）。

### HTTP 契约层

在此之前，9 个 controller 里只有 1 个是真打 HTTP 验的（[`AuthHttpIntegrationTest`](src/test/java/com/onlinehospital/integration/AuthHttpIntegrationTest.java)），其余 8 个直接调 service。那一层看不见**路径写错、动词不对、DTO 字段改名、参数绑定失败**——而前端只认 HTTP。补齐后 9/10 个 controller 有 HTTP 行为断言（第 10 个是后来为前端补的 `DepartmentController`）。

| 测试类 | 例 | 管什么 |
|---|---|---|
| [`ApiRouteTableTest`](src/test/java/com/onlinehospital/integration/ApiRouteTableTest.java) | 2 | 路由表**恰好**是 44 条、一级路径**恰好** 10 条（多一条少一条都红），且两条防「空转通过」的自检 |
| [`ApiErrorMappingHttpTest`](src/test/java/com/onlinehospital/integration/ApiErrorMappingHttpTest.java) | 7 | 未知路径 404 / 方法不支持 405 / 坏 JSON 400 / 缺参数 400 / 坏令牌与无令牌同形 |
| [`ApiReadSurfaceHttpTest`](src/test/java/com/onlinehospital/integration/ApiReadSurfaceHttpTest.java) | 12 | 药品、通知、死信、号源、科室的信封与**逐个字段名**，四个列表页各自的可见性，取消退号 |
| [`PrescriptionHttpChainIntegrationTest`](src/test/java/com/onlinehospital/integration/PrescriptionHttpChainIntegrationTest.java) | 5 | 挂号→付款→问诊→接诊→对话→开方→审方→发药全链，含取消问诊与三个审方结论（放行 / WARN / BLOCK） |
| [`PrescriptionOcrImageHttpTest`](src/test/java/com/onlinehospital/integration/PrescriptionOcrImageHttpTest.java) | 4 | 全仓唯一返回二进制的端点：`Content-Type` 按**字节**嗅探（JPEG 写进 `.png` 路径也读成 `image/jpeg`）、`Cache-Control: private`、缺记录/缺文件/别人的记录三种都是 404、无令牌 401 |
| [`TriageTop1IntegrationTest`](src/test/java/com/onlinehospital/integration/TriageTop1IntegrationTest.java) | 3 | 科室命中 Top-1（带 n）、表外样本如实弃权、规则表引用的科室 code 真的存在 |
| [`PrescriptionReviewReplaySetTest`](src/test/java/com/onlinehospital/integration/PrescriptionReviewReplaySetTest.java) | 4 | 审方回放集：17 张处方各自与人工标注逐维比对，多跳路径只提示不判定 |
| [`EntityTimestampHydrationTest`](src/test/java/com/onlinehospital/domain/entity/EntityTimestampHydrationTest.java) | 1 | 反射守卫：17 个实体、22 个时间列，缺 `@Generated` 就红 |

两条容易踩的机制，写在 [DevInfraHttpSupport](src/test/java/com/onlinehospital/integration/DevInfraHttpSupport.java) 里：

- **`@EnabledIf` 不被继承**（JUnit 源码明写 *this annotation is not @Inherited*）。闸门写在基类上等于没写，每个子类都必须自己再写一遍。
- **每个用例前必须清 `oh:rl:bucket:*`**。限流桶在 Redis 里跨进程共享，而 MockMvc 的所有请求共用同一个 `remoteAddr` —— 不清的话这一层会随「之前跑过多少遍」随机变红，且红得完全没有规律。

仍然**没有** HTTP 断言的端点（诚实清单，不是遗漏的清单）：

| 端点 | 为什么没打 |
|---|---|
| `POST /api/prescriptions/ocr`（上传）与 `GET /api/prescriptions/ocr/{id}`（详情） | 上传要连真模型，详情与已覆盖的回读端点共用同一段可见性校验；回读那一条（`/{id}/image`）已经打过了 |
| `POST /api/dead-letters/{id}/replay` `/discard` | 要先造一条死信行，且 replay 会真的重投 Kafka |
| `POST /api/prescriptions/{id}/review` | 需要一条停在 `PENDING_REVIEW` 的处方，那要求语义维度降级 —— 与运行环境的模型配置耦合 |

这三个仍由 service 层测试兜着，但**它们的路由与 DTO 形状没有断言**：改个字段名，测试不会红，前端的运维页会空。

### 审方回放集与两个指标

[`PrescriptionReviewReplaySetTest`](src/test/java/com/onlinehospital/integration/PrescriptionReviewReplaySetTest.java) 是一组**带人工期望标注**的处方（17 例，写在 Java 里而不是 `src/test/resources` —— 那个目录在本次之前完全是空的，没有「从文件读夹具」的先例）。每例都写明「这张处方按临床判断应该是什么结论」，跑完把实际结论逐维比一遍：

| 指标 | 口径 | 结果（2026-09-25） |
|---|---|---|
| 审方一致率 | **确定性**（三维规则 + 图，语义维 `SKIPPED`） | **1.0000（n=17，命中 17）** |
| 转人工率 | 同上 | **0.0000（n=17）** |
| 审方一致率 | **LLM 口径**（语义维真的跑，见下） | **0.9412（n=17，命中 16）** |

它覆盖：干净单药 / 干净两药 / 剂量超限 / 恰好卡在上限（`WARN` → `APPROVED`+`MEDIUM`）/ MAJOR 直接边 / MODERATE 直接边 / CONTRAINDICATED 边 / **多跳只在明细里提示、判定仍是 PASS** / 适应症命中禁忌 / 两维同时阻断 / 无主诉 / 剂型单位不匹配 / `timesPerDay=0` / 三药取最坏边 / 一例**只有模型能判**的语义例（「计划怀孕，需长期抗凝」+ 华法林 —— 「妊娠」不是主诉里的字面词）。

三条必须一起读的口径说明：

- **`REJECTED` 这类期望值是配置无关的。** 本地维度一旦给出 BLOCK，`PhaseGate.UNLESS_ALREADY_DECIDED` 整段跳过语义维（`SEMANTIC=SKIPPED`）→ 汇总仍是 `REJECTED`。所以开着模型跑，这些用例的 status/risk 断言照样成立。干净处方则**只有在模型关着时才比 status/risk** —— 模型一开，WARN 会把风险抬到 MEDIUM，那不是回归。
- **转人工率 0% 是默认配置下的必然结果，不是「一条都没测到」。** 三个规则维从不产出 `ERROR`，`SEMANTIC` 关掉是 `SKIPPED` 而非 `ERROR`，而 `ReviewAggregator` 的判定分支里没有 SKIPPED 这一支 —— 于是没有一张处方会因为「没模型」而转人工。这是设计如此，写在这里是为了让这个 0 有解释。
- **有模型的那一版一致率要单独量**，它不进 CI（会真的花 token，且同一个提示词两次未必同一个答案）：见 [docs/实测数据记录.md](docs/实测数据记录.md) §9。实测 0.9412 里那唯一一条不一致是「计划怀孕 + 华法林」——**人工标注 WARN、模型给 BLOCK**。标注**故意不改**成模型刚说的那个（种子里 WARF 的妊娠登记本来就是 BLOCK，模型的判断按那份表看更严也更对，但那是另一个判断）；把期望值改成模型的答案，下一轮测的就成了「模型和它自己一致不一致」。

### 真服务 smoke（2026-09-24）

MockMvc 走的是同一套 DispatcherServlet + 过滤器链，但它**不经过 Tomcat**。所以除了上面那个测试层，还起了一次真服务（`mvn spring-boot:run` → `18080`），从真 socket 上打了一遍：

```
/actuator/health          → UP（db UP / redis 7.4.9 / llm disabled）
POST /api/auth/login      → 200，拿到真 token（73 字符，v1.<payload>.<hmac>，**不是 JWT**）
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
| `app.llm.timeout-ms`（8s） | 文本那条**现在有样本了，且不够用**：语义维单次耗时 5.7–24.4s（n=22），**18/22 超过 8s**。带图那条更差，见下面两行。 |
| 收敛式降级（`SemanticReviewer` 的兜底）的**实际命中率** | **未单独量。** 那次 LLM 口径跑下来，兜底一次都没把 `ERROR` 升级成 `BLOCK`（12 例全落在「本地没有多跳严重路径可查」那一支）—— 与类注释里那句「绝大多数时候仍然落到 ERROR」一致。**但它不是死代码**：种子图里确有可触发它的一张处方 —— 布洛芬 + 华法林（`ASP` 不在处方里，所以没有直接边，但有一条 `IBU → ASP → WARF` 的两跳路径，**闭合边是 MAJOR**），这条现在被 `PrescriptionReviewReplaySetTest.multiHopPathsAreRecordedButNeverDecide` 钉住了「路径存在且严重」。回放集里没有这张组合，所以那一轮没触发它。它的取值边界由 `SemanticReviewerTest` 的 6 条断言守着（含「绝不产出 PASS/WARN」，且 `Optional` 返回类型让 PASS/WARN 在结构上写不出来）。 |
| 带图调用的耗时 | **已量到，8s 这个共享超时对视觉识别不够用。** n=3，硅基流动 `Qwen/Qwen3-VL-32B-Instruct`：**5081 / 17862 / 48992 ms**，三次全部超过 8s。它的表现不是「慢」，是「识别恒定失败」。跑探针要显式放宽：`LLM_TIMEOUT_MS=60000`（探针读的就是这个环境变量，与 `application.yml` 的 `${LLM_TIMEOUT_MS:8000}` 同一份契约 —— 量出来的余量才对得上线上真的会用多少秒）。 |
| `/actuator/health` | 配了 `show-details: always` 且无认证。本地开发用，**上生产前必须收紧**。 |
| OCR 原图回看 | **已完成**（`GET /api/prescriptions/ocr/{id}/image`，见「处方图片识别」一节）。落下的只有：上传端点与详情端点仍**没有** HTTP 行为断言 —— 但那两条的路由与 DTO 形状没变过。 |
| 分诊的**覆盖广度** | **未实测。** 规则表命中 Top-1 = 1.0000（n=28）量的是「规则表里每个词归类得对不对」，不是覆盖率。真实患者不会按关键词表说话（「心里发慌」不含「心慌」、「往上返酸水」不含「反酸」，这两条都在表外样本里）。表外那部分靠模型兜底，要真 key 才能量，本次没量 —— 而默认配置下表外的正确答案就是「没匹配到」。 |
| 语义维的**耗时与预算** | **已量到，而且不够用。** 2026-09-25 用 `Qwen/Qwen3-32B`（硅基流动）跑审方回放集：默认配置（8s / 10s）下走到语义维的 12 例里**只有 3 例答得完**；把单次超时放到 25s 再量一轮，单次耗时落在 **5.7–24.4s**（n=22，中位数 ≈10.1s，其中 **18/22 ≥ 8s**，2 次连 25s 都没答完）。所以默认的 `LLM_TIMEOUT_MS=8000` + `REVIEW_SEMANTIC_TIMEOUT_MS=10000` 对**这个**模型是紧的（推理模型先出 `reasoning_content`，秒级起步）。要么按实测调大这两个数，要么换一个非推理模型 —— 后者是**模型的变更**，必须重跑回放集。分布明细见 [docs/实测数据记录.md](docs/实测数据记录.md) §9.4。 |
| 序号兜底路径 | `allocateSeqNo` 在 Redis 不可用时退回 `max+1`，并发下会撞 `uk_appt_schedule_seq`；这条路径**没有重试**，直接 500。此前注释写着「撞了就重试，重试到上限才失败」，与代码不符 —— 已按代码改正。只有 Redis 挂掉时才可达。 |
| xxl-job-admin | 控制台里有两个已停止的历史任务，是调试留下的，与当前代码无关。 |

---

## 仓库约定

- **`.env` 绝不入库**（`.gitignore` 已覆盖 `*.env`）；配置文件里不出现 `api_key` 键，key 只从环境变量读。
- **失败不降级成空结果**：OCR 的 `readable`、审方的 `ERROR` 转人工，都是这条约定的实例。一个「看起来成功但其实是失败」的返回值，比一个错误贵得多。
- **配置键必须有且只有一个读者**：没有读者的配置键是谎话，它让人以为改一下就能生效。
