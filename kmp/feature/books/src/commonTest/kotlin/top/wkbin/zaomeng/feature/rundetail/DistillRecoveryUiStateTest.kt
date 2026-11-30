package top.wkbin.zaomeng.feature.rundetail

import kotlin.test.*
import top.wkbin.zaomeng.data.api.*

class DistillRecoveryUiStateTest {
    @Test
    fun `legacy ready books without a distillation checkpoint do not require recovery`() {
        val legacy = RunManifestDto(status = "ready", lockedCharacters = listOf("甲"))
        assertFalse(legacy.needsDistillRecovery)
    }

    @Test
    fun `ready partial books expose recovery without hiding available personas`() {
        val run = RunManifestDto(status = "ready", lockedCharacters = listOf("甲", "乙"),
            progress = RunProgressDto(completedCharacters = listOf("甲"), failedCharacters = listOf("乙"), graphStatus = "failed"),
            artifactIndex = ArtifactIndexDto(listOf(PersonaIndexDto("甲"))))
        assertTrue(run.needsDistillRecovery)
        assertEquals(listOf("乙"), run.unfinishedCharacters)
        assertEquals(listOf("甲"), run.availableCharacters)
    }

    @Test
    fun `failed graph alone remains actionable after all profiles completed`() {
        val run = RunManifestDto(status = "ready", lockedCharacters = listOf("甲", "乙"),
            progress = RunProgressDto(completedCharacters = listOf("甲", "乙"), graphStatus = "failed"))
        assertTrue(run.needsDistillRecovery)
        assertTrue(run.unfinishedCharacters.isEmpty())
        assertFalse(run.copy(progress = run.progress.copy(graphStatus = "complete")).needsDistillRecovery)
    }

    @Test
    fun `running stop request does not expose restart actions`() {
        val run = RunManifestDto(status = "running", lockedCharacters = listOf("甲", "乙"),
            progress = RunProgressDto(stage = "stopping", graphStatus = "running"), control = RunControlDto(stopRequested = true))
        assertFalse(run.needsDistillRecovery)
        assertFalse(run.isTerminal)
    }

    @Test
    fun `imported cards and one-person skipped graph do not look like failed distillation`() {
        val card = RunManifestDto(status = "ready", entrypoint = "sillytavern", lockedCharacters = listOf("甲"))
        assertFalse(card.needsDistillRecovery)
        val single = RunManifestDto(status = "ready", lockedCharacters = listOf("甲"),
            progress = RunProgressDto(completedCharacters = listOf("甲"), graphStatus = "skipped"))
        assertFalse(single.needsDistillRecovery)
    }
}
