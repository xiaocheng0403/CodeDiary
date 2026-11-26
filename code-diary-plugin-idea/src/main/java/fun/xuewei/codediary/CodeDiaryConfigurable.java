package fun.xuewei.codediary;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.options.Configurable;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.util.Objects;

/**
 * IDEA 设置界面：File → Settings → Tools → CodeDiary。
 * 让用户自行填写 AI 协议、请求地址、API Key 和模型名，插件据此直连 AI 服务。
 * 提供"测试连接"按钮，可在保存前验证配置是否可用。
 */
public class CodeDiaryConfigurable implements Configurable {

    /** 协议下拉框 */
    private JComboBox<AiProtocol> protocolCombo;
    /** 请求地址输入框（base URL，路径自动追加） */
    private JBTextField urlField;
    /** API Key 密码框，避免明文展示 */
    private JPasswordField keyField;
    /** 模型名输入框 */
    private JBTextField modelField;
    /** 测试连接按钮 */
    private JButton testButton;
    /** 测试结果展示标签 */
    private JBLabel testResultLabel;
    /** 设置页主面板 */
    private JPanel mainPanel;

    @Nls(capitalization = Nls.Capitalization.Title)
    @Override
    public String getDisplayName() {
        return "CodeDiary";
    }

    @Nullable
    @Override
    public JComponent createComponent() {
        // 初始化表单控件
        protocolCombo = new JComboBox<>(AiProtocol.values());
        urlField = new JBTextField();
        keyField = new JPasswordField();
        modelField = new JBTextField();
        testButton = new JButton("测试连接");
        testResultLabel = new JBLabel(" ");
        // 测试按钮点击事件：后台线程发起测试请求，避免阻塞 UI
        testButton.addActionListener(e -> onTestConnection());

        // 把测试按钮和结果标签放在同一行，按钮在左、结果在右
        JPanel testPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        testPanel.add(testButton);
        testPanel.add(testResultLabel);

        // 用 FormBuilder 按行拼接表单，并给出每个字段的填写示例
        mainPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent("AI 协议：", protocolCombo)
            .addTooltip("Anthropic Messages：Kimi for Coding、Claude 官方、部分自建网关")
            .addTooltip("OpenAI Chat Completions：DeepSeek、通义千问、Moonshot、OpenAI 官方")
            .addLabeledComponent("请求地址：", urlField)
            .addTooltip("仅填 base URL，路径自动追加。示例：https://api.kimi.com/coding")
            .addTooltip("Anthropic 协议自动追加 /v1/messages；OpenAI 协议自动追加 /v1/chat/completions")
            .addLabeledComponent("API Key：", keyField)
            .addTooltip("保存在 PasswordSafe 中，不会明文写入配置文件")
            .addLabeledComponent("模型名：", modelField)
            .addTooltip("例如：kimi-k2-0905-preview、deepseek-chat、claude-sonnet-4-5")
            // 测试连接行：按钮 + 结果标签
            .addComponent(testPanel)
            .addTooltip("使用当前表单中填写的配置发起一次最小化请求，验证 AI 服务是否可用")
            .addComponentFillVertically(new JPanel(), 0)
            .getPanel();

        // 把当前持久化值加载到 UI
        reset();
        return mainPanel;
    }

