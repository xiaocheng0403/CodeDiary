# CodeDiary IDEA 插件构建与安装指南

本文档记录在 Windows 11 环境下，从源码编译、打包到安装 CodeDiary 插件的完整流程。

> 适用场景：插件改为「用户配置 AI 直连」后，使用本机 IDEA 作为编译目标，**不下载** JetBrains 官方 SDK（避免 644MB 大文件下载中断）。
>
> **统一执行要求：每次编译、打包或更新插件版本号之前，都必须先阅读并引用本文档，按照本文档记录的环境、命令和版本号规则执行。**

---

## 一、环境要求

| 项 | 版本 | 说明 |
|---|------|------|
| 操作系统 | Windows 11 | 已在 Win11 IoT Enterprise LTSC 2024 验证 |
| JDK | **21**（必须） | 本机 IDEA 2025.3.6 的 jar 是 Java 21 编译，**JDK 17 及以下无法读取** |
| 本机 IDEA | **2025.3.6（build 253）** | 用作编译目标和运行目标 |
| Gradle Wrapper | 8.10 | 项目 `gradle/wrapper/gradle-wrapper.properties` 已固定 |
| IntelliJ Platform Gradle Plugin | 2.2.1 | 项目 `build.gradle.kts` 已固定 |
| 代理 | Clash Verge（可选） | 监听 `127.0.0.1:7897`，用于访问 jetbrains.com 元数据 |

### 本机路径（按需修改）

```
JDK 21:        D:\Softwares\JDK\jdk-21.0.9
IDEA 2025.3.6: D:\Softwares\IDEA\IntelliJ IDEA 2025.3.6
项目根目录:     D:\Softwares\CodeDiary\code-diary-plugin-idea
```

> ⚠️ 如果你的路径不同，需要同步修改：
> - `build.gradle.kts` 中 `local("...")` 和 `compileOnly(files("..."))` 两处路径
> - 下文 CMD 命令中的 `JAVA_HOME`

---

## 二、编译

### 2.1 什么时候需要代理（**不是每次都要**）

| 场景 | 是否需要代理 |
|------|------------|
| **首次构建**（拉取插件元数据） | ✅ 必须 |
| **清理 `~/.gradle/caches` 后重建** | ✅ 必须 |
| **升级插件版本 / 依赖版本** | ⚠️ 可能要 |
| **日常改代码后 `compileJava` / `buildPlugin`** | ❌ 不需要（已缓存） |

**原因**：2.x 插件初始化时会访问 `https://www.jetbrains.com/updates/updates.xml` 拉产品版本元数据，**该域名在国内无法直连**。但**下载一次后会被 Gradle 缓存**，后续构建不再访问。

#### 需要代理时的操作

1. 启动 Clash Verge，确认监听在 `127.0.0.1:7897`
2. 编辑项目根目录 `gradle.properties`，**取消下面 4 行注释**：
   ```properties
   systemProp.http.proxyHost=127.0.0.1
   systemProp.http.proxyPort=7897
   systemProp.https.proxyHost=127.0.0.1
   systemProp.https.proxyPort=7897
   ```
3. 跑 `gradlew.bat compileJava`，构建成功后再把这 4 行**注释回去**（避免日常构建走代理拖慢速度）

> 如果你的代理端口不是 7897，请同步修改端口号。

### 2.2 执行编译

打开 **CMD**（不是 PowerShell），**单行复制粘贴执行**：

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat compileJava
```

**说明**：
- `chcp 65001`：把 CMD 切到 UTF-8 代码页，避免中文乱码
- `cd /d`：切换到项目目录（`/d` 允许跨盘符切换）
- `set JAVA_HOME=...`：只在当前 CMD 窗口生效，重开窗口需重新执行本行
- `&&`：前一个命令成功才执行下一个
- **注意 `set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&&` 末尾不要有空格**，否则空格会被带入变量值
- `gradlew.bat`：CMD 直接写名字即可，不需要 `./`

**预期结果**：

```
BUILD SUCCESSFUL in XXs
```

可能出现 **1 个无害警告**（不影响编译产物）：

```
警告: [removal] ContentFactory 中的 SERVICE 已过时, 且标记为待删除
```

---

## 三、打包

编译通过后，**单行复制粘贴执行**：

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat buildPlugin
```

