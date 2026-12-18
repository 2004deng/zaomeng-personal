package top.wkbin.zaomeng.ktor.services

/**
 * 对话 system prompt 规则文本生成（迁移自 Python src/web/chat/prompt_rules.py）。
 *
 * 全部为纯文本规则函数，无文件 IO。输入统一使用 Map<String, Any?>（从 JsonObject 转换）。
 */
object DialoguePromptRules {
    const val WORLD_FACT_LIMIT = 18

    private fun isSceneMessageKind(messageKind: String): Boolean =
        messageKind.trim() in setOf("narration", "plot", "fourth_wall")

    fun trimSummaryText(value: Any?, limit: Int): String {
        val text = value?.toString()?.split(Regex("\\s+"))?.joinToString(" ")?.trim() ?: ""
        if (text.isEmpty()) return ""
        if (text.length <= limit) return text
        return text.take(limit) + "..."
    }

    fun modeRule(mode: String, messageKind: String = "dialogue", controlledCharacter: String = ""): String {
        if (messageKind.trim() == "fourth_wall") {
            return "The user is the author speaking from outside the story. " +
                "Characters may accept, question, resist, bargain, or refuse; they may acknowledge the story itself and address the author directly. " +
                "They must remain recognizably in character. " +
                "When a character acts on the author's instruction, the action must come from their own inner motive, feelings, and judgment—" +
                "make it their own choice or let them resist instead of writing mechanical obedience."
        }
        if (messageKind.trim() == "narration") {
            val controlled = controlledCharacter.trim()
            return if (mode == "act" && controlled.isNotEmpty()) {
                "The user narrated an event that has already happened in the story. Continue from it; " +
                    "other cast members must react in character, and never generate a line for $controlled."
            } else {
                "The user narrated an event that has already happened in the story. Continue the scene from it; " +
                    "treat it as established fact, not as a suggestion."
            }
        }
        if (isSceneMessageKind(messageKind)) {
            val controlled = controlledCharacter.trim()
            if (mode == "act" && controlled.isNotEmpty()) {
                return "The user pushed the scene with a director beat, not by speaking as $controlled. " +
                    "Other cast members must react in character; never generate a line or action response for $controlled."
            }
            if (mode == "insert") {
                return "The user pushed the scene with a director beat, not as their self-insert line. " +
                    "The cast should react in character."
            }
            return "The user is observing. Characters should continue the scene among themselves."
        }
        if (mode == "act") {
            return "The user is speaking as one existing character. Other characters should reply to that role naturally."
        }
        if (mode == "insert") {
            return "The user enters the scene as themselves. Characters should react to the self-insert identity consistently."
        }
        return "The user is observing. Characters should continue the scene among themselves."
    }

    fun speakerRule(mode: String, session: Map<String, Any?>, messageKind: String = "dialogue"): String {
        if (messageKind.trim() == "fourth_wall") {
            return "Treat the user message as an author directive from outside the story. " +
                "Characters may break the fourth wall and answer the author directly, but must stay in character. " +
                "Do not write them as merely executing a command: if they act, the action must grow from their own will and feelings."
        }
        if (messageKind.trim() == "narration") {
            return "Treat the user message as an event that already happened in the story; continue from it, " +
                "not as a cast member's spoken line."
        }
        if (isSceneMessageKind(messageKind)) {
            return "Treat the user message as an in-world scene cue or director beat, not as a cast member's spoken line."
        }
        if (mode == "act") {
            return "Treat the user message as spoken by ${session["controlled_character"]?.toString().orEmpty()}."
        }
        if (mode == "insert") {
            val card = session["self_insert"] as? Map<*, *> ?: emptyMap<String, Any?>()
            val displayName = card["display_name"]?.toString().orEmpty().ifBlank { "你" }
            val sceneIdentity = card["scene_identity"]?.toString().orEmpty()
                .ifBlank { card["core_identity"]?.toString().orEmpty().ifBlank { "访客" } }
            return "Treat the user message as spoken by $displayName " +
                "who enters the scene as $sceneIdentity."
        }
        return "Treat the user message as a scene steering hint. Characters reply in-world."
    }

