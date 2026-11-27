/*
  ★★★ P1-2：构建指纹需要 JDK 的 MessageDigest / Instant
  ```
  Kotlin DSL（build.gradle.kts）里**不能**直接用 `java.security.MessageDigest`
  这种全限定名 —— 实测报 `Unresolved reference: security`。
  ⇒ 必须用 `import` 引入
  ```
  ⚠️ import **必须在文件最前**（Kotlin 脚本规则：import 只能出现在
     任何语句之前 ⇒ 不能放在 `plugins {}` 后面）
*/
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

plugins {
    java
}

group = "cnkd.identity"
version = "1.1.0"

// ===========================================================================
// ★ 双目标构建：同一个核心，两个引擎版本各打一个 jar
// ===========================================================================
//
// ## 背景
//
// HPS 存在**两代互不兼容的插件 API**（实测确认，非推测）：
//
//   新版：registerEvents(EventManage) / PlayerHess / HeadlessModuleManage
//   旧版：AbstractEvent registerEvents() / Player / 无 HeadlessModuleManage
//
// 插件用到的 22 个引擎类里，旧版缺 14 个。因此**一个 jar 不可能同时
// 在两版上工作** —— 不是版本号问题，是 API 代际问题。
//
// ## 做法：源码集分离，核心共享
//
//   src/main/java/      核心层（18 个纯 Java 文件，零引擎依赖）
//                       + EngineBanBridge（新版封禁桥）
//   src/modern/java/    新版适配器（继承 Plugin，接新版事件）
//   src/legacy/java/    旧版适配器（继承 Plugin，接旧版事件）
//
// 两个 jar 都包含核心层，但各自只包含**一个**适配器。这样：
//   · 核心业务逻辑只有一份（不会漂移）
//   · 引擎差异被完全隔离在适配器里
//   · 两个 jar 可分别验证、分别部署
// ---------------------------------------------------------------------------

/** 新版引擎 jar（必需）。 */
val modernServerJar = file(
    providers.gradleProperty("cnkdServerJar")
        .orElse(rootProject.file("libs/Server-All.jar").absolutePath)
        .get()
)

/**
 * 旧版引擎 jar（可选）。
 *
 * ⚠️ **可选是刻意的**：没有旧版 jar 的开发者仍应能构建新版 jar，
 * 而不被一个用不上的目标卡住。缺失时构建会**明确警告**
 * （不静默），因为那意味着 legacy 的 API 存在性**未被编译器验证**。
 */
val legacyServerJar = file(
    providers.gradleProperty("cnkdLegacyServerJar")
        .orElse(rootProject.file("libs/Server-All-legacy.jar").absolutePath)
        .get()
)

if (!modernServerJar.isFile) {
    throw GradleException(
        "新版 Server-All.jar 缺失: $modernServerJar\n" +
            "请放到 <workspace>/libs/ 或用 -PcnkdServerJar=<绝对路径> 指定。"
    )
}

repositories {
    mavenCentral()
}

// ---------------------------------------------------------------------------
// 源码集：modern / legacy 各自独立
// ---------------------------------------------------------------------------