**产物位置**：

```
D:\Softwares\CodeDiary\code-diary-plugin-idea\build\distributions\CodeDiary-26.12.29.2.zip
```

版本号 `26.12.29.2` 来自 `build.gradle.kts` 第 8 行的 `version` 字段。

**产物内容**：包含插件自身代码、资源及 JGit 等第三方依赖，不包含 IDEA 平台 jar。

---

## 四、安装到本机 IDEA

### 4.1 安装 zip 包

1. 打开本机 IDEA 2025.3.6
2. `File → Settings → Plugins`
3. 点右上角 **⚙️ 齿轮图标** → `Install Plugin from Disk...`
4. 选择 `CodeDiary-26.12.29.2.zip`
5. 点 **Restart IDE** 重启

### 4.2 配置 AI 服务（**首次必配**）

重启后：

1. `File → Settings → Tools → CodeDiary`
2. 按你的 AI 服务商填入以下四项：

#### 方案 1：Kimi for Coding（推荐，Anthropic 协议）

| 字段 | 值 |
|------|---|
| AI 协议 | `Anthropic Messages` |
| 请求地址 | `https://api.kimi.com/coding` |
| API Key | 你的 Kimi API Key |
| 模型名 | `kimi-k2-0905-preview` |

插件会自动把 URL 补全为 `https://api.kimi.com/coding/v1/messages`。

#### 方案 2：DeepSeek（OpenAI 协议）

| 字段 | 值 |
|------|---|
| AI 协议 | `OpenAI Chat Completions` |
| 请求地址 | `https://api.deepseek.com` |
| API Key | 你的 DeepSeek API Key |
| 模型名 | `deepseek-chat` |

插件会自动把 URL 补全为 `https://api.deepseek.com/v1/chat/completions`。

#### 方案 3：其他厂商

- **Claude 官方**：协议选 Anthropic，URL `https://api.anthropic.com`
- **通义千问**：协议选 OpenAI，URL `https://dashscope.aliyuncs.com/compatible-mode`
- **Moonshot**：协议选 OpenAI，URL `https://api.moonshot.cn`
- **OpenAI 官方**：协议选 OpenAI，URL `https://api.openai.com`

> **URL 填写规则**：
> - 只填 base URL（不带末尾路径），插件按协议自动追加 `/v1/messages` 或 `/v1/chat/completions`
> - 如果你填的 URL 已包含 `/v1/messages` 或 `/chat/completions`，插件不会重复追加
> - API Key 通过 IntelliJ **PasswordSafe** 加密存储，不会明文写入 `codeDiary.xml`

3. 点 **Apply → OK** 保存

---

## 五、功能验证

### 5.1 验证日报生成

1. 在 IDEA 中打开一个有 Git 提交记录的项目
2. 点击右侧工具栏 **CodeDiary** 图标，打开工具窗口
3. 选择时间范围（默认"今天"）
4. 勾选需要纳入日报的提交记录
5. 点 **生成** 按钮
6. 等待 AI 返回（约 10~60 秒），查看弹窗中的日报内容

### 5.2 验证 Git 提交日志生成

1. 在 IDEA 中修改几个文件
2. 打开 **Commit 面板**（`Alt + 0` 或 `View → Tool Windows → Commit`）
3. 勾选要提交的文件
4. 点 Commit 消息框工具栏上的 **CodeDiary 图标**（蓝色圆形）
5. 等待 AI 返回，提交消息自动回填到输入框

### 5.3 配置不完整时的行为

如果你**没配置 AI** 就点"生成"，插件会弹窗提示：
> 尚未配置 AI 服务，是否前往设置？

点 **Yes** 自动跳转到 `Settings → Tools → CodeDiary`。

---

## 六、常见问题排查

### 6.1 编译报"找不到符号 JBUI/JBFont/AllIcons"

**原因**：JDK 版本不对。本机 IDEA 2025.3.6 的 jar 是 Java 21 编译（class major 65），JDK 17 及以下读不了。

