import java.util.Properties

plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

// Same secret resolution as :core — env first, then gitignored local.properties at the repo root.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(key: String): String? = System.getenv(key) ?: localProps.getProperty(key)

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation(project(":core"))

    intellijPlatform {
        // Compile against the locally-installed IntelliJ (2025.1 Ultimate) for an exact binary match —
        // no SDK download, and no forward-compat risk when loaded into that same IDE.
        local(file("/Applications/IntelliJ IDEA.app"))
    }

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Do NOT bundle the Kotlin stdlib/reflect into the plugin — the IntelliJ Platform provides them, and
// bundling a second copy breaks plugin classloading (the cause of the unresolved toolWindow extension).
configurations.named("runtimeClasspath") {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-reflect")
}

intellijPlatform {
    buildSearchableOptions = false // no custom settings UI; avoids a slow/noisy headless-IDE step
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "251"
            untilBuild = "251.*"
        }
    }
}

tasks.test {
    useJUnitPlatform()
}

// Make the sandbox IDE demo-ready: inject the Mongo URI + LLM keys and pre-fill the demo requestId.
tasks.named<JavaExec>("runIde") {
    listOf("GHOSTRUN_MONGO_URI", "GHOSTRUN_MONGO_DB", "GHOSTRUN_LLM", "GHOSTRUN_OLLAMA_API_KEY", "GHOSTRUN_OLLAMA_URL")
        .forEach { key -> secret(key)?.let { environment(key, it) } }
    environment("GHOSTRUN_DEMO_REQUEST_ID", "ghostrun-demo-checkout-success")
}

kotlin {
    jvmToolchain(21)
}
