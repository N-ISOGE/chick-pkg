import groovy.json.JsonSlurper
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Zip
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Locale
import java.util.jar.Manifest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
    java
}

group = "bms.player.chickpkg"
version = "0.1.0"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
    // No --release: ct.sym hides the JDK-bundled javafx.* modules.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Standalone plugin: zero host class contracts. Two pinned runtime libraries, zero transitive runtime JARs:
//   Gson 2.15.0 (Apache-2.0, compile-only error_prone_annotations excluded) and
//   TomlJ 2.2.0 (Apache-2.0, bundles the BSD-3-Clause ANTLR 4 runtime). See licenses/THIRD_PARTY_NOTICES.md.
repositories {
    mavenCentral()
}

dependencies {
    implementation("com.google.code.gson:gson:2.15.0") {
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    }
    implementation("org.tomlj:tomlj:2.2.0")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.named<Jar>("jar") {
    archiveFileName.set("chick-pkg.jar")
    manifest {
        attributes(
            "Main-Class" to "chickpkg.Main",
            "Class-Path" to "gson-2.15.0.jar tomlj-2.2.0.jar"
        )
    }
}

val bundledDocs = listOf(
    "README.md",
    "architecture-uml.md",
    "package-format.md",
    "publishing.md",
    "legacy-table-ipfs.md",
    "protocol.md",
    "guides/README.md",
    "guides/quickstart-player.md",
    "guides/quickstart-author.md",
    "guides/quickstart-operator.md"
)

fun githubHeadingSlug(heading: String): String {
    val withoutLinks = Regex("""\[([^\]]+)]\([^)]+\)""").replace(heading, "$1")
    val cleaned = withoutLinks.replace("`", "").trim().lowercase(Locale.ROOT)
    val sb = StringBuilder(cleaned.length)
    var i = 0
    while (i < cleaned.length) {
        val cp = cleaned.codePointAt(i)
        val charCount = Character.charCount(cp)
        when {
            cp == ' '.code || cp == '-'.code -> sb.append('-')
            cp == '_'.code -> sb.append('_')
            Character.isLetterOrDigit(cp) -> sb.appendCodePoint(cp)
            else -> {
                val type = Character.getType(cp)
                if (type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.COMBINING_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
                ) {
                    sb.appendCodePoint(cp)
                }
            }
        }
        i += charCount
    }
    return sb.toString()
}

fun forEachNonFencedLine(content: String, action: (String) -> Unit) {
    var fenceChar: Char? = null
    var fenceLen = 0
    for (line in content.lineSequence()) {
        val trimmed = line.trimStart()
        val fc = fenceChar
        if (fc == null) {
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val ch = trimmed[0]
                var len = 0
                while (len < trimmed.length && trimmed[len] == ch) len++
                if (len >= 3) {
                    fenceChar = ch
                    fenceLen = len
                    continue
                }
            }
            action(line)
        } else {
            var len = 0
            while (len < trimmed.length && trimmed[len] == fc) len++
            if (len >= fenceLen && trimmed.substring(len).isBlank()) {
                fenceChar = null
                fenceLen = 0
            }
        }
    }
}

fun extractMarkdownAnchors(content: String): Set<String> {
    val headingRegex = Regex("""^#{1,6}\s+(.+?)\s*#*\s*$""")
    val counts = mutableMapOf<String, Int>()
    val anchors = mutableSetOf<String>()
    forEachNonFencedLine(content) { line ->
        val m = headingRegex.matchEntire(line) ?: return@forEachNonFencedLine
        val base = githubHeadingSlug(m.groupValues[1])
        val n = counts.getOrDefault(base, 0)
        counts[base] = n + 1
        anchors += if (n == 0) base else "$base-$n"
    }
    return anchors
}

fun extractMarkdownLinks(content: String): List<String> {
    val inlineCodeRegex = Regex("""`[^`]*`""")
    val linkRegex = Regex("""\[[^\]]+]\(([^)]+)\)""")
    val links = mutableListOf<String>()
    forEachNonFencedLine(content) { line ->
        val stripped = inlineCodeRegex.replace(line, "")
        for (match in linkRegex.findAll(stripped)) {
            val raw = match.groupValues[1].trim().removeSurrounding("<", ">")
            val target = raw.substringBefore(" \"").substringBefore(" '").trim()
            if (target.isEmpty()) continue
            if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:")) continue
            links += target
        }
    }
    return links
}

