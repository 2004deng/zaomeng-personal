package top.wkbin.zaomeng.ktor.services

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialoguePromptRulesTest {
    @Test
    fun `narration style starts with a scene beat like the count and output rules`() {
        val narration = DialoguePromptRules.responseStyleRule("observe", "narration")
        assertTrue(narration.contains("First continue from where the user's narration ends with one scene-level 场景提示 or 旁白 beat"))
        assertTrue(narration.contains("Beyond that opening beat"))
        assertFalse(narration.contains("director beat"))

        val plot = DialoguePromptRules.responseStyleRule("observe", "plot")
        assertTrue(plot.contains("A director beat still requires its concrete story change."))
        assertFalse(plot.contains("user's narration ends"))

        val actNarration = DialoguePromptRules.responseStyleRule("act", "narration", "沈照")
        assertTrue(actNarration.contains("one scene-level 场景提示 or 旁白 beat"))
        assertTrue(actNarration.contains("never generate 沈照's line or action response"))
    }

    @Test
    fun `user agency rule lists the identities owned by the user`() {
        val act = DialoguePromptRules.userAgencyRule(
            "act",
            mapOf("forbidden_responders" to listOf("沈照"), "controlled_character" to "沈照", "speaker" to "沈照"),
        )
        assertTrue(act.contains("用户控制权：沈照 属于用户一侧"))

        val insert = DialoguePromptRules.userAgencyRule(
            "insert",
            mapOf("forbidden_responders" to listOf("阿青"), "speaker" to "阿青"),
        )
        assertTrue(insert.contains("用户控制权：阿青 属于用户一侧"))

        val actWithoutForbiddenResponders = DialoguePromptRules.userAgencyRule(
            "act",
            mapOf("controlled_character" to "沈照", "speaker" to "沈照"),
        )
        assertTrue(actWithoutForbiddenResponders.contains("用户控制权：沈照 属于用户一侧"))

        val insertWithoutForbiddenResponders = DialoguePromptRules.userAgencyRule(
            "insert",
            mapOf("speaker" to "阿青"),
        )
        assertTrue(insertWithoutForbiddenResponders.contains("用户控制权：阿青 属于用户一侧"))

        val observe = DialoguePromptRules.userAgencyRule("observe", mapOf("speaker" to "User"))
        assertTrue(observe.contains("用户控制权：用户控制的身份 属于用户一侧"))
    }
}