**解决**：确认 `JAVA_HOME` 指向 **JDK 21**，单行执行：

```cmd
set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& java -version
```

应显示 `java version "21.0.9"` 或更高。

### 6.2 编译报"找不到符号 AbstractCommitWorkflowHandler / IdeaTextPatchBuilder"

**原因**：这些 VCS 类在 `lib/modules/intellij.platform.vcs.impl.jar` 里，2.x 插件默认不加载。

**解决**：确认 `build.gradle.kts` 的 `dependencies` 块包含：

```kotlin
compileOnly(files("D:/Softwares/IDEA/IntelliJ IDEA 2025.3.6/lib/modules/intellij.platform.vcs.impl.jar"))
```

### 6.3 插件初始化失败 `Could not get resource 'https://www.jetbrains.com/updates/updates.xml'`

**原因**：jetbrains.com 在国内无法直连。

**解决**：
1. 启动 Clash Verge，确认监听在 `127.0.0.1:7897`
2. 检查项目根目录 `gradle.properties` 是否配置了代理（见第 2.1 节）
3. 如果代理端口不是 7897，改 `gradle.properties` 中端口号

### 6.4 CMD 控制台中文乱码

**原因**：CMD 默认 GBK，但 Gradle 输出是 UTF-8。

**解决**：每次开新 CMD 窗口后先执行：

```cmd
chcp 65001
```

如果还是乱码，确认 `gradle.properties` 包含：

```properties
org.gradle.jvmargs=-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8
```

### 6.5 javac 警告"编码 GBK 的不可映射字符"

**原因**：`.java` 源文件是 UTF-8，但 javac 默认用 GBK 读。

**解决**：`build.gradle.kts` 已配置：

```kotlin
withType<JavaCompile> {
    options.encoding = "UTF-8"
}
```

不要删除这一行。

### 6.6 AI 调用报"连接超时"或"HTTP 401"

- **超时**：检查 `Settings → CodeDiary` 中的 URL 是否正确（只填 base URL，不要填完整路径）
- **401**：API Key 错误，重新粘贴；注意 Key 前后不要有空格
- **404**：URL 填错或协议选错。Anthropic 协议要求服务支持 `/v1/messages`，OpenAI 协议要求支持 `/v1/chat/completions`

### 6.7 打包报 `buildSearchableOptions FAILED ... -javaagent failed`

**原因**：`buildSearchableOptions` 任务会启动沙箱 IDE 生成 Settings 搜索索引，与本机 JBR 21 的 `-javaagent` 机制不兼容。

**解决**：`build.gradle.kts` 已禁用此任务：

```kotlin
tasks {
    buildSearchableOptions {
        enabled = false
    }
}
```

不要删除这段配置。此任务对插件功能非必需，只影响 Settings 搜索友好度。

### 6.8 AI 返回为空、提示截断或格式混乱

- 生成阶段插件内置了「400 超上限自动回落 → 长度截断自动提额重生成 → 到顶后自动续写接力（最多续写 4 轮、全程 HTTP 请求最多 10 次）」机制：单次响应没写完时会自动继续请求补全，因此复杂大 diff 可能耗时 30~120 秒以上，属正常现象，请等待 loading 结束。
- 若生成日志里出现 `进入续写接力模式` 或 `达到最大续写轮数`，表示模型单次输出额度不足以一次写完，插件正在自动分段续写；续写完成后会自动回填到提交框/日报。
- 换一个模型试试（例如 Kimi 换 `kimi-k2-turbo-preview`）
- 在 CodeDiary 工具窗口的齿轮配置里，调整"日报格式"模板和"其他补充内容"
- 在 `idea.log` 中搜 `CodeDiary` 关键字查看各阶段（`首次` / `提额重试` / `续写1`…）的 AI 调用日志（`Help → Show Log in Explorer`）

---

## 七、卸载与清理

### 7.1 卸载插件

`File → Settings → Plugins` → 找到 CodeDiary → 右键 → `Uninstall` → 重启 IDEA。

### 7.2 清理本地配置

插件配置（不含 API Key）保存在：

