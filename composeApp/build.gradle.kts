plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ktfmt)
}

ktfmt { kotlinLangStyle() }

kotlin {
    jvmToolchain(21)

    jvm {
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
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

        nativeDistributions {
            packageName = "transcode"
        }
    }
}
