package fun.xuewei.codediary;

/**
 * AI 接口协议枚举。
 * 仅支持 Anthropic Messages 与 OpenAI Chat Completions 两种主流协议，
 * 不同厂商（Kimi、DeepSeek、OpenAI、Claude 等）通常都兼容其中一种。
 */
public enum AiProtocol {

    /** Anthropic Messages 协议，端点 /v1/messages，响应取 content[0].text */
    ANTHROPIC("Anthropic Messages"),

    /** OpenAI Chat Completions 协议，端点 /v1/chat/completions，响应取 choices[0].message.content */
    OPENAI("OpenAI Chat Completions");

    /** 在设置界面下拉框中展示的名称 */
    private final String displayName;

    AiProtocol(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    /** JComboBox 直接显示枚举时调用 toString，返回可读名称 */
    @Override
    public String toString() {
        return displayName;
    }

    /**
     * 根据持久化的 name 反查枚举。
     * 未匹配（包括 null、空串、未知值）时返回 ANTHROPIC 作为兜底，避免升级或配置损坏时崩溃。
     */
    public static AiProtocol fromName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return ANTHROPIC;
        }
        for (AiProtocol protocol : values()) {
            if (protocol.name().equalsIgnoreCase(name.trim())) {
                return protocol;
            }
        }
        return ANTHROPIC;
    }
}