fun normalizePosixPath(baseDir: String, relativeTarget: String): String? {
    val combined = if (baseDir.isEmpty()) relativeTarget else "$baseDir/$relativeTarget"
    val stack = ArrayDeque<String>()
    for (seg in combined.replace('\\', '/').split('/')) {
        when (seg) {
            "", "." -> continue
            ".." -> {
                if (stack.isEmpty()) return null
                stack.removeLast()
            }
            else -> stack.addLast(seg)
        }
    }
    return stack.joinToString("/")
}

val verifyBundleDocs = tasks.register("verifyBundleDocs") {
    group = "verification"
    description = "Verify root README, all bundled EN/KO docs and repository-only EN/KO specs/ suites exist with 1:1 parity, translation headers, docs/ boundaries, and no broken relative links or anchors."
    doLast {
        val docsDir = file("docs")
        val docsKoDir = docsDir.resolve("ko")
        val docsRoot = docsDir.toPath().normalize().toAbsolutePath()
        val specsDir = file("specs")
        val specsKoDir = specsDir.resolve("ko")
        val specsRequired = listOf(
            "README.md",
            "01-package-format-spec.md",
            "02-signing-and-trust-spec.md",
            "03-host-protocol-spec.md",
            "04-sync-wal-and-state-spec.md"
        )
        val headerRegex = Regex("""^<!-- Translation Source: ([^\s|]+) \| Version: [^\s|]+ \| Base Commit: [0-9a-fA-F]{7,40} -->$""")
        fun collectMarkdown(root: File, excludeTopDir: String? = null): List<String> =
            root.walkTopDown()
                .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .filter { excludeTopDir == null || !it.startsWith("$excludeTopDir/") }
                .sorted()
                .toList()
        fun checkTranslationHeader(docFile: File, expectedSource: String, label: String) {
            val firstLine = docFile.readText(Charsets.UTF_8).lineSequence().firstOrNull()?.trimEnd('\r').orEmpty()
            val match = headerRegex.matchEntire(firstLine)
            check(match != null && match.groupValues[1] == expectedSource) {
                "Missing or invalid translation header in $label (expected Translation Source: $expectedSource)"
            }
        }
        val anchorCache = mutableMapOf<File, Set<String>>()
        fun anchorsOf(mdFile: File): Set<String> =
            anchorCache.getOrPut(mdFile.canonicalFile) {
                extractMarkdownAnchors(mdFile.readText(Charsets.UTF_8))
            }
        fun checkDoc(docFile: File, label: String, confineTo: java.nio.file.Path?) {
            check(docFile.isFile) { "Missing required doc: $label" }
            val content = docFile.readText(Charsets.UTF_8)
            check(content.isNotBlank()) { "Doc is empty: $label" }
            for (rawTarget in extractMarkdownLinks(content)) {
                val hashIdx = rawTarget.indexOf('#')
                val pathPart = if (hashIdx >= 0) rawTarget.substring(0, hashIdx) else rawTarget
                val fragment = if (hashIdx >= 0) rawTarget.substring(hashIdx + 1) else null
                val targetFile = if (pathPart.isEmpty()) {
                    docFile
                } else {
                    val resolvedPath = docFile.parentFile.toPath().resolve(pathPart).normalize().toAbsolutePath()
                    if (confineTo != null) {
                        check(resolvedPath.startsWith(confineTo)) {
                            "Relative link '$rawTarget' in $label escapes docs/ directory"
                        }
                    }
                    val resolvedFile = resolvedPath.toFile()
                    check(resolvedFile.exists()) {
                        "Broken relative link '$rawTarget' in $label"
                    }
                    resolvedFile
                }
                if (fragment != null) {
                    val decoded = URLDecoder.decode(fragment, Charsets.UTF_8)
                    check(targetFile.isFile && targetFile.extension.equals("md", ignoreCase = true)) {
                        "Anchor link '$rawTarget' in $label does not target a Markdown file"
                    }
                    val anchors = anchorsOf(targetFile)
                    check(decoded in anchors) {
                        "Broken anchor '#$fragment' in $label (target: ${targetFile.relativeTo(projectDir).invariantSeparatorsPath})"
                    }
                }
            }
        }
        checkDoc(file("README.md"), "README.md", null)
        val nonKoDirDocs = collectMarkdown(docsDir, excludeTopDir = "ko")
        val siblingKoDocs = nonKoDirDocs.filter { it.endsWith(".ko.md", ignoreCase = true) }
        val enDocs = nonKoDirDocs.filterNot { it.endsWith(".ko.md", ignoreCase = true) }
        val enDocSet = enDocs.toSet()
        val siblingPairedEnDocs = siblingKoDocs.map { it.dropLast(6) + ".md" }
        val orphanSiblingKo = siblingKoDocs.filter { (it.dropLast(6) + ".md") !in enDocSet }
        check(orphanSiblingKo.isEmpty()) {
            "Orphan sibling Korean docs without matching EN source: $orphanSiblingKo"
        }
        val expectedKoDirDocs = (enDocs - siblingPairedEnDocs.toSet()).sorted()
        val koDocs = collectMarkdown(docsKoDir)
        check(expectedKoDirDocs == koDocs) {
            "EN/KO docs parity mismatch: missing in docs/ko=${expectedKoDirDocs - koDocs.toSet()}, extra in docs/ko=${koDocs - expectedKoDirDocs.toSet()}"
        }
        for (name in bundledDocs) {
            check(name in enDocs) { "Missing required doc: docs/$name" }
        }
        for (name in enDocs) {
            val enFile = docsDir.resolve(name)
            checkDoc(enFile, "docs/$name", docsRoot)
        }
        for (name in siblingKoDocs) {
            val koFile = docsDir.resolve(name)
            checkDoc(koFile, "docs/$name", docsRoot)
        }
        for (name in koDocs) {
            val koFile = docsKoDir.resolve(name)
            checkDoc(koFile, "docs/ko/$name", docsRoot)
            checkTranslationHeader(koFile, "docs/$name", "docs/ko/$name")
        }
        // Repository-only open specifications: validated here (EN + KO) but intentionally NOT packaged into distZip.
        val enSpecs = collectMarkdown(specsDir, excludeTopDir = "ko")
        val koSpecs = collectMarkdown(specsKoDir)
        check(enSpecs == koSpecs) {
            "EN/KO specs parity mismatch: missing in specs/ko=${enSpecs - koSpecs.toSet()}, extra in specs/ko=${koSpecs - enSpecs.toSet()}"
        }
        for (name in specsRequired) {
            check(name in enSpecs) { "Missing required spec: specs/$name" }
        }
        for (name in enSpecs) {
            val enFile = specsDir.resolve(name)
            checkDoc(enFile, "specs/$name", null)
            val koFile = specsKoDir.resolve(name)
            checkDoc(koFile, "specs/ko/$name", null)
            checkTranslationHeader(koFile, "specs/$name", "specs/ko/$name")
        }
    }
}

