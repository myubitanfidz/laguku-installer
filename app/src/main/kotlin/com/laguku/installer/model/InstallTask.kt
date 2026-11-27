package com.laguku.installer.model

sealed class InstallState {
    data object Queued : InstallState()
    data object ResolvingMetadata : InstallState()
    data object FetchingLyrics : InstallState()
    data class Downloading(val progress: Int) : InstallState()
    data object Tagging : InstallState()
    data object Installing : InstallState()
    data class Completed(val audioUri: String, val lrcFileName: String) : InstallState()
    data class Failed(val reason: String) : InstallState()
}

data class InstallTask(
    val id: String,
    val queryOrUrl: String,
    val title: String,
    val artist: String,
    val format: AudioFormat,
    val state: InstallState = InstallState.Queued,
    val progressPercent: Int = 0,
    val dominantColor: Int? = null
)
