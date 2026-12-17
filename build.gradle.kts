plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("io.ktor.plugin")
    id("org.jetbrains.kotlinx.kover")
}

group = "ru.omsu.quietwater"
version = "1.0.0"

val ktorVersion: String by project
val serializationJsonVersion: String by project
val logbackVersion: String by project
val kafkaVersion: String by project
val flywayVersion: String by project
val postgresVersion: String by project
val hikariVersion: String by project
val junitJupiterVersion: String by project
val junitPlatformLauncherVersion: String by project
val jvmToolchainVersion: String by project
val mavenCentralUrl: String by project
val mavenCentralMirrorUrl: String by project

repositories {
    maven {
        url = uri(mavenCentralMirrorUrl)
    }
    maven {
        url = uri(mavenCentralUrl)
    }
}

kotlin {
    jvmToolchain(jvmToolchainVersion.toInt())
}

application {
    mainClass.set("ru.omsu.quietwater.QuietWaterApplicationKt")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8")
}

dependencies {
    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-netty-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktorVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationJsonVersion")
    implementation("ch.qos.logback:logback-classic:$logbackVersion")
    implementation("org.apache.kafka:kafka-clients:$kafkaVersion")
    implementation("org.flywaydb:flyway-core:$flywayVersion")
    implementation("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    implementation("org.postgresql:postgresql:$postgresVersion")
    implementation("com.zaxxer:HikariCP:$hikariVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter-api:$junitJupiterVersion")
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    testImplementation("io.ktor:ktor-client-content-negotiation-jvm:$ktorVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformLauncherVersion")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        showStandardStreams = true
    }
    val coverageReport = gradle.startParameter.taskNames.any { name ->
        name.substringAfterLast(':').startsWith("kover")
    }
    if (coverageReport) {
        filter {
            excludeTestsMatching("ru.omsu.quietwater.domain.PaperAccountReplayTest*")
        }
    }
}
