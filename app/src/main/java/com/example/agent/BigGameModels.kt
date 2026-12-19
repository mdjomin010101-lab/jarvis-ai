package com.example.agent

data class GamePlanFile(
    val path: String,
    val purpose: String,
    val exports: String = "",
    val dependencies: List<String> = emptyList()
)

data class GamePlanAsset(
    val path: String,
    val url: String,
    val license: String,
    val source: String,
    val type: String = "asset",
    val fallbackDescription: String = ""
)

data class GameBuildPlan(
    val title: String,
    val slugHint: String,
    val description: String,
    val files: List<GamePlanFile>,
    val assets: List<GamePlanAsset> = emptyList(),
    val cdnLibraries: List<String> = emptyList(),
    val notes: List<String> = emptyList()
)

sealed interface BigGameBuildEvent {
    data class Planning(val message: String) : BigGameBuildEvent
    data class PlanReady(
        val slug: String,
        val plan: GameBuildPlan,
        val resumed: Boolean
    ) : BigGameBuildEvent
    data class StepProgress(
        val stepIndex: Int,
        val totalSteps: Int,
        val filePath: String,
        val message: String
    ) : BigGameBuildEvent
    data class StepRetrying(
        val stepIndex: Int,
        val totalSteps: Int,
        val filePath: String,
        val attempt: Int,
        val error: String
    ) : BigGameBuildEvent
    data class AssetProgress(
        val index: Int,
        val total: Int,
        val assetPath: String,
        val message: String
    ) : BigGameBuildEvent
    data class Finalizing(val message: String) : BigGameBuildEvent
    data class Completed(
        val project: BuiltWebProject,
        val extras: GameProjectExtras,
        val reportText: String
    ) : BigGameBuildEvent
    data class Error(
        val message: String,
        val canResumeSlug: String? = null
    ) : BigGameBuildEvent
}

data class BigGameBuildStatus(
    val isActive: Boolean = false,
    val slug: String? = null,
    val stepIndex: Int = 0,
    val totalSteps: Int = 0,
    val currentFile: String = "",
    val message: String = "",
    val resumableSlug: String? = null
)

sealed interface GameApkBuildState {
    data object Idle : GameApkBuildState
    data class Building(val statusText: String) : GameApkBuildState
    data class Ready(
        val releasePageUrl: String,
        val directApkUrl: String,
        val apkFileName: String,
        val sizeBytes: Long,
        val releaseTag: String = ""
    ) : GameApkBuildState
    data class TooLarge(
        val sizeBytes: Long,
        val reason: String
    ) : GameApkBuildState
    data class Failed(val errorMessage: String) : GameApkBuildState
}

data class GameProjectExtras(
    val slug: String,
    val isBigGame: Boolean = false,
    val zipDownloadUrl: String = "",
    val fileCount: Int = 1,
    val totalSizeBytes: Long = 0L,
    val summaryNote: String = "",
    val buildStatus: String = "completed",
    val completedSteps: Int = 0,
    val totalSteps: Int = 0,
    val apkState: GameApkBuildState = GameApkBuildState.Idle
)

data class GameReleaseApkInfo(
    val releasePageUrl: String,
    val directApkUrl: String,
    val releaseTag: String,
    val releaseTitle: String,
    val apkFileName: String,
    val sizeBytes: Long
)