```
C:\Users\GrayHunter\AppData\Roaming\JetBrains\IntelliJIdea2025.3\options\codeDiary.xml
```

API Key 保存在 IntelliJ PasswordSafe（Windows 凭据管理器），删除方式：

```
控制面板 → 用户帐户 → 凭据管理器 → Windows 凭据 → 找到 "CodeDiary/fun.xuewei.codediary.ai" 删除
```

### 7.3 清理 Gradle 缓存（可选）

如果编译出现诡异问题，可清理缓存后重试，**单行执行**：

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop && rmdir /s /q "C:\Users\GrayHunter\.gradle\caches"
```

下次编译会重新下载所需依赖（**不会**重新下载 ideaIC，因为用的是本机 IDEA）。

### 7.4 清理开发过程产生的临时文件

排查问题或日常开发时，会在以下位置产生临时文件，**不影响插件功能，可定期清理释放磁盘空间**。

#### 7.4.1 清理项目 build 目录（Gradle 构建产物）

包含编译中间产物、打包 zip、沙箱 IDE 等，**删除后下次构建会重新生成**：

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop && rmdir /s /q build
```

> ⚠️ 注意：`build\distributions\` 下的打包 zip 也会被删除，**如有需要请先备份**。

#### 7.4.2 清理排查问题时在 /tmp 下创建的临时目录

开发过程中排查问题（如解 jar 验证类、解压 zip 验证 plugin.xml 等）会在 `/tmp` 下创建临时目录，例如：

```
/tmp/vcs-keys/          解出 VcsDataKeys.class 验证常量
/tmp/checkin-panel/     解出 CheckinProjectPanel.class 验证接口
/tmp/zip-verify/        解压打包 zip 验证 plugin.xml
/tmp/jar-check/         解出 JBUI.class 验证 class 文件版本
... 等
```

**Windows 下 `/tmp` 实际对应 `C:\Users\GrayHunter\AppData\Local\Temp`**，可用 CMD 清理：

```cmd
rmdir /s /q "C:\Users\GrayHunter\AppData\Local\Temp\vcs-keys" "C:\Users\GrayHunter\AppData\Local\Temp\checkin-panel" "C:\Users\GrayHunter\AppData\Local\Temp\zip-verify" "C:\Users\GrayHunter\AppData\Local\Temp\jar-check"
```

> 💡 提示：这些临时目录名不固定（取决于排查时创建的名字），**最简单的方式是直接清空整个 Temp 目录**（⚠️ 会影响其他程序的临时文件，谨慎操作）：
>
> ```cmd
> :: 谨慎！会删除所有程序的临时文件，建议先关闭其他应用
> del /q /f /s "C:\Users\GrayHunter\AppData\Local\Temp\*.*" && for /d %d in ("C:\Users\GrayHunter\AppData\Local\Temp\*") do rmdir /s /q "%d"
> ```
>
> 或者**只删除本次排查创建的目录**（按实际名字替换）。

#### 7.4.3 清理沙箱 IDE 配置（可选）

沙箱 IDE 的配置目录在 `build\idea-sandbox\`，**删除后下次 `runIde` 会重新初始化一个干净的沙箱**：

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop && rmdir /s /q build\idea-sandbox
```

> ⚠️ 注意：沙箱中填写的 AI 配置（URL/Key/Model）也会被清除，**下次启动沙箱需要重新填写**。

---

## 八、后续维护建议

### 8.1 修改业务代码后重新打包

