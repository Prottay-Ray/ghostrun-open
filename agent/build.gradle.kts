import java.util.Properties

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    // Fat-jar so the agent ships self-contained (core + kotlinx + mongo + byte-buddy) as one -javaagent jar.
    id("com.gradleup.shadow") version "8.3.5"
}

// Same secret resolution as :core — env first, then gitignored local.properties at the repo root.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(key: String): String? = System.getenv(key) ?: localProps.getProperty(key)

dependencies {
    // Reuse the canonical trace model + Mongo store; the agent never redefines the schema.
    implementation(project(":core"))

    // kotlinx JSON to build captured values (mirrors :core).
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // ByteBuddy: the instrumentation engine. Inlined advice rewrites target methods at load/retransform.
    implementation("net.bytebuddy:byte-buddy:1.15.11")

    // ASM: our OWN analysis engine for CFG-from-bytecode + block-probe insertion. We deliberately use
    // the standalone ASM (not ByteBuddy's shaded copy) so the analyzer is a stable, documented contract.
    implementation("org.ow2.asm:asm:9.7")
    implementation("org.ow2.asm:asm-tree:9.7")
    implementation("org.ow2.asm:asm-analysis:9.7")

    // Runtime self-attach for the capture test (gets an Instrumentation without a real -javaagent flag).
    testImplementation("net.bytebuddy:byte-buddy-agent:1.15.11")
    // MDC correlation in tests — the agent reads org.slf4j.MDC reflectively at runtime.
    testImplementation("org.slf4j:slf4j-api:2.0.16")
    // A real SLF4J provider with a working MDCAdapter so MDC.put/get actually stores values
    // (slf4j-simple / NOP providers discard MDC). Logback ships LogbackMDCAdapter.
    testRuntimeOnly("ch.qos.logback:logback-classic:1.5.12")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // ByteBuddyAgent.install() self-attaches to the running test JVM; modern JDKs gate that.
    jvmArgs("-Djdk.attach.allowAttachSelf=true")
    System.getProperty("ghostrun.debug")?.let { systemProperty("ghostrun.debug", it) }
    // Inject local secrets so an optional live-Mongo assertion (gated by assumeTrue) can resolve.
    listOf("GHOSTRUN_MONGO_URI", "GHOSTRUN_MONGO_DB").forEach { key ->
        secret(key)?.let { environment(key, it) }
    }
}

tasks.shadowJar {
    archiveBaseName.set("ghostrun-agent")
    archiveClassifier.set("")
    archiveVersion.set("") // produce a clean `ghostrun-agent.jar` for the -javaagent path
    manifest {
        attributes(
            "Premain-Class" to "com.headout.ghostrun.agent.GhostRunAgent",
            "Agent-Class" to "com.headout.ghostrun.agent.GhostRunAgent",
            "Can-Redefine-Classes" to "true",
            "Can-Retransform-Classes" to "true",
        )
    }

    // Relocate bundled libraries so the agent (loaded on the system classloader) can't clash with the
    // TARGET app's own copies of these libraries and crash it. We do NOT relocate `kotlin` (stdlib) —
    // it can't be safely relocated; on the shared classloader the app's copy is used.
    mergeServiceFiles() // mongo/bson ship META-INF/services that must follow the relocation
    relocate("org.bson", "ghostrun.shaded.org.bson")
    relocate("com.mongodb", "ghostrun.shaded.com.mongodb")
    relocate("net.bytebuddy", "ghostrun.shaded.net.bytebuddy")
    relocate("org.objectweb.asm", "ghostrun.shaded.org.objectweb.asm")
    relocate("kotlinx.serialization", "ghostrun.shaded.kotlinx.serialization")
}

kotlin {
    jvmToolchain(17)
}
