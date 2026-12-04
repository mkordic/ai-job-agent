plugins {
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.serialization") version "2.2.20"
    application
}

kotlin { jvmToolchain(21) }
application { mainClass.set("jobs.agent.MainKt") }

val ktor = "3.3.3"
dependencies {
    implementation("io.ktor:ktor-server-cio:$ktor")
    implementation("io.ktor:ktor-server-body-limit:$ktor")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11")
    implementation("org.postgresql:postgresql:42.7.14")
    implementation("org.flywaydb:flyway-core:11.15.0")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:11.15.0")
    implementation("redis.clients:jedis:5.2.0")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.32")
    testImplementation(kotlin("test-junit"))
    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.zonky.test:embedded-postgres:2.2.3")
    testRuntimeOnly(enforcedPlatform("io.zonky.test.postgres:embedded-postgres-binaries-bom:17.12.0"))
    testRuntimeOnly("io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8")
    testImplementation("com.github.lansheng228:embedded-redis:7.4.1")
}

// Exercise the actual shared HTTP client when both builds are available in the monorepo.
if (providers.gradleProperty("withMobileContract").orNull == "true") {
    tasks.compileTestKotlin {
        source("../mobile/shared/src/commonMain/kotlin/jobs/agent/mobile/AccountApi.kt")
        source("../integration/MobileOverHttpTest.kt")
    }
}
