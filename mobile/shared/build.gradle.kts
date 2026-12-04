plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
}

kotlin {
    androidLibrary {
        namespace = "jobs.agent.shared"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}
    }
    listOf(iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            baseName = "JobAgentKit"
            isStatic = true
        }
    }
    val ktor = "3.3.3"
    sourceSets {
        commonMain.dependencies {
            implementation(compose.material3)
            implementation("io.ktor:ktor-client-core:$ktor")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
        }
        androidMain.dependencies { implementation("io.ktor:ktor-client-okhttp:$ktor") }
        iosMain.dependencies { implementation("io.ktor:ktor-client-darwin:$ktor") }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("io.ktor:ktor-client-mock:$ktor")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
    }
}
