import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

kotlin { jvmToolchain(21) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        intellijIdea("2026.2.5")
        testFramework(TestFrameworkType.Platform)
        // -PzigBrains=32.0.0-262 tests and runs next to the Zig language plugin most users have.
        providers.gradleProperty("zigBrains").orNull?.let {
            plugin("com.falsepattern.zigbrains", it)
            plugin("com.redhat.devtools.lsp4ij", "0.30.2") // required by ZigBrains
        }
    }
}

intellijPlatform {
    pluginVerification { ides { recommended() } }
}
