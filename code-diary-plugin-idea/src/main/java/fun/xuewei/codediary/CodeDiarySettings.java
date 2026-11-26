package fun.xuewei.codediary;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.credentialStore.Credentials;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.ServiceManager;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * CodeDiary 应用级配置服务，状态保存到用户本地。
 * 普通配置项落到 codeDiary.xml，API Key 通过 PasswordSafe 安全存储，避免明文落盘。
 */
@State(
    name = "CodeDiarySettings",
    storages = @Storage("codeDiary.xml")
)
public class CodeDiarySettings implements PersistentStateComponent<CodeDiaryState> {

    /** PasswordSafe 中存储 API Key 的服务名 */
    private static final String AI_KEY_SERVICE = "fun.xuewei.codediary.ai";
    /** PasswordSafe 中存储 API Key 的用户名（单账号场景固定值） */
    private static final String AI_KEY_USER = "apiKey";

    private final CodeDiaryState state = new CodeDiaryState();

    @Override
    public @Nullable CodeDiaryState getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull CodeDiaryState state) {
        this.state.setReportFormat(state.getReportFormat());
        this.state.setOtherContent(state.getOtherContent());
        this.state.setMachineCode(state.getMachineCode());
        this.state.setGitCommitLogFormat(state.getGitCommitLogFormat());
        this.state.setAiProtocol(state.getAiProtocol());
        this.state.setAiUrl(state.getAiUrl());
        this.state.setAiModel(state.getAiModel());
    }

    public String getReportFormat() {
        return state.getReportFormat();
    }

    public void setReportFormat(String reportFormat) {
        state.setReportFormat(reportFormat);
    }

    public String getOtherContent() {
        return state.getOtherContent();
    }

    public void setOtherContent(String otherContent) {
        state.setOtherContent(otherContent);
    }

    public String getMachineCode() {
        return state.getMachineCode();
    }

    public void setMachineCode(String machineCode) {
        state.setMachineCode(machineCode);
    }

    public String getGitCommitLogFormat() {
        return state.getGitCommitLogFormat();
    }

    public void setGitCommitLogFormat(String gitCommitLogFormat) {
        state.setGitCommitLogFormat(gitCommitLogFormat);
    }

    public String getAiProtocol() {
        return state.getAiProtocol();
    }

    public void setAiProtocol(String aiProtocol) {
        state.setAiProtocol(aiProtocol);
    }

    public String getAiUrl() {
        return state.getAiUrl();
    }

    public void setAiUrl(String aiUrl) {
        state.setAiUrl(aiUrl);
    }

    public String getAiModel() {
        return state.getAiModel();
    }

    public void setAiModel(String aiModel) {
        state.setAiModel(aiModel);
    }

    /** 从 PasswordSafe 读取 API Key；未设置或读取失败时返回空串 */
    public String getAiKey() {
        try {
            CredentialAttributes attributes = createAiKeyAttributes();
            Credentials credentials = PasswordSafe.getInstance().get(attributes);
            if (credentials == null || credentials.getPassword() == null) {
                return "";
            }
            // PasswordSafe 的密码是 char[]，用 String.valueOf 转字符串，避免触发 toString 警告
            return String.valueOf(credentials.getPassword());
        } catch (Throwable ignored) {
            // PasswordSafe 在某些 Linux 桌面环境可能无可用密钥库，读取失败视为未配置
            return "";
        }
    }

    /** 写入 PasswordSafe；传 null 或空串表示清除已保存的 Key */
    public void setAiKey(String aiKey) {
        try {
            CredentialAttributes attributes = createAiKeyAttributes();
            String safeKey = aiKey != null ? aiKey : "";
            Credentials credentials = new Credentials(AI_KEY_USER, safeKey);
            PasswordSafe.getInstance().set(attributes, credentials);
        } catch (Throwable ignored) {
            // 保存失败不阻塞用户操作，下次启动会要求重新填写
        }
    }

    /** 检查 AI 配置是否完整：协议、URL、Key、Model 均非空才视为已配置 */
    public boolean isAiConfigured() {
        return hasText(getAiUrl()) && hasText(getAiKey()) && hasText(getAiModel());
    }

    /** 构造 PasswordSafe 访问所需的 CredentialAttributes */
    private static CredentialAttributes createAiKeyAttributes() {
        return new CredentialAttributes(
            CredentialAttributesKt.generateServiceName("CodeDiary", AI_KEY_SERVICE),
            AI_KEY_USER
        );
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    public static CodeDiarySettings getInstance() {
        return ServiceManager.getService(CodeDiarySettings.class);
    }
}
