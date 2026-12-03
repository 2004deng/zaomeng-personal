package top.wkbin.zaomeng.ktor.services

private val dialogueSpeakerDecoration = Regex("[（(\\[【].*?[）)\\]】]")
private const val DIALOGUE_SPEAKER_TRIM_CHARS = "　 \t·:：,，.。!！?？;；、\"'“”‘’*_-—"

/** 最终解析与流式过滤共用同一名称键，避免合法正文只在提交后才出现。 */
fun normalizeDialogueSpeaker(value: String): String =
    dialogueSpeakerDecoration.replace(value, "")
        .trim { it in DIALOGUE_SPEAKER_TRIM_CHARS }
        .filterNot(Char::isWhitespace)
        .lowercase()

/** 场景发言只承载正文，不承载角色内心。 */
fun isDialogueSceneSpeaker(value: String): Boolean =
    normalizeDialogueSpeaker(value).let { it == "旁白" || it == "场景提示" }
