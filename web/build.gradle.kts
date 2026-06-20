import java.util.Properties

plugins {
    kotlin("jvm")
    application
}

// Secret resolution (env -> gitignored local.properties), mirroring :core.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(key: String): String? = System.getenv(key) ?: localProps.getProperty(key)

val ktorVersion = "2.3.12"

dependencies {
    implementation(project(":core")) // load traces for the server-side web fallback
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-cio:$ktorVersion")

    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("com.headout.ghostrun.web.ReplayServerKt")
}

// `./gradlew :web:run` needs the Mongo URI for the web fallback viewer.
tasks.named<JavaExec>("run") {
    listOf("GHOSTRUN_MONGO_URI", "GHOSTRUN_MONGO_DB", "GHOSTRUN_WEB_PORT").forEach { key ->
        secret(key)?.let { environment(key, it) }
    }
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    jvmToolchain(17)
}
