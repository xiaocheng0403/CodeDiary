plugins {
    id("java")
    // IntelliJ Platform Gradle Plugin 2.x：支持 2025.3 的新版模块化 jar 结构
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

group = "fun.xuewei"
version = "26.12.02.1"

repositories {
    // 优先走阿里云镜像，国内访问快且稳定，避免每次下载依赖都卡顿
    maven { url = uri("https://maven.aliyun.com/repository/public") }
    // 保留 mavenCentral 作为兜底（阿里云没有的小众依赖会回退到这里）
    mavenCentral()
    // 2.x 必须显式声明 IntelliJ Platform 相关仓库
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // 使用本机 IDEA 2025.3.6 作为编译目标和沙箱 IDE，避免下载 644MB 的 ideaIC-2021.3.3.zip
        local("D:/Softwares/IDEA/IntelliJ IDEA 2025.3.6")
        // 沙箱不需要 git4idea 等额外插件
    }

    // 2.x 插件默认不会把 lib/modules/*.jar 加入 classpath，
    // 但 AbstractCommitWorkflowHandler / IdeaTextPatchBuilder / UnifiedDiffWriter 等 VCS 类都在这个 jar 里，必须显式引入
    implementation(files("D:/Softwares/IDEA/IntelliJ IDEA 2025.3.6/lib/modules/intellij.platform.vcs.impl.jar"))

    // 排除 JGit 自带的 slf4j，避免与 IDEA 平台的 SLF4J 类加载冲突
    implementation("org.eclipse.jgit:org.eclipse.jgit:6.7.0.202309050840-r") {
        exclude(group = "org.slf4j")
    }
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

intellijPlatform {
    pluginConfiguration {
        // 2.x 把 sinceBuild/untilBuild 嵌套在 ideaVersion 块中
        ideaVersion {
            // 编译目标改为 JDK 17 字节码，最早可运行版本为 JBR 17 起步的 IDE（2022.2+）
            // 本机编译目标是 253（2025.3），sinceBuild 与之对齐，避免误装到旧版本导致 NoClassDefFoundError
            sinceBuild.set("253")
            untilBuild.set("253.*")
        }
    }
}

tasks {
    // 本机 IDEA 2025.3.6 用 JBR 21，app.jar 内 class 文件为 Java 21（major 65）
    // 必须用 JDK 21 编译，且 target 设为 21，否则 javac 17 无法读取 Java 21 的 class
    withType<JavaCompile> {
        sourceCompatibility = "21"
        targetCompatibility = "21"
        // 显式指定源文件编码为 UTF-8，避免 Windows 下 javac 默认用 GBK 读取中文注释报"不可映射字符"
        options.encoding = "UTF-8"
    }

    test {
        useJUnitPlatform()
    }

    // buildSearchableOptions 会启动一个沙箱 IDE 生成 Settings 搜索索引，
    // 与本机 JBR 21 的 -javaagent 机制不兼容，且对插件功能非必需，直接禁用
    buildSearchableOptions {
        enabled = false
    }

    signPlugin {
        certificateChain.set(System.getenv("CERTIFICATE_CHAIN"))
        privateKey.set(System.getenv("PRIVATE_KEY"))
        password.set(System.getenv("PRIVATE_KEY_PASSWORD"))
    }

    publishPlugin {
        token.set(System.getenv("PUBLISH_TOKEN"))
    }
}