**单行复制粘贴执行**：

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat clean buildPlugin
```

然后在 IDEA 中卸载旧版本插件 → 重启 → 安装新 zip → 重启。

### 8.2 更新版本号

每次更新版本号、编译或打包前，都必须先阅读并引用本文档。需要生成新的安装包时，应更新版本号，避免不同批次的产物无法区分。

修改 `build.gradle.kts` 第 8 行：

```kotlin
version = "26.12.29.2"  // 修改为本次要发布的新版本号
```

版本号日常采用 `YY.MM.DD[.N]` 格式；需要标记当天最终版本时，采用 `YY.MM.DD-final` 格式。规则如下：

1. `YY.MM.DD` 表示构建日期，例如 `26.12.14` 表示 2026 年 12 月 14 日。
2. 当天首个发布版本使用 `YY.MM.DD`；同一天再次发布时，依次追加修订号 `.1`、`.2`、`.3`。
3. 当天开发收尾并生成最终安装包时，使用 `YY.MM.DD-final`，例如当天收尾版本可命名为 `26.12.29-final`。
4. 跨日期发布时使用新日期，并从当天首个版本重新开始，不延续前一日的修订号或最终版本标识。
5. 更新版本号后，必须同步更新本文档中的产物文件名、版本说明和相关示例，再按照本文档命令执行编译与打包。

打包产物文件名会自动跟随。

### 8.3 沙箱调试（可选）

不打包，直接在一个**隔离的沙箱 IDE** 中测试插件，**单行执行**：

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat runIde
```

会启动一个新的 IDEA 2025.3.6 实例（配置与本机隔离），插件已自动安装。

沙箱配置目录：`code-diary-plugin-idea\build\idea-sandbox\`

### 8.4 未来想分发到旧版本 IDE

当前配置只能生成兼容 **2025.3+** 的插件（因为编译目标是 Java 21 字节码）。

如果要分发给使用 2021.3 ~ 2024.x 的用户，需要：

1. 把 `build.gradle.kts` 中的 `local(...)` 改回 `create("IC", "2021.3.3")` 或对应版本
2. 把 `sourceCompatibility / targetCompatibility` 改回 `11`
3. 把 `sinceBuild` 改回 `213`
4. 让 Gradle 下载对应版本的 SDK（需要代理 + 稳定网络）

---

## 九、命令速查表

以下命令都是 **Windows CMD 单行可直接执行**（复制粘贴即可），**先打开 CMD 再粘贴**。

### 编译

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat compileJava
```

### 打包

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat buildPlugin
```

### 清理后重新打包

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat clean buildPlugin
```

### 沙箱调试

```cmd
chcp 65001 && cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat runIde
```

### 验证 JDK 版本

```cmd
set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& java -version
```

### 清理 Gradle 缓存（排查诡异问题）

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop && rmdir /s /q "C:\Users\GrayHunter\.gradle\caches"
```

### 停止所有 Gradle daemon

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop
```

### 清理项目 build 目录（构建产物 + 沙箱）

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop && rmdir /s /q build
```

### 清理沙箱 IDE 配置

```cmd
cd /d D:\Softwares\CodeDiary\code-diary-plugin-idea && set JAVA_HOME=D:\Softwares\JDK\jdk-21.0.9&& gradlew.bat --stop && rmdir /s /q build\idea-sandbox
```

### 清理排查问题时创建的 /tmp 临时目录（按实际名字替换）

```cmd
rmdir /s /q "C:\Users\GrayHunter\AppData\Local\Temp\vcs-keys" "C:\Users\GrayHunter\AppData\Local\Temp\checkin-panel" "C:\Users\GrayHunter\AppData\Local\Temp\zip-verify"
```

> **注意事项**：
> - 所有命令都在 **CMD** 中执行，不要在 PowerShell 中执行（PowerShell 的 `set` 语法不同）
> - `set JAVA_HOME=...&&` 末尾**不要留空格**，否则空格会进入变量值
> - `set JAVA_HOME` 只在当前 CMD 窗口生效，重开窗口需要重新执行
> - 路径含空格时（如 `IntelliJ IDEA 2025.3.6`），只在 `cd` 命令中用双引号包裹，本表已避开此类路径
> - 清理 `build` 目录会同时删除打包 zip 和沙箱配置，**操作前请确认已备份需要的产物**

---

## 十、参考文档

- [IntelliJ Platform Gradle Plugin 2.x 官方文档](https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html)
- [IntelliJ Platform SDK 开发指南](https://plugins.jetbrains.com/docs/intellij/welcome.html)
- [Anthropic Messages API](https://docs.anthropic.com/en/api/messages)
- [OpenAI Chat Completions API](https://platform.openai.com/docs/api-reference/chat)

---

**文档版本**：2026-12-29
**对应插件版本**：26.12.29.2
