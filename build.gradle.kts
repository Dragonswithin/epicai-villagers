/* Build the Paper runtime and compile-only Villagers API against Core's public API.
 * The runtime jar is also a program: its main class connects an AI assistant to the running plugin (README.md).
 * Verify consumer dependencies, artifact separation and the innkeeper example.
 */
import java.util.zip.ZipFile

plugins {
    java
}

group = "ai.epic"
version = "0.2.0-SNAPSHOT"

// Paper identity follows EpicAI-Core's reviewed pin (gradle.properties paperApiVersion there);
// scripts/run_gradle_serial.sh passes the sibling Core pin when the caller does not override it.
val paperApiVersion = providers.gradleProperty("paperApiVersion")
    .orElse("26.3.build.277-stable")
    .get()
val epicAiApiJarPath = providers.gradleProperty("epicAiApiJar")
    .orElse(providers.environmentVariable("EPIC_AI_API_JAR"))
    .orNull
    ?: throw GradleException(
        "Set -PepicAiApiJar=/path/to/the/exact/epicai-core-api.jar or EPIC_AI_API_JAR; " +
            "EpicAI Villagers must compile against the exact Core API-only artifact."
    )
val epicAiApiJar = file(epicAiApiJarPath)
if (!epicAiApiJar.isFile) {
    throw GradleException("EpicAI-Core API artifact does not exist: $epicAiApiJar")
}

allprojects {
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    compileOnly(files(epicAiApiJar))

    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation(files(epicAiApiJar))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Paper ships this driver in its server libraries (seen in 26.3.build.227: 3.49.1.0), so production bundles none.
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.49.1.0")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
}

tasks.processResources {
    val expansionProperties = mapOf("version" to project.version.toString())
    inputs.properties(expansionProperties)
    filesMatching("plugin.yml") {
        expand(expansionProperties)
    }
}

tasks.jar {
    manifest.attributes("Main-Class" to "ai.epic.villagers.tools.ToolMcp")
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<Jar>().configureEach {
    from("LICENSE") { into("META-INF") }
}

val apiJar = tasks.register<Jar>("apiJar") {
    group = "build"
    description = "Builds the compile-only Villagers consumer API artifact (no plugin.yml or runtime)."
    archiveBaseName.set("epicai-villagers-api")
    from(sourceSets.main.get().output.classesDirs) {
        include("ai/epic/villagers/api/**")
    }
    dependsOn(tasks.classes)
}

tasks.assemble {
    dependsOn(apiJar)
}

val verifyVillagersApiJar = tasks.register("verifyVillagersApiJar") {
    group = "verification"
    description = "Proves the Villagers api jar is self-contained, plugin-free, and bundles no Core."
    dependsOn(apiJar)

    doLast {
        val artifact = apiJar.get().archiveFile.get().asFile
        ZipFile(artifact).use { archive ->
            val classes = archive.entries().asSequence()
                .filter { !it.isDirectory && it.name.endsWith(".class") }
                .toList()
            val packaged = classes.map { it.name.removeSuffix(".class") }.toSet()
            if (archive.getEntry("plugin.yml") != null) {
                throw GradleException("Villagers api jar must not be a deployable Paper plugin.")
            }
            if ("ai/epic/villagers/api/EpicAiVillagersApi" !in packaged) {
                throw GradleException("Villagers api jar does not contain EpicAiVillagersApi.class.")
            }
            val bundledCore = packaged.filter { it.startsWith("ai/epic/core/") }
            if (bundledCore.isNotEmpty()) {
                throw GradleException("Villagers api jar bundles EpicAI-Core classes: $bundledCore")
            }
            // Class-file constant pools name every referenced type as a slash-separated UTF-8 string.
            val villagersReference = Regex("""ai/epic/villagers/[A-Za-z0-9_/$]+""")
            val missing = classes.flatMap { entry ->
                val constantPool = archive.getInputStream(entry).use { it.readBytes() }
                    .toString(Charsets.ISO_8859_1)
                villagersReference.findAll(constantPool).map { it.value }
                    .filter { it !in packaged }
                    .map { "${entry.name} -> $it" }
                    .toList()
            }.distinct()
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "Villagers api jar references classes outside ai.epic.villagers.api; keep " +
                        "every type the public API exposes in that package:\n" +
                        missing.sorted().joinToString("\n")
                )
            }
        }
    }
}

