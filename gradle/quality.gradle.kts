import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

val sources = providers.gradleProperty("stagedRoot").map { file(it).canonicalFile }.getOrElse(rootDir)
val snapshot = sources != rootDir
val reports = sources.resolve(if (snapshot) "reports" else "build/reports/quality")
val qualitySources: FileCollection by extra
val formattedJava: Provider<File> by extra

fun elements(file: File, tag: String): List<Element> {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val document = factory.newDocumentBuilder().parse(file)
    val nodes = document.getElementsByTagName(tag)
    return List(nodes.length) { nodes.item(it) as Element }
}

fun checkstyle(file: File): List<String> = elements(file, "error").map { error ->
    val path = (error.parentNode as Element).getAttribute("name").replace('\\', '/')
    val rule = error.getAttribute("source")
    require(rule.startsWith("standard:") || rule.startsWith("detekt.")) {
        "$path: ${error.getAttribute("message")}"
    }
    "$path\t$rule"
}

fun androidWarnings(): List<String> {
    val lint = file("app/build/reports/lint-results-debug.xml")
    return elements(lint, "issue").filter { it.getAttribute("severity") == "Warning" }.map {
        val location = it.getElementsByTagName("location").item(0) as? Element
        val path = location?.getAttribute("file")?.let { name -> file(name).relativeTo(rootDir) }
        "${path?.invariantSeparatorsPath ?: "app"}\t${it.getAttribute("id")}"
    }
}

fun formatIssues(): List<String> {
    val result = mutableListOf<String>()
    if (qualitySources.any { it.extension != "java" }) {
        result.addAll(checkstyle(reports.resolve("ktlint.xml")))
    }
    for (source in qualitySources) {
        val path = source.relativeTo(sources).invariantSeparatorsPath
        val lines = source.readLines().size
        if (lines > 500) result.addAll(List(lines - 500) { "$path\tlines-over-500" })
        if (source.extension != "java") continue
        // Spotless 只为有差异的文件输出修正副本。只读比较可保留工作区和暂存区的独立内容。
        val formatted = formattedJava.get().resolve(source.relativeTo(rootDir))
        if (!formatted.exists()) continue
        val diff = providers.exec {
            commandLine("git", "diff", "--no-index", "--ignore-cr-at-eol", "--numstat", "--", source, formatted)
            isIgnoreExitValue = true
        }
        check(diff.result.get().exitValue in 0..1)
        val stats = diff.standardOutput.asText.get()
        if (stats.isNotBlank()) {
            val changedLines = stats.split('\t').take(2).sumOf { it.toInt() }
            result.addAll(List(changedLines) { "$path\teclipse-changed-lines" })
        }
    }
    return result
}

fun compare(name: String, findings: List<String>, enforce: Boolean) {
    val counts = findings.groupingBy { it }.eachCount().toSortedMap()
    val report = reports.resolve("$name.tsv")
    report.parentFile.mkdirs()
    report.writeText(counts.entries.joinToString("") { "${it.key}\t${it.value}\n" })
    logger.lifecycle("$name: ${counts.size} file/rule pairs. $report")
    if (!enforce) return

    val baseline = file("config/baseline/$name.tsv").readLines().associate {
        it.substringBeforeLast('\t') to it.substringAfterLast('\t').toInt()
    }
    val violations = counts.filter { (key, count) -> count > baseline.getOrDefault(key, 0) }
    for ((key, count) in violations) {
        logger.error("$key: ${baseline.getOrDefault(key, 0)} -> $count")
    }
    if (snapshot && violations.isNotEmpty() && reports.resolve("ktlint.xml").isFile) {
        // 暂存快照在 Hook 结束后即删除，需要在此处提供可定位的诊断。
        for (error in elements(reports.resolve("ktlint.xml"), "error")) {
            val path = (error.parentNode as Element).getAttribute("name").replace('\\', '/')
            if ("$path\t${error.getAttribute("source")}" in violations) {
                logger.error("$path:${error.getAttribute("line")}: ${error.getAttribute("message")}")
            }
        }
    }
    check(violations.isEmpty()) { "New $name findings exceed the baseline. See the diagnostics above." }
    // 已清零的规则必须移除豁免，才能防止后续回退。局部快照不包含完整文件集。
    if (!snapshot) {
        val resolved = baseline.keys - counts.keys
        check(resolved.isEmpty()) { "Remove resolved entries from config/baseline/$name.tsv: $resolved" }
    }
}

tasks.register("stagedFormatCheck") {
    group = "verification"
    dependsOn("ktlintReport", "spotlessJava")
    doLast {
        check(snapshot) { "请通过 pre-commit 传入暂存区快照。" }
        compare("format", formatIssues(), true)
    }
}

tasks.register("detekt") {
    group = "verification"
    dependsOn("detektReport")
    doLast { compare("detekt", checkstyle(reports.resolve("detekt.xml")), true) }
}

for (name in listOf("qualityCheck", "qualityReport")) {
    tasks.register(name) {
        group = "verification"
        dependsOn("ktlintReport", "spotlessJava", "detektReport", ":app:lintDebug")
        doLast {
            val enforce = name == "qualityCheck"
            compare("format", formatIssues(), enforce)
            compare("detekt", checkstyle(reports.resolve("detekt.xml")), enforce)
            compare("android", androidWarnings(), enforce)
        }
    }
}
