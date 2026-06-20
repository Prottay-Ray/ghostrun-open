import java.util.Properties

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

// Secrets resolution: prefer the real environment, fall back to a gitignored local.properties at the
// repo root. Keeps GHOSTRUN_MONGO_URI / LLM keys out of tracked files while still working locally.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(key: String): String? = System.getenv(key) ?: localProps.getProperty(key)

val ghostrunSecretKeys = listOf(
    "GHOSTRUN_MONGO_URI",
    "GHOSTRUN_MONGO_DB",
    "GHOSTRUN_LLM",
    "GHOSTRUN_OLLAMA_API_KEY",
    "GHOSTRUN_OLLAMA_URL",
)

dependencies {
    // Trace (de)serialization — kotlinx JSON is the single source of truth.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Mongo access. We persist via kotlinx-JSON -> org.bson.Document.parse(), so we
    // need the driver + bson (transitive) but NOT the kotlinx BSON POJO codec.
    implementation("org.mongodb:mongodb-driver-kotlin-sync:5.2.1")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Inject local secrets into the test JVM so System.getenv(...) resolves (live Mongo test).
    ghostrunSecretKeys.forEach { key -> secret(key)?.let { environment(key, it) } }
}

kotlin {
    jvmToolchain(17)
}

// Dev utility: write the canonical demo trace to Mongo and print the stored shape.
tasks.register<JavaExec>("verifyStore") {
    group = "verification"
    description = "Write + read the canonical demo trace against the configured Mongo and print it."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.headout.ghostrun.store.VerifyStoreMainKt")
    ghostrunSecretKeys.forEach { key -> secret(key)?.let { environment(key, it) } }
}

// Load + print a trace by requestId (verify a capture landed in Mongo).
tasks.register<JavaExec>("loadTrace") {
    group = "verification"
    description = "Load a trace by requestId and print a summary. -Prequestid=<id> or env GHOSTRUN_TRACE_ID."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.headout.ghostrun.store.LoadTraceMainKt")
    (project.findProperty("requestid") as String?)?.let { args(it) }
    ghostrunSecretKeys.forEach { key -> secret(key)?.let { environment(key, it) } }
}

// Look up request mappings by identifier. Usage:
//   ./gradlew :core:lookupMappings -Pidentifier=booking_123 -PidentifierKey=bookingId
// If identifierKey is omitted, searches common keys like bookingId/paymentId/providerRef.
tasks.register<JavaExec>("lookupMappings") {
    group = "verification"
    description = "Find request mappings by identifier. -Pidentifier=<value> [-PidentifierKey=<key>]."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.headout.ghostrun.store.LookupMappingsMainKt")
    (project.findProperty("identifier") as String?)?.let { args(it) }
    (project.findProperty("identifierKey") as String?)?.let { args(it) }
    ghostrunSecretKeys.forEach { key -> secret(key)?.let { environment(key, it) } }
}

// Seed the demo trace(s) + CFG into Mongo and export offline JSON copies.
tasks.register<JavaExec>("seed") {
    group = "application"
    description = "Write the seeded checkout trace + demo CFG to Mongo and export offline JSON."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.headout.ghostrun.seed.SeedCheckoutTraceKt")
    ghostrunSecretKeys.forEach { key -> secret(key)?.let { environment(key, it) } }
}
