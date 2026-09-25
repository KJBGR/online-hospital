package com.onlinehospital.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型客户端。
 *
 * <b>用 JDK 自带的 {@code com.sun.net.httpserver} 起真服务，不用 {@code MockRestServiceServer}。</b>
 * 后者会替换掉底层的 request factory，于是**超时这类真正要紧的行为根本测不到** ——
 * 而「读超时」正是这个类里唯一能救命的设置（不设就是无限等）。真起一个本地端口，
 * 才能把「不重试 4xx」「重试 5xx」「超时归成 TIMEOUT 而不是 UNREACHABLE」都验成行为，
 * 而不是验成「我们以为我们会这么调」。
 *
 * 端口用 0 让系统分配：固定端口在 CI 上会和别的进程撞。
 */
class LlmClientTest {

    private static final String KEY = "sk-local-test-key-not-real";
    private static final String MODEL = "qwen-plus";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @FunctionalInterface
    private interface Responder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;

    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> authHeader = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private volatile Responder responder = ok(content("ok"));

    /**
     * 桩侧**同时**在处理中的请求数，以及它的历史峰值。
     *
     * <p>并发上限这类断言不能靠「客户端说自己限住了」—— 那是自己证自己。
     * 计数放在服务的这一侧，量的是「上游真的同时看到了几个请求」，才是那个上限
     * 真正承诺的东西（它承诺的是别把上游打爆，不是别把线程池占满）。
     */
    private final AtomicInteger serverInFlight = new AtomicInteger();
    private final AtomicInteger serverMaxInFlight = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "llm-stub");
            thread.setDaemon(true);
            return thread;
        });
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            serverMaxInFlight.accumulateAndGet(serverInFlight.incrementAndGet(), Math::max);
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                responder.respond(exchange);
            } catch (IOException | RuntimeException ex) {
                // 超时用例里客户端会先断开，桩写回失败是预期的，不是被测代码的问题
            } finally {
                serverInFlight.decrementAndGet();
                exchange.close();
            }
        });
        server.setExecutor(serverExecutor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    @Test
    @DisplayName("关着的时候一次网络请求都不发 —— 不是「发了再忽略」")
    void disabledNeverTouchesTheNetwork() {
        LlmUnavailableException ex = catchOf(() -> client(false, KEY, 3_000, 2).chat("s", "u"));

        assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.DISABLED);
        assertThat(ex.getMessage()).contains("enabled=false");
        assertThat(requests).as("关着还发请求就说明判定位置错了").hasValue(0);
    }

    @Test
    @DisplayName("开着但没 key：在发请求之前就失败，且归类成配置错误（重试没有意义）")
    void missingKeyFailsBeforeSending() {
        LlmClient client = client(true, "   ", 3_000, 2);

        LlmUnavailableException ex = catchOf(() -> client.chat("s", "u"));

        assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.NO_API_KEY);
        assertThat(ex.retryable()).isFalse();
        assertThat(requests).hasValue(0);
    }

    @Test
    @DisplayName("正常路径：读出文本、模型名、token 数、结束原因，且请求体是 OpenAI 兼容形状")
    void readsTheReplyAndSendsTheExpectedRequest() throws Exception {
        responder = ok("""
                {"model":"qwen-plus-2024-09-19","choices":[{"message":{"role":"assistant",
                "content":"{\\"verdict\\":\\"BLOCK\\"}"},"finish_reason":"stop"}],
                "usage":{"total_tokens":42}}
                """);

        LlmReply reply = client(true, KEY, 3_000, 2).chat("你是审方助手", "这张处方有问题吗");

        assertThat(reply.text()).isEqualTo("{\"verdict\":\"BLOCK\"}");
        assertThat(reply.model()).as("用服务端回显的模型名，不是我们请求里的那个").isEqualTo("qwen-plus-2024-09-19");
        assertThat(reply.finishReason()).isEqualTo("stop");
        assertThat(reply.totalTokens()).isEqualTo(42);
        assertThat(reply.latencyMs()).isNotNegative();
        assertThat(reply.truncated()).isFalse();

        assertThat(authHeader.get()).isEqualTo("Bearer " + KEY);
        JsonNode sent = MAPPER.readTree(requestBody.get());
        assertThat(sent.path("model").asText()).isEqualTo(MODEL);
        assertThat(sent.path("temperature").asDouble()).as("审方不该交给采样").isZero();
        assertThat(sent.path("messages").size()).isEqualTo(2);
        assertThat(sent.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(sent.path("messages").get(1).path("content").asText()).isEqualTo("这张处方有问题吗");
    }

    @Test
    @DisplayName("响应里没带模型名时回落到配置值 —— 否则日志里会出现 model=null")
    void modelFallsBackToTheConfiguredOne() {
        responder = ok("{\"choices\":[{\"message\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");

        assertThat(client(true, KEY, 3_000, 0).chat("s", "u").model()).isEqualTo(MODEL);
    }

    @Test
    @DisplayName("5xx 重试到上限才抛，且带上真实状态码（否则分不清该等还是该改配置）")
    void serverErrorsAreRetriedThenReported() {
        responder = status(500, "{\"error\":{\"message\":\"internal\"}}");

        LlmUnavailableException ex = catchOf(() -> client(true, KEY, 3_000, 2).chat("s", "u"));

        assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.HTTP_ERROR);
        assertThat(ex.httpStatus()).isEqualTo(500);
        assertThat(ex.retryable()).isTrue();
        assertThat(requests).as("首次 + 2 次重试").hasValue(3);
    }

    @Test
    @DisplayName("429 也重试 —— 被限流等一会儿大概率能过")
    void rateLimitIsRetried() {
        responder = status(429, "{\"error\":{\"message\":\"throttled\"}}");

        assertThatThrownBy(() -> client(true, KEY, 3_000, 2).chat("s", "u"))
                .isInstanceOf(LlmUnavailableException.class);
        assertThat(requests).hasValue(3);
    }

    @Test
    @DisplayName("401 不重试：key 失效是确定性失败，重试只会让日志里出现三条一模一样的行")
    void authFailureIsNotRetried() {
        responder = status(401, "{\"error\":{\"message\":\"invalid api key\"}}");

        LlmUnavailableException ex = catchOf(() -> client(true, KEY, 3_000, 2).chat("s", "u"));

        assertThat(ex.httpStatus()).isEqualTo(401);
        assertThat(ex.retryable()).isFalse();
        assertThat(requests).hasValue(1);
    }

    @Test
    @DisplayName("400 不重试：请求本身有问题（多半是模型名写错），再投一次还是 400")
    void badRequestIsNotRetried() {
        responder = status(400, "{\"error\":{\"message\":\"model not found\"}}");

        catchOf(() -> client(true, KEY, 3_000, 2).chat("s", "u"));

        assertThat(requests).hasValue(1);
    }

    @Test
    @DisplayName("上游把收到的请求回显在错误体里时，key 必须被抹掉 —— 这句话会进日志和死信表")
    void theKeyNeverLeaksIntoTheErrorMessage() {
        // 有些网关报错时会把请求原样回显，其中就含 Authorization 头
        responder = exchange -> {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            send(exchange, 401, "{\"received\":\"" + header + "\"}");
        };

        LlmUnavailableException ex = catchOf(() -> client(true, KEY, 3_000, 0).chat("s", "u"));

        assertThat(ex.getMessage()).doesNotContain(KEY).contains("***");
    }

    @Test
    @DisplayName("响应体不是 JSON（网关的 HTML 错误页）→ 归类成响应坏掉并重试，不是「没有风险」")
    void nonJsonBodyIsRetriedAndReported() {
        responder = ok("<html><body>502 Bad Gateway</body></html>");

        LlmUnavailableException ex = catchOf(() -> client(true, KEY, 3_000, 2).chat("s", "u"));

        assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.MALFORMED_RESPONSE);
        assertThat(ex.retryable()).isTrue();
        assertThat(requests).hasValue(3);
    }

    @Test
    @DisplayName("200 但 choices 为空 → 抛异常（放行成空串会被读成「模型看过了、没问题」）")
    void emptyChoicesThrows() {
        responder = ok("{\"choices\":[]}");

        assertThat(catchOf(() -> client(true, KEY, 3_000, 0).chat("s", "u")).reason())
                .isEqualTo(LlmUnavailableException.Reason.MALFORMED_RESPONSE);
    }

    @Test
    @DisplayName("200 但内容是空串 → 同样抛异常，不返回空串")
    void emptyContentThrows() {
        responder = ok("{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]}");

        assertThat(catchOf(() -> client(true, KEY, 3_000, 0).chat("s", "u")).reason())
                .isEqualTo(LlmUnavailableException.Reason.MALFORMED_RESPONSE);
    }

    @Test
    @DisplayName("content 是分片数组（视觉模型的形状）→ 拼接，别在这一层报「内容为空」")
    void arrayContentIsJoined() {
        responder = ok("{\"choices\":[{\"message\":{\"content\":[{\"text\":\"阿莫\"},{\"text\":\"西林\"}]}}]}");

        assertThat(client(true, KEY, 3_000, 0).chat("s", "u").text()).isEqualTo("阿莫西林");
    }

    @Test
    @DisplayName("读超时 → TIMEOUT；连不上 → UNREACHABLE。两者要人做的事不一样")
    void timeoutAndUnreachableAreDistinct() {
        responder = exchange -> {
            sleepQuietly(1_500);
            send(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"too late\"}}]}");
        };
        LlmUnavailableException timeout = catchOf(() -> client(true, KEY, 300, 0).chat("s", "u"));

        // 一个刚被占过、现在没人在听的端口：连接会被立刻拒绝
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        LlmClient unreachableClient = new LlmClient(true, KEY, "http://127.0.0.1:" + deadPort, MODEL, 1_000, 0);
        LlmUnavailableException unreachable = catchOf(() -> unreachableClient.chat("s", "u"));

        assertThat(timeout.reason())
                .as("超时的成因是「读不到」，不是「连不上」—— 修法一个是调超时，一个是查地址")
                .isEqualTo(LlmUnavailableException.Reason.TIMEOUT);
        assertThat(unreachable.reason()).isEqualTo(LlmUnavailableException.Reason.UNREACHABLE);
    }

    @Test
    @DisplayName("chatJson：围栏 + 散文都能读出来")
    void chatJsonHandlesFencedReply() {
        responder = ok(content("好的，结果如下：\n```json\n{\"verdict\":\"WARN\"}\n```"));

        assertThat(client(true, KEY, 3_000, 0).chatJson("s", "u").path("verdict").asText()).isEqualTo("WARN");
    }

    @Test
    @DisplayName("chatJson：输出被截断时说清是截断，别让人去改提示词格式")
    void chatJsonExplainsTruncation() {
        responder = ok("{\"choices\":[{\"message\":{\"content\":\"{\\\"verdict\\\":\\\"BL\"},"
                + "\"finish_reason\":\"length\"}]}");

        assertThatThrownBy(() -> client(true, KEY, 3_000, 0).chatJson("s", "u"))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("截断")
                .hasMessageContaining("finish_reason=length");
    }

    @Test
    @DisplayName("chatJson：模型答得完整但格式不对 → UNPARSEABLE，且不重试（重试同样的提示词只会再来一遍）")
    void chatJsonReportsAGenuinelyBadAnswer() {
        responder = ok(content("我觉得这张处方没什么问题。"));

        LlmUnavailableException ex = catchOf(() -> client(true, KEY, 3_000, 2).chatJson("s", "u"));

        assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.UNPARSEABLE);
        assertThat(requests).as("解析失败发生在拿到响应之后，不该再投一次").hasValue(1);
    }

    @Test
    @DisplayName("成功会清掉上次的失败记录 —— 否则一次抖动会让 /health 永远停在 DOWN")
    void aSuccessClearsTheRecordedFailure() {
        responder = status(500, "boom");
        LlmClient client = client(true, KEY, 3_000, 0);
        catchOf(() -> client.chat("s", "u"));
        assertThat(client.lastFailure()).isNotNull();

        responder = ok(content("ok"));
        client.chat("s", "u");

        assertThat(client.lastFailure()).isNull();
        assertThat(client.lastSuccessAt()).isNotNull();
    }

    @Test
    @DisplayName("base-url 为空或超时 <= 0 在构造期就炸 —— 别等到审方线程里才表现为「某个维度偶尔 ERROR」")
    void invalidConfigFailsAtConstruction() {
        assertThatThrownBy(() -> new LlmClient(true, KEY, "  ", MODEL, 1_000, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("base-url");
        assertThatThrownBy(() -> new LlmClient(true, KEY, baseUrl, MODEL, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout-ms");
        assertThatThrownBy(() -> new LlmClient(true, KEY, baseUrl, MODEL, 1_000, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-retries");
        assertThatThrownBy(() -> new LlmClient(true, KEY, "not a url", MODEL, 1_000, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("base-url 末尾多个斜杠不会拼出 //chat/completions")
    void trailingSlashInBaseUrlIsNormalized() {
        LlmClient client = new LlmClient(true, KEY, baseUrl + "///", MODEL, 3_000, 0);
        responder = ok(content("ok"));

        assertThat(client.chat("s", "u").text()).isEqualTo("ok");
    }

    @Test
    @DisplayName("带图请求：分片形状对、图走 data URI、模型用传进来的那个（不共用审方的文本模型）")
    void anImageRequestCarriesTheImageAsADataUriAndTheGivenModel() throws Exception {
        responder = ok("{\"choices\":[{\"message\":{\"content\":\"{\\\"readable\\\":true}\"}}]}");
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};

        JsonNode reply = client(true, KEY, 3_000, 0)
                .chatJsonWithImage("你是处方识别助手", "请识别这张处方图片", png, "image/png", "qwen-vl-plus");

        assertThat(reply.path("readable").asBoolean()).isTrue();
        JsonNode sent = MAPPER.readTree(requestBody.get());
        assertThat(sent.path("model").asText())
                .as("OCR 用视觉模型，文本模型读不了图 —— 共用一个键会逼着其中一方将就")
                .isEqualTo("qwen-vl-plus");
        JsonNode parts = sent.path("messages").get(1).path("content");
        assertThat(parts.isArray()).as("视觉请求的 content 是分片数组，不是字符串").isTrue();
        assertThat(parts.get(0).path("type").asText()).isEqualTo("image_url");
        String url = parts.get(0).path("image_url").path("url").asText();
        assertThat(url).startsWith("data:image/png;base64,");
        assertThat(Base64.getDecoder().decode(url.substring("data:image/png;base64,".length())))
                .as("base64 要能原样解回那串字节，否则模型收到的是另一张图")
                .isEqualTo(png);
        assertThat(parts.get(1).path("type").asText()).isEqualTo("text");
        assertThat(parts.get(1).path("text").asText()).isEqualTo("请识别这张处方图片");
        assertThat(sent.path("messages").get(0).path("content").asText()).isEqualTo("你是处方识别助手");
    }

    @Test
    @DisplayName("带图请求与文本请求共用同一条重试与归类路径 —— 不是复制了一份出来")
    void imageRequestsShareTheTextRequestRetryPath() {
        responder = status(503, "{\"error\":{\"message\":\"busy\"}}");
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

        LlmUnavailableException ex = catchOf(() -> client(true, KEY, 3_000, 2)
                .chatWithImage("s", "u", png, "image/png", "qwen-vl-plus"));

        assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.HTTP_ERROR);
        assertThat(ex.httpStatus()).isEqualTo(503);
        assertThat(requests).as("首次 + 2 次重试").hasValue(3);
    }

    @Test
    @DisplayName("空图片是我们的入参 bug，不是模型故障 —— 不许进 lastFailure 让 /health 报一个不存在的故障")
    void anEmptyImageDoesNotBecomeAModelFailure() {
        LlmClient client = client(true, KEY, 3_000, 0);

        assertThatThrownBy(() -> client.chatWithImage("s", "u", new byte[0], "image/png", "qwen-vl-plus"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("图片字节为空");

        assertThat(requests).hasValue(0);
        assertThat(client.lastFailure()).isNull();
    }

    // ---- 在飞并发上限 ----

    @Test
    @DisplayName("上限真的限住了上游看到的并发：上限 3 时能到 2 以上，上限 1 时桩侧同时只会有 1 个")
    void theInFlightCapActuallyBoundsWhatTheUpstreamSees() throws Exception {
        int withCapThree = maxUpstreamConcurrencyUnderAThreeWayBurst(3);
        int withCapOne = maxUpstreamConcurrencyUnderAThreeWayBurst(1);

        // 对照组：没有它，下面那条「恰好是 1」可能只是因为桩自己就是串行处理的，
        // 那样这个测试什么都没测到，却在删掉信号量之后依然全绿。
        assertThat(withCapThree)
                .as("三个调用同时出发、上限是 3，上游应当真的同时看到 2 个以上 —— 对不上就说明这个测法无效")
                .isGreaterThanOrEqualTo(2);
        assertThat(withCapOne)
                .as("上限 1 时上游同时处理的请求数必须恰好是 1：这是「别把上游打爆」这句话的全部内容")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("拿不到配额：抛 TIMEOUT，且这次调用**没有被发出**（配额是在发送之前抢的）")
    void saturationFailsWithoutSendingTheRequest() throws Exception {
        // 桩回得很慢，于是持有名额的那次调用会在读超时上耗掉三整轮（首次 + 2 次重试），
        // 全程不放手 —— 配额是跨整个重试序列握着的。3 × 200ms 的持有时间
        // 远长于下面那个 200ms 的等配额预算，所以谁先放弃是确定的，不靠抢跑。
        responder = exchange -> {
            sleepQuietly(600);
            send(exchange, 200, content("ok"));
        };
        LlmClient client = client(true, KEY, 200, 2, 1);

        ExecutorService holder = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "llm-saturation-holder");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<LlmReply> occupying = holder.submit(() -> client.chat("s", "u"));
            waitUntilTheFirstRequestIsInFlight();

            LlmUnavailableException ex = catchOf(() -> client.chat("s", "u"));

            assertThat(ex.reason()).isEqualTo(LlmUnavailableException.Reason.TIMEOUT);
            assertThat(ex.getMessage())
                    .as("这条消息把「等不到配额」与「发出去了没读回来」分开 —— 两者的修法完全不同")
                    .contains("max-concurrency=1")
                    .contains("没有被发出");
            assertThat(requests)
                    .as("等不到配额的调用不该出现在上游；这里只应有那个占着名额的第一轮请求")
                    .hasValue(1);

            // 持有者最终也会因读超时放弃，并且它拿到的同样是 TIMEOUT（不是别的归类）
            assertThatThrownBy(occupying::get)
                    .hasCauseInstanceOf(LlmUnavailableException.class);
        } finally {
            holder.shutdownNow();
        }
    }

    @Test
    @DisplayName("max-concurrency < 1 在构造期就炸 —— 它的表现是「模型服务全挂」，而实际是配置写错了")
    void aNonPositiveConcurrencyCapFailsAtConstruction() {
        assertThatThrownBy(() -> client(true, KEY, 3_000, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-concurrency");
    }

    /**
     * 三个调用尽量同时出发，返回桩侧观察到的最大并发。
     *
     * <p>用闸门而不是 {@code invokeAll}：要的是「三个都在飞」这个状态，
     * 谁先谁后无所谓，让它们在同一毫秒附近出发最接近真实的突发。
     */
    private int maxUpstreamConcurrencyUnderAThreeWayBurst(int maxConcurrency) throws Exception {
        resetUpstreamCounters();
        responder = exchange -> {
            sleepQuietly(250);
            send(exchange, 200, content("ok"));
        };
        LlmClient client = client(true, KEY, 5_000, 0, maxConcurrency);

        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(3, runnable -> {
            Thread thread = new Thread(runnable, "llm-burst-caller");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<String>> replies = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                replies.add(callers.submit(() -> {
                    gate.await();
                    return client.chat("s", "u").text();
                }));
            }
            gate.countDown();
            for (Future<String> reply : replies) {
                assertThat(reply.get(20, TimeUnit.SECONDS))
                        .as("被限流不等于被拒 —— 上限之下每一个调用最终都该拿到结果")
                        .isEqualTo("ok");
            }
        } finally {
            callers.shutdownNow();
        }
        return serverMaxInFlight.get();
    }

    /** 两轮对照共用同一个桩，峰值要分开数，否则第二轮会被第一轮的峰值顶住。 */
    private void resetUpstreamCounters() {
        serverInFlight.set(0);
        serverMaxInFlight.set(0);
    }

    /** 等到桩真的收到了第一个请求 —— 那时持有者已经握着名额进了发送。 */
    private void waitUntilTheFirstRequestIsInFlight() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (requests.get() == 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("10s 内没等到第一个请求到达桩 —— 被测路径没有按预期发出调用");
            }
            sleepQuietly(5);
        }
    }

    // ---- 桩与辅助 ----

    private LlmClient client(boolean enabled, String key, int timeoutMs, int maxRetries) {
        return new LlmClient(enabled, key, baseUrl, MODEL, timeoutMs, maxRetries);
    }

    /**
     * 走七参构造器，把在飞上限压到指定值。
     *
     * <p>四参的那个保留不动，是刻意的：它调的正是六参构造器，
     * 也就是「不问上限时行为与从前一模一样」这句话的证据。
     */
    private LlmClient client(boolean enabled, String key, int timeoutMs, int maxRetries, int maxConcurrency) {
        return new LlmClient(enabled, key, baseUrl, MODEL, timeoutMs, maxRetries, maxConcurrency);
    }

    private static Responder ok(String body) {
        return exchange -> send(exchange, 200, body);
    }

    private static Responder status(int status, String body) {
        return exchange -> send(exchange, status, body);
    }

    /** 包成标准的 chat/completions 响应体。 */
    private static String content(String text) {
        return "{\"choices\":[{\"message\":{\"content\":" + quote(text) + "},\"finish_reason\":\"stop\"}]}";
    }

    private static String quote(String text) {
        try {
            return MAPPER.writeValueAsString(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** 收下异常本身，好对 reason / httpStatus / retryable 做断言。 */
    private static LlmUnavailableException catchOf(Runnable action) {
        try {
            action.run();
        } catch (LlmUnavailableException ex) {
            return ex;
        }
        throw new AssertionError("预期抛出 LlmUnavailableException，实际没有抛出 —— 失败被静默吞掉了");
    }
}
