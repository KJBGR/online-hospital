package com.onlinehospital.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 阿里云百炼（DashScope）OpenAI 兼容端点的调用封装。
 *
 * <b>这一层不解释语义，只负责「要么给出一段可用的回复，要么抛 {@link LlmUnavailableException}」。</b>
 * 重试、状态码归类、超时、响应体检都在这里做掉，所以上层（语义审方）不必再写一遍
 * try/catch 与重试计数 —— 那些重复的实现正是「降级被静默吃掉」的高发区。
 *
 * 三个刻意的选择：
 * <ul>
 *   <li><b>失败一律抛异常，绝不返回空串。</b> 理由写在 {@link LlmUnavailableException} 的类注释里。</li>
 *   <li><b>用 JDK 的 {@code HttpClient} + {@code JdkClientHttpRequestFactory} 显式设超时。</b>
 *       不设就是「永远等」，一次挂死的调用会把审方线程一直占着 ——
 *       表现是接口转圈而不是报错。（换掉 {@code SimpleClientHttpRequestFactory} 的原因
 *       是它读不到 401 的响应体，见构造器里的注释。）</li>
 *   <li><b>不写 {@code max_tokens}。</b> 没测过就给的数字只是猜；输出被截断这件事由
 *       {@link LlmReply#finishReason()} 如实报出来，看到 {@code length} 再加也不迟。</li>
 * </ul>
 *
 * 最近一次失败的 {@link #lastFailure()} 会被 {@code LlmHealthIndicator} 读走，
 * 所以这里保存的是**状态**，不是日志 —— 日志打完就散了，{@code /health} 要能随时问。
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 审方是安全判定，能确定的就别留给采样。0 不等于确定性，但 1 连「尽量一致」都不是。 */
    private static final double TEMPERATURE = 0.0;

    private static final long BACKOFF_BASE_MILLIS = 300L;
    private static final long BACKOFF_MAX_MILLIS = 2_000L;

    private static final int ERROR_BODY_EXCERPT = 300;

    /** 不配 {@code app.llm.max-concurrency} 时的在飞上限。理由见字段注释。 */
    private static final int DEFAULT_MAX_CONCURRENCY = 4;

    private final boolean enabled;
    private final String apiKey;
    private final String baseUrl;
    private final String endpoint;
    private final String model;
    private final int maxRetries;
    private final int timeoutMs;
    private final int maxConcurrency;

    /**
     * 在飞的模型调用数上限。三个调用方共用：语义审方（{@code chatJson}）、
     * 处方 OCR（{@code chatJsonWithImage}）、分诊（{@code chatJson}）。
     *
     * <b>它限的不是「有几个维度在跑」。</b>那个数是 {@code app.review.max-concurrency}（8），
     * 限的是维度的线程池 —— 而一个维度只发一次模型调用，更关键的是**另外两个调用方
     * 根本不在那个池里**：处方 OCR 与分诊都跑在各自的请求线程上，
     * 池的容量对它们一个字符的约束都没有。所以有了这个信号量，三个调用方才都真的被限住。
     *
     * <b>公平模式是有意的。</b>非公平时排队中的线程可能被新来的请求反复插队，
     * 而新来的多半是 OCR 或分诊 —— 于是并发压力大时先被饿死的是审方。审方是安全判定，
     * 它不该输给「患者重新拍一张」或者「患者想挂哪个科」。
     */
    private final Semaphore inFlight;

    private final RestClient restClient;

    /** 最近一次失败。成功会把它清掉 —— 否则一次抖动会让 {@code /health} 永远停在 DOWN。 */
    private final AtomicReference<LlmUnavailableException> lastFailure = new AtomicReference<>();
    private volatile Instant lastSuccessAt;

    /**
     * 六参构造器，**给测试用的**（{@code LlmClientTest} 有十来处直接 new 它）。
     * Spring 走的是下面那个七参的，见它的 {@code @Autowired}。
     */
    public LlmClient(boolean enabled, String apiKey, String baseUrl, String model,
                     int timeoutMs, int maxRetries) {
        this(enabled, apiKey, baseUrl, model, timeoutMs, maxRetries, DEFAULT_MAX_CONCURRENCY);
    }

    /**
     * Spring 用这个。
     *
     * <p>{@code @Autowired} 是必须的：有两个构造器时，Spring 不会替你猜哪一个是装配用的，
     * 歧义的结果是启动直接失败。标注一个，就是在明确回答这个问题。
     */
    @Autowired
    public LlmClient(@Value("${app.llm.enabled:false}") boolean enabled,
                     @Value("${app.llm.api-key:}") String apiKey,
                     @Value("${app.llm.base-url:}") String baseUrl,
                     @Value("${app.llm.model:qwen-plus}") String model,
                     @Value("${app.llm.timeout-ms:20000}") int timeoutMs,
                     @Value("${app.llm.max-retries:2}") int maxRetries,
                     @Value("${app.llm.max-concurrency:" + DEFAULT_MAX_CONCURRENCY + "}") int maxConcurrency) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("app.llm.base-url 不能为空");
        }
        if (timeoutMs < 1) {
            throw new IllegalArgumentException("app.llm.timeout-ms 必须 >= 1，实际为 " + timeoutMs
                    + " —— 0 或不设超时的后果是一次挂死的调用永久占住审方线程");
        }
        if (maxRetries < 0) {
            throw new IllegalArgumentException("app.llm.max-retries 不能为负，实际为 " + maxRetries);
        }
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("app.llm.max-concurrency 必须 >= 1，实际为 " + maxConcurrency
                    + " —— 0 会让每一次模型调用都在等待时超时，表现是「模型服务全挂」而实际是配置写错了");
        }
        this.enabled = enabled;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = trimTrailingSlash(baseUrl.trim());
        this.model = model;
        this.maxRetries = maxRetries;
        this.timeoutMs = timeoutMs;
        this.maxConcurrency = maxConcurrency;
        this.inFlight = new Semaphore(maxConcurrency, true);
        // 启动时就校验地址，别等到第一次调用才发现写错了 —— 那时错误发生在审方线程里，
        // 表现是「某个维度偶尔 ERROR」，没人会想到是配置里的一个错字。
        this.endpoint = URI.create(this.baseUrl + "/chat/completions").toString();

        // 用 JDK 的 HttpClient，不用 SimpleClientHttpRequestFactory（HttpURLConnection 那一套）。
        // 实测：同一个桩服务返回 400/500 时体读得到，返回 401 时 readTimeout 那套实现把它读成空串，
        // 于是错误消息里只剩「模型服务返回 401: 」，而错误体恰恰是排障时唯一的信息来源。
        //
        // 连接超时复用同一个值：拆成两个键在没有第二个消费者之前只是多一个旋钮；
        // 代价是黑洞地址要等满整个超时才报错（连接被拒是立刻返回的，不受影响）。
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        this.restClient = RestClient.builder().requestFactory(factory).build();

        warnAboutContradictoryConfig();
    }

    /**
     * 两种「看着配了、其实永远不会生效」的组合，在启动日志里说清楚。
     *
     * 它们都不会让应用起不来，正因为如此才必须主动说 —— 沉默的话，下一次看到的是
     * 「语义审方怎么从来没跑过」，而那时已经离配置改动很远了。
     */
    private void warnAboutContradictoryConfig() {
        if (enabled && apiKey.isEmpty()) {
            log.error("app.llm.enabled=true 但 app.llm.api-key 为空：模型调用一定失败。"
                    + "设置环境变量 DASHSCOPE_API_KEY，或把 app.llm.enabled 改回 false");
        } else if (!enabled && !apiKey.isEmpty()) {
            log.warn("配置了 app.llm.api-key 但 app.llm.enabled=false：key 不会生效，模型调用全部走降级。"
                    + "要么把 LLM_ENABLED 设为 true，要么清掉这个 key");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** key 是否配了。不含「有没有用」这层意思 —— 那是 {@link #enabled()}。 */
    public boolean configured() {
        return !apiKey.isEmpty();
    }

    public String model() {
        return model;
    }

    public LlmUnavailableException lastFailure() {
        return lastFailure.get();
    }

    public Instant lastSuccessAt() {
        return lastSuccessAt;
    }

    /**
     * 一次对话。失败抛 {@link LlmUnavailableException}，成功返回非空文本。
     *
     * 重试在内部完成：值不值得重投由 {@link LlmUnavailableException#retryable()} 判断
     * （429/5xx/超时/连不上再试；401/400 与「没配 key」不试）。不重投确定性失败，
     * 是为了不让日志里出现三条一模一样的行 —— 那看起来像偶发，会把人引向错误方向。
     */
    public LlmReply chat(String system, String user) {
        return retrying(() -> send(system, textMessage(user), model));
    }

    /**
     * 带图的一次对话，用于处方 OCR。
     *
     * <b>图片走 base64 data URI，不先上传再传 URL。</b> 先上传意味着多一个中间态要管：
     * 上传成功而调用失败会留下垃圾对象，还得有清理任务；而这里的图本来就在内存里
     * （上传体积有上限，见 {@code app.ocr.max-image-bytes}），多一跳没有任何收益。
     * 代价是请求体比原图大 1/3 —— 对几 MB 的处方照片可以接受。
     *
     * <b>{@code mediaType} 必须由调用方按字节嗅探得出，不能采信上传声明的 Content-Type。</b>
     * 这一点在这个方法里看不出来，但它是这个入参的契约。
     *
     * <b>{@code model} 是显式入参，不共用 {@code app.llm.model}。</b> OCR 只能用视觉模型，
     * 审方只需要文本模型，两者的价钱与能力需求不一样；共用一个键会逼着其中一方将就，
     * 而将就的那一方（用文本模型读图）**不会报错**，它会编出一张处方来。
     *
     * 重试、超时、错误归类与 {@link #chat} 完全共用一条路径 ——
     * 复制一份重试循环出去，两边迟早只在一处修 bug。
     */
    public LlmReply chatWithImage(String system, String user, byte[] image, String mediaType, String model) {
        return retrying(() -> send(system, imageMessage(user, image, mediaType), model));
    }

    /**
     * 并发闸门 + 重试循环。{@link #chat} 与 {@link #chatWithImage} 都汇到这里，
     * 所以**两个调用方共用同一个上限** —— 这正是要的效果：OCR 与审方抢的是同一份
     * 上游配额，分两个信号量只会让总量重新变成两倍。
     *
     * <p><b>配额在整个重试序列期间一直握着</b>，不在两次尝试之间放掉。
     * 否则「重试」会变成「同时多开几个请求」，而上限约束的是在飞请求数 ——
     * 一个正在指数的调用松开配额再抢回来，等于自己给自己开了后门。
     * 代价是一次重试中的调用占着名额更久，这是刻意的保守方向。
     *
     * <p><b>拿不到配额时不重试</b>：等不到就是等不到，「再等一轮」等价于把超时调大，
     * 而把超时调大正是这个参数要防的事。让调用方立刻看到 TIMEOUT 并自己决定
     * （审方那条路是转人工，一条都不放行），比在这里堆一个无上限的队列安全。
     */
    private LlmReply retrying(Supplier<LlmReply> sender) {
        requireUsable();
        acquireSlot();
        try {
            return attemptUntilGivingUp(sender);
        } finally {
            inFlight.release();
        }
    }

    /**
     * 拿一个在飞配额，拿不到就抛 {@code TIMEOUT}。
     *
     * <p>等待时间就用模型超时那个值：这个类里只有一个「我们愿意为一次调用等多久」的概念，
     * 再引入第二个旋钮只会让人在排障时多猜一个变量。等不到配额的 {@code TIMEOUT}
     * 与读响应的 {@code TIMEOUT} 在消息里分得清清楚楚（一个是「没发出去」，一个是「发出去了没读回来」），
     * 因为排障时要做的事完全不同。
     */
    private void acquireSlot() {
        try {
            if (!inFlight.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new LlmUnavailableException(LlmUnavailableException.Reason.TIMEOUT,
                        "在飞的模型调用已达上限（app.llm.max-concurrency=" + maxConcurrency
                                + "），等待 " + timeoutMs + "ms 仍未拿到配额；这次调用**没有被发出**");
            }
        } catch (InterruptedException ex) {
            // 中断多半来自外层预算取消或应用关闭。复位标志位让调用方的池能正常收敛，
            // 然后如实报成 TIMEOUT —— 它确实没拿到执行机会。
            Thread.currentThread().interrupt();
            throw new LlmUnavailableException(LlmUnavailableException.Reason.TIMEOUT,
                    "等待模型调用配额时被中断（外层预算取消或应用正在关闭）；这次调用**没有被发出**", ex);
        }
    }

    private LlmReply attemptUntilGivingUp(Supplier<LlmReply> sender) {
        for (int attempt = 0; ; attempt++) {
            try {
                LlmReply reply = sender.get();
                lastFailure.set(null);
                lastSuccessAt = Instant.now();
                if (log.isDebugEnabled()) {
                    log.debug("模型调用成功 model={} latencyMs={} tokens={} finish={}",
                            reply.model(), reply.latencyMs(), reply.totalTokens(), reply.finishReason());
                }
                return reply;
            } catch (LlmUnavailableException ex) {
                if (attempt >= maxRetries || !ex.retryable()) {
                    lastFailure.set(ex);
                    log.warn("模型调用失败（已尝试 {} 次，不再重试）reason={} status={} {}",
                            attempt + 1, ex.reason(), ex.httpStatus(), ex.getMessage());
                    throw ex;
                }
                log.warn("模型调用失败（第 {} 次），稍后重试：reason={} status={} {}",
                        attempt + 1, ex.reason(), ex.httpStatus(), ex.getMessage());
                if (!pause(attempt)) {
                    // 线程被中断：把**原始失败**抛出去，不要用「被中断」顶替它 ——
                    // 真正的成因（超时/500）比「谁打断了我」有用得多。
                    lastFailure.set(ex);
                    log.warn("等待重试时线程被中断，放弃重试");
                    throw ex;
                }
            }
        }
    }

    /**
     * 要一段 JSON 的对话。
     *
     * <b>解析失败时若输出是被截断的，换一条更准确的错误消息。</b>
     * 「模型回复不是合法 JSON」在 {@code finish_reason=length} 下是误导性的 ——
     * 模型格式没错，是我们（或默认值）给它留的输出空间不够，去改提示词只会白费力气。
     */
    public JsonNode chatJson(String system, String user) {
        return parseJson(chat(system, user));
    }

    /** {@link #chatWithImage} 的 JSON 版本，供处方 OCR 使用。 */
    public JsonNode chatJsonWithImage(String system, String user, byte[] image, String mediaType, String model) {
        return parseJson(chatWithImage(system, user, image, mediaType, model));
    }

    private JsonNode parseJson(LlmReply reply) {
        try {
            return LlmJson.object(reply.text());
        } catch (LlmUnavailableException ex) {
            if (reply.truncated()) {
                throw new LlmUnavailableException(LlmUnavailableException.Reason.UNPARSEABLE,
                        "模型输出被 token 上限截断（finish_reason=length），内容不完整；"
                                + "这不是格式问题，要改的是输出上限或提示词长度。原文片段: " + reply.text(),
                        ex);
            }
            throw ex;
        }
    }

    private void requireUsable() {
        if (!enabled) {
            throw new LlmUnavailableException(LlmUnavailableException.Reason.DISABLED,
                    "app.llm.enabled=false，模型调用被关闭（这是配置状态，不是故障）");
        }
        if (apiKey.isEmpty()) {
            throw new LlmUnavailableException(LlmUnavailableException.Reason.NO_API_KEY,
                    "app.llm.api-key 为空，无法调用模型；key 只能通过环境变量 DASHSCOPE_API_KEY 提供");
        }
    }

    private LlmReply send(String system, Map<String, Object> userMessage, String model) {
        long start = System.nanoTime();
        String raw;
        try {
            raw = restClient.post()
                    .uri(URI.create(endpoint))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody(system, userMessage, model))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException ex) {
            // 有响应、状态码非 2xx。注意这里**没有**把 apiKey 带进消息：异常会进日志和
            // dead_letter 表，而 key 一旦写进那些地方就等于泄露了。
            throw new LlmUnavailableException(LlmUnavailableException.Reason.HTTP_ERROR,
                    ex.getStatusCode().value(),
                    "模型服务返回 " + ex.getStatusCode().value() + ": " + redact(ex.getResponseBodyAsString()),
                    ex);
        } catch (ResourceAccessException ex) {
            throw transport(ex);
        } catch (RuntimeException ex) {
            // 兜底：其他 RestClient 侧的异常（如请求体序列化失败）不该以 500 的形态冒到控制器，
            // 归类成「连不上」比归类成「业务异常」更接近事实。
            throw new LlmUnavailableException(LlmUnavailableException.Reason.UNREACHABLE,
                    "调用模型服务时发生未预期的错误: " + ex.getMessage(), ex);
        }
        return parse(raw, elapsedMillis(start));
    }

    /**
     * 「连不上」与「读超时」分开。前者要看地址和网络，后者要么模型太慢、要么我们给的时间太短，
     * 要人做的事不一样，所以在异常里就是两个 reason。
     *
     * 两种超时类型都要认：{@code HttpTimeoutException} 是 JDK HttpClient 的，
     * {@code SocketTimeoutException} 是更底层传上来的。只认后者的话，读超时会被报成
     * 「连不上」—— 而「地址写错了」和「模型太慢」是两条完全不同的排查路径。
     */
    private LlmUnavailableException transport(ResourceAccessException ex) {
        Throwable cause = ex.getMostSpecificCause();
        boolean timeout = cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException;
        String what = timeout ? "读取模型响应超时" : "连不上模型服务";
        return new LlmUnavailableException(
                timeout ? LlmUnavailableException.Reason.TIMEOUT : LlmUnavailableException.Reason.UNREACHABLE,
                what + "（" + endpoint + "）: " + cause.getMessage(), ex);
    }

    /**
     * 响应体检。凡是「读不出可用文本」的情况都在这里变成异常，包括 HTTP 200 但内容为空 ——
     * 那是模型侧出的问题，如果放行成空串，上层会把它当成「模型没发现风险」。
     */
    private LlmReply parse(String raw, long latencyMs) {
        if (raw == null || raw.isBlank()) {
            throw new LlmUnavailableException(LlmUnavailableException.Reason.MALFORMED_RESPONSE,
                    "模型返回了空响应体（HTTP 200 但内容为空）");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(raw);
        } catch (JsonProcessingException ex) {
            throw new LlmUnavailableException(LlmUnavailableException.Reason.MALFORMED_RESPONSE,
                    "模型响应不是合法 JSON: " + ex.getOriginalMessage() + "，原文片段: " + excerpt(raw), ex);
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new LlmUnavailableException(LlmUnavailableException.Reason.MALFORMED_RESPONSE,
                    "模型响应里没有 choices 数组，原文片段: " + excerpt(raw));
        }
        JsonNode choice = choices.get(0);
        String text = textOf(choice.path("message").path("content"));
        if (text == null || text.isBlank()) {
            throw new LlmUnavailableException(LlmUnavailableException.Reason.MALFORMED_RESPONSE,
                    "模型返回的内容为空，原文片段: " + excerpt(raw));
        }
        Integer tokens = root.path("usage").path("total_tokens").isNumber()
                ? root.path("usage").path("total_tokens").asInt()
                : null;
        return new LlmReply(text, root.path("model").asText(model),
                choice.path("finish_reason").asText(null), latencyMs, tokens);
    }

    /**
     * 取出 content 的文本。
     *
     * 兼容端点有两种形态：文本模型给字符串，视觉模型给「分片数组」。
     * 只认字符串的话，接 Qwen-VL 做处方 OCR 时会在这一层报「内容为空」——
     * 而那时真正的成因是「我们没读它给的另一种格式」。
     */
    private String textOf(JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        if (content.isArray()) {
            StringBuilder joined = new StringBuilder();
            for (JsonNode part : content) {
                if (part.path("text").isTextual()) {
                    joined.append(part.path("text").asText());
                }
            }
            return joined.isEmpty() ? null : joined.toString();
        }
        return null;
    }

    private Map<String, Object> requestBody(String system, Map<String, Object> userMessage, String model) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", TEMPERATURE);
        body.put("messages", List.of(
                Map.of("role", "system", "content", system),
                userMessage));
        return body;
    }

    private static Map<String, Object> textMessage(String text) {
        return Map.of("role", "user", "content", text);
    }

    /**
     * 图文分片的消息体（OpenAI 兼容端点的视觉形状）。
     *
     * <b>图片分片在前、文字指令在后</b>，与百炼文档里 Qwen-VL 的示例一致。
     * 这个顺序没有做过对照实测，所以别顺手改 —— 改了以后，「识别结果变了」这件事
     * 就分不清是模型的问题还是这次调序的问题。
     *
     * 文字分片不能省：这个协议下 content 是数组时它至少要有一片文字，
     * 而且那句指令本身也是提示词的一部分。
     */
    private static Map<String, Object> imageMessage(String instruction, byte[] image, String mediaType) {
        return Map.of("role", "user", "content", List.of(
                Map.of("type", "image_url", "image_url", Map.of("url", dataUri(mediaType, image))),
                Map.of("type", "text", "text", instruction)));
    }

    private static String dataUri(String mediaType, byte[] image) {
        if (image == null || image.length == 0) {
            // 走到这里说明调用方没做前置校验。抛 IllegalArgumentException 而不是
            // LlmUnavailableException：这是我们的 bug，不是模型不可用 ——
            // 归成后者会被记进 lastFailure，让 /health 报一个不存在的模型故障。
            throw new IllegalArgumentException("图片字节为空，不该走到模型调用这一步");
        }
        return "data:" + mediaType + ";base64," + Base64.getEncoder().encodeToString(image);
    }

    /** 返回 false 表示线程被中断、应当放弃重试。中断标志位会被复位，让调用方的池能正常收敛。 */
    private boolean pause(int attempt) {
        long millis = Math.min(BACKOFF_BASE_MILLIS << Math.min(attempt, 8), BACKOFF_MAX_MILLIS);
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /**
     * 摘录错误响应体，**并抹掉里面出现的 key**。
     *
     * 上游网关（以及一些反向代理）在报错时会把收到的请求回显在响应体里，其中就含
     * {@code Authorization} 头。这段文字会被写进日志，也会被写进 {@code dead_letter} 表 ——
     * key 一旦落到那两处，就等于泄露了，而且是长期留存的泄露。
     */
    private String redact(String raw) {
        String text = excerpt(raw);
        return apiKey.isEmpty() ? text : text.replace(apiKey, "***");
    }

    private static String excerpt(String raw) {
        if (raw == null) {
            return "（无响应体）";
        }
        String text = raw.strip().replaceAll("\\s+", " ");
        return text.length() > ERROR_BODY_EXCERPT ? text.substring(0, ERROR_BODY_EXCERPT) + "..." : text;
    }

    private static String trimTrailingSlash(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }
}
