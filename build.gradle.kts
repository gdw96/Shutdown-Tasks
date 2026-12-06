import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.10.4"
}

group = "dev.gdw"
version = "1.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// Configure IntelliJ Platform Gradle Plugin
// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    intellijPlatform {
        create(IntelliJPlatformType.IntellijIdea, "2025.2.4")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)

        // Add necessary plugin dependencies for compilation here, example:
        // bundledPlugin("com.intellij.java")
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "252"
        }
        changeNotes = """
            <h3>Version 1.1.0</h3>
            <ul>
                <li><strong>Cancel now stops the whole batch:</strong> previously, canceling the progress dialog only skipped the wait - subsequent tasks were still launched. Remaining tasks are now skipped as expected.</li>
                <li><strong>Processes are no longer orphaned:</strong> when a task exceeds its timeout or is canceled, its process is now terminated instead of being left running in the background.</li>
                <li><strong>Instant completion detection:</strong> the next task starts as soon as the current process terminates, instead of being detected by periodic polling.</li>
                <li><strong>Failed starts no longer consume the timeout:</strong> a configuration that cannot start is reported immediately with its name, instead of silently waiting for the full timeout.</li>
                <li>Fixed a crash when pressing the Edit button in the task list with no task selected.</li>
            </ul>
            <h3>Version 1.0.1</h3>
            <ul>
                <li>Fixed an issue that could cause an error when selecting run configurations.</li>
                <li>Improved the stability of the shutdown task configuration screen.</li>
                <li>Improved validation when adding or saving shutdown tasks.</li>
            </ul>
            """.trimIndent()
    }

    pluginVerification {
        ides {
            recommended()
        }
    }
}

tasks {
    // Set the JVM compatibility versions
    withType<JavaCompile> {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}