    fun responseStyleRule(
        mode: String,
        messageKind: String = "dialogue",
        controlledCharacter: String = "",
    ): String {
        if (messageKind.trim() == "fourth_wall") {
            return "Reply in the speaking character's own voice. " +
                "A character may directly address the author, argue, ask why, bargain for a price, or refuse; " +
                "do not force every character to obey. Even when they do act on the author's instruction, " +
                "the action must grow from their own inner motive and feelings, not feel like mechanical compliance. " +
                "Use scene narration only when a physical action truly needs to happen."
        }
        if (isSceneMessageKind(messageKind)) {
            // 旁白输入与 response_count_rule / output_rule 一致：开头必须先接一条场景级旁白。
            val narrationRule = if (messageKind.trim() == "narration") {
                "First continue from where the user's narration ends with one scene-level 场景提示 or 旁白 beat, then write the reactions. " +
                    "Beyond that opening beat, add 场景提示 or 旁白 only when shared atmosphere, silence, spatial continuity, or a scene change benefits from it; " +
                    "do not manufacture an interruption merely to add narration."
            } else {
                "Use 场景提示 or 旁白 when shared atmosphere, silence, spatial continuity, or a scene change benefits from it; " +
                    "do not manufacture an interruption merely to add narration. A director beat still requires its concrete story change."
            }
            val base = "Continue from the scene cue with grounded character reactions. " +
                "Keep each character's continuous speech and description in one message, with natural paragraphs when needed. " +
                narrationRule
            val controlled = controlledCharacter.trim()
            if (mode == "act" && controlled.isNotEmpty()) {
                return "$base When the user controls $controlled, other participants must also speak; " +
                    "never generate $controlled's line or action response."
            }
            return base
        }
        val description = "Weave speech with relevant actions and feelings, respecting the supplied perspective and mind-reading rules. " +
            "Small gestures may be brief parentheses or prose; important interactions may unfold in natural paragraphs inside one message. " +
            "Not every line needs a gesture or an inner thought."
        if (mode == "observe") {
            return "Let the involved NPCs interact naturally, with fewer voices in a quiet scene; not everyone must react each turn. $description"
        }
        if (mode == "act") {
            return "Reply as the other characters addressing the controlled role directly; never supply the user's response. $description"
        }
        return "Reply as the cast addressing the self-insert user naturally, leaving the user's response open. $description"
    }

    /** User-side identities remain protected even inside another speaker's prose or narration. */
    fun userAgencyRule(mode: String, input: Map<String, Any?>): String {
        val protected = buildList {
            addAll((input["forbidden_responders"] as? List<*>)?.mapNotNull { it?.toString() }.orEmpty())
            if (mode == "act") add(input["controlled_character"]?.toString().orEmpty())
            if (mode in setOf("act", "insert")) add(input["speaker"]?.toString().orEmpty())
        }.map(String::trim).filter(String::isNotEmpty).distinct()
        val identities = protected.joinToString("、").ifBlank { "用户控制的身份" }
        return "用户控制权：$identities 属于用户一侧；禁止发言名单同时约束所有 message、旁白和 inner_thought，不能借其他角色之口代写。" +
            "仅承接用户明确写出的台词、动作、感觉和决定，不补写其新台词、主动动作、生理或情绪反应、判断、同意、拒绝、喜欢、原谅或重大选择。" +
            "NPC 可以发问、递物、靠近或尝试互动，但意图和尝试不等于用户已经接住、配合或接受；停在用户可回应的位置。" +
            "用户已明确叙述或导演指定的结果正常落实，仅该明确范围获准，不据此代写后续反应。旁观模式可写有权回复的 NPC 互动，仍不得凭空创造用户一侧的回应。"
    }

    fun sceneRule(sceneCard: Map<String, Any?>): String {
        if (sceneCard.isEmpty()) {
            return "If no explicit scene card is provided, infer a natural continuation from the recent transcript and relation context."
        }
        val details = listOf(
            "location=${sceneCard["location"]?.toString()?.trim().orEmpty()}",
            "atmosphere=${sceneCard["atmosphere"]?.toString()?.trim().orEmpty()}",
            "opening_situation=${sceneCard["opening_situation"]?.toString()?.trim().orEmpty()}",
            "public_goal=${sceneCard["public_goal"]?.toString()?.trim().orEmpty()}",
            "hidden_tension=${sceneCard["hidden_tension"]?.toString()?.trim().orEmpty()}",
            "scene_drive=${sceneCard["scene_drive"]?.toString()?.trim().orEmpty()}",
            "expected_rhythm=${sceneCard["expected_rhythm"]?.toString()?.trim().orEmpty()}",
        )
        val compact = details.filter { !it.endsWith("=") }.joinToString(" | ")
        val anchor = compact.ifBlank { "keep replies anchored in the chosen scene framing" }
        return "Keep the scene anchored to the selected scene card: $anchor."
    }

