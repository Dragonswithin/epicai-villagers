plugins {
    java
}

group = "ai.epic.examples"
version = rootProject.version

val paperApiVersion = providers.gradleProperty("paperApiVersion")
    .orElse("26.3.build.177-stable")
    .get()
val epicAiApiJarPath = providers.gradleProperty("epicAiApiJar")
    .orElse(providers.environmentVariable("EPIC_AI_API_JAR"))
    .orNull
    ?: throw GradleException(
        "Set -PepicAiApiJar=/path/to/the/exact/epicai-core-api.jar or EPIC_AI_API_JAR."
    )

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    compileOnly(files(epicAiApiJarPath))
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
