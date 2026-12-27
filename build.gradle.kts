plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.composeHotReload) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
}

// The version numbers are defined in the AudioBridgeVersion object in AudioBridge.kt.
// That is the only place that needs to be updated for a release.
val audioBridgeSource = "audio-bridge/src/commonMain/kotlin/com/softsynth/audiobridge/AudioBridge.kt"
val audioBridgeText = providers.fileContents(layout.projectDirectory.file(audioBridgeSource)).asText.get()

version = listOf("MAJOR", "MINOR", "REVISION").joinToString(".") { name ->
    Regex("""^\s*private const val $name = (\d+)\b""", RegexOption.MULTILINE)
        .find(audioBridgeText)?.groupValues?.get(1)
        ?: throw GradleException("Could not find 'private const val $name = <number>' in $audioBridgeSource")
}