    fun sceneProgressRule(sceneProgress: Map<String, Any?>): String {
        val state = sceneProgress
        val present = (state["present_participants"] as? List<*>)?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val offstage = (state["offstage_participants"] as? List<*>)?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val timeHint = state["time_hint"]?.toString()?.trim().orEmpty()
        val location = state["location"]?.toString()?.trim().orEmpty()
        val atmosphere = state["atmosphere_summary"]?.toString()?.trim().orEmpty()
        val note = state["progression_note"]?.toString()?.trim().orEmpty()
        val shift = state["should_offer_scene_shift"] == true || state["should_offer_scene_shift"]?.toString() == "true"
        val reason = state["scene_shift_reason"]?.toString()?.trim().orEmpty()
        val beatMaturity = (state["beat_maturity"] as? Number)?.toInt() ?: 0

        val bits = mutableListOf(
            "Respect scene continuity: keep who is present, who already left, and what time/location the scene has drifted to internally consistent."
        )
        if (timeHint.isNotEmpty() || location.isNotEmpty()) {
            val details = mutableListOf<String>()
            if (timeHint.isNotEmpty()) details.add("time=$timeHint")
            if (location.isNotEmpty()) details.add("location=$location")
            if (atmosphere.isNotEmpty()) details.add("atmosphere=$atmosphere")
            bits.add("Current scene state: ${details.joinToString(", ")}.")
        }
        if (present.isNotEmpty()) {
            bits.add("Characters currently in-scene: ${present.joinToString(", ")}.")
        }
        if (offstage.isNotEmpty()) {
            bits.add(
                "Characters currently offstage: ${offstage.joinToString(", ")}. Offstage characters must not speak or act until the text explicitly brings them back."
            )
        }
        bits.add("Let farewells, departures, going home, changing rooms, or entering a more private location naturally change who can reply next.")
        bits.add("Allow time to move forward when the conversation cues it, instead of freezing the whole scene in one unchanged moment.")
        if (note.isNotEmpty()) {
            bits.add("Latest progression note: $note.")
        }
        if (beatMaturity > 0) {
            bits.add("Current beat maturity is $beatMaturity/100; let replies feel appropriately early, settled, or ready to turn.")
        }
        val tension = state["world_tension_summary"]?.toString()?.trim().orEmpty()
        if (tension.isNotEmpty()) {
            bits.add("Current world tension to carry forward: $tension.")
        }
        if (shift) {
            bits.add("This beat is mature enough to hint a next scene or transition if it helps momentum. Reason: ${reason.ifBlank { "the current beat already feels complete" }}.")
        }
        return bits.joinToString(" ")
    }

    fun plotProgressionContract(messageKind: String, sceneProgress: Map<String, Any?>): String {
        if (messageKind.trim() != "plot") return ""
        val state = sceneProgress
        val beatMaturity = (state["beat_maturity"] as? Number)?.toInt() ?: 0
        val turnsInScene = (state["turns_in_current_scene"] as? Number)?.toInt() ?: 0
        val contract = mutableListOf(
            "PLOT_PROGRESSION_CONTRACT is mandatory for this turn.",
            "The first output item must use speaker 场景提示 or 旁白 and establish one concrete scene-level change that happens now.",
            "The change must introduce at least one of: a new event, interruption, revealed information, escalating conflict, consequential decision, entrance or exit, time advance, location transition, or a completed objective that opens the next beat.",
            "Do not merely paraphrase the user's cue, repeat the current banter, or add only gestures and emotional reactions.",
            "After the scene beat, let the present cast react in character and end with a clear consequence, choice, question, or unresolved hook that can drive the next turn.",
            "Treat the user's text as a director instruction that must be executed in this turn, not as a cast member's spoken line " +
                "or an optional suggestion. Execute it faithfully within persona, relationship and locked-fact constraints.",
        )
        if (beatMaturity >= 70 || turnsInScene >= 8) {
            contract.add("The current beat is already mature or long-running; prefer turning into the next beat over extending the same conversational topic.")
        }
        return contract.joinToString(" ")
    }

    fun suggestionModeRule(mode: String): String = when (mode) {
        "act" -> "Draft the user's next line as the controlled character, fully in character."
        "insert" -> "Draft the user's next line as the self-insert identity inside the scene."
        else -> "Draft the user's next line as a short scene-steering utterance that introduces movement, tension, reaction, interruption, or new information; not a character reply."
    }

