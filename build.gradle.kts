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
    description = "Verify root README, all bundled docs and the repository-only specs/ suite exist, are non-empty, and contain no broken relative links."
    doLast {
        val docsDir = file("docs")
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
        fun checkLinks(baseDir: File, docFile: File, label: String) {
            check(docFile.isFile) { "Missing required doc: $label" }
            val content = docFile.readText(Charsets.UTF_8)
            check(content.isNotBlank()) { "Doc is empty: $label" }
            for (match in linkRegex.findAll(content)) {
                val target = match.groupValues[1].trim()
                if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:")) continue
                check(baseDir.resolve(target).normalize().exists()) {
                    "Broken relative link '$target' in $label"
                }
            }
        }
        checkLinks(projectDir, file("README.md"), "README.md")
        for (name in required) {
            val docFile = docsDir.resolve(name)
            checkLinks(docFile.parentFile, docFile, "docs/$name")
        }
        // Repository-only open specifications: validated here but intentionally NOT packaged into distZip.
        val specsDir = file("specs")
        val specsRequired = listOf(
            "README.md",
            "01-package-format-spec.md",
            "02-signing-and-trust-spec.md",
            "03-host-protocol-spec.md",
            "04-sync-wal-and-state-spec.md"
        )
        for (name in specsRequired) {
            checkLinks(specsDir, specsDir.resolve(name), "specs/$name")
        }
    }
}

val verifyArchitectureBoundaries = tasks.register("verifyArchitectureBoundaries") {
    group = "verification"
    description = "Enforce chick-pkg internal package layering boundaries."
    doLast {
        val srcRoot = file("src/main/java/chickpkg")
        val importRegex = Regex("""(?m)^\s*import\s+(?:static\s+)?([a-zA-Z0-9_.*]+)\s*;""")
        val gsonFqn = Regex("""\bcom\.google\.gson\.""")
        val tomljFqn = Regex("""\borg\.tomlj\.""")
        val uiFqn = Regex("""\b(?:javafx|chickpkg\.ui)\.""")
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
        val violations = mutableListOf<String>()
        srcRoot.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { f ->
            val rel = f.relativeTo(srcRoot).invariantSeparatorsPath
            val pkg = if ('/' in rel) rel.substringBefore('/') else ""
            val code = stripJavaNoise(f.readText(Charsets.UTF_8))
            val imports = importRegex.findAll(code).map { it.groupValues[1] }.toList()
            // Fully qualified references in code (imports already checked below) must not bypass the codec wrappers.
            val body = importRegex.replace(code, "")
            if (pkg != "json" && gsonFqn.containsMatchIn(body)) {
                violations += "$rel must not reference com.google.gson.* directly; use chickpkg.json.JsonCodec"
            }
            if (pkg != "toml" && tomljFqn.containsMatchIn(body)) {
                violations += "$rel must not reference org.tomlj.* directly; use chickpkg.toml.TomlCodec"
            }
            if (pkg == "pkg" && uiFqn.containsMatchIn(body)) {
                violations += "$rel must stay UI-free (no javafx.* / chickpkg.ui.* references)"
            }
            for (imp in imports) {
                if (imp.startsWith("com.google.gson.") && pkg != "json") {
                    violations += "$rel must not import Gson directly; use chickpkg.json.JsonCodec ($imp)"
                }
                if (imp.startsWith("org.tomlj.") && pkg != "toml") {
                    violations += "$rel must not import TomlJ directly; use chickpkg.toml.TomlCodec ($imp)"
                }
                val internalPkg = if (imp.startsWith("chickpkg.")) imp.removePrefix("chickpkg.").substringBefore('.') else null
                when (pkg) {
                    "util", "json", "toml" -> if (internalPkg != null && internalPkg != pkg) {
                        violations += "$rel must be a leaf package (forbidden import $imp)"
                    }
                    "ipfs" -> if (internalPkg != null && internalPkg !in setOf("ipfs", "json", "util")) {
                        violations += "$rel cannot import higher layer $imp"
                    }
                    "rpc", "pkg" -> if (imp.startsWith("javafx.") || internalPkg == "ui") {
                        violations += "$rel must stay headless (forbidden import $imp)"
                    }
                    "ui" -> if (internalPkg == "rpc") {
                        violations += "$rel cannot depend on rpc layer ($imp)"
                    }
                    "crypto" -> if (imp == "chickpkg.pkg.ChickPkgConfig") {
                        violations += "$rel must use util.AtomicFiles instead of ChickPkgConfig"
                    }
                }
            }
        }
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
