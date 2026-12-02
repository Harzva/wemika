plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

val customBuildRoot = providers.gradleProperty("buildRoot").orNull?.takeIf { it.isNotBlank() }
if (customBuildRoot != null) {
    val rootBuildDir = file(customBuildRoot)
    layout.buildDirectory.set(rootBuildDir)
    subprojects {
        layout.buildDirectory.set(rootBuildDir.resolve(name))
    }
}