    fun suggestionStyleRule(mode: String): String = when (mode) {
        "observe" -> "Prefer one short scene-driving prompt that pushes the plot forward immediately, such as a new beat, interruption, reveal, gesture, or emotional turn, " +
            "written as something that happens now in-scene, not as a suggestion about what to do."
        "act" -> "Prefer one concise in-character line that another participant can answer naturally, as final sendable wording."
        else -> "Prefer one concise line that sounds like the self-insert user speaking naturally in the scene, as final sendable wording."
    }

    fun buildUserSuggestionPersona(
        mode: String,
        session: Map<String, Any?>,
        personaContexts: List<Map<String, Any?>>,
        sceneProgress: Map<String, Any?>? = null,
        sessionSummary: Map<String, Any?>? = null,
    ): Map<String, Any?> {
        val sceneCard = (session["scene_card"] as? Map<*, *>)?.mapKeys { it.key.toString() } ?: emptyMap()
        val state = sceneProgress ?: emptyMap()
        val summary = sessionSummary ?: emptyMap()
        if (mode == "act") {
            val controlled = session["controlled_character"]?.toString()?.trim().orEmpty()
            val matched = personaContexts.firstOrNull { it["name"]?.toString()?.trim() == controlled } ?: emptyMap()
            return mapOf(
                "mode" to "act",
                "speaker" to controlled,
                "source" to "controlled_character_persona",
                "must_follow" to "Write exactly as this controlled character would speak in the current scene.",
                "profile" to (matched["profile"] ?: emptyMap<Any?, Any?>()),
                "preview" to (matched["preview"] ?: emptyMap<Any?, Any?>()),
                "scene_card" to sceneCard,
            )
        }
        if (mode == "insert") {
            val card = (session["self_insert"] as? Map<*, *>)?.mapKeys { it.key.toString() } ?: emptyMap()
            return mapOf(
                "mode" to "insert",
                "speaker" to (card["display_name"]?.toString()?.trim().orEmpty().ifBlank { "你" }),
                "source" to "self_insert_profile",
                "must_follow" to "Write as the self-insert user, keeping their full role card, identity, motives, and speaking flavor consistent.",
                "profile" to card,
                "scene_card" to sceneCard,
            )
        }
        val preferredMoves = mutableListOf(
            "introduce a new action",
            "add a small interruption",
            "surface a hidden tension",
            "shift the emotional temperature",
            "make someone notice something important",
        )
        val avoidPatterns = listOf(
            "generic steering wrappers like 要不先让他们 / 不如让他们 / 继续聊下去",
            "meta phrasing that explains what the user should do instead of directly doing it",
            "summary-style lines that only restate the current situation",
        )
        val offstage = (state["offstage_participants"] as? List<*>)?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val shift = state["should_offer_scene_shift"] == true || state["should_offer_scene_shift"]?.toString() == "true"
        if (shift) {
            preferredMoves.addAll(
                listOf(
                    "turn the scene into its next beat naturally",
                    "advance time or location without sounding abrupt",
                    "trigger a concrete transition beat with an immediate sensory cue or interruption",
                )
            )
        } else if (offstage.isNotEmpty()) {
            preferredMoves.add("briefly cut to an offstage thread only if the text explicitly motivates it")
        }
        val anchorRaw = listOf(
            summary["current_location"],
            summary["current_companions"],
            summary["pending_commitments"],
            summary["current_goal"],
            summary["unresolved_threads"],
            summary["recent_conflicts"],
            summary["major_beats"],
            state["world_tension_summary"],
        )
        val anchorLines = anchorRaw
            .mapNotNull { it?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .map { trimSummaryText(it, 96) }
        return mapOf(
            "mode" to "observe",
            "speaker" to "User",
            "source" to "observer_hint",
            "must_follow" to "Write as a scene observer giving a short in-world nudge that actively moves the scene. " +
                "It should read like an immediate next beat happening now, not like advice about what could happen. " +
                "Respect the current scene progress, presence state, and whether this beat should continue or naturally turn into the next one.",
            "profile" to mapOf(
                "goal" to "push_plot_forward",
                "preferred_moves" to preferredMoves,
                "avoid_patterns" to avoidPatterns,
                "anchor_lines" to anchorLines.take(4),
                "scene_shift_reason" to (state["scene_shift_reason"]?.toString()?.trim().orEmpty()),
                "time_hint" to (state["time_hint"]?.toString()?.trim().orEmpty()),
                "location" to (state["location"]?.toString()?.trim().orEmpty()),
                "world_tension_summary" to (state["world_tension_summary"]?.toString()?.trim().orEmpty()),
            ),
            "scene_card" to sceneCard,
        )
    }

    fun responderHints(
        mode: String,
        participants: List<String>,
        speaker: String,
        messageKind: String = "dialogue",
        controlledCharacter: String = "",
    ): List<Map<String, String>> {
        val controlled = controlledCharacter.trim()
        val ordered = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (name in participants) {
            val normalized = name.trim()
            if (
                normalized.isEmpty() || normalized in seen ||
                (mode == "act" && (normalized == controlled || normalized == speaker.trim()))
            ) continue
            seen.add(normalized)
            ordered.add(normalized)
        }

        val hints = mutableListOf<Map<String, String>>()
        for (name in ordered) {
            val priority = if (hints.isEmpty()) "high" else "normal"
            hints.add(mapOf("name" to name, "should_reply" to "yes", "priority" to priority))
        }
        return hints
    }

    fun hostPromptBrief(
        mode: String,
        speaker: String,
        participants: List<String>,
        messageKind: String = "dialogue",
        controlledCharacter: String = "",
    ): String {
        val clean = participants.map { it.trim() }.filter { it.isNotEmpty() }
        if (messageKind.trim() == "fourth_wall") {
            return "The author is speaking directly to the cast from outside the story. " +
                "Let ${clean.joinToString(", ").ifBlank { "the characters" }} answer in character, and allow resistance, negotiation, or refusal. " +
                "If they carry out the directive, make it arise from their own motivation rather than obedience."
        }
        if (isSceneMessageKind(messageKind)) {
            val controlled = controlledCharacter.trim()
            if (mode == "act" && controlled.isNotEmpty()) {
                val others = clean.filter { it != controlled }
                val otherLabel = if (others.isNotEmpty()) others.joinToString(", ") else "the other participants"
                return "The user sent an in-world scene cue (not a line from $controlled). " +
                    "Let $otherLabel answer in character; never generate a response for $controlled."
            }
            if (mode == "insert") {
                return "The user sent a scene cue. Let ${clean.joinToString(", ")} react in character, " +
                    "with multiple cast voices when the scene is busy."
            }
            return "The user is observing. Let ${clean.joinToString(", ")} continue the scene in character and keep the chosen scene moving."
        }
        if (mode == "act") {
            return "The user speaks as $speaker. Let the other participants answer in character."
        }
        if (mode == "insert") {
            return "The user enters the scene as $speaker. Let the cast react in character."
        }
        return "The user is observing. Let ${clean.joinToString(", ")} continue the scene in character and keep the chosen scene moving."
    }

    fun hostSuggestionPromptBrief(
        mode: String,
        speaker: String,
        participants: List<String>,
        sceneProgress: Map<String, Any?>? = null,
    ): String {
        val state = sceneProgress ?: emptyMap()
        val clean = participants.map { it.trim() }.filter { it.isNotEmpty() }
        if (mode == "act") {
            return "Help the user speak as $speaker with one believable next line."
        }
        if (mode == "insert") {
            return "Help the user speak as $speaker inside the current scene with one natural next line."
        }
        val shiftReason = state["scene_shift_reason"]?.toString()?.trim().orEmpty()
        val shift = state["should_offer_scene_shift"] == true || state["should_offer_scene_shift"]?.toString() == "true"
        if (shift) {
            return "Help the user guide ${clean.joinToString(", ")} with one short prompt that naturally turns this scene into its next beat. " +
                "Current transition pressure: ${shiftReason.ifBlank { "the current beat already feels complete" }}. " +
                "Make it feel like the next beat is already landing, not like a planning note."
        }
        val tension = state["world_tension_summary"]?.toString()?.trim().orEmpty()
        if (tension.isNotEmpty()) {
            return "Help the user guide ${clean.joinToString(", ")} with one short prompt that clearly pushes the scene forward. " +
                "Carry this tension: $tension. Make it sound like an immediate in-world beat, not a meta hint."
        }
        return "Help the user guide ${clean.joinToString(", ")} with one short prompt that clearly pushes the scene into its next beat. " +
            "It must sound like an immediate in-world development."
    }

    fun normalizeMessageKind(messageKind: String): String {
        val kind = messageKind.trim().lowercase()
        if (kind in setOf("fourth_wall", "author", "break_fourth_wall", "author_directive")) return "fourth_wall"
        if (kind in setOf("plot", "plot_push", "advance")) return "plot"
        if (kind in setOf("narration", "scene", "scene_prompt", "director")) return "narration"
        return "dialogue"
    }
}
