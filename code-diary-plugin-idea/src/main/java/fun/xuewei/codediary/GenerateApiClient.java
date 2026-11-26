package fun.xuewei.codediary;

import com.google.gson.JsonArray;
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

/**
 * 直连 AI 的客户端。
 * 根据用户在 Settings 中配置的协议（Anthropic Messages / OpenAI Chat Completions）、
 * 请求地址、API Key、模型名，构造请求并解析响应。
 */
public final class GenerateApiClient {

    private static final Logger LOG = Logger.getInstance(GenerateApiClient.class);

    /** Anthropic 协议要求的版本头 */
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    /** Anthropic 协议必填的 max_tokens，给日报/提交日志生成足够空间 */
    private static final int MAX_TOKENS = 4096;
    /** 请求超时：与后端 AiClient.TIMEOUT_MS 对齐，AI 生成大文本时 60s 不够 */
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
     * 核心流程：读取配置 → 构造请求体 → 发送 HTTP → 解析响应。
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
        String requestBody = protocol == AiProtocol.ANTHROPIC
            ? buildAnthropicRequestBody(model.trim(), prompt)
            : buildOpenAiRequestBody(model.trim(), prompt);

        long startMillis = System.currentTimeMillis();
        LOG.info("CodeDiary 调用 AI：protocol=" + protocol + ", url=" + url
            + ", model=" + model + ", promptLength=" + prompt.length());

        String responseBody = post(url, apiKey.trim(), requestBody, protocol);

        long costMillis = System.currentTimeMillis() - startMillis;
        LOG.info("CodeDiary AI 调用完成：protocol=" + protocol + ", 耗时=" + costMillis + "ms");

        return protocol == AiProtocol.ANTHROPIC
            ? parseAnthropicResponse(responseBody)
            : parseOpenAiResponse(responseBody);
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
     * Anthropic Messages 协议请求体。
     * 格式：{model, max_tokens, messages:[{role:"user", content:"..."}]}
     */
    private static String buildAnthropicRequestBody(String model, String prompt) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", prompt);

        JsonArray messages = new JsonArray();
        messages.add(message);

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", MAX_TOKENS);
        body.add("messages", messages);
        return body.toString();
    }

    /**
     * OpenAI Chat Completions 协议请求体。
     * 格式：{model, messages:[{role:"user", content:"..."}]}
     */
    private static String buildOpenAiRequestBody(String model, String prompt) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", prompt);

        JsonArray messages = new JsonArray();
        messages.add(message);

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", messages);
        return body.toString();
    }

    /**
     * 发送 HTTP POST 请求（使用默认 120 秒超时）。
     * 失败时抛出 RuntimeException，错误信息包含 HTTP 状态码和后端返回的 error.message（如有）。
     */
    private static String post(String url, String apiKey, String jsonBody, AiProtocol protocol) throws Exception {
        return postWithTimeout(url, apiKey, jsonBody, protocol, REQUEST_TIMEOUT);
    }

    /**
     * 发送 HTTP POST 请求（支持自定义超时）。
     * 抽出此方法供生成请求（120 秒）和测试连接（15 秒）共用，避免重复代码。
     */
    private static String postWithTimeout(String url, String apiKey, String jsonBody, AiProtocol protocol, Duration timeout) throws Exception {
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
        String body = response.body();
        int statusCode = response.statusCode();

        if (statusCode < 200 || statusCode >= 300) {
            LOG.warn("CodeDiary AI 请求失败：url=" + url + ", statusCode=" + statusCode);
            throw new RuntimeException("AI 请求失败: HTTP " + statusCode + extractErrorMessage(body));
        }
        return body;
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
     * 解析 Anthropic Messages 响应，取 content 数组中第一个 text 字段。
     */
    private static String parseAnthropicResponse(String body) {
        JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
        if (!obj.has("content") || !obj.get("content").isJsonArray()) {
            throw new IllegalStateException("AI 响应缺少 content 字段");
        }
        JsonArray content = obj.getAsJsonArray("content");
        for (int i = 0; i < content.size(); i++) {
            JsonObject block = content.get(i).getAsJsonObject();
            if (block.has("text")) {
                return block.get("text").getAsString();
            }
        }
        throw new IllegalStateException("AI 响应 content 中没有 text 内容");
    }

    /**
     * 解析 OpenAI Chat Completions 响应，取 choices[0].message.content。
     */
    private static String parseOpenAiResponse(String body) {
        JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
        if (!obj.has("choices") || !obj.get("choices").isJsonArray()) {
            throw new IllegalStateException("AI 响应缺少 choices 字段");
        }
        JsonArray choices = obj.getAsJsonArray("choices");
        if (choices.size() == 0) {
            throw new IllegalStateException("AI 响应 choices 为空");
        }
        JsonObject first = choices.get(0).getAsJsonObject();
        if (!first.has("message") || !first.get("message").isJsonObject()) {
            throw new IllegalStateException("AI 响应缺少 message 字段");
        }
        JsonObject message = first.getAsJsonObject("message");
        if (!message.has("content")) {
            throw new IllegalStateException("AI 响应缺少 content 字段");
        }
        return message.get("content").getAsString();
    }
}