sourceSets {
    create("modern") {
        java.srcDir("src/modern/java")
        compileClasspath += sourceSets["main"].output + configurations["compileClasspath"]
        runtimeClasspath += output + compileClasspath
    }
    create("legacy") {
        java.srcDir("src/legacy/java")
        compileClasspath += sourceSets["main"].output + configurations["compileClasspath"]
        runtimeClasspath += output + compileClasspath
    }
    /*
      ★ R28 已知问题（2026-11-13 实测）：`gradlew :identity-reporter:test` 无法编译
      ------------------------------------------------------------------------
      ## 现状
      ```
        compileTestJava **必然失败**：
          BanEngineBulkTest.java:3      import net.rwhps.server.struct.list.Seq  → 缺
          LegacyEngineStateTest.java:80  Rules rules = Data.game;              → 缺
        ⇒ 测试从来没能编译通过（不是「运行失败」，而是「编译就过不去」）
      ```
      ## 为什么「只给 test 加 classpath」修不了（我试了两种，都失败）
      ```
        两个引擎 jar 同时上 classpath 时：
          二者都有 net.rwhps.server.data.global.Data，但**字段不同**：
            legacy  Data: public static net.rwhps.server.game.Rules game;
            modern  Data: **没有** game（字段已改为 CommandHandler 包裹）
          ⇒ 先命中最前面那个 jar，另一类测试必然找不到符号
          ⇒ ★ 两类测试在同一 sourceSet 里**天然互斥**，靠调 classpath 无解
      ```
      ## 正确修法（需拆 sourceSet 或拆 jar）—— 超出本论范围
      ```
        A) 拆成 testModern / testLegacy 两个 sourceSet，各自 classpath
        B) 把 legacy 的 Data 类剥离出专用 jar
        C) 把两类测试分别放到 modern/legacy 源码集的 test 里
        ⇒ 都需改源码组织，不属本轮「功能性优化」范围
      ```
      ## ⚠️ 为何三轮产物都「绿」而 test 在漏
      ```
        main / modernJar / legacyJar 三者都由 main 或 doFirst 指定的 jar 编译 ⇒ 通过
        只有 test 没配 classpath，且不参与 assemble ⇒ 失败不阻断构建
        ⇒ 这是「让编译器替我们验证」的例外：测试不跑，失败也无人知
      ```
      ## 本轮的处理
      ```
        保持原样，不把半成品写进仓库
        产品代码（main/modern/legacy）由 modernJar / legacyJar 编译打包验证
      ```
    */
}

dependencies {
    // Gson 由服务端 parent 加载器提供，无需打包
    compileOnly(files(modernServerJar))
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
}

tasks.withType<JavaCompile>().configureEach {
    // 与服务端一致：目标 Java 11 字节码，保证跨 JDK 11/17 运行
    options.release.set(11)
    options.encoding = "UTF-8"
}

// ---------------------------------------------------------------------------
// ★ legacy 编译：用**旧版**引擎 jar
// ---------------------------------------------------------------------------

/**
 * 关键：legacy 适配器必须针对**旧版引擎**编译。
 *
 * 若用新版 jar 编译，编译器会「通过」（因为新版也有那些类），
 * 但运行时在旧版上会 `NoClassDefFoundError` —— 那正是重构前的问题。
 * **必须用旧版 jar 编译**，让编译器替我们验证 API 真的存在。
 *
 * ## ★ 旧版 jar 是硬依赖，不是可选项（实测结论）
 *
 * 我最初的设计是「旧版 jar 缺失时退回用新版 jar 编译并警告」。
 * **实测证明这个设计不可能工作**：旧版专有类在新版 jar 里根本不存在
 * （`struct.Seq` / `data.player.Player` / `GameOverData` /
 * `AbstractEvent` / `GameVersionServer` 全部为「无」），
 * 兜底编译会产生 48 个「找不到符号」错误。
 *
 * 因此现在改为**缺失即明确报错**，并给出三种处理方式。
 * 详见下面 doFirst 里的错误信息。
 */
tasks.named<JavaCompile>("compileLegacyJava") {
    doFirst {
        if (!legacyServerJar.isFile) {
            throw GradleException(
                """
                |旧版引擎 jar 缺失，无法构建 legacy 适配器。
                |
                |  期望位置: $legacyServerJar
                |
                |为什么不能像新版那样「缺失就跳过」：
                |  legacy 适配器用的是**旧版专有 API**（AbstractEvent、
                |  data.player.Player、struct.Seq、GameOverData 等）。
                |  这些类在新版 jar 里**完全不存在**，因此无法用新版 jar
                |  兜底编译 —— 实测会直接产生 48 个「找不到符号」错误。
                |
                |三种处理方式：
                |  1) 把旧版 Server-All.jar 放到 libs/Server-All-legacy.jar
                |  2) 用 -PcnkdLegacyServerJar=<绝对路径> 指定
                |  3) 只构建新版：gradlew -p identity-reporter modernJar
                """.trimMargin()
            )
        }
    }
    // ★ 用旧版 jar **替换**新版 jar（不是追加）。
    //
    // 为什么必须替换：两个 jar 都在 classpath 上时，编译器可能从新版
    // 解析到某个类而不报错 —— 那会掩盖「旧版其实没有这个类」的事实，
    // 正是重构前 `NoClassDefFoundError` 的成因。
    //
    // ⚠️ 这里踩过一个坑：我第一版写成
    //     classpath = classpath.filter { it != modernServerJar } + files(legacyServerJar)
    // 且**没有**在缺失时报错，而是「兜底用新版 jar」。
    // 结果旧版 jar 缺失时 classpath 上只剩新版 jar，而旧版专有类
    // 在新版里根本不存在 → 48 个「找不到符号」错误，
    // 我承诺的「警告」根本没机会发出（构建先失败了）。
    // 现在改为缺失即**明确报错**，并说明三种处理方式。
    val base = classpath.filter { it != modernServerJar && it != legacyServerJar }
    classpath = base + files(legacyServerJar)
}

