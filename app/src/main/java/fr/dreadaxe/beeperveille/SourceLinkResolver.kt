package fr.dreadaxe.beeperveille

import android.net.Uri
import java.util.Locale

data class MessageReference(
    val protocol: String,
    val beeperRoomId: String,
    val beeperOriginalId: String,
    val senderContactId: String,
    val nativeChatUrl: String? = null,
    val nativeMessageUrl: String? = null,
    val nativeIds: Map<String, String> = emptyMap(),
    val nativeLinkStatus: String = "unavailable",
    val beeperDirectUrl: String? = null,
    val beeperDirectStatus: String = "no_documented_portable_deep_link",
    val beeperDesktopFocusEndpoint: String = "http://localhost:23373/v1/focus",
    val beeperDesktopChatIdCandidate: String,
    val beeperDesktopMessageIdCandidate: String,
    val beeperDesktopIdsVerified: Boolean = false
)

object SourceLinkResolver {

    fun key(roomId: String, originalId: String): String = roomId + "\u001F" + originalId

    fun build(
        room: BeeperRoom,
        message: BeeperMessage,
        configuredConversationUrl: String
    ): MessageReference {
        val protocol = normalizeProtocol(room.protocol, room.roomId)
        val configured = configuredConversationUrl.trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val nativeIds = linkedMapOf<String, String>()
        var chatUrl: String? = configured
        var messageUrl: String? = null
        var status = if (configured != null) "conversation_url_configured" else "unavailable"

        when (protocol) {
            "discord" -> {
                val parsed = configured?.let { parseDiscord(it) }
                if (parsed != null) {
                    nativeIds["guildId"] = parsed.first
                    nativeIds["channelId"] = parsed.second
                    chatUrl = "https://discord.com/channels/${parsed.first}/${parsed.second}"
                    val messageId = discordMessageId(message.originalId)
                    if (messageId != null) {
                        nativeIds["messageId"] = messageId
                        messageUrl = "$chatUrl/$messageId"
                        status = "reconstructed"
                    }
                }
            }

            "telegram" -> {
                val base = configured?.let { normalizeTelegramBase(it) }
                val messageId = message.originalId.takeIf { it.matches(Regex("""\d+""")) }
                if (base != null) {
                    chatUrl = base
                    extractTelegramChatId(base)?.let { nativeIds["chat"] = it }
                    if (messageId != null) {
                        nativeIds["messageId"] = messageId
                        messageUrl = "$base/$messageId"
                        status = "reconstructed"
                    }
                }
            }

            "slack" -> {
                val base = configured?.let { normalizeSlackChannelBase(it) }
                val ts = message.originalId.takeIf { it.matches(Regex("""\d{10}\.\d{6}""")) }
                if (base != null) {
                    chatUrl = base
                    Regex("""/archives/([A-Z0-9]+)""", RegexOption.IGNORE_CASE)
                        .find(base)?.groupValues?.getOrNull(1)?.let { nativeIds["channelId"] = it }
                    if (ts != null) {
                        nativeIds["messageTs"] = ts
                        val p = ts.replace(".", "")
                        nativeIds["permalinkKey"] = "p$p"
                        messageUrl = "$base/p$p"
                        status = "reconstructed"
                    }
                }
            }

            "beeper", "matrix" -> {
                if (room.roomId.startsWith("!") || room.roomId.startsWith("#")) {
                    nativeIds["matrixRoomId"] = room.roomId
                    chatUrl = matrixTo(room.roomId)
                    status = "reconstructed"
                    if (message.originalId.startsWith("$")) {
                        nativeIds["matrixEventId"] = message.originalId
                        messageUrl = matrixTo(room.roomId, message.originalId)
                    }
                }
            }

            else -> {
                // WhatsApp, Signal, Google Messages and many other networks do not expose
                // a portable per-message permalink through Beeper Android's Content Provider.
                // Keep a manually configured conversation URL when provided, but never invent one.
            }
        }

        return MessageReference(
            protocol = protocol,
            beeperRoomId = room.roomId,
            beeperOriginalId = message.originalId,
            senderContactId = message.senderId,
            nativeChatUrl = chatUrl,
            nativeMessageUrl = messageUrl,
            nativeIds = nativeIds,
            nativeLinkStatus = status,
            beeperDesktopChatIdCandidate = room.roomId,
            beeperDesktopMessageIdCandidate = message.originalId
        )
    }

    fun normalizeProtocol(protocolRaw: String, roomId: String = ""): String {
        val p = protocolRaw.lowercase(Locale.ROOT).trim()
        val id = roomId.lowercase(Locale.ROOT)
        return when {
            p == "discord" || p.contains("discord") || id.contains("discord") -> "discord"
            p == "whatsapp" || p.contains("whatsapp") || id.contains("whatsapp") -> "whatsapp"
            p == "telegram" || p.contains("telegram") || id.contains("telegram") -> "telegram"
            p == "signal" || p.contains("signal") || id.contains("signal") -> "signal"
            p == "slack" || p.contains("slack") || id.contains("slack") -> "slack"
            p in setOf("gmessages", "googlemessages", "google-messages", "google_messages", "rcs", "sms", "android-sms", "android_sms") ||
                p.contains("gmessages") || p.contains("googlemessages") || p.contains("google-messages") ||
                id.contains("gmessages") || id.contains("googlemessages") || id.contains("google-messages") -> "gmessages"
            p == "beeper" || p == "matrix" || p.contains("matrix") -> "beeper"
            else -> p.ifBlank { "other" }
        }
    }

    private fun discordMessageId(originalId: String): String? =
        Regex("""(?<!\d)(\d{15,22})(?!\d)""").findAll(originalId).lastOrNull()?.groupValues?.getOrNull(1)

    private fun parseDiscord(url: String): Pair<String, String>? {
        val m = Regex(
            """https?://(?:www\.)?(?:discord(?:app)?\.com)/channels/(\d+)/(\d+)(?:/\d+)?""",
            RegexOption.IGNORE_CASE
        ).find(url) ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    private fun normalizeTelegramBase(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (!uri.host.orEmpty().equals("t.me", true) && !uri.host.orEmpty().equals("telegram.me", true)) return null
        val segments = uri.pathSegments.toMutableList()
        if (segments.isEmpty()) return null
        // If a message URL was pasted, strip the final numeric message segment.
        if (segments.lastOrNull()?.matches(Regex("""\d+""")) == true) segments.removeAt(segments.lastIndex)
        if (segments.isEmpty()) return null
        return "https://t.me/" + segments.joinToString("/")
    }

    private fun extractTelegramChatId(base: String): String? {
        val uri = runCatching { Uri.parse(base) }.getOrNull() ?: return null
        val parts = uri.pathSegments
        return when {
            parts.size >= 2 && parts[0] == "c" -> "c/" + parts[1]
            parts.isNotEmpty() -> parts[0]
            else -> null
        }
    }

    private fun normalizeSlackChannelBase(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host.orEmpty()
        if (!host.endsWith(".slack.com", true) && !host.equals("slack.com", true)) return null
        val m = Regex("""(/archives/[A-Z0-9]+)""", RegexOption.IGNORE_CASE).find(uri.path.orEmpty()) ?: return null
        return "https://$host${m.groupValues[1]}"
    }

    private fun matrixTo(roomId: String, eventId: String? = null): String {
        val encodedRoom = Uri.encode(roomId, "!:#")
        return if (eventId.isNullOrBlank()) {
            "https://matrix.to/#/$encodedRoom"
        } else {
            val encodedEvent = Uri.encode(eventId, "$:")
            "https://matrix.to/#/$encodedRoom/$encodedEvent"
        }
    }
}
