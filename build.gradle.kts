import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Zip
import java.security.MessageDigest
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

val verifyBundleDocs = tasks.register("verifyBundleDocs") {
    group = "verification"
    description = "Verify root README, all bundled EN/KO docs and repository-only EN/KO specs/ suites exist with 1:1 parity, translation headers, and no broken relative links."
    doLast {
        val docsDir = file("docs")
        val docsKoDir = docsDir.resolve("ko")
        val required = listOf(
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
        val linkRegex = Regex("""\[[^\]]+]\(([^)#]+)(?:#[^)]+)?\)""")
        val headerRegex = Regex("""^<!-- Translation Source: ([^\s|]+) \| Version: [^\s|]+ \| Base Commit: [0-9a-fA-F]{7,40} -->$""")
        fun collectMarkdown(root: File, excludeTopDir: String? = null): List<String> =
            root.walkTopDown()
                .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .filter { excludeTopDir == null || !it.startsWith("$excludeTopDir/") }
                .sorted()
                .toList()
        fun checkLinks(baseDir: File, docFile: File, label: String, stayWithinDir: File? = null) {
            check(docFile.isFile) { "Missing required doc: $label" }
            val content = docFile.readText(Charsets.UTF_8)
            check(content.isNotBlank()) { "Doc is empty: $label" }
            val boundary = stayWithinDir?.toPath()?.toAbsolutePath()?.normalize()
            for (match in linkRegex.findAll(content)) {
                val target = match.groupValues[1].trim()
                if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:")) continue
                val resolved = baseDir.resolve(target).normalize()
                check(resolved.exists()) {
                    "Broken relative link '$target' in $label"
                }
                if (boundary != null) {
                    check(resolved.toPath().toAbsolutePath().normalize().startsWith(boundary)) {
                        "Bundled doc link '$target' in $label escapes docs/ boundary"
                    }
                }
            }
        }
        fun checkTranslationHeader(docFile: File, expectedSource: String, label: String) {
            val firstLine = docFile.readText(Charsets.UTF_8).lineSequence().firstOrNull()?.trimEnd('\r').orEmpty()
            val match = headerRegex.matchEntire(firstLine)
            check(match != null && match.groupValues[1] == expectedSource) {
                "Missing or invalid translation header in $label (expected Translation Source: $expectedSource)"
            }
        }
        checkLinks(projectDir, file("README.md"), "README.md")
        val enDocs = collectMarkdown(docsDir, excludeTopDir = "ko")
        val koDocs = collectMarkdown(docsKoDir)
        check(enDocs == koDocs) {
            "EN/KO docs parity mismatch: missing in docs/ko=${enDocs - koDocs.toSet()}, extra in docs/ko=${koDocs - enDocs.toSet()}"
        }
        for (name in required) {
            check(name in enDocs) { "Missing required doc: docs/$name" }
        }
        for (name in enDocs) {
            val enFile = docsDir.resolve(name)
            checkLinks(enFile.parentFile, enFile, "docs/$name", stayWithinDir = docsDir)
            val koFile = docsKoDir.resolve(name)
            checkLinks(koFile.parentFile, koFile, "docs/ko/$name", stayWithinDir = docsDir)
            checkTranslationHeader(koFile, "docs/$name", "docs/ko/$name")
        }
        // Repository-only open specifications: validated here (EN + KO) but intentionally NOT packaged into distZip.
        val specsDir = file("specs")
        val specsKoDir = specsDir.resolve("ko")
        val specsRequired = listOf(
            "README.md",
            "01-package-format-spec.md",
            "02-signing-and-trust-spec.md",
            "03-host-protocol-spec.md",
            "04-sync-wal-and-state-spec.md"
        )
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
            checkLinks(enFile.parentFile, enFile, "specs/$name")
            val koFile = specsKoDir.resolve(name)
            checkLinks(koFile.parentFile, koFile, "specs/ko/$name")
            checkTranslationHeader(koFile, "specs/$name", "specs/ko/$name")
        }
    }
}

