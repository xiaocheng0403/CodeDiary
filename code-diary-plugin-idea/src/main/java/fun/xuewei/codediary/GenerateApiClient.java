package fun.xuewei.codediary;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 直连 AI 的客户端。
 * 根据用户在 Settings 中配置的协议（Anthropic Messages / OpenAI Chat Completions）、
 * 请求地址、API Key、模型名，构造请求并解析响应。
 * 正式生成支持：400 输出上限/参数名自纠、长度截断自动提额整篇重生成、达到硬上限后续写接力直到完成。
 */
public final class GenerateApiClient {

    private static final Logger LOG = Logger.getInstance(GenerateApiClient.class);

    /** Anthropic 协议要求的版本头 */
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    /**
     * Anthropic 协议首次请求的 max_tokens 目标值。
     * 该额度由 thinking（思考过程）与 text（正文）共享；若超过服务端模型硬上限返回 400，会自动按合法上限回落。
     */
    private static final int INITIAL_ANTHROPIC_MAX_TOKENS = 16384;
    /** OpenAI 首次不传 max_tokens，首次被长度截断需要提额时以此额度作为提额起点 */
    private static final int OPENAI_ESCALATE_BASE_TOKENS = 16384;
    /** 单次生成允许的最大续写轮数（每轮续写最多对应一次续写逻辑请求），达到后停止续写防止无限扣费 */
    private static final int MAX_CONTINUATION_ROUNDS = 4;
    /** 单次生成全程硬总 HTTP 请求次数上限（包含首次、提额重生成、400 自纠重发、续写在内的所有实际请求） */
    private static final int MAX_TOTAL_HTTP_ATTEMPTS = 10;
    /** 单次逻辑请求内针对 400 超限或参数名错误的最大自纠重发次数（首发 + 最多 2 次纠正重发） */
    private static final int MAX_PARAM_CORRECTIONS = 2;
    /** 从服务端错误消息提取的输出上限合法值下界（低于此值视为误提取数字，不采纳） */
    private static final int MIN_VALID_MAX_TOKENS = 512;
    /** 从服务端错误消息提取的输出上限合法值上界（防止把错误里的超大无关数字当成上限） */
    private static final int MAX_VALID_MAX_TOKENS = 200000;
    /** 匹配常见范围写法，例如 [1, 8192]、(1, 8192)、[1~32768] */
    private static final Pattern RANGE_LIMIT_PATTERN = Pattern.compile("[\\[(]\\s*1\\s*[,~]\\s*(\\d+)\\s*[\\])]");
    /** 匹配常见比较写法，例如 <= 8192、≤ 8192、< 16384 */
    private static final Pattern COMPARE_LIMIT_PATTERN = Pattern.compile("(<=|≤|<)\\s*(\\d+)");
    /** 兜底提取纯数字串（仅在显式范围和比较写法都没匹配到时使用） */
    private static final Pattern ANY_NUMBER_PATTERN = Pattern.compile("\\d+");
    /** 请求超时：与后端 AiClient.TIMEOUT_MS 对齐，AI 生成大文本时 60s 不够（按单次 HTTP 请求独立计时） */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);
    /** 测试连接超时：Kimi K2 等带推理的模型响应需要 10~60 秒思考时间，15 秒会超时 */
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(60);
    /** 测试连接时使用的极简 prompt，明确要求 AI 直接回复不思考，避免带推理的模型长时间 hang 住 */
    private static final String TEST_PROMPT = "请直接回复 pong，不要解释，不要思考过程。";
    /** 测试连接时的 max_tokens，太小可能导致 AI 还没输出 text 就被截断（特别是带 thinking 的模型） */
    private static final int TEST_MAX_TOKENS = 50;

    private GenerateApiClient() {
        // 工具类禁止实例化
    }

    /** 日报生成请求参数（已不再需要 machineCode/clientVersion） */
    public static class GenerateRequest {
        public String projectName;
        public List<String> commits;
        public String reportFormat;
        public String otherContent;
    }

    /** Git 提交日志生成请求参数 */
    public static class GitCommitLogRequest {
        public String projectName;
        public List<String> recentCommits;
        public List<String> changes;
        public String commitLogFormat;
    }

    /** HTTP 调用原始结果：保留状态码与响应体，供 400 参数自纠读取错误详情后再决定是否重发 */
    private static final class HttpResult {
        private final int statusCode;
        private final String body;

        private HttpResult(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    /**
     * 单次生成过程的输出预算上下文：记录当前请求额度、OpenAI 额度参数名、已学到的模型硬上限和累计 HTTP 次数。
     */
    private static final class RequestBudget {
        private Integer maxTokens;
        private String openAiTokenField;
        private Integer learnedHardLimit;
        private int httpAttempts;

        private RequestBudget(AiProtocol protocol, String model) {
            // Anthropic 首次给 16384 目标额度（超上限会由 400 自纠回落）；OpenAI 首次不传上限沿用服务端默认
            this.maxTokens = protocol == AiProtocol.ANTHROPIC ? INITIAL_ANTHROPIC_MAX_TOKENS : null;
            this.openAiTokenField = protocol == AiProtocol.OPENAI ? defaultOpenAiTokenField(model) : null;
            this.learnedHardLimit = null;
            this.httpAttempts = 0;
        }
    }

    /** 单轮 AI 响应解析结果：只保留正文提取结论与诊断元数据，绝不把 thinking / reasoning_content 放进 text */
    private static final class TurnResult {
        private final String text;
        private final boolean lengthTruncated;
        private final String specialError;
        private final String diagnostic;

        private TurnResult(String text, boolean lengthTruncated, String specialError, String diagnostic) {
            this.text = text;
            this.lengthTruncated = lengthTruncated;
            this.specialError = specialError;
            this.diagnostic = diagnostic;
        }
    }

    /**
     * 生成日报：拼 Prompt → 调 AI → 返回 AI 文本。
     */
    public static String generate(GenerateRequest req) throws Exception {
        String prompt = PromptBuilder.buildDiaryPrompt(
            req.projectName, req.commits, req.reportFormat, req.otherContent
        );
        return callAi(prompt);
    }

    /**
     * 生成 Git 提交日志：拼 Prompt → 调 AI → 返回 AI 文本。
     */
    public static String generateGitCommitLog(GitCommitLogRequest req) throws Exception {
        String prompt = PromptBuilder.buildGitCommitLogPrompt(
            req.projectName, req.recentCommits, req.changes, req.commitLogFormat
        );
        return callAi(prompt);
    }

    /**
     * 核心入口：读取配置 → 校验完整性 → 进入双协议统一的接力完成状态机。
     */
    private static String callAi(String prompt) throws Exception {
        CodeDiarySettings settings = CodeDiarySettings.getInstance();
        AiProtocol protocol = AiProtocol.fromName(settings.getAiProtocol());
        String baseUrl = settings.getAiUrl();
        String apiKey = settings.getAiKey();
        String model = settings.getAiModel();

        // 配置完整性兜底校验，正常流程调用方已检查，这里再防一次
        if (baseUrl == null || baseUrl.trim().isEmpty()
            || apiKey == null || apiKey.trim().isEmpty()
            || model == null || model.trim().isEmpty()) {
            throw new IllegalStateException("请先在 Settings → Tools → CodeDiary 中完成 AI 配置");
        }

        String url = resolveUrl(baseUrl, protocol);
        return executeChatCompletion(protocol, url, apiKey.trim(), model.trim(), prompt);
    }

    /**
     * 统一的接力完成状态机（Anthropic / OpenAI 共用，确保最终完成内容）：
     * 1. 未截断且拿到非空正文：直接返回（常规场景仅 1 次请求）；
     * 2. 被长度截断且还有提额空间：自动翻倍额度整篇重新生成一次（结果完整替换，不拼接重稿）；
     * 3. 已到硬上限或提额后仍截断：以「已累计正文 + 续写指令」进入最多 4 轮续写，拼接剩余部分直到正常结束；
     * 4. 全程 HTTP 请求严格不超过 10 次；达到轮数/次数上限时已累计有正文则优先交付并记 WARN，不静默丢内容。
     */
    private static String executeChatCompletion(
        AiProtocol protocol, String url, String apiKey, String model, String prompt
    ) throws Exception {
        RequestBudget budget = new RequestBudget(protocol, model);
        // 续写模式下已累计的正文内容
        StringBuilder accumulated = new StringBuilder();
        // 非续写阶段（首次/提额/精简重试）拿到的最长非空正文，作为进入续写时的起始素材
        String latestWholeText = null;
        boolean continuationMode = false;
        boolean escalated = false;
        boolean concisePromptTried = false;
        int continuationCount = 0;
        TurnResult lastResult = null;

        while (budget.httpAttempts < MAX_TOTAL_HTTP_ATTEMPTS) {
            JsonArray messages;
            String stage;

            if (continuationMode) {
                // 到达最大续写轮数后不再发起续写，跳出循环走已积累内容兜底
                if (continuationCount >= MAX_CONTINUATION_ROUNDS || accumulated.length() == 0) {
                    break;
                }
                continuationCount++;
                stage = "续写" + continuationCount;
                messages = buildContinuationMessages(prompt, String.valueOf(accumulated), continuationCount);
            } else {
                // 非续写阶段：首次 / 提额重试 / 精简思考兜底重试
                stage = lastResult == null ? "首次" : (concisePromptTried ? "精简思考重试" : "提额重试");
                String effectivePrompt = concisePromptTried
                    ? prompt + "\n\n补充要求：请尽量精简内部思考过程，直接、完整地输出最终结果正文，不要只输出分析过程。"
                    : prompt;
                messages = buildSingleUserMessages(effectivePrompt);
            }

            // 发送本轮逻辑请求（内部已处理最多 2 次 400 超限/参数名自纠，且计入全局 HTTP 次数）
            String responseBody = postWithBudgetRetry(protocol, url, apiKey, model, messages, budget, stage);
            lastResult = parseTurnResult(protocol, responseBody, budget.maxTokens);
            int currentTextLength = lastResult.text != null ? lastResult.text.length() : 0;
            LOG.info("CodeDiary 本轮生成解析（" + stage + "）：lengthTruncated=" + lastResult.lengthTruncated
                + ", 本轮正文长度=" + currentTextLength + ", 累计正文长度=" + accumulated.length()
                + ", 已发HTTP次数=" + budget.httpAttempts);

            // 一、安全拒绝 / 内容过滤等明确特殊原因：不盲目重试；若续写已积累正文则优先保留成果返回
            if (lastResult.specialError != null) {
                if (accumulated.length() > 0) {
                    LOG.warn("CodeDiary 续写过程中出现中断原因，返回已累计正文：reason=" + lastResult.specialError);
                    return String.valueOf(accumulated).trim();
                }
                throw new IllegalStateException(lastResult.specialError + lastResult.diagnostic);
            }

            // 二、未因长度上限截断（正常结束 stop / end_turn / stop_sequence 等）
            if (!lastResult.lengthTruncated) {
                if (continuationMode) {
                    if (lastResult.text != null) {
                        accumulated.append(lastResult.text);
                    }
                    if (accumulated.length() > 0) {
                        LOG.info("CodeDiary 续写正常结束，返回完整拼接正文：长度=" + accumulated.length());
                        return String.valueOf(accumulated).trim();
                    }
                } else {
                    if (lastResult.text != null) {
                        return lastResult.text;
                    }
                    // 正常结束但正文为空（个别网关把纯 thinking 响应标为 end_turn/stop）：允许一次精简思考重试
                    if (!concisePromptTried && budget.httpAttempts < MAX_TOTAL_HTTP_ATTEMPTS) {
                        concisePromptTried = true;
                        LOG.info("CodeDiary AI 正常结束但正文为空，追加精简思考提示再尝试一次");
                        continue;
                    }
                    // 已重试过仍为空：优先返回此前已拿到的非空正文（如有），否则抛明确诊断异常
                    if (latestWholeText != null) {
                        LOG.warn("CodeDiary 重试后正文仍为空，返回此前已获取的正文：长度=" + latestWholeText.length());
                        return latestWholeText;
                    }
                    throw new IllegalStateException("AI 正常结束但未返回可用正文" + lastResult.diagnostic);
                }
            }

            // 三、因长度上限被截断（无论有没有半截正文，都视为未完成内容）
            // 非续写阶段先记录最长的一版正文，供后续万一进入续写时作为起点
            if (!continuationMode && lastResult.text != null
                && (latestWholeText == null || lastResult.text.length() >= latestWholeText.length())) {
                latestWholeText = lastResult.text;
            }

            if (!continuationMode) {
                // 计算提额后的目标额度：OpenAI 首次为 null 时以 16384 起步，其余翻倍；不超过已学到的硬上限
                Integer nextTokens = budget.maxTokens == null
                    ? OPENAI_ESCALATE_BASE_TOKENS : budget.maxTokens * 2;
                if (budget.learnedHardLimit != null) {
                    nextTokens = Math.min(nextTokens, budget.learnedHardLimit);
                }
                // 尚未整篇提额重试过，且新额度确实大于当前额度（当前 null 视为服务端默认），则先整篇提额重试
                boolean hasRoomToEscalate = budget.learnedHardLimit == null || budget.maxTokens == null
                    || budget.maxTokens < budget.learnedHardLimit;
                if (!escalated && hasRoomToEscalate && (budget.maxTokens == null || nextTokens > budget.maxTokens)) {
                    budget.maxTokens = nextTokens;
                    escalated = true;
                    LOG.info("CodeDiary 输出被长度上限截断，自动将输出额度提升至 " + nextTokens + " 整篇重新生成一次");
                    continue;
                }

                // 已到硬上限无法再提额，或提额后仍截断：手头已有非空正文则进入续写接力
                if (accumulated.length() == 0 && latestWholeText != null) {
                    accumulated.append(latestWholeText);
                }
                if (accumulated.length() > 0) {
                    continuationMode = true;
                    LOG.info("CodeDiary 单次最大额度下仍未写完，进入续写接力模式：当前已有正文长度=" + accumulated.length());
                    continue;
                }

                // 极端情况：模型在硬上限下连一个字的正文都没产出，无法基于空 assistant 续写，做末次精简思考尝试
                if (!concisePromptTried && budget.httpAttempts < MAX_TOTAL_HTTP_ATTEMPTS) {
                    concisePromptTried = true;
                    LOG.info("CodeDiary 模型在输出硬上限下未产出正文，追加精简思考提示做末次尝试");
                    continue;
                }
                break;
            }

            // 续写模式下本轮仍被截断：accumulated 已在上方累积本轮新增 text（此处统一累加本轮新增部分）
            // 注意：上面续写分支只有在「未截断」时才 append，这里为「截断」分支，同样需要把本轮新增 text 拼入累计
            if (lastResult.text != null) {
                accumulated.append(lastResult.text);
            }
            // 继续下一轮 while，由循环开头的 continuationCount 上限控制是否发起下一次续写
        }

        // 循环结束兜底：已达到最大续写轮数或全局 HTTP 次数硬上限
        if (accumulated.length() > 0) {
            LOG.warn("CodeDiary 达到最大续写轮数或总请求次数上限，返回已累计的最完整正文：累计长度="
                + accumulated.length() + ", HTTP请求次数=" + budget.httpAttempts);
            return String.valueOf(accumulated).trim();
        }
        if (latestWholeText != null) {
            LOG.warn("CodeDiary 达到总请求次数上限，返回已获取的非空正文：长度=" + latestWholeText.length());
            return latestWholeText;
        }
        String detail = lastResult != null ? lastResult.diagnostic : "（未获取到有效响应）";
        throw new IllegalStateException("AI 未能在限制次数内完成正文输出" + detail);
    }

    /**
     * 单次逻辑请求的发送与 400 参数自纠：最多纠正 MAX_PARAM_CORRECTIONS 次。
     * 仅对明确的 max_tokens 超范围或 OpenAI 额度参数名不支持错误自动重发，其他 HTTP 错误原样抛出。
     */
    private static String postWithBudgetRetry(
        AiProtocol protocol, String url, String apiKey, String model,
        JsonArray messages, RequestBudget budget, String stage
    ) throws Exception {
        int corrections = 0;
        while (true) {
            // 按当前预算构造请求体（OpenAI 首次 maxTokens 为 null 时不写任何上限字段）
            String requestBody = buildChatRequestBody(protocol, model, messages, budget);
            String maxTokensLabel = budget.maxTokens != null ? String.valueOf(budget.maxTokens) : "服务端默认";
            String tokenFieldLabel = protocol == AiProtocol.ANTHROPIC ? "max_tokens" : budget.openAiTokenField;

            long startMillis = System.currentTimeMillis();
            LOG.info("CodeDiary 调用 AI（" + stage + "）：protocol=" + protocol.getDisplayName() + ", url=" + url
                + ", model=" + model + ", maxTokens=" + maxTokensLabel + ", tokenField=" + tokenFieldLabel
                + ", messagesChars=" + totalMessageChars(messages));

            // 每次真实发出 HTTP 前先递增计数（包含自纠重发），严格执行全程 10 次请求硬上限
            budget.httpAttempts++;
            HttpResult httpResult = executeHttp(url, apiKey, requestBody, protocol, REQUEST_TIMEOUT);

            long costMillis = System.currentTimeMillis() - startMillis;
            LOG.info("CodeDiary AI HTTP 返回（" + stage + "）：statusCode=" + httpResult.statusCode
                + ", 耗时=" + costMillis + "ms");

            int statusCode = httpResult.statusCode;
            String responseBody = httpResult.body;
            if (statusCode >= 200 && statusCode < 300) {
                return responseBody;
            }

            // 非 2xx：非 400/422、自纠次数用完或已达全局请求上限时直接抛出原有格式错误
            if ((statusCode != 400 && statusCode != 422)
                || corrections >= MAX_PARAM_CORRECTIONS
                || budget.httpAttempts >= MAX_TOTAL_HTTP_ATTEMPTS) {
                LOG.warn("CodeDiary AI 请求失败：url=" + url + ", statusCode=" + statusCode);
                throw new RuntimeException("AI 请求失败: HTTP " + statusCode + extractErrorMessage(responseBody));
            }

            String errorDetail = extractErrorDetail(responseBody);
            String lowerError = errorDetail.toLowerCase(Locale.ROOT);

            // 自纠类型 1：OpenAI 提示当前额度参数名不支持（例如自定义别名推理模型要求 max_completion_tokens）
            if (protocol == AiProtocol.OPENAI && budget.maxTokens != null
                && isTokenFieldUnsupported(lowerError, budget.openAiTokenField)) {
                String switchedField = "max_tokens".equals(budget.openAiTokenField)
                    ? "max_completion_tokens" : "max_tokens";
                corrections++;
                LOG.info("CodeDiary OpenAI 额度参数名不被支持，自动将 " + budget.openAiTokenField
                    + " 切换为 " + switchedField + " 重发");
                budget.openAiTokenField = switchedField;
                continue;
            }

            // 自纠类型 2：max_tokens 数值超出模型硬上限——提取服务端允许的最大合法值后回落重发
            if (budget.maxTokens != null && isMaxTokensLimitError(lowerError)) {
                Integer allowedMax = extractAllowedMaxTokens(errorDetail, budget.maxTokens);
                if (allowedMax != null) {
                    // 记录学到的最小硬上限，后续提额不会再次越过它
                    budget.learnedHardLimit = budget.learnedHardLimit == null
                        ? allowedMax : Math.min(budget.learnedHardLimit, allowedMax);
                    budget.maxTokens = Math.min(budget.maxTokens, budget.learnedHardLimit);
                    corrections++;
                    LOG.info("CodeDiary max_tokens 超过模型硬上限，自动回落到合法上限 " + budget.maxTokens + " 重发");
                    continue;
                }
            }

            // 不属于可自纠错误，或错误消息里解析不出合法上限数值：不盲目重试，直接抛出服务端原始原因
            LOG.warn("CodeDiary AI 请求失败：url=" + url + ", statusCode=" + statusCode);
            throw new RuntimeException("AI 请求失败: HTTP " + statusCode + extractErrorMessage(responseBody));
        }
    }

    /**
     * 构造单次逻辑请求的正文 JSON：两种协议共用 messages 数组，区别仅在输出上限字段名及 OpenAI 可不传上限。
     */
    private static String buildChatRequestBody(
        AiProtocol protocol, String model, JsonArray messages, RequestBudget budget
    ) {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", messages);
        if (protocol == AiProtocol.ANTHROPIC) {
            // Anthropic 协议 max_tokens 为必填项：正常预算非空，异常兜底时退回 16384 保证字段一定存在
            int effectiveMaxTokens = budget.maxTokens != null ? budget.maxTokens : INITIAL_ANTHROPIC_MAX_TOKENS;
            body.addProperty("max_tokens", effectiveMaxTokens);
        } else if (budget.maxTokens != null) {
            // OpenAI 协议仅在显式指定上限时写入参数，且只写 max_tokens / max_completion_tokens 其中之一
            body.addProperty(budget.openAiTokenField, budget.maxTokens);
        }
        return String.valueOf(body);
    }

    /** 构造仅含单条 user 消息的数组（首次、提额整篇重生成、精简思考重试使用） */
    private static JsonArray buildSingleUserMessages(String promptText) {
        JsonArray messages = new JsonArray();
        addTextMessage(messages, "user", promptText);
        return messages;
    }

    /**
     * 构造续写请求的 3 条消息：[user 原始需求, assistant 已累计正文, user 续写指令]。
     * 采用严格交替的标准对话轮，不使用 assistant prefill（避免新模型 400），不回传 thinking 块（避免签名校验）。
     */
    private static JsonArray buildContinuationMessages(String prompt, String accumulatedText, int round) {
        JsonArray messages = new JsonArray();
        addTextMessage(messages, "user", prompt);
        // 已累计正文始终非空，不会触发模型接口对空 assistant content 的校验报错
        addTextMessage(messages, "assistant", accumulatedText);

        // 截取已有正文末尾最多 80 个字符作为衔接锚点，帮助模型找准断点、减少重复
        String tailAnchor = accumulatedText.length() > 80
            ? accumulatedText.substring(accumulatedText.length() - 80) : accumulatedText;
        String hint = "（续写请求，第 " + round + " 次）你上一次的回复因输出长度上限被截断。"
            + "你已输出文本的结尾部分是：\n<tail>\n" + tailAnchor + "\n</tail>\n"
            + "请直接从上述结尾之后紧接着输出剩余内容，保持原有格式、编号、语言和风格连续。"
            + "严格只输出尚未输出的剩余文本，不要重复标题或已写要点，不要解释或致歉，不要使用 Markdown 代码块包裹。";
        addTextMessage(messages, "user", hint);
        return messages;
    }

    /** 向 messages 数组追加一条 content 为纯字符串的消息（Anthropic 与 OpenAI 均支持字符串 content） */
    private static void addTextMessage(JsonArray messages, String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        messages.add(message);
    }

    /** 统计 messages 文本字符总长度（仅用于日志观察规模，不输出具体内容） */
    private static int totalMessageChars(JsonArray messages) {
        int total = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).isJsonObject()) {
                String content = readJsonString(messages.get(i).getAsJsonObject(), "content");
                if (content != null) {
                    total += content.length();
                }
            }
        }
        return total;
    }

    /** 按模型名前缀推断 OpenAI 默认额度参数名：o1/o3/o4/gpt-5 系列用 max_completion_tokens，其余用 max_tokens */
    private static String defaultOpenAiTokenField(String model) {
        String lowerModel = model != null ? model.toLowerCase(Locale.ROOT) : "";
        boolean isOpenAiReasoning = lowerModel.startsWith("o1") || lowerModel.startsWith("o3")
            || lowerModel.startsWith("o4") || lowerModel.startsWith("gpt-5");
        return isOpenAiReasoning ? "max_completion_tokens" : "max_tokens";
    }

    /** 判断 400 错误是否为「当前 OpenAI 额度参数名不被该模型支持，需换用另一个参数名」 */
    private static boolean isTokenFieldUnsupported(String lowerError, String currentField) {
        if (currentField == null || !lowerError.contains(currentField) || !lowerError.contains("max_")) {
            return false;
        }
        boolean mentionsOtherField = "max_tokens".equals(currentField)
            ? lowerError.contains("max_completion_tokens")
            : lowerError.contains("max_tokens");
        if (!mentionsOtherField) {
            return false;
        }
        return lowerError.contains("not supported") || lowerError.contains("unsupported")
            || lowerError.contains("instead") || lowerError.contains("use ");
    }

    /** 判断 400 错误是否为「max_tokens 数值超出允许范围」，排除「缺少必填字段」「类型错误」等非数值问题 */
    private static boolean isMaxTokensLimitError(String lowerError) {
        boolean mentionsTokenField = lowerError.contains("max_tokens") || lowerError.contains("max_completion_tokens");
        if (!mentionsTokenField) {
            return false;
        }
        return lowerError.contains("range") || lowerError.contains("valid") || lowerError.contains("maximum")
            || lowerError.contains("limit") || lowerError.contains("exceed") || lowerError.contains("too large")
            || lowerError.contains("greater than") || lowerError.contains("<") || lowerError.contains(">");
    }

    /**
     * 从服务端 400 错误消息中提取最大合法输出上限。
     * 仅采纳小于本次请求额度且在合理区间内的数值，确保每次数值回落都严格变小，绝不原地重发。
     */
    private static Integer extractAllowedMaxTokens(String errorDetail, int requestedMaxTokens) {
        // 1. 优先匹配明确的范围写法 [1, 8192]
        Matcher rangeMatcher = RANGE_LIMIT_PATTERN.matcher(errorDetail);
        if (rangeMatcher.find()) {
            Integer candidate = validateAllowedCandidate(parseSafeInt(rangeMatcher.group(1)), requestedMaxTokens);
            if (candidate != null) {
                return candidate;
            }
        }

        // 2. 匹配比较写法 <= 8192 或 < 8192（取其中符合要求的较大上限）
        Integer best = null;
        Matcher compareMatcher = COMPARE_LIMIT_PATTERN.matcher(errorDetail);
        while (compareMatcher.find()) {
            Integer rawValue = parseSafeInt(compareMatcher.group(2));
            Integer value = rawValue;
            // 严格小于号 < 表示上限本身不可取，需减 1
            if (value != null && "<".equals(compareMatcher.group(1))) {
                value = value - 1;
            }
            Integer candidate = validateAllowedCandidate(value, requestedMaxTokens);
            if (candidate != null && (best == null || candidate > best)) {
                best = candidate;
            }
        }
        if (best != null) {
            return best;
        }

        // 3. 兜底：扫描所有数字，筛选小于本次请求额度且在合理区间内的最大值（避开模型名年份等小数字干扰）
        Matcher numberMatcher = ANY_NUMBER_PATTERN.matcher(errorDetail);
        while (numberMatcher.find()) {
            Integer candidate = validateAllowedCandidate(parseSafeInt(numberMatcher.group()), requestedMaxTokens);
            if (candidate != null && (best == null || candidate > best)) {
                best = candidate;
            }
        }
        return best;
    }

    /** 校验候选上限必须大于等于下界、小于等于上界且严格小于本次请求额度 */
    private static Integer validateAllowedCandidate(Integer value, int requestedMaxTokens) {
        if (value == null) {
            return null;
        }
        boolean valid = value >= MIN_VALID_MAX_TOKENS && value <= MAX_VALID_MAX_TOKENS && value < requestedMaxTokens;
        return valid ? value : null;
    }

    /** 安全把纯数字字符串解析为 Integer：超长数字直接返回 null，避免溢出抛 NumberFormatException */
    private static Integer parseSafeInt(String digits) {
        if (digits == null || digits.isEmpty() || digits.length() > 9) {
            return null;
        }
        try {
            return Integer.valueOf(Integer.parseInt(digits));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 从错误响应 JSON 中提取纯 error.message 文本（供超限/参数名正则识别使用，不带前缀冒号）。
     */
    private static String extractErrorDetail(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            if (obj.has("error") && obj.get("error").isJsonObject()) {
                String message = readJsonString(obj.getAsJsonObject("error"), "message");
                if (message != null) {
                    return message;
                }
            }
            String message = readJsonString(obj, "message");
            if (message != null) {
                return message;
            }
        } catch (Exception ignored) {
            // 非标准 JSON 错误体直接走下面的截断文本
        }
        return abbreviate(body, 300);
    }

    /**
     * 解析一轮 AI 响应为 TurnResult：提取非空正文、是否长度截断、安全拦截原因与诊断摘要。
     * 绝不把 thinking 或 reasoning_content 当作正文放进 text。
     */
    private static TurnResult parseTurnResult(AiProtocol protocol, String body, Integer maxTokens) {
        JsonObject obj = parseAiResponseObject(body);
        String maxTokensText = maxTokens != null ? String.valueOf(maxTokens) : "服务端默认";

        if (protocol == AiProtocol.ANTHROPIC) {
            String text = extractAnthropicText(obj);
            String stopReason = readJsonString(obj, "stop_reason");
            boolean lengthTruncated = "max_tokens".equals(stopReason);

            JsonObject usage = obj.has("usage") && obj.get("usage").isJsonObject()
                ? obj.getAsJsonObject("usage") : null;
            String outputTokens = usage != null ? readJsonString(usage, "output_tokens") : null;

            String specialError = null;
            if ("refusal".equals(stopReason)) {
                specialError = "AI 安全策略拒绝生成该内容（stop_reason=refusal）";
            } else if (text == null && !lengthTruncated) {
                // 非截断却拿不到正文时，如果服务端在 HTTP 200 中夹带 error.message 也一并透出
                String gatewayError = readGatewayErrorMessage(obj);
                if (gatewayError != null) {
                    specialError = "AI 服务返回错误：" + gatewayError;
                }
            }

            String diagnostic = "（max_tokens=" + maxTokensText
                + "，stop_reason=" + (stopReason != null ? stopReason : "未返回")
                + "，outputTokens=" + (outputTokens != null ? outputTokens : "未知") + "）";
            if (specialError == null && text == null && !lengthTruncated) {
                LOG.warn("CodeDiary Anthropic 正常结束但无 text 正文" + diagnostic);
            }
            return new TurnResult(text, lengthTruncated, specialError, diagnostic);
        }

        // OpenAI 协议解析
        String text = extractOpenAiText(obj);
        JsonObject choice = getFirstOpenAiChoice(obj);
        String finishReason = choice != null ? readJsonString(choice, "finish_reason") : null;
        boolean lengthTruncated = "length".equals(finishReason);

        JsonObject usage = obj.has("usage") && obj.get("usage").isJsonObject()
            ? obj.getAsJsonObject("usage") : null;
        String completionTokens = usage != null ? readJsonString(usage, "completion_tokens") : null;
        String reasoningTokens = null;
        if (usage != null && usage.has("completion_tokens_details")
            && usage.get("completion_tokens_details").isJsonObject()) {
            reasoningTokens = readJsonString(usage.getAsJsonObject("completion_tokens_details"), "reasoning_tokens");
        }

        JsonObject message = choice != null && choice.has("message") && choice.get("message").isJsonObject()
            ? choice.getAsJsonObject("message") : null;
        String reasoningContent = message != null ? readJsonString(message, "reasoning_content") : null;
        boolean hasReasoning = reasoningContent != null && !reasoningContent.trim().isEmpty();
        String refusal = message != null ? readJsonString(message, "refusal") : null;

        String specialError = null;
        if (refusal != null && !refusal.trim().isEmpty()) {
            specialError = "AI 安全策略拒绝生成该内容（refusal=" + abbreviate(refusal.trim(), 80) + "）";
        } else if ("content_filter".equals(finishReason)) {
            specialError = "AI 响应被内容安全过滤拦截（finish_reason=content_filter）";
        } else if (text == null && !lengthTruncated) {
            String gatewayError = readGatewayErrorMessage(obj);
            if (gatewayError != null) {
                specialError = "AI 服务返回错误：" + gatewayError;
            }
        }

        String diagnostic = "（max_tokens=" + maxTokensText
            + "，finish_reason=" + (finishReason != null ? finishReason : "未返回")
            + "，completionTokens=" + (completionTokens != null ? completionTokens : "未知")
            + (reasoningTokens != null ? "，reasoningTokens=" + reasoningTokens : "")
            + "，含reasoning_content=" + (hasReasoning ? "是" : "否") + "）";
        if (specialError == null && text == null && !lengthTruncated) {
            LOG.warn("CodeDiary OpenAI 正常结束但无 content 正文" + diagnostic);
        }
        return new TurnResult(text, lengthTruncated, specialError, diagnostic);
    }

    /** 当响应体顶层或 error 字段携带 message 时读取该错误文本（无则返回 null） */
    private static String readGatewayErrorMessage(JsonObject obj) {
        if (obj.has("error") && obj.get("error").isJsonObject()) {
            String message = readJsonString(obj.getAsJsonObject("error"), "message");
            if (message != null && !message.trim().isEmpty()) {
                return abbreviate(message, 200);
            }
        }
        String topMessage = readJsonString(obj, "message");
        return topMessage != null && !topMessage.trim().isEmpty() ? abbreviate(topMessage, 200) : null;
    }

    /**
     * 测试 AI 连接：发送一个最小化请求，验证 URL/Key/Model 是否可用。
     * 不依赖 CodeDiarySettings，由调用方显式传入参数（用于设置页"测试连接"按钮，
     * 因为用户可能修改了表单但尚未点击 Apply，此时不能用持久化值）。
     *
     * @param protocol 协议（Anthropic / OpenAI）
     * @param baseUrl  请求地址（base URL，路径自动追加）
     * @param apiKey   API Key
     * @param model    模型名
     * @return 成功时返回 AI 返回的文本（通常为"pong"或类似简短回复）
     * @throws Exception 连接失败时抛出，message 中含失败原因
     */
    public static String testConnection(AiProtocol protocol, String baseUrl, String apiKey, String model) throws Exception {
        // 入参非空校验，给调用方清晰的错误提示
        if (protocol == null) {
            throw new IllegalArgumentException("AI 协议不能为空");
        }
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("请求地址不能为空");
        }
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
        if (model == null || model.trim().isEmpty()) {
            throw new IllegalArgumentException("模型名不能为空");
        }

        String url = resolveUrl(baseUrl, protocol);
        // 测试请求用极简 prompt 和极小 max_tokens，仅验证连通性，尽量减少 token 消耗
        String requestBody = buildTestRequestBody(protocol, model.trim());
        String responseBody = postWithTimeout(url, apiKey.trim(), requestBody, protocol, TEST_TIMEOUT);

        // 测试连接使用容错解析：兼容 Kimi 等厂商返回的 thinking / reasoning_content 等非标准字段
        return parseTestResponse(protocol, responseBody);
    }

    /**
     * 测试连接专用响应解析，容错性更强。
     * 与正常生成的严格解析（要求必须有 text/content）不同，测试只验证"AI 服务可达且能返回内容"，
     * 因此兼容以下场景：
     * - Anthropic 标准 text block（Claude 官方）
     * - Anthropic thinking block（Kimi K2 等带推理的模型）
     * - OpenAI 标准 message.content
     * - OpenAI reasoning_content（DeepSeek-R1 等带推理的模型）
     */
    private static String parseTestResponse(AiProtocol protocol, String body) {
        JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
        if (protocol == AiProtocol.ANTHROPIC) {
            if (!obj.has("content") || !obj.get("content").isJsonArray()) {
                throw new IllegalStateException("AI 响应缺少 content 字段");
            }
            JsonArray content = obj.getAsJsonArray("content");
            // 优先取 text 字段，找不到则取 thinking，最后兜底返回第一个 block 的字符串
            for (int i = 0; i < content.size(); i++) {
                JsonObject block = content.get(i).getAsJsonObject();
                if (block.has("text")) {
                    return block.get("text").getAsString();
                }
                if (block.has("thinking")) {
                    return block.get("thinking").getAsString();
                }
            }
            if (content.size() > 0) {
                return content.get(0).toString();
            }
            throw new IllegalStateException("AI 响应 content 为空");
        } else {
            if (!obj.has("choices") || !obj.get("choices").isJsonArray()) {
                throw new IllegalStateException("AI 响应缺少 choices 字段");
            }
            JsonArray choices = obj.getAsJsonArray("choices");
            if (choices.size() == 0) {
                throw new IllegalStateException("AI 响应 choices 为空");
            }
            JsonObject first = choices.get(0).getAsJsonObject();
            if (first.has("message") && first.get("message").isJsonObject()) {
                JsonObject message = first.getAsJsonObject("message");
                if (message.has("content")) {
                    return message.get("content").getAsString();
                }
                // DeepSeek-R1 / Kimi 等带推理的模型，content 可能为空但 reasoning_content 有值
                if (message.has("reasoning_content")) {
                    return message.get("reasoning_content").getAsString();
                }
            }
            // 兜底：返回 choices[0] 的字符串表示，至少证明 AI 服务可达
            return first.toString();
        }
    }

    /**
     * 构造测试连接的请求体。Anthropic 协议必填 max_tokens，OpenAI 协议可选但也加上以节省 token。
     */
    private static String buildTestRequestBody(AiProtocol protocol, String model) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", TEST_PROMPT);

        JsonArray messages = new JsonArray();
        messages.add(message);

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", TEST_MAX_TOKENS);
        body.add("messages", messages);
        return body.toString();
    }

    /**
     * 把用户填的 base URL 补全为具体端点。
     * - 已包含 /v1/messages 或 /chat/completions 视为完整路径，原样返回
     * - 否则按协议自动追加 /v1/messages 或 /v1/chat/completions
     */
    static String resolveUrl(String baseUrl, AiProtocol protocol) {
        String trimmed = baseUrl != null ? baseUrl.trim() : "";
        if (trimmed.isEmpty()) {
            return "";
        }
        // 去掉末尾多余的斜杠，避免拼接出双斜杠
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        // 用户已填完整路径则直接返回
        if (trimmed.contains("/v1/messages") || trimmed.contains("/chat/completions")) {
            return trimmed;
        }
        String path = protocol == AiProtocol.ANTHROPIC ? "/v1/messages" : "/v1/chat/completions";
        return trimmed + path;
    }

    /**
     * 发送 HTTP POST 请求并直接返回 2xx 响应体（供测试连接使用）。
     * 失败时抛出 RuntimeException，错误信息包含 HTTP 状态码和后端返回的 error.message（如有）。
     */
    private static String postWithTimeout(String url, String apiKey, String jsonBody, AiProtocol protocol, Duration timeout) throws Exception {
        HttpResult result = executeHttp(url, apiKey, jsonBody, protocol, timeout);
        int statusCode = result.statusCode;
        String body = result.body;
        if (statusCode < 200 || statusCode >= 300) {
            LOG.warn("CodeDiary AI 请求失败：url=" + url + ", statusCode=" + statusCode);
            throw new RuntimeException("AI 请求失败: HTTP " + statusCode + extractErrorMessage(body));
        }
        return body;
    }

    /**
     * 底层 HTTP POST 收发：返回原始状态码与响应体，不在此处抛非 2xx，以便上层识别 400 超限后自纠重发。
     */
    private static HttpResult executeHttp(String url, String apiKey, String jsonBody, AiProtocol protocol, Duration timeout) throws Exception {
        HttpClient client = HttpClient.newBuilder()
            .connectTimeout(timeout)
            .build();

        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Authorization", "Bearer " + apiKey)
            .timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));

        // Anthropic 协议必须带 anthropic-version 头
        if (protocol == AiProtocol.ANTHROPIC) {
            builder.header("anthropic-version", ANTHROPIC_VERSION);
        }

        HttpResponse<String> response = client.send(
            builder.build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        return new HttpResult(response.statusCode(), response.body());
    }

    /**
     * 从错误响应中提取 error.message 字段，便于用户定位问题。
     * 解析失败时返回原始 body 前 200 字符作为兜底。
     */
    private static String extractErrorMessage(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            // OpenAI 风格：{error: {message: "...", type: "..."}}
            if (obj.has("error") && obj.get("error").isJsonObject()) {
                JsonObject error = obj.getAsJsonObject("error");
                if (error.has("message")) {
                    return "：" + error.get("message").getAsString();
                }
            }
            // 部分网关顶层直接放 message
            if (obj.has("message")) {
                return "：" + obj.get("message").getAsString();
            }
        } catch (Exception ignored) {
            // 解析失败走下面的兜底
        }
        String truncated = body.length() > 200 ? body.substring(0, 200) : body;
        return "：" + truncated;
    }

    /**
     * 将 AI 响应体解析为 JSON 根对象（Anthropic / OpenAI 通用）；
     * 非合法 JSON 或根节点不是对象时，给出带截断摘要的明确异常。
     */
    private static JsonObject parseAiResponseObject(String body) {
        try {
            // 先解析整棵 JSON 树再判断根节点类型，避免非对象 JSON 直接抛未包装的异常
            JsonElement root = JsonParser.parseString(body);
            if (root.isJsonObject()) {
                return root.getAsJsonObject();
            }
        } catch (Exception e) {
            // JSON 语法错误或空响应：保留原始异常作为 cause，提示中附 200 字以内的摘要
            throw new IllegalStateException("AI 响应不是合法的 JSON 对象：" + abbreviate(body, 200), e);
        }
        // 根节点是合法 JSON 但不是对象（例如数组或纯字符串）：单独提示实际根节点形态
        throw new IllegalStateException("AI 响应根节点不是 JSON 对象：" + abbreviate(body, 200));
    }

    /**
     * 提取 Anthropic 响应中所有非空白 text 文本块并用换行拼接。
     * 返回 null 表示没有可用正文（例如只有 thinking 块或 content 为空），绝不把思考过程当正文返回。
     */
    private static String extractAnthropicText(JsonObject obj) {
        // content 缺失或不是数组时直接返回 null，交由上层生成带上下文的诊断异常
        if (!obj.has("content") || !obj.get("content").isJsonArray()) {
            return null;
        }
        JsonArray content = obj.getAsJsonArray("content");
        StringBuilder textBuilder = new StringBuilder();
        for (int i = 0; i < content.size(); i++) {
            // 非 JSON 对象的数组成员（如字符串、null）不属于有效内容块，直接跳过
            if (!content.get(i).isJsonObject()) {
                continue;
            }
            JsonObject block = content.get(i).getAsJsonObject();
            // 显式声明了 type 的块必须是 text；未声明 type 但带 text 字段的兼容网关块也予以兼容
            String blockType = readJsonString(block, "type");
            if (blockType != null && !"text".equals(blockType)) {
                continue;
            }
            // text 为 JsonNull 或非字符串类型时安全跳过，不会触发 getAsString 异常
            String text = readJsonString(block, "text");
            // 忽略纯空白文本块，避免把空白块误当作生成成功而丢掉后面的有效 text 块
            if (text == null || text.trim().isEmpty()) {
                continue;
            }
            // 多个有效 text 块之间用换行分隔，保持原有段落结构
            if (textBuilder.length() > 0) {
                textBuilder.append('\n');
            }
            textBuilder.append(text);
        }
        // 最终统一 trim 返回；若只有空白内容则返回 null
        return textBuilder.length() > 0 ? String.valueOf(textBuilder).trim() : null;
    }

    /**
     * 安全读取 JSON 对象中的字符串或数字字段；字段缺失、为 JsonNull 或非基本类型时返回 null。
     */
    private static String readJsonString(JsonObject obj, String fieldName) {
        if (obj == null || !obj.has(fieldName) || !obj.get(fieldName).isJsonPrimitive()) {
            return null;
        }
        return obj.get(fieldName).getAsString();
    }

    /**
     * 截断过长文本用于日志和错误提示，避免完整思考内容或大段 HTML 错误页刷屏。
     */
    private static String abbreviate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() > maxLength ? text.substring(0, maxLength) + "...(已截断)" : text;
    }

    /**
     * 安全获取 OpenAI 响应 choices 数组的第一个 JSON 对象元素；缺失、非数组或首元素非对象时返回 null。
     */
    private static JsonObject getFirstOpenAiChoice(JsonObject obj) {
        // 先校验 choices 存在且为数组，避免 getAsJsonArray 抛异常
        if (obj == null || !obj.has("choices") || !obj.get("choices").isJsonArray()) {
            return null;
        }
        JsonArray choices = obj.getAsJsonArray("choices");
        // 空数组或首元素不是 JSON 对象时均视为无可读候选结果
        if (choices.size() == 0 || !choices.get(0).isJsonObject()) {
            return null;
        }
        return choices.get(0).getAsJsonObject();
    }

    /**
     * 提取 OpenAI Chat Completions 响应中的非空白正文 content。
     * 支持标准字符串 content 与网关兼容的内容块数组 content；绝不把 reasoning_content 推理过程当正文返回。
     * 返回 null 表示无可用正文。
     */
    private static String extractOpenAiText(JsonObject obj) {
        // 定位 choices[0].message，任一环节缺失或类型不符都安全返回 null 交由上层处理
        JsonObject choice = getFirstOpenAiChoice(obj);
        if (choice == null || !choice.has("message") || !choice.get("message").isJsonObject()) {
            return null;
        }
        JsonObject message = choice.getAsJsonObject("message");
        if (!message.has("content") || message.get("content").isJsonNull()) {
            // OpenAI 推理截断或安全拒绝时常返回 content: null，属于无正文而非可解析文本
            return null;
        }
        JsonElement content = message.get("content");
        // 标准形态：content 为字符串，非空白才作为有效正文返回
        if (content.isJsonPrimitive()) {
            String text = readJsonString(message, "content");
            return text != null && !text.trim().isEmpty() ? text.trim() : null;
        }
        // 兼容形态：部分网关将 content 返回为 [{"type":"text","text":"..."}] 数组，拼接其中非空文本块
        if (content.isJsonArray()) {
            JsonArray parts = content.getAsJsonArray();
            StringBuilder textBuilder = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                if (!parts.get(i).isJsonObject()) {
                    continue;
                }
                JsonObject part = parts.get(i).getAsJsonObject();
                // 跳过图片等非文本块，未标注 type 的块按文本块兼容处理
                String partType = readJsonString(part, "type");
                if (partType != null && !"text".equals(partType)) {
                    continue;
                }
                String partText = readJsonString(part, "text");
                if (partText == null || partText.trim().isEmpty()) {
                    continue;
                }
                if (textBuilder.length() > 0) {
                    textBuilder.append('\n');
                }
                textBuilder.append(partText);
            }
            return textBuilder.length() > 0 ? String.valueOf(textBuilder).trim() : null;
        }
        // content 为其他非预期结构时不强行转换，按无正文处理
        return null;
    }
}
