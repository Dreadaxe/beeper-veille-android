package fr.dreadaxe.beeperveille

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

object DigestBuilder {
    private val dayFmt = SimpleDateFormat("EEEE d MMMM yyyy", Locale.FRENCH)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.FRENCH)
    private val fullFmt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.FRENCH)

    fun keywords(raw: String): List<String> = raw.split(',', ';', '\n')
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase(Locale.FRENCH) }

    fun selectKeywordContext(messages: List<BeeperMessage>, words: List<String>, radius: Int): List<BeeperMessage> {
        if (words.isEmpty()) return messages
        val indexes = linkedSetOf<Int>()
        messages.forEachIndexed { i, m ->
            if (words.any { w -> m.text.contains(w, ignoreCase = true) }) {
                for (j in (i - radius).coerceAtLeast(0)..(i + radius).coerceAtMost(messages.lastIndex)) indexes += j
            }
        }
        return indexes.sorted().map { messages[it] }
    }

    fun localDigest(
        rooms: Map<String, BeeperRoom>,
        messages: List<BeeperMessage>,
        words: List<String>,
        references: Map<String, MessageReference> = emptyMap()
    ): String {
        if (messages.isEmpty()) return "Aucun message correspondant à la période et aux filtres."
        val byDay = messages.groupBy { dayFmt.format(Date(it.timestamp)) }
        return buildString {
            appendLine("CONDENSÉ DE VEILLE")
            appendLine("${messages.size} message(s) retenu(s)")
            if (words.isNotEmpty()) appendLine("Mots-clés : ${words.joinToString(", ")}")
            appendLine()
            byDay.forEach { (day, dayMessages) ->
                appendLine("=== $day ===")
                dayMessages.groupBy { it.roomId }.forEach { (roomId, rm) ->
                    val room = rooms[roomId]
                    val title = room?.title ?: roomId
                    val participants = rm.groupingBy { it.displayName }.eachCount().entries
                        .sortedByDescending { it.value }.take(5)
                        .joinToString(", ") { "${it.key} (${it.value})" }
                    val hits = if (words.isEmpty()) 0 else rm.count { m -> words.any { m.text.contains(it, true) } }
                    appendLine("$title — ${rm.size} message(s)${if (words.isNotEmpty()) ", $hits occurrence(s)" else ""}")
                    appendLine("Participants : $participants")
                    rm.filter { it.text.isNotBlank() }
                        .sortedWith(compareByDescending<BeeperMessage> { m -> words.count { m.text.contains(it, true) } }.thenByDescending { it.text.length })
                        .take(6)
                        .sortedBy { it.timestamp }
                        .forEach { m ->
                            appendLine("  ${timeFmt.format(Date(m.timestamp))} ${m.displayName}: ${oneLine(m.text, 220)}")
                            val ref = references[SourceLinkResolver.key(m.roomId, m.originalId)]
                            (ref?.nativeMessageUrl ?: ref?.nativeChatUrl)?.let { appendLine("    ↗ $it") }
                        }
                    appendLine()
                }
            }
        }.trim()
    }

    fun rawTxt(
        rooms: Map<String, BeeperRoom>,
        messages: List<BeeperMessage>,
        words: List<String>,
        references: Map<String, MessageReference> = emptyMap()
    ): String = buildString {
        appendLine("BEEPER VEILLE — EXPORT TXT MULTI-SOURCES")
        appendLine("Export généré : ${fullFmt.format(Date())}")
        if (words.isNotEmpty()) appendLine("Filtre mots-clés : ${words.joinToString(", ")}")
        appendLine("Références : roomId/originalId proviennent du Content Provider Android de Beeper.")
        appendLine("Ouverture Beeper directe : aucun deep-link portable documenté ; Beeper Desktop propose POST /v1/focus avec chatID/messageID compatibles.")
        appendLine()

        var currentDay = ""
        var currentRoom = ""
        messages.sortedBy { it.timestamp }.forEach { m ->
            val day = dayFmt.format(Date(m.timestamp))
            if (day != currentDay) {
                currentDay = day
                currentRoom = ""
                appendLine("\n===== $day =====")
            }

            val room = rooms[m.roomId]
            val roomTitle = room?.title ?: m.roomId
            val ref = references[SourceLinkResolver.key(m.roomId, m.originalId)]

            if (roomTitle != currentRoom) {
                currentRoom = roomTitle
                appendLine("\n--- $roomTitle ---")
                appendLine("Source : ${ref?.protocol ?: room?.protocol.orEmpty()}")
                appendLine("Beeper roomId : ${m.roomId}")
                ref?.nativeChatUrl?.let { appendLine("Lien conversation source : $it") }
            }

            val marker = if (words.any { m.text.contains(it, true) }) " [MOT-CLÉ]" else ""
            appendLine("[${timeFmt.format(Date(m.timestamp))}] ${m.displayName}$marker")
            appendLine(m.text.ifBlank { "[${m.type}]" })
            if (m.reactions.isNotBlank()) appendLine("Réactions : ${m.reactions}")

            appendLine("Beeper originalId : ${m.originalId}")
            if (m.senderId.isNotBlank()) appendLine("Beeper senderContactId : ${m.senderId}")

            if (ref != null) {
                if (ref.nativeIds.isNotEmpty()) {
                    appendLine("Identifiants source : " + ref.nativeIds.entries.joinToString(" | ") { "${it.key}=${it.value}" })
                }
                ref.nativeMessageUrl?.let { appendLine("Lien message source : $it") }
                if (ref.nativeMessageUrl == null) {
                    ref.nativeChatUrl?.let { appendLine("Lien conversation source : $it") }
                }
            }
            appendLine()
        }
    }

    fun rawJson(
        rooms: Map<String, BeeperRoom>,
        messages: List<BeeperMessage>,
        words: List<String>,
        references: Map<String, MessageReference> = emptyMap(),
        exportTitle: String
    ): String {
        val root = JSONObject()
        root.put("schema", "beeper-veille.export.v1")
        root.put("title", exportTitle)
        root.put("generatedAt", Instant.now().toString())

        root.put("filters", JSONObject().apply {
            put("keywords", JSONArray(words))
        })

        root.put("compatibility", JSONObject().apply {
            put("nativeHttpLinks", "Portable desktop/mobile when the source network exposes stable HTTP(S) permalinks.")
            put("beeperAndroidDeepLink", JSONObject.NULL)
            put("beeperAndroidDeepLinkStatus", "No documented portable chat/message deep-link in the Android Content Provider or public Android intents.")
            put("beeperDesktopFocus", "Beeper Desktop exposes POST http://localhost:23373/v1/focus with chatID/messageID, but Android Content Provider IDs are exported as candidates and are not asserted cross-device equivalent.")
        })

        val conversations = JSONArray()
        messages.groupBy { it.roomId }.forEach { (roomId, roomMessages) ->
            val room = rooms[roomId]
            val firstRef = roomMessages.firstNotNullOfOrNull { references[SourceLinkResolver.key(it.roomId, it.originalId)] }
            val conversation = JSONObject().apply {
                put("roomId", roomId)
                put("title", room?.title ?: roomId)
                put("protocol", firstRef?.protocol ?: room?.protocol.orEmpty())
                put("nativeChatUrl", firstRef?.nativeChatUrl ?: JSONObject.NULL)
                put("messages", JSONArray())
            }

            val msgArray = conversation.getJSONArray("messages")
            roomMessages.sortedBy { it.timestamp }.forEach { m ->
                val ref = references[SourceLinkResolver.key(m.roomId, m.originalId)]
                val msg = JSONObject().apply {
                    put("originalId", m.originalId)
                    put("senderContactId", m.senderId)
                    put("displayName", m.displayName)
                    put("timestamp", m.timestamp)
                    put("timestampIso", Instant.ofEpochMilli(m.timestamp).toString())
                    put("type", m.type)
                    put("text", m.text)
                    put("reactions", m.reactions)
                    put("sentByMe", m.sentByMe)
                    put("searchMatch", m.searchMatch)

                    put("source", JSONObject().apply {
                        put("protocol", ref?.protocol ?: room?.protocol.orEmpty())
                        put("chatUrl", ref?.nativeChatUrl ?: JSONObject.NULL)
                        put("messageUrl", ref?.nativeMessageUrl ?: JSONObject.NULL)
                        put("linkStatus", ref?.nativeLinkStatus ?: "unavailable")
                        val ids = JSONObject()
                        ref?.nativeIds?.forEach { (k, v) -> ids.put(k, v) }
                        put("identifiers", ids)
                    })

                    put("beeper", JSONObject().apply {
                        put("roomId", ref?.beeperRoomId ?: m.roomId)
                        put("originalId", ref?.beeperOriginalId ?: m.originalId)
                        put("senderContactId", ref?.senderContactId ?: m.senderId)
                        put("directUrl", ref?.beeperDirectUrl ?: JSONObject.NULL)
                        put("directLinkStatus", ref?.beeperDirectStatus ?: "no_documented_portable_deep_link")
                        put("desktopFocus", JSONObject().apply {
                            put("method", "POST")
                            put("endpoint", ref?.beeperDesktopFocusEndpoint ?: "http://localhost:23373/v1/focus")
                            put("bodyCandidate", JSONObject().apply {
                                put("chatID", ref?.beeperDesktopChatIdCandidate ?: m.roomId)
                                put("messageID", ref?.beeperDesktopMessageIdCandidate ?: m.originalId)
                            })
                            put("idsVerifiedAcrossAndroidAndDesktopApis", ref?.beeperDesktopIdsVerified ?: false)
                        })
                    })
                }
                msgArray.put(msg)
            }
            conversations.put(conversation)
        }
        root.put("conversations", conversations)
        return root.toString(2)
    }

    fun chatGptPrompt(
        rooms: Map<String, BeeperRoom>,
        messages: List<BeeperMessage>,
        words: List<String>,
        references: Map<String, MessageReference> = emptyMap(),
        chatTitle: String = "VEILLE BEEPER"
    ): String {
        val raw = rawTxt(rooms, messages, words, references)
        val header = """
            $chatTitle

            Cette veille s'intitule « $chatTitle ». Garde ce libellé visible au début de ton résumé afin que cette discussion reste facilement identifiable dans l'historique ChatGPT.

            Je veux une veille concise de ces discussions récupérées via Beeper, quelle que soit leur messagerie d’origine.
            Fais un condensé JOUR PAR JOUR et CONVERSATION PAR CONVERSATION, en conservant la source (Discord, WhatsApp, Telegram, Signal, Slack, Google Messages, Matrix/Beeper, etc.) lorsqu’elle est indiquée.
            Pour chaque bloc, distingue :
            - sujets discutés ;
            - informations ou liens importants ;
            - décisions / consensus ;
            - désaccords ou questions encore ouvertes ;
            - actions à faire ou personnes qui doivent vérifier quelque chose ;
            - occurrences pertinentes des mots-clés, sans surinterpréter.

            CONSERVATION DES SOURCES :
            - conserve dans la synthèse les liens sources fournis dans l’export et rends-les cliquables ;
            - lorsqu’un « Lien message source » est disponible, conserve-le au plus près de l’information ou du message concerné ;
            - à défaut, conserve le « Lien conversation source » lorsqu’il est utile pour revenir au contexte ;
            - ne remplace pas, ne raccourcis pas et n’invente pas d’URL ;
            - lorsqu’aucun lien n’est disponible mais qu’un message est important, conserve si utile ses identifiants Beeper roomId/originalId afin qu’il puisse être retrouvé.

            Ne complète jamais ce qui n'apparaît pas dans les messages. Si un passage manque de contexte, indique-le.

        """.trimIndent()
        return header + raw
    }

    private fun oneLine(s: String, max: Int): String {
        val clean = s.replace(Regex("\\s+"), " ").trim()
        return if (clean.length <= max) clean else clean.take(max - 1) + "…"
    }
}