val verifyArchitectureBoundaries = tasks.register("verifyArchitectureBoundaries") {
    group = "verification"
    description = "Enforce chick-pkg internal package layering boundaries."
    doLast {
        val srcRoot = file("src/main/java/chickpkg")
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
        // Graph nodes come from the declared packages (chickpkg.<node>[.sub]), so new packages are checked too.
        val internalPackages = sources.mapNotNull { (_, code) ->
            packageName.find(code)?.groupValues?.get(1)?.removePrefix("chickpkg.")
                ?.takeIf { it != "chickpkg" }?.substringBefore('.')
        }.toSortedSet()
        // Layer DAG: leaf (util, json, toml) <- ipfs <- crypto <- pkg <- {rpc, ui} <- Main.
        val leaves = setOf("util", "json", "toml")
        // Pure UI helpers and presentation models: unit-testable without starting the JavaFX toolkit.
        val pureUi = setOf("PanelText.java", "PackageTreeRow.java", "GuiHelpers.java", "PublishFlowModel.java",
            "SyncFlowModel.java", "LocaleResolver.java")
        // A banned name ending in '.' is a package prefix; otherwise it is one exact type.
        fun bannedFor(pkg: String, fileName: String): List<String> = buildList {
            add("bms.player.beatoraja.")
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
            val pkg = if ('/' in rel) rel.substringBefore('/') else ""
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
        val leaked = names.filter { it.startsWith("bms/player/beatoraja/") }
        check(leaked.isEmpty()) { "chick-pkg.jar must not contain host classes: $leaked" }
    }
}

tasks.named<Test>("test") {
    enabled = false
}

val verifyDistZip = tasks.register("verifyDistZip") {
    group = "verification"
    description = "Verify distZip bundles exactly the chick-pkg, gson, and tomlj JARs (pinned SHA-256) with zero host classes, plus tool.json and licenses."
    dependsOn("distZip")
    val zipFile = tasks.named<Zip>("distZip").flatMap { it.archiveFile }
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
        val hostClass = Regex("""^(META-INF/versions/[^/]+/)?bms/player/beatoraja/""")
        ZipFile(zipFile.get().asFile).use { zip ->
            val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            val names = entries.map { it.name }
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
                ZipInputStream(zip.getInputStream(zip.getEntry(jarName))).use { jin ->
                    while (true) {
                        val e = jin.nextEntry ?: break
                        if (hostClass.containsMatchIn(e.name)) leaked += e.name
                    }
                }
                check(leaked.isEmpty()) { "$jarName must not contain host classes: ${leaked.take(10)}" }
            }
            val toolJson = zip.getEntry("chick-pkg/tool.json")
            check(toolJson != null) { "distZip missing chick-pkg/tool.json" }
            val toolText = zip.getInputStream(toolJson).use { it.readBytes().toString(Charsets.UTF_8) }
            check("\"lib/*\"" in toolText) { "tool.json must reference \"lib/*\" on its launch classpath" }
            val notices = zip.getEntry("chick-pkg/licenses/THIRD_PARTY_NOTICES.md")
            check(notices != null && notices.size > 0) { "distZip missing or empty chick-pkg/licenses/THIRD_PARTY_NOTICES.md" }
            // Verify all docs/ and docs/ko/ Markdown files are bundled and specs/ (including specs/ko/) is excluded.
            val docsDir = file("docs")
            val expectedDocs = docsDir.walkTopDown()
                .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                .map { "chick-pkg/docs/" + it.relativeTo(docsDir).invariantSeparatorsPath }
                .sorted()
                .toList()
            for (docEntryName in expectedDocs) {
                val docEntry = zip.getEntry(docEntryName)
                check(docEntry != null && docEntry.size > 0) { "distZip missing or empty $docEntryName" }
            }
            val leakedSpecs = names.filter { it.startsWith("chick-pkg/specs/") || "/specs/" in it }
            check(leakedSpecs.isEmpty()) { "distZip must not bundle specs/: $leakedSpecs" }
        }
    }
}

tasks.named("check") {
    dependsOn(chickPkgTest, verifyBundleDocs, verifyArchitectureBoundaries, verifyJarExcludesHostApi, verifyDistZip)
}

val distZip = tasks.register<Zip>("distZip") {
    group = "distribution"
    description = "Package chick-pkg/ distribution ZIP (extract into <beatoraja>/tools/)."
    dependsOn("jar", verifyBundleDocs)
    archiveBaseName.set("chick-pkg")
    archiveVersion.set(project.version.toString())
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