    /**
     * 测试连接按钮点击处理。
     * 使用表单当前填的值（而非已保存的值），让用户在不点 Apply 的情况下也能验证配置。
     */
    private void onTestConnection() {
        // 读取 UI 当前值
        AiProtocol protocol = (AiProtocol) protocolCombo.getSelectedItem();
        String url = urlField.getText().trim();
        String apiKey = new String(keyField.getPassword());
        String model = modelField.getText().trim();

        // 前置校验：必填项任一为空则直接提示，不发请求
        if (protocol == null) {
            showTestResult(false, "请先选择 AI 协议");
            return;
        }
        if (url.isEmpty()) {
            showTestResult(false, "请填写请求地址");
            return;
        }
        if (apiKey.isEmpty()) {
            showTestResult(false, "请填写 API Key");
            return;
        }
        if (model.isEmpty()) {
            showTestResult(false, "请填写模型名");
            return;
        }

        // 禁用按钮并显示"测试中"，防止用户重复点击
        testButton.setEnabled(false);
        testResultLabel.setForeground(JBColor.GRAY);
        testResultLabel.setText("正在测试连接…");

        // 后台线程发起请求，避免阻塞 EDT
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            String resultText;
            boolean success;
            try {
                String aiReply = GenerateApiClient.testConnection(protocol, url, apiKey, model);
                // AI 回复可能很长或为空，截取前 30 字符用于展示
                String preview = aiReply != null ? aiReply.trim() : "";
                if (preview.length() > 30) {
                    preview = preview.substring(0, 30) + "…";
                }
                resultText = "连接成功" + (preview.isEmpty() ? "" : "，AI 回复：" + preview);
                success = true;
            } catch (Exception ex) {
                // 提取异常 message，没有则用异常类名兜底
                String message = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                resultText = "连接失败：" + message;
                success = false;
            }
            boolean finalSuccess = success;
            String finalText = resultText;
            // 回到 EDT 更新 UI
            SwingUtilities.invokeLater(() -> {
                showTestResult(finalSuccess, finalText);
                testButton.setEnabled(true);
            });
        });
    }

    /**
     * 更新测试结果标签：成功绿色、失败红色。
     */
    private void showTestResult(boolean success, String message) {
        testResultLabel.setForeground(success ? new JBColor(new Color(0, 128, 0), new Color(120, 200, 120)) : JBColor.RED);
        testResultLabel.setText(message);
    }

    @Override
    public boolean isModified() {
        CodeDiarySettings settings = CodeDiarySettings.getInstance();
        // 协议是否变化
        AiProtocol selectedProtocol = (AiProtocol) protocolCombo.getSelectedItem();
        String currentProtocol = settings.getAiProtocol();
        if (!Objects.equals(selectedProtocol != null ? selectedProtocol.name() : "ANTHROPIC", currentProtocol)) {
            return true;
        }
        // URL 是否变化
        if (!Objects.equals(urlField.getText().trim(), settings.getAiUrl())) {
            return true;
        }
        // Key 是否变化（注意 PasswordSafe 返回的是 char[]，需用 String 构造）
        String uiKey = new String(keyField.getPassword());
        if (!Objects.equals(uiKey, settings.getAiKey())) {
            return true;
        }
        // 模型名是否变化
        return !Objects.equals(modelField.getText().trim(), settings.getAiModel());
    }

    @Override
    public void apply() {
        CodeDiarySettings settings = CodeDiarySettings.getInstance();
        // 协议：把枚举的 name 持久化
        AiProtocol selectedProtocol = (AiProtocol) protocolCombo.getSelectedItem();
        settings.setAiProtocol(selectedProtocol != null ? selectedProtocol.name() : "ANTHROPIC");
        // URL 和模型名直接保存，setter 内部已 trim
        settings.setAiUrl(urlField.getText());
        settings.setAiModel(modelField.getText());
        // Key 走 PasswordSafe
        settings.setAiKey(new String(keyField.getPassword()));
    }

    @Override
    public void reset() {
        CodeDiarySettings settings = CodeDiarySettings.getInstance();
        // 协议：根据 name 反查枚举，未匹配则回落到 ANTHROPIC
        protocolCombo.setSelectedItem(AiProtocol.fromName(settings.getAiProtocol()));
        urlField.setText(settings.getAiUrl());
        keyField.setText(settings.getAiKey());
        modelField.setText(settings.getAiModel());
    }

    @Override
    public void disposeUIResources() {
        // 释放 UI 引用，避免内存泄漏
        mainPanel = null;
        protocolCombo = null;
        urlField = null;
        keyField = null;
        modelField = null;
        testButton = null;
        testResultLabel = null;
    }
}