val checkSourceSizes = tasks.register("checkSourceSizes") {
    group = "verification"
    // 800 lines is a review point, not a cap: a file past it is listed so the change assesses
    // a clean split, and it may stay larger when no clean seam exists.
    description = "Lists handwritten source and test files over 800 physical lines for a split review."

    doLast {
        val overLimit = fileTree(projectDir) {
            include("src/**/*.java", "src/**/*.kt")
            include("examples/**/*.java", "examples/**/*.kt", "examples/**/*.kts")
            include("*.gradle.kts")
            exclude("**/build/**")
        }.files.map { source ->
            source to source.useLines { lines -> lines.count() }
        }.filter { (_, count) -> count > 800 }

        if (overLimit.isNotEmpty()) {
            val details = overLimit.joinToString("\n") { (source, count) ->
                "${source.relativeTo(projectDir)}: $count lines"
            }
            logger.warn("Handwritten files past the 800-line review point (assess a split; keep it when no clean seam exists):\n$details")
        }
    }
}

val verifyEpicAiApiBoundary = tasks.register("verifyEpicAiApiBoundary") {
    group = "verification"
    description = "Proves all EpicAI-Core references and the resolved dependency stay on the public API."

    doLast {
        val sourceFiles = fileTree(projectDir) {
            include("src/**/*.java", "examples/**/*.java")
            exclude("**/build/**")
        }.files
        val coreReference = Regex("""ai\.epic\.core(?:\.[A-Za-z_][A-Za-z0-9_]*)+""")
        val forbiddenReferences = sourceFiles.flatMap { source ->
            coreReference.findAll(source.readText()).mapNotNull { match ->
                val reference = match.value
                if (reference == "ai.epic.core.api" || reference.startsWith("ai.epic.core.api.")) {
                    null
                } else {
                    "${source.relativeTo(projectDir)}: $reference"
                }
            }.toList()
        }
        if (forbiddenReferences.isNotEmpty()) {
            throw GradleException(
                "EpicAI Villagers may reference only ai.epic.core.api:\n" +
                    forbiddenReferences.sorted().joinToString("\n")
            )
        }

        ZipFile(epicAiApiJar).use { archive ->
            val entries = archive.entries().asSequence().toList()
            val forbiddenEntries = entries.filter { entry ->
                !entry.isDirectory
                    && entry.name.startsWith("ai/epic/core/")
                    && !entry.name.startsWith("ai/epic/core/api/")
            }.map { it.name }
            if (forbiddenEntries.isNotEmpty()) {
                throw GradleException(
                    "Resolved EpicAI-Core API artifact contains runtime classes:\n" +
                        forbiddenEntries.sorted().joinToString("\n")
                )
            }
            if (archive.getEntry("ai/epic/core/api/EpicAiCoreApi.class") == null) {
                throw GradleException("Resolved artifact does not contain EpicAiCoreApi.class.")
            }
            if (archive.getEntry("plugin.yml") != null) {
                throw GradleException("Resolved API artifact must not be a deployable Paper plugin.")
            }
        }
    }
}

val verifyConsumerBoundaries = tasks.register("verifyConsumerBoundaries") {
    group = "verification"
    description = "Proves Villagers and the standalone innkeeper example do not bundle each other or Core."
    dependsOn(tasks.jar, ":examples:innkeeper:jar")

    doLast {
        val artifacts = listOf(
            "EpicAI Villagers" to tasks.jar.get().archiveFile.get().asFile,
            "innkeeper example" to project(":examples:innkeeper")
                .tasks.named<Jar>("jar").get().archiveFile.get().asFile
        )
        artifacts.forEach { (label, artifact) ->
            ZipFile(artifact).use { archive ->
                val bundledCore = archive.entries().asSequence().any { entry ->
                    !entry.isDirectory && entry.name.startsWith("ai/epic/core/")
                }
                if (bundledCore) {
                    throw GradleException("$label bundles EpicAI-Core classes: ${artifact.name}")
                }
            }
        }

        val exampleJar = artifacts.single { (label, _) -> label == "innkeeper example" }.second
        ZipFile(exampleJar).use { archive ->
            val bundlesVillagers = archive.entries().asSequence().any { entry ->
                !entry.isDirectory && entry.name.startsWith("ai/epic/villagers/")
            }
            if (bundlesVillagers) {
                throw GradleException("Innkeeper example bundles EpicAI Villagers classes.")
            }
            val descriptor = archive.getInputStream(archive.getEntry("plugin.yml"))
                .bufferedReader().use { it.readText() }
            val dependencies = descriptor.lineSequence().map { it.trim() }.toSet()
            if ("- EpicAI-Core" !in dependencies || descriptor.contains("EpicAI-Villagers")) {
                throw GradleException(
                    "Innkeeper example must depend on EpicAI-Core and remain independent of Villagers."
                )
            }
        }
    }
}

tasks.check {
    dependsOn(
        checkSourceSizes,
        verifyEpicAiApiBoundary,
        verifyConsumerBoundaries,
        verifyVillagersApiJar,
        ":examples:innkeeper:check"
    )
}
