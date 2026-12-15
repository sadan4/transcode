plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ktlint)
}

ktlint { version.set(libs.versions.ktlint.cli) }

dependencies { ktlintRuleset(libs.compose.rules.ktlint) }

kotlin {
    jvmToolchain(21)

    jvm {
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
            systemProperty("kotlin-logging.logStartupMessage", "false")
            testLogging {
                events("started", "passed", "skipped", "failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    sourceSets {
        jvmMain.dependencies {
            implementation(libs.compose.desktop)
            implementation(libs.compose.material3)
            implementation(libs.kotlinx.coroutinesCore)
            implementation(libs.kotlinx.coroutinesSwing)
            implementation(libs.kotlinx.serializationJson)
            implementation(libs.jbr.api)
            implementation(libs.kotlin.logging)
            implementation(libs.logback.classic)
            implementation(libs.dbus.java.core)
            implementation(libs.dbus.java.transportUnixsocket)
        }
        jvmTest.dependencies {
            implementation(libs.kotest.runnerJunit5)
            implementation(libs.kotest.assertionsCore)
            implementation(libs.kotest.property)
        }
    }
}

compose.desktop {
    application {
        mainClass = "zip.sadan.transcode.MainKt"
        jvmArgs += "-Dkotlin-logging.logStartupMessage=false"

        nativeDistributions {
            packageName = "transcode"
        }
    }
}
