package fun.xuewei.codediary;

import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.IconLoader;
import com.intellij.openapi.vcs.CheckinProjectPanel;
import com.intellij.openapi.vcs.CommitMessageI;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.ProjectLevelVcsManager;
import com.intellij.openapi.vcs.VcsDataKeys;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.ui.Refreshable;
import com.intellij.vcs.commit.CommitMessageUi;
import com.intellij.vcs.commit.CommitWorkflowUi;
import com.intellij.ui.AnimatedIcon;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Commit 消息工具栏入口：根据当前勾选的 Git 变更生成提交日志并回填消息框。
 */
public final class GenerateGitCommitLogAction extends AnAction {

    private static final int RECENT_COMMIT_LIMIT = 10;
    private static final String ACTION_TEXT = "生成 Git 提交日志";
    private static final String GENERATING_TEXT = "正在生成 Git 提交日志…";
    private static final Icon ACTION_ICON = IconLoader.getIcon(
        "/icons/codeDiary.svg",
        GenerateGitCommitLogAction.class
    );

    private final Set<Project> generatingProjects = ConcurrentHashMap.newKeySet();

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        boolean gitActive = project != null
            && ProjectLevelVcsManager.getInstance(project).checkVcsIsActive("Git");
        CommitTarget target = resolveCommitTarget(e);
        boolean generating = project != null && generatingProjects.contains(project);
        e.getPresentation().setVisible(gitActive);
        updatePresentation(
            e.getPresentation(),
            generating,
            gitActive && target.canWriteMessage() && target.hasIncludedFiles()
        );
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) return;

        CommitTarget target = resolveCommitTarget(e);
        if (!target.hasIncludedFiles()) {
            Messages.showInfoMessage(project, "请先勾选要提交的代码变更。", "CodeDiary");
            return;
        }
        if (!target.canWriteMessage()) {
            Messages.showWarningDialog(project, "未找到可回填的提交消息输入框。", "CodeDiary");
            return;
        }

        // 直连 AI 前校验配置完整性：URL/Key/Model 任一为空则引导用户去设置页
        CodeDiarySettings settings = CodeDiarySettings.getInstance();
        if (!settings.isAiConfigured()) {
            int result = Messages.showYesNoDialog(
                project,
                "尚未配置 AI 服务，是否前往设置？",
                "CodeDiary",
                Messages.getQuestionIcon()
            );
            if (result == Messages.YES) {
                com.intellij.openapi.options.ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, CodeDiaryConfigurable.class);
            }
            return;
        }

        if (!generatingProjects.add(project)) return;

        Presentation presentation = e.getPresentation();
        updatePresentation(presentation, true, false);

        String commitLogFormat = settings.getGitCommitLogFormat();

        ProgressManager.getInstance().run(new Task.Backgroundable(project, "正在生成 Git 提交日志", true) {
            private String generatedMessage;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(false);
                indicator.setText("正在读取已选择的代码变更");
                indicator.setFraction(0.15);
                String changeSummary = GitChangeSummaryBuilder.build(
                    project,
                    target.changes,
                    target.unversionedFiles
                );

                indicator.checkCanceled();
                indicator.setText("正在读取最近的 Git 提交记录");
                indicator.setFraction(0.45);
                List<String> recentCommits = GitTodayCommitsLoader.loadRecentCommitSubjects(
                    project,
                    RECENT_COMMIT_LIMIT
                );

                indicator.checkCanceled();
                indicator.setText("正在生成提交日志");
                indicator.setFraction(0.65);
                GenerateApiClient.GitCommitLogRequest request = new GenerateApiClient.GitCommitLogRequest();
                // 直连 AI 后不再上报 machineCode/clientVersion
                request.projectName = project.getName();
                request.recentCommits = recentCommits;
                request.changes = Collections.singletonList(changeSummary);
                request.commitLogFormat = commitLogFormat;
                try {
                    generatedMessage = GenerateApiClient.generateGitCommitLog(request);
                } catch (Exception exception) {
                    throw new RuntimeException(exception.getMessage(), exception);
                }
                if (generatedMessage == null || generatedMessage.trim().isEmpty()) {
                    throw new IllegalStateException("生成结果为空");
                }
                if (generatedMessage.startsWith("生成失败：")) {
                    throw new IllegalStateException(generatedMessage);
                }
                generatedMessage = normalizeGeneratedMessage(generatedMessage);
                if (generatedMessage.isEmpty()) {
                    throw new IllegalStateException("生成结果为空");
                }
                indicator.setFraction(1.0);
            }

            @Override
            public void onSuccess() {
                if (!project.isDisposed()) {
                    target.setCommitMessage(generatedMessage);
                }
            }

            @Override
            public void onThrowable(@NotNull Throwable error) {
                if (!project.isDisposed()) {
                    String message = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                    Messages.showErrorDialog(project, "Git 提交日志生成失败：" + message, "CodeDiary");
                }
            }

            @Override
            public void onFinished() {
                generatingProjects.remove(project);
                updatePresentation(
                    presentation,
                    false,
                    !project.isDisposed() && target.canWriteMessage() && target.hasIncludedFiles()
                );
            }
        });
    }

    private static void updatePresentation(Presentation presentation, boolean generating, boolean enabled) {
        // 2025.3 中 update() 会被频繁调用，每次都 setIcon 会导致 AnimatedIcon 被反复重置，
        // 动画无法启动。只在状态变化时才 setIcon：
        // - 进入 loading 时创建独立的 AnimatedIcon 实例（共享单例的 Animator 会绑定错位）
        // - 离开 loading 时恢复为 ACTION_ICON
        if (generating) {
            if (!(presentation.getIcon() instanceof AnimatedIcon)) {
                presentation.setIcon(new AnimatedIcon.Default());
            }
        } else {
            if (presentation.getIcon() != ACTION_ICON) {
                presentation.setIcon(ACTION_ICON);
            }
        }
        presentation.setText(generating ? GENERATING_TEXT : ACTION_TEXT);
        presentation.setDescription(generating ? GENERATING_TEXT : "根据已选择的代码变更生成 Git 提交日志");
        // loading 时必须保持 enabled=true：IntelliJ 对禁用的 action 不重绘 icon 动画，
        // 只画一次静态灰图，导致 AnimatedIcon 无法播放。
        // 重复点击由 actionPerformed 中的 generatingProjects.add() 防止。
        presentation.setEnabled(generating || enabled);
    }

    private static CommitTarget resolveCommitTarget(AnActionEvent e) {
        CommitMessageI messageControl = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL);
        CommitWorkflowUi workflowUi = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI);
        List<Change> changes = new ArrayList<>();
        List<FilePath> unversionedFiles = new ArrayList<>();

        Refreshable refreshable = e.getData(Refreshable.PANEL_KEY);

        // 2025.3 模块化类加载器隔离导致 instanceof AbstractCommitWorkflowHandler 可能返回 false，
        // 因此优先使用 COMMIT_WORKFLOW_UI 接口，避免依赖具体实现类。
        if (workflowUi != null) {
            changes.addAll(workflowUi.getIncludedChanges());
            unversionedFiles.addAll(workflowUi.getIncludedUnversionedFiles());

            // 通过 CommitWorkflowUi 获取消息输入框（用于后续回填）
            if (messageControl == null) {
                CommitMessageUi commitMessageUi = workflowUi.getCommitMessageUi();
                if (commitMessageUi instanceof CommitMessageI) {
                    messageControl = (CommitMessageI) commitMessageUi;
                }
            }
        } else if (refreshable instanceof CheckinProjectPanel) {
            // 回退：通过 PANEL_KEY 获取 CheckinProjectPanel
            CheckinProjectPanel panel = (CheckinProjectPanel) refreshable;
            changes.addAll(panel.getSelectedChanges());
            if (messageControl == null) {
                messageControl = panel;
            }
        } else {
            Change[] contextChanges = e.getData(VcsDataKeys.CHANGES);
            if (contextChanges != null) changes.addAll(Arrays.asList(contextChanges));
        }
        return new CommitTarget(messageControl, workflowUi, changes, unversionedFiles);
    }

    static String normalizeGeneratedMessage(String message) {
        String normalized = message != null ? message.trim() : "";
        if (!normalized.startsWith("```")) return normalized;
        int firstLineEnd = normalized.indexOf('\n');
        if (firstLineEnd < 0) return normalized;
        normalized = normalized.substring(firstLineEnd + 1);
        int closingFence = normalized.lastIndexOf("```");
        if (closingFence >= 0 && normalized.substring(closingFence + 3).trim().isEmpty()) {
            normalized = normalized.substring(0, closingFence);
        }
        return normalized.trim();
    }

    private static final class CommitTarget {
        private final CommitMessageI messageControl;
        private final CommitWorkflowUi workflowUi;
        private final List<Change> changes;
        private final List<FilePath> unversionedFiles;

        private CommitTarget(
            CommitMessageI messageControl,
            CommitWorkflowUi workflowUi,
            List<Change> changes,
            List<FilePath> unversionedFiles
        ) {
            this.messageControl = messageControl;
            this.workflowUi = workflowUi;
            this.changes = changes;
            this.unversionedFiles = unversionedFiles;
        }

        private boolean hasIncludedFiles() {
            return !changes.isEmpty() || !unversionedFiles.isEmpty();
        }

        private boolean canWriteMessage() {
            return messageControl != null || workflowUi != null;
        }

        private void setCommitMessage(String message) {
            if (messageControl != null) {
                messageControl.setCommitMessage(message);
            } else if (workflowUi != null) {
                // 2025.3 中通过 CommitWorkflowUi 回填消息，避免依赖 AbstractCommitWorkflowHandler
                CommitMessageUi commitMessageUi = workflowUi.getCommitMessageUi();
                if (commitMessageUi != null) {
                    commitMessageUi.setText(message);
                }
            }
        }
    }
}
