import java.util.concurrent.Callable

plugins {
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.serialization") version "2.2.20"
    application
}

kotlin { jvmToolchain(21) }
application { mainClass.set("jobs.agent.MainKt") }

val ktor = "3.3.3"
val postgresBinaries = "17.12.0"
val embeddedRedis = "7.4.1"
// The PostgreSQL and Redis builds that the tests use, unpacked for scripts/local-stack. Nothing is installed system-wide.
val localStack: Configuration by configurations.creating { isTransitive = false }
dependencies {
    localStack("io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8:$postgresBinaries")
    localStack("com.github.lansheng228:embedded-redis:$embeddedRedis")
}
tasks.register<Sync>("localStackBinaries") {
    description = "Unpacks the macOS arm64 PostgreSQL and Redis binaries that scripts/local-stack runs."
    from(Callable { localStack.map { zipTree(it) } }) {
        include("postgres-darwin-arm_64.txz", "redis-server-*-darwin-arm64", "redis-cli-*-darwin-arm64")
    }
    into(layout.buildDirectory.dir("local-stack"))
}

dependencies {
    implementation("io.ktor:ktor-server-cio:$ktor")
    implementation("io.ktor:ktor-server-body-limit:$ktor")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11")
    implementation("org.postgresql:postgresql:42.7.14")
    implementation("com.zaxxer:HikariCP:6.3.0")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("org.flywaydb:flyway-core:11.15.0")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:11.15.0")
    implementation("redis.clients:jedis:5.2.0")
    // Official Claude SDK, used only inside the Anthropic adapter (ADR-006).
    implementation("com.anthropic:anthropic-java:3.17.0")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.32")
    testImplementation(kotlin("test-junit"))
    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.zonky.test:embedded-postgres:2.2.3")
    testRuntimeOnly(enforcedPlatform("io.zonky.test.postgres:embedded-postgres-binaries-bom:$postgresBinaries"))
    testRuntimeOnly("io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8")
    testImplementation("com.github.lansheng228:embedded-redis:$embeddedRedis")
}

tasks.test {
    // Opt-in check against the real public source: ./gradlew test -PliveHimalayas=true --tests '*LiveHimalayasSmokeTest'
    systemProperty("live.himalayas", providers.gradleProperty("liveHimalayas").getOrElse("false"))
    testLogging { showStandardStreams = providers.gradleProperty("liveHimalayas").isPresent }
}

// Exercise the actual shared HTTP client when both builds are available in the monorepo.
if (providers.gradleProperty("withMobileContract").orNull == "true") {
    tasks.compileTestKotlin {
        source("../mobile/shared/src/commonMain/kotlin/jobs/agent/mobile/AccountApi.kt")
        source("../mobile/shared/src/commonMain/kotlin/jobs/agent/mobile/JobsApi.kt")
        source("../mobile/shared/src/commonMain/kotlin/jobs/agent/mobile/MatchingApi.kt")
        source("../mobile/shared/src/commonMain/kotlin/jobs/agent/mobile/OpportunitiesApi.kt")
        source("../integration/MobileOverHttpTest.kt")
    }
}
