import com.diffplug.gradle.spotless.SpotlessTask

plugins {
    id("com.diffplug.spotless") version "8.12.0"
    id("com.android.application") version "9.2.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
    id("com.google.devtools.ksp") version "2.3.6" apply false
}

val ktlintVersion = "1.8.0"
val checkRoot = providers.gradleProperty("stagedRoot").map { file(it).canonicalFile }.getOrElse(rootDir)
val staged = checkRoot != rootDir
if (staged) {
    require(checkRoot.parentFile == layout.buildDirectory.get().asFile && checkRoot.name.startsWith("staged-"))
    require(checkRoot.isDirectory && gradle.startParameter.taskNames == listOf(":stagedFormatCheck"))
}
val reports = checkRoot.resolve(if (staged) "reports" else "build/reports/quality")
val kotlinSources = fileTree(checkRoot) { include("app/src/**/*.kt", "tools/tinker/src/**/*.kt") }
val kotlinScripts = fileTree(checkRoot) {
    include("*.gradle.kts", "app/*.gradle.kts", "gradle/*.gradle.kts", "tools/tinker/*.gradle.kts")
}
val javaSources = fileTree(checkRoot) { include("app/src/**/*.java", "tools/tinker/src/**/*.java") }
val qualitySources by extra(kotlinSources + kotlinScripts + javaSources)
val formattedJava by extra(providers.provider { tasks.named<SpotlessTask>("spotlessJava").get().cleanDirectory })

spotless {
    kotlin {
        target(kotlinSources)
        ktlint(ktlintVersion)
    }
    kotlinGradle {
        target(kotlinScripts)
        ktlint(ktlintVersion)
    }
    java {
        target(javaSources)
        eclipse().configFile("config/spotless/eclipse.xml")
    }
}

// CLI 单独加载编译器，避免与 AGP 内置 Kotlin 和 Compose 插件共用类路径。
val detektCli by configurations.creating
val ktlintCli by configurations.creating {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attributes.attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
}

dependencies {
    detektCli("dev.detekt:detekt-cli:2.0.0-alpha.6")
    ktlintCli("com.pinterest.ktlint:ktlint-cli:$ktlintVersion")
}

tasks.register<JavaExec>("detektReport") {
    classpath = detektCli
    mainClass = "dev.detekt.cli.Main"
    inputs.files(kotlinSources, "config/detekt/config.yml")
    outputs.file(reports.resolve("detekt.xml"))
    args(
        "--input", "app/src", "--jvm-target", "17",
        "--build-upon-default-config", "--config", "config/detekt/config.yml",
        "--report", "checkstyle:${reports.resolve("detekt.xml")}",
        "--fail-on-severity", "Never",
    )
}

tasks.register<JavaExec>("ktlintReport") {
    classpath = ktlintCli
    mainClass = "com.pinterest.ktlint.Main"
    workingDir(checkRoot)
    val sources = kotlinSources + kotlinScripts
    val report = reports.resolve("ktlint.xml")
    args("--relative", "--reporter=checkstyle,output=$report")
    args(sources.map { it.relativeTo(checkRoot).invariantSeparatorsPath })
    inputs.files(sources, checkRoot.resolve(".editorconfig"))
    outputs.file(report)
    onlyIf { !sources.isEmpty }
    // ktlint 以 1 表示存在违规。只有本次成功输出的报告才能用于增量比较。
    doFirst { report.writeText("") }
    isIgnoreExitValue = true
    doLast {
        val exit = executionResult.get().exitValue
        val reportedViolations = exit == 1 && report.useLines { lines -> lines.any { "<error " in it } }
        check((exit == 0 || reportedViolations) && report.length() > 0)
    }
}

apply(from = "gradle/quality.gradle.kts")