val verifyTextHygiene = tasks.register("verifyTextHygiene") {
    group = "verification"
    description = "Verify tracked text files are valid UTF-8 without BOM, have no mixed line endings, gradlew is LF-only, and gradlew.bat is CRLF-only."
    doLast {
        // A linked worktree has a .git file. Never fall back to walking the workspace on a Git error.
        val candidates = if (file(".git").exists()) {
            providers.exec {
                workingDir(projectDir)
                commandLine("git", "ls-files", "--cached", "-z")
            }.standardOutput.asBytes.get().toString(Charsets.UTF_8)
                .split('\u0000').filter { it.isNotEmpty() }.map { file(it) }
        } else {
            // Source archives have no index. Limit the scan to public build inputs.
            fileTree(projectDir) {
                include(".gitattributes", ".gitignore", ".github/workflows/*.yml", "README.md",
                    "build.gradle.kts", "settings.gradle.kts", "tool.json", "gradlew", "gradlew.bat",
                    "gradle/wrapper/*.properties", "src/main/java/**/*.java", "src/test/java/**/*.java",
                    "docs/**/*.md", "specs/**/*.md", "licenses/*.md")
            }.files
        }
        val binaryExtensions = setOf(
            "jar", "zip", "png", "jpg", "jpeg", "gif", "ico", "bmp", "webp",
            "ogg", "wav", "mp3", "mp4", "mpg", "mpeg", "avi", "mkv",
            "pdf", "class", "keystore", "p12", "bin"
        )
        val violations = mutableListOf<String>()
        val files = candidates
            .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                it.extension.lowercase(Locale.ROOT) !in binaryExtensions }
            .sortedBy { it.invariantSeparatorsPath }
        for (f in files) {
            val rel = f.relativeTo(projectDir).invariantSeparatorsPath
            val bytes = f.readBytes()
            if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                violations += "$rel: contains UTF-8 BOM"
            }
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
            } catch (e: CharacterCodingException) {
                violations += "$rel: invalid UTF-8 bytes (${e.message})"
                continue
            }
            var crlf = 0
            var lf = 0
            var cr = 0
            var i = 0
            while (i < bytes.size) {
                val b = bytes[i]
                if (b == '\r'.code.toByte()) {
                    if (i + 1 < bytes.size && bytes[i + 1] == '\n'.code.toByte()) {
                        crlf++
                        i += 2
                        continue
                    } else {
                        cr++
                    }
                } else if (b == '\n'.code.toByte()) {
                    lf++
                }
                i++
            }
            if (cr > 0) {
                violations += "$rel: contains lone CR line endings ($cr)"
            }
            if (crlf > 0 && lf > 0) {
                violations += "$rel: contains mixed line endings (CRLF=$crlf, LF=$lf)"
            }
            if (rel == "gradlew" && (crlf > 0 || cr > 0)) {
                violations += "$rel: must use LF-only line endings (CRLF=$crlf, CR=$cr)"
            }
            if (rel == "gradlew.bat" && (lf > 0 || cr > 0 || crlf == 0)) {
                violations += "$rel: must use CRLF-only line endings (CRLF=$crlf, LF=$lf, CR=$cr)"
            }
        }
        check(violations.isEmpty()) { "Text hygiene violations:\n" + violations.joinToString("\n") }
    }
}