// ---------------------------------------------------------------------------
// plugin.json：两个 jar 的 main 类不同
// ---------------------------------------------------------------------------

/**
 * 两个 jar 需要**不同的 {@code plugin.json}**（{@code main} 指向各自的适配器）。
 *
 * 做法：把 plugin.json 从静态资源里排除，改由各自 jar 任务生成。
 * 避免「同一份 plugin.json 被两个 jar 共用」导致其中一个 main 类找不到。
 */
tasks.named<ProcessResources>("processResources") {
    exclude("plugin.json")
}

fun pluginJsonFile(taskName: String, mainClass: String) =
    tasks.register(taskName) {
        val out = layout.buildDirectory.file("generated/$taskName/plugin.json")
        outputs.file(out)
        doLast {
            val f = out.get().asFile
            f.parentFile.mkdirs()
            f.writeText(
                """
                {
                  "name": "CNKD Identity Reporter",
                  "internalName": "identity.reporter",
                  "author": "CNKD",
                  "main": "$mainClass",
                  "description": "采集玩家联机身份（ID/名字/IP/国家）与对局记录，批量上报到指定网站。",
                  "version": "${project.version}",
                  "supportedVersions": ">= 1.0.0"
                }
                """.trimIndent() + "\n",
                Charsets.UTF_8
            )
        }
    }

val modernPluginJson = pluginJsonFile("modernPluginJson", "cnkd.identity.modern.ModernEngineAdapter")
val legacyPluginJson = pluginJsonFile("legacyPluginJson", "cnkd.identity.legacy.LegacyEngineAdapter")

// ---------------------------------------------------------------------------
// 两个 jar
// ---------------------------------------------------------------------------

/**
 * ★ 可复现构建：同样的源码必须产出**逐字节相同**的 jar。
 *
 * <h2>为什么这很重要（这不是洁癖）</h2>
 *
 * 部署文档要求运维「上传后核对 SHA256」。而 Gradle 默认会把
 * **文件时间戳**写进 jar 条目 —— 于是每次重新构建，即使源码一字未改，
 * jar 的哈希也会变。后果是：
 *
 * <ul>
 *   <li>文档里写死的哈希**必然过期**，运维核对时看到不一致 →
 *       要么误判为「文件被篡改」而中止部署，要么学会「忽略校验」——
 *       后者更糟，等于把这道防线废掉了</li>
 *   <li>批量部署多台时，无法证明各台装的是同一个产物</li>
 * </ul>
 *
 * <p>我在本次工作中实际踩到了这一点：重新构建后哈希从
 * {@code 227e302f…} 变成了 {@code 7da0e15d…}，而文档里写的还是旧值。
 *
 * <h2>做法</h2>
 *
 * <ul>
 *   <li>{@code isPreserveFileTimestamps = false} —— 条目时间戳统一为固定值</li>
 *   <li>{@code isReproducibleFileOrder = true} —— 条目顺序按名称排序</li>
 * </ul>
 *
 * 这两项是 Gradle 内置能力，设上之后「同样的输入 → 同样的字节」。
 * 已实测：连续两次 clean build 产出相同哈希（见部署文档）。
 */
