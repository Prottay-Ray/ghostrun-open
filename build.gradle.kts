plugins {
    kotlin("jvm") version "2.0.21" apply false
    kotlin("plugin.serialization") version "2.0.21" apply false
}

allprojects {
    group = "com.headout.ghostrun"
    version = "0.2.0"

    repositories {
        mavenCentral()
    }
}