val verifyArchitectureBoundaries = tasks.register("verifyArchitectureBoundaries") {
    group = "verification"
    description = "Enforce chick-pkg internal package layering boundaries."
    doLast {
        val srcRoot = file("src/main/java")
        val importRegex = Regex("""(?m)^\s*import\s+(?:static\s+)?([a-zA-Z0-9_.*]+)\s*;""")
        // Blank out comments, string/char literals and text blocks (newlines kept) so only real code is scanned.
        fun stripJavaNoise(src: String): String {
            val out = StringBuilder(src.length)
            var i = 0
            fun blank(c: Char) = if (c == '\n' || c == '\r') c else ' '
            while (i < src.length) {
                val c = src[i]
                val n = if (i + 1 < src.length) src[i + 1] else '\u0000'
                when {
                    c == '/' && n == '/' -> {
                        while (i < src.length && src[i] != '\n' && src[i] != '\r') { out.append(' '); i++ }
                    }
                    c == '/' && n == '*' -> {
                        out.append("  "); i += 2
                        while (i < src.length && !(src[i] == '*' && i + 1 < src.length && src[i + 1] == '/')) {
                            out.append(blank(src[i])); i++
                        }
                        if (i < src.length) { out.append("  "); i += 2 }
                    }
                    c == '"' && src.startsWith("\"\"\"", i) -> {
                        out.append("   "); i += 3
                        while (i < src.length && !src.startsWith("\"\"\"", i)) {
                            if (src[i] == '\\' && i + 1 < src.length) { out.append(' ').append(blank(src[i + 1])); i += 2 }
                            else { out.append(blank(src[i])); i++ }
                        }
                        if (i < src.length) { out.append("   "); i += 3 }
                    }
                    c == '"' || c == '\'' -> {
                        out.append(' '); i++
                        while (i < src.length && src[i] != c && src[i] != '\n') {
                            if (src[i] == '\\' && i + 1 < src.length) { out.append("  "); i += 2 }
                            else { out.append(' '); i++ }
                        }
                        if (i < src.length && src[i] == c) { out.append(' '); i++ }
                    }
                    else -> { out.append(c); i++ }
                }
            }
            return out.toString()
        }
        // "com . google . gson . Gson" is legal Java: join qualified names so whitespace (or a blanked comment)
        // around '.' cannot hide a reference from the import / FQN scans.
        val dotSpacing = Regex("""\s*\.\s*""")
        val packageName = Regex("""(?m)^\s*package\s+([\w.]+)\s*;""")
        val sources = srcRoot.walkTopDown().filter { it.isFile && it.extension == "java" }
            .map { it to dotSpacing.replace(stripJavaNoise(it.readText(Charsets.UTF_8)), ".") }.toList()
        val internalPackages = setOf("util", "json", "toml", "ipfs", "crypto", "pkg", "rpc", "ui")
        // Layer DAG: leaf (util, json, toml) <- ipfs <- crypto <- pkg <- {rpc, ui} <- Main.
        val leaves = setOf("util", "json", "toml")
        // Pure UI helpers and presentation models: unit-testable without starting the JavaFX toolkit.
        val pureUi = setOf("PanelText.java", "PackageTreeRow.java", "GuiHelpers.java", "PublishFlowModel.java",
            "SyncFlowModel.java", "LocaleResolver.java")
        // A banned name ending in '.' is a package prefix; otherwise it is one exact type.
        fun bannedFor(pkg: String, fileName: String): List<String> = buildList {
            add("bms.player.beatoraja.")
            add("javax.swing.")
            if (pkg != "json") add("com.google.gson.")
            if (pkg != "toml") add("org.tomlj.")
            when (pkg) {
                in leaves -> {
                    internalPackages.filter { it != pkg }.forEach { add("chickpkg.$it.") }
                    addAll(listOf("chickpkg.Main", "javafx.", "java.net.http."))
                }
                "ipfs" -> {
                    internalPackages.filter { it !in setOf("ipfs", "json", "util") }.forEach { add("chickpkg.$it.") }
                    addAll(listOf("chickpkg.Main", "javafx."))
                }
                // TUF-lite: offline signing keys never meet the network client, the UI or the orchestration layers.
                "crypto" -> addAll(listOf("chickpkg.pkg.", "chickpkg.ui.", "chickpkg.rpc.", "chickpkg.Main",
                    "chickpkg.ipfs.KuboClient", "javafx.", "java.net.http."))
                "pkg" -> addAll(listOf("javafx.", "chickpkg.ui.", "chickpkg.rpc.", "java.net.http.", "chickpkg.Main"))
                "rpc" -> addAll(listOf("javafx.", "chickpkg.ui.", "chickpkg.crypto.", "java.net.http.", "chickpkg.Main"))
                "ui" -> {
                    addAll(listOf("chickpkg.rpc.", "java.net.http.", "chickpkg.Main"))
                    if (fileName in pureUi) add("javafx.")
                }
                // Main reaches the GUI only through ChickPkgGui.launch so --stdio / --cli never load JavaFX.
                "" -> add("javafx.")
            }
        }
        // Normalizes "a.b.C" / "a.b.*" / static "a.b.C.m" to a dotted prefix "a.b.C." / "a.b.".
        fun dotted(name: String) = if (name.endsWith(".*")) name.removeSuffix("*") else "$name."
        fun importHits(imp: String, banned: String): Boolean {
            val i = dotted(imp)
            val b = if (banned.endsWith(".")) banned else "$banned."
            return i.startsWith(b) || (imp.endsWith(".*") && b.startsWith(i))
        }
        fun fqnRegex(banned: String) =
            Regex("""\b""" + Regex.escape(banned) + if (banned.endsWith(".")) "" else """\b""")
        val internalRef = Regex("""\bchickpkg\.([a-z][a-z0-9_]*)\.""")
        val violations = mutableListOf<String>()
        val edges = sortedMapOf<String, MutableSet<String>>()
        sources.forEach { (f, code) ->
            val rel = f.relativeTo(srcRoot).invariantSeparatorsPath
            val declared = packageName.find(code)?.groupValues?.get(1)
            val pkg = declared.orEmpty().substringAfter('.', "").substringBefore('.')
            if (!rel.startsWith("chickpkg/") || declared != rel.substringBeforeLast('/', "").replace('/', '.') ||
                (declared != "chickpkg" && pkg !in internalPackages)) {
                violations += "$rel has unknown or misplaced package: $declared"
            }
            val imports = importRegex.findAll(code).map { it.groupValues[1] }.toList()
            // Fully qualified references in code must not bypass the import rules.
            val body = packageName.replace(importRegex.replace(code, ""), "")
            for (banned in bannedFor(pkg, f.name)) {
                imports.filter { importHits(it, banned) }.forEach { violations += "$rel must not import $it ($banned)" }
                if (fqnRegex(banned).containsMatchIn(body)) violations += "$rel must not reference $banned by FQN"
            }
            val node = pkg.ifEmpty { "Main" }
            val targets = imports.mapNotNull { internalRef.find(dotted(it))?.groupValues?.get(1) } +
                internalRef.findAll(body).map { it.groupValues[1] }
            edges.getOrPut(node) { sortedSetOf() }.addAll(targets.filter { it != pkg && it in internalPackages })
        }
        // The internal package graph must stay a DAG, independent of the per-layer rules above.
        val visiting = mutableSetOf<String>()
        val done = mutableSetOf<String>()
        fun visit(node: String, path: List<String>) {
            if (node in done) return
            if (!visiting.add(node)) {
                violations += "Package dependency cycle: " + (path + node).joinToString(" -> ")
                return
            }
            edges[node].orEmpty().forEach { visit(it, path + node) }
            visiting.remove(node)
            done.add(node)
        }
        edges.keys.forEach { visit(it, emptyList()) }
        check(violations.isEmpty()) { "Architecture boundary violations:\n" + violations.joinToString("\n") }
    }
}