fun Jar.makeReproducible() {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

/**
 * ★★★ P1-2 构建指纹：让「这个 jar 是**哪次构建、用哪个引擎**编译的」可追溯。
 *
 * <h2>为什么必须有（第 12 轮审计发现的真实问题）</h2>
 *
 * 修复前 MANIFEST 只有 {@code Implementation-Version: 1.1.0}：
 * <pre>
 *   生产插件  107,056 bytes
 *   本地 modern 108,672 bytes
 *   ⇒ ★ **同一个版本号，不同产物** ⇒ 无法判断生产跑的是哪个构建
 * </pre>
 * 后果：任何「升级到 1.1.17」都**缺基线** —— 不知道现在装的是什么。
 *
 * <h2>★★★ 加了 Build-Time 后，可复现性**被有意放弃**（必须理解这一点）</h2>
 *
 * <pre>
 *   修复前：同样源码 → 两次构建 → **相同 hash**（见 makeReproducible 的说明）
 *   修复后：同样源码 → 两次构建 → **不同 hash**（因为 Build-Time 变了）
 * </pre>
 *
 * ★ 这是**有意的取舍**，不是退化：
 * <ul>
 *   <li>**构建指纹的目的**就是「区分不同的构建」—— 若 hash 恒定，
 *       就回到「同版本号无法区分」的原点</li>
 *   <li>但代价是：**不能用 jar hash 判断源码是否相同**
 *       ⇒ 要判断源码是否相同，看 {@code Build-Git-Sha}</li>
 * </ul>
 *
 * <h2>四个属性</h2>
 * <ul>
 *   <li>{@code Build-Time} —— ISO-8601 UTC，构建时刻</li>
 *   <li>{@code Build-Git-Sha} —— git 短 sha；无 git 时 {@code no-git}</li>
 *   <li>{@code Build-Engine-Baseline} —— ★ 最关键：**编译所用的引擎 jar 标识**
 *       （文件名 + 大小 + sha256 前 12 位），让「插件是用哪个引擎编译的」可追溯</li>
 *   <li>{@code Build-Jdk} —— 构建 JDK 版本</li>
 * </ul>
 *
 * <h2>⚠️ 关于 legacy jar 的 Build-Engine-Baseline</h2>
 *
 * <pre>
 *   两个 jar 用**不同的引擎 jar** 编译：
 *     modern ⇒ libs/Server-All.jar        （新版）
 *     legacy ⇒ libs/Server-All-legacy.jar （旧版）
 *   ⇒ ★ 因此 Build-Engine-Baseline **必须分别取各自的 jar**，
 *     不能共用同一个值 —— 否则「插件用哪个引擎编译的」这条信息就失真了
 * </pre>
 */

/**
 * 计算引擎 jar 的标识（用于 {@code Build-Engine-Baseline}）。
 *
 * <p>格式：{@code <文件名>|<字节数>|sha256:<前12位>}
 *
 * <p>为什么三者都要：
 * <ul>
 *   <li>**文件名** —— 人能一眼看懂（modern / legacy）</li>
 *   <li>**字节数** —— 不用工具就能初步判断是不是同一个包</li>
 *   <li>**sha256 前 12 位** —— 精确身份（同字节数的不同构建也能区分）</li>
 * </ul>
 *
 * <p>⚠️ 为什么只取前 12 位：MANIFEST 单行不宜过长（超过 72 字节会折行，
 * 虽然规范支持续行，但很多运维工具读 MANIFEST 时不做续行拼接）。
 * 12 位十六进制 = 48 bit ⇒ 碰撞概率对本用途足够低。
 */
fun engineBaselineOf(jarFile: File): String {
    if (!jarFile.isFile) {
        return "missing:" + jarFile.name
    }
    val bytes = jarFile.readBytes()
    // ★ 用 import 进来的简单名（全限定名在 Kotlin DSL 脚本里实测不可用）
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sha12 = digest.joinToString("") { "%02x".format(it) }.take(12)
    return jarFile.name + "|" + bytes.size + "|sha256:" + sha12
}

/** 构建时刻（ISO-8601 UTC）。★ 每次构建都不同 ⇒ 这是指纹的意义所在。 */
fun buildTimeNow(): String =
    Instant.now().atOffset(ZoneOffset.UTC)
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"))

/**
 * git 短 sha；无 git 仓库时返回 {@code no-git}。
 *
 * <p>⚠️ **不能**让「无 git」变成构建失败 —— 从源码包解压构建是正常场景
 * （CI 里常见），那种情况下没有 {@code .git} 目录。
 * ⇒ 明确写 {@code no-git}（而不是空串），让「为什么没有 sha」可分辨。
 */
fun gitShortSha(): String {
    return try {
        val proc = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
            .directory(rootProject.projectDir)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        val ok = proc.waitFor() == 0
        if (ok && out.isNotEmpty() && !out.contains(" ")) out else "no-git"
    } catch (e: Exception) {
        "no-git"
    }
}

/** 构建 JDK 版本（如 {@code 17.0.18}）。 */
fun buildJdk(): String = System.getProperty("java.version") ?: "unknown"

/**
 * 把 4 个构建指纹属性加进 MANIFEST。
 *
 * <p>★ 抽成函数是为了**两个 jar 都用同一份逻辑** ——
 * 若各写一遍，将来加第 5 个属性时容易只改一个（那正是 P1-2 要防的「两处漂移」）。
 *
 * @param platform {@code modern} 或 {@code legacy}（仅用于注释可读性，不写入属性）
 * @param engineJar 该平台**实际编译所用**的引擎 jar
 */
fun Jar.applyBuildFingerprint(engineJar: File) {
    manifest {
        attributes(
            // ★ 每次构建不同 ⇒ 这是指纹的核心（详见上方 makeReproducible 的取舍说明）
            "Build-Time" to buildTimeNow(),
            // ★ 判断「源码是否相同」看这个，**不是**看 jar hash
            "Build-Git-Sha" to gitShortSha(),
            // ★★ 最关键：插件是用哪个引擎编译的
            "Build-Engine-Baseline" to engineBaselineOf(engineJar),
            "Build-Jdk" to buildJdk()
        )
    }
}

/** 新版 jar（默认产物名，保持与既有部署脚本兼容）。 */
val modernJar by tasks.registering(Jar::class) {
    dependsOn(modernPluginJson)
    archiveBaseName.set("cnkd-identity-reporter")
    archiveClassifier.set("")
    from(sourceSets["main"].output)
    from(sourceSets["modern"].output)
    from(modernPluginJson) { into("") }
    makeReproducible()
    manifest {
        attributes(
            "Implementation-Title" to "CNKD Identity Reporter (modern)",
            "Implementation-Version" to project.version,
            "CNKD-Platform" to "modern"
        )
    }
    // ★ P1-2：modern 用**新版**引擎 jar 的标识
    applyBuildFingerprint(modernServerJar)
}

/** 旧版 jar。 */
val legacyJar by tasks.registering(Jar::class) {
    dependsOn(legacyPluginJson)
    archiveBaseName.set("cnkd-identity-reporter")
    archiveClassifier.set("legacy")
    from(sourceSets["main"].output) {
        // ⚠️ 核心层里的 EngineBanBridge 是**新版专用**（import 了新版的
        //    HeadlessModuleManage / PlayerManage / ServerRoom），
        //    旧版 jar 必须排除，否则旧版加载时会 NoClassDefFoundError。
        exclude("cnkd/identity/EngineBanBridge*.class")
    }
    from(sourceSets["legacy"].output)
    from(legacyPluginJson) { into("") }
    makeReproducible()
    manifest {
        attributes(
            "Implementation-Title" to "CNKD Identity Reporter (legacy)",
            "Implementation-Version" to project.version,
            "CNKD-Platform" to "legacy"
        )
    }
    /*
      ★ P1-2：legacy 用**旧版**引擎 jar 的标识。

      ⚠️ 这里有个陷阱：`legacyServerJar` 是 `File` 对象，若文件不存在
         ⇒ `engineBaselineOf` 会返回 "missing:Server-All-legacy.jar"
         ⇒ ★ 那是**正确**行为（让「legacy 引擎缺失」在 MANIFEST 里可见），
           而不是让构建失败 —— 因为 legacy jar 任务本身已有
           `doFirst` 检查并给出明确错误（见 compileLegacyJava）。
      ⇒ 但**本任务只在 legacy 引擎存在时才会成功**，所以正常构建下
         Build-Engine-Baseline 不会是 "missing:"。
    */
    applyBuildFingerprint(legacyServerJar)
}

// 关掉默认 jar，避免产出第三个空壳；assemble 同时产出两个
tasks.named("jar") { enabled = false }
tasks.named("assemble") { dependsOn(modernJar, legacyJar) }
