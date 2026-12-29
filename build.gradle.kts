import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Zip
import java.util.zip.ZipFile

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

// Standalone plugin: zero host class contracts and zero external runtime dependencies.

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
        attributes("Main-Class" to "chickpkg.Main")
    }
}

val verifyBundleDocs = tasks.register("verifyBundleDocs") {
    group = "verification"
    description = "Verify root README and all bundled docs exist, are non-empty, and contain no broken relative links."
    doLast {
        val docsDir = file("docs")
        val required = listOf("README.md", "architecture-uml.md", "package-format.md", "publishing.md", "legacy-table-ipfs.md", "protocol.md")
        val linkRegex = Regex("""\[[^\]]+]\(([^)#]+)(?:#[^)]+)?\)""")
        fun checkLinks(baseDir: File, docFile: File, label: String) {
            check(docFile.isFile) { "Missing required doc: $label" }
            val content = docFile.readText(Charsets.UTF_8)
            check(content.isNotBlank()) { "Doc is empty: $label" }
            for (match in linkRegex.findAll(content)) {
                val target = match.groupValues[1].trim()
                if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:")) continue
                check(baseDir.resolve(target).normalize().isFile) {
                    "Broken relative link '$target' in $label"
                }
            }
        }
        checkLinks(projectDir, file("README.md"), "README.md")
        for (name in required) {
            checkLinks(docsDir, docsDir.resolve(name), "docs/$name")
        }
    }
}

val verifyArchitectureBoundaries = tasks.register("verifyArchitectureBoundaries") {
    group = "verification"
    description = "Enforce chick-pkg internal package layering boundaries."
    doLast {
        val srcRoot = file("src/main/java/chickpkg")
        val importRegex = Regex("""(?m)^\s*import\s+([a-zA-Z0-9_.]+)\s*;""")
        val violations = mutableListOf<String>()
        srcRoot.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { f ->
            val rel = f.relativeTo(srcRoot).invariantSeparatorsPath
            val pkg = if ('/' in rel) rel.substringBefore('/') else ""
            val imports = importRegex.findAll(f.readText(Charsets.UTF_8)).map { it.groupValues[1] }.toList()
            for (imp in imports) {
                val internalPkg = if (imp.startsWith("chickpkg.")) imp.removePrefix("chickpkg.").substringBefore('.') else null
                when (pkg) {
                    "util", "json", "toml" -> if (internalPkg != null && internalPkg != pkg) {
                        violations += "$rel must be a leaf package (forbidden import $imp)"
                    }
                    "ipfs" -> if (internalPkg != null && internalPkg !in setOf("ipfs", "json", "util")) {
                        violations += "$rel cannot import higher layer $imp"
                    }
                    "rpc" -> if (imp.startsWith("javafx.") || internalPkg == "ui") {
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

tasks.named("check") {
    dependsOn(chickPkgTest, verifyBundleDocs, verifyArchitectureBoundaries, verifyJarExcludesHostApi)
}

val distZip = tasks.register<Zip>("distZip") {
    group = "distribution"
    description = "Package tools/chick-pkg/ distribution ZIP."
    dependsOn("jar", verifyBundleDocs)
    archiveBaseName.set("chick-pkg")
    archiveVersion.set(project.version.toString())
    into("tools/chick-pkg") {
        from("tool.json")
        from(tasks.named("jar")) {
            into("lib")
        }
        from("docs") {
            into("docs")
        }
    }
}