val chickPkgTest = tasks.register<JavaExec>("chickPkgTest") {
    group = "verification"
    description = "Run chick-pkg self-contained unit and protocol v1 test suite."
    dependsOn("compileTestJava", "jar", verifyBundleDocs)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("chickpkg.ChickPkgTestSuite")
}

val hostClass = Regex("""^(META-INF/versions/[^/]+/)?bms/player/beatoraja/""")

val verifyJarExcludesHostApi = tasks.register("verifyJarExcludesHostApi") {
    group = "verification"
    description = "Verify chick-pkg.jar ships the standalone GUI and no host beatoraja classes."
    val jarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    inputs.file(jarFile)
    doLast {
        val names = ZipFile(jarFile.get().asFile).use { zip ->
            zip.entries().asSequence().map { it.name }.toList()
        }
        check("chickpkg/ui/ChickPkgGui.class" in names) { "chick-pkg.jar lacks ChickPkgGui" }
        val leaked = names.filter(hostClass::containsMatchIn)
        check(leaked.isEmpty()) { "chick-pkg.jar must not contain host classes: $leaked" }
    }
}

tasks.named<Test>("test") {
    enabled = false
}

val verifyDistZip = tasks.register("verifyDistZip") {
    group = "verification"
    description = "Verify distZip enforces all 10 release invariants: layout, JARs/SHA-256/manifest, zero host classes, bundled docs, specs exclusion, stray-file rejection, full tool.json schema, and licenses."
    dependsOn("distZip")
    val zipFile = tasks.named<Zip>("distZip").flatMap { it.archiveFile }
    val expectedVersion = project.version.toString()
    inputs.file(zipFile)
    doLast {
        val expectedJars = listOf(
            "chick-pkg/lib/chick-pkg.jar",
            "chick-pkg/lib/gson-2.15.0.jar",
            "chick-pkg/lib/tomlj-2.2.0.jar"
        )
        val pinnedSha256 = mapOf(
            "chick-pkg/lib/gson-2.15.0.jar" to "96d3dd843dc2911de01cdabcd50064cb9e860353102a0a78c96fd833d396fc7d",
            "chick-pkg/lib/tomlj-2.2.0.jar" to "e1fc98734f3b4285b4f87d1f1f473300c83791f2fb406feb86bca67e371896e7"
        )
        fun isStraySegment(segment: String): Boolean {
            val lower = segment.lowercase(Locale.ROOT)
            return segment == ".DS_Store" ||
                lower == "thumbs.db" ||
                lower == "desktop.ini" ||
                lower.endsWith(".tmp") ||
                lower.endsWith(".bak") ||
                segment.endsWith("~")
        }
        ZipFile(zipFile.get().asFile).use { zip ->
            val allEntries = zip.entries().asSequence().toList()
            val allNames = allEntries.map { it.name }.toSet()
            for (entry in allEntries) {
                val name = entry.name
                check(name.startsWith("chick-pkg/")) {
                    "distZip entry lacks chick-pkg/ root prefix: $name"
                }
                val segments = name.split('/').filter { it.isNotEmpty() }
                check(segments.none { it.equals("specs", ignoreCase = true) }) {
                    "distZip must not contain specs/ entries: $name"
                }
                check(segments.none { isStraySegment(it) }) {
                    "distZip must not contain stray OS/temp entry: $name"
                }
                val rel = name.removePrefix("chick-pkg/")
                val allowed = rel.isEmpty() ||
                    rel == "tool.json" ||
                    rel == "lib" || rel.startsWith("lib/") ||
                    rel == "docs" || rel.startsWith("docs/") ||
                    rel == "licenses" || rel.startsWith("licenses/")
                check(allowed) {
                    "distZip contains unexpected entry outside tool.json, lib/, docs/, licenses/: $name"
                }
            }
            val entries = allEntries.filter { !it.isDirectory }
            val names = entries.map { it.name }
            val fileNames = names.toSet()
            // Every .jar anywhere in the ZIP must be exactly the expected set (no nested subdirs, no strays).
            val jars = names.filter { it.endsWith(".jar", ignoreCase = true) }.sorted()
            check(jars == expectedJars) { "Unexpected distZip JARs: $jars (expected $expectedJars)" }
            for ((name, expectedHash) in pinnedSha256) {
                val digest = MessageDigest.getInstance("SHA-256")
                zip.getInputStream(zip.getEntry(name)).use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                check(actual == expectedHash) { "SHA-256 mismatch for $name: $actual (expected $expectedHash)" }
            }
            for (jarName in expectedJars) {
                val leaked = mutableListOf<String>()
                var manifest: Manifest? = null
                ZipInputStream(zip.getInputStream(zip.getEntry(jarName))).use { jin ->
                    while (true) {
                        val e = jin.nextEntry ?: break
                        if (hostClass.containsMatchIn(e.name)) leaked += e.name
                        if (jarName == "chick-pkg/lib/chick-pkg.jar" && e.name == "META-INF/MANIFEST.MF") {
                            manifest = Manifest(ByteArrayInputStream(jin.readBytes()))
                        }
                    }
                }
                check(leaked.isEmpty()) { "$jarName must not contain host classes: ${leaked.take(10)}" }
                if (jarName == "chick-pkg/lib/chick-pkg.jar") {
                    val mf = checkNotNull(manifest) { "$jarName missing META-INF/MANIFEST.MF" }
                    val mainClass = mf.mainAttributes.getValue("Main-Class")
                    val classPath = mf.mainAttributes.getValue("Class-Path")
                    check(mainClass == "chickpkg.Main") {
                        "$jarName Main-Class mismatch: $mainClass (expected chickpkg.Main)"
                    }
                    check(classPath == "gson-2.15.0.jar tomlj-2.2.0.jar") {
                        "$jarName Class-Path mismatch: $classPath (expected gson-2.15.0.jar tomlj-2.2.0.jar)"
                    }
                }
            }
            val toolJson = zip.getEntry("chick-pkg/tool.json")
            check(toolJson != null) { "distZip missing chick-pkg/tool.json" }
            val toolText = zip.getInputStream(toolJson).use { it.readBytes().toString(Charsets.UTF_8) }
            val toolMap = JsonSlurper().parseText(toolText) as? Map<*, *>
                ?: error("chick-pkg/tool.json root must be a JSON object")
            check("panel" !in toolMap) { "tool.json must not declare a \"panel\" key" }
            check(toolMap["manifestVersion"] == 1) { "tool.json manifestVersion must be 1, got: ${toolMap["manifestVersion"]}" }
            check(toolMap["id"] == "chick-pkg") { "tool.json id must be \"chick-pkg\", got: ${toolMap["id"]}" }
            check(toolMap["name"] == "chick-pkg") { "tool.json name must be \"chick-pkg\", got: ${toolMap["name"]}" }
            check(toolMap["version"] == expectedVersion) {
                "tool.json version must match project.version ($expectedVersion), got: ${toolMap["version"]}"
            }
            check(toolMap["lifecycle"] == "persistent") {
                "tool.json lifecycle must be \"persistent\", got: ${toolMap["lifecycle"]}"
            }
            val caps = toolMap["capabilities"] as? Map<*, *>
                ?: error("tool.json capabilities must be an object")
            for (capKey in listOf("song.download", "library.notify", "chart.resolve")) {
                check(caps[capKey] == listOf(1)) {
                    "tool.json capabilities[\"$capKey\"] must be [1], got: ${caps[capKey]}"
                }
            }
            fun checkOsCommands(blockName: String, obj: Any?, requiredModeFlag: String) {
                val map = obj as? Map<*, *> ?: error("tool.json $blockName must be an object")
                for (os in listOf("windows", "macos", "linux")) {
                    val argv = map[os] as? List<*>
                        ?: error("tool.json $blockName.$os must be an array")
                    check(argv.isNotEmpty() && argv.all { it is String && it.isNotBlank() }) {
                        "tool.json $blockName.$os must be a non-empty array of non-blank strings"
                    }
                    check("\${java}" in argv && "lib/*" in argv && "chickpkg.Main" in argv && requiredModeFlag in argv) {
                        "tool.json $blockName.$os must invoke \${java} with lib/*, chickpkg.Main, and $requiredModeFlag: $argv"
                    }
                }
            }
            val rpc = toolMap["rpc"] as? Map<*, *> ?: error("tool.json rpc must be an object")
            check(rpc["protocol"] == listOf(1)) { "tool.json rpc.protocol must be [1], got: ${rpc["protocol"]}" }
            checkOsCommands("rpc.command", rpc["command"], "--stdio")
            checkOsCommands("gui", toolMap["gui"], "--gui")

            val notices = zip.getEntry("chick-pkg/licenses/THIRD_PARTY_NOTICES.md")
            check(notices != null && notices.size > 0) { "distZip missing or empty chick-pkg/licenses/THIRD_PARTY_NOTICES.md" }
            // Verify all bundled docs (EN + KO) exist, are non-empty, and all relative links/anchors resolve inside the ZIP.
            val docsDir = file("docs")
            val expectedDocs = docsDir.walkTopDown()
                .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                .map { it.relativeTo(docsDir).invariantSeparatorsPath }
                .sorted()
                .toList()
            for (doc in bundledDocs) {
                check(doc in expectedDocs) { "Missing required bundled doc in workspace: docs/$doc" }
                check("ko/$doc" in expectedDocs) { "Missing required bundled Korean doc in workspace: docs/ko/$doc" }
            }
            val zipAnchorCache = mutableMapOf<String, Set<String>>()
            fun zipAnchorsOf(entryName: String): Set<String> =
                zipAnchorCache.getOrPut(entryName) {
                    val text = zip.getInputStream(zip.getEntry(entryName)).use { it.readBytes().toString(Charsets.UTF_8) }
                    extractMarkdownAnchors(text)
                }
            for (doc in expectedDocs) {
                val entryName = "chick-pkg/docs/$doc"
                val docEntry = zip.getEntry(entryName)
                check(docEntry != null && !docEntry.isDirectory && docEntry.size > 0) {
                    "distZip missing or empty bundled doc: $entryName"
                }
                val content = zip.getInputStream(docEntry).use { it.readBytes().toString(Charsets.UTF_8) }
                check(content.isNotBlank()) { "distZip bundled doc is blank: $entryName" }
                val baseDir = entryName.substringBeforeLast('/', "")
                for (rawTarget in extractMarkdownLinks(content)) {
                    val hashIdx = rawTarget.indexOf('#')
                    val pathPart = if (hashIdx >= 0) rawTarget.substring(0, hashIdx) else rawTarget
                    val fragment = if (hashIdx >= 0) rawTarget.substring(hashIdx + 1) else null
                    val targetEntry = if (pathPart.isEmpty()) {
                        entryName
                    } else {
                        val normalized = normalizePosixPath(baseDir, pathPart)
                        check(normalized != null && normalized.startsWith("chick-pkg/")) {
                            "Broken in-ZIP relative link '$rawTarget' in $entryName (escapes archive)"
                        }
                        val existsInZip = normalized in fileNames ||
                            "$normalized/" in allNames ||
                            fileNames.any { it.startsWith("$normalized/") }
                        check(existsInZip) {
                            "Broken in-ZIP relative link '$rawTarget' in $entryName (resolved: $normalized)"
                        }
                        normalized
                    }
                    if (fragment != null) {
                        val decoded = URLDecoder.decode(fragment, Charsets.UTF_8)
                        check(targetEntry in fileNames && targetEntry.endsWith(".md", ignoreCase = true)) {
                            "Anchor link '$rawTarget' in $entryName does not target a Markdown entry"
                        }
                        check(decoded in zipAnchorsOf(targetEntry)) {
                            "Broken in-ZIP anchor '#$fragment' in $entryName (target: $targetEntry)"
                        }
                    }
                }
            }
        }
    }
}

tasks.named("check") {
    dependsOn(chickPkgTest, verifyBundleDocs, verifyTextHygiene, verifyArchitectureBoundaries, verifyJarExcludesHostApi, verifyDistZip)
}

val distZip = tasks.register<Zip>("distZip") {
    group = "distribution"
    description = "Package chick-pkg/ distribution ZIP (extract into <beatoraja>/tools/)."
    dependsOn("jar", verifyBundleDocs)
    archiveBaseName.set("chick-pkg")
    archiveVersion.set(project.version.toString())
    exclude("**/.DS_Store", "**/Thumbs.db", "**/desktop.ini", "**/*.tmp", "**/*.bak", "**/*~")
    into("chick-pkg") {
        from("tool.json")
        from(tasks.named("jar")) {
            into("lib")
        }
        from(configurations.runtimeClasspath) {
            into("lib")
        }
        from("docs") {
            into("docs")
        }
        from("licenses") {
            into("licenses")
        }
    }
}
