package com.siconnect.sender.remote

import java.net.URLEncoder
import java.text.Normalizer

/**
 * Context-aware Vietnamese & English voice command parser for Android TV:
 * - TV channel commands (e.g. "VTV3", "mở HTV7", "kênh 5") -> stay in the active TV app context
 * - Navigation / volume commands -> execute remote keys directly
 * - App launch commands (e.g. "Mở YouTube", "Mở TV360", "Mở VTV Go") -> launch the requested app
 * - Video / song / movie queries outside TV channels -> open YouTube search directly!
 */
sealed class ParsedVoiceCommand {
    data class NavKey(val key: KeyType, val repeat: Int = 1) : ParsedVoiceCommand()

    /**
     * Stays inside the currently open TV app (TV360, VTV Go, FPT Play, MyTV) to switch channels.
     * If [channelDigits] is non-null (e.g. "kênh 5" -> "5"), sends numeric channel keys directly;
     * otherwise triggers in-app search with [channelName] (e.g. "vtv3", "htv7").
     */
    data class SwitchTvChannel(
        val displayLabel: String,
        val channelName: String,
        val channelDigits: String? = null
    ) : ParsedVoiceCommand()

    data class LaunchApp(
        val displayLabel: String,
        val appKeyword: String,
        val appLinkUrl: String?
    ) : ParsedVoiceCommand()

    data class YouTubeSearch(
        val originalQuery: String,
        val asciiQuery: String,
        val youtubeUrl: String
    ) : ParsedVoiceCommand()

    enum class KeyType {
        HOME, BACK, POWER, MUTE, VOL_UP, VOL_DOWN, PLAY_PAUSE, MENU
    }
}

object VoiceCommandProcessor {

    // Regex matching popular Vietnam TV channel names (VTV1..9, HTV1..9, THVL1..4, VTC1..16, SCTV1..22, etc.)
    private val TV_CHANNEL_REGEX = Regex(
        """^(?:(?:mo|xem|chuyen|bat|kenh|chuyen kenh|mo kenh|xem kenh)\s+)*((?:vtv|htv|vtc|thvl|sctv|vtvcab|hanoi|hn|qtv|btv|dn|la|th)\s*\d{1,2}|vtv\s*can\s*tho|vinh\s*long\s*\d?|k\s*\+|kplus|antv|qpvn|ttxvn|vnews|quoc\s*hoi)$"""
    )

    private val NUMERIC_CHANNEL_REGEX = Regex(
        """^(?:(?:chuyen|mo|xem|bat)\s+)?kenh(?:\s+so)?\s+(\d{1,4})$"""
    )

    fun parse(rawSpeech: String): ParsedVoiceCommand {
        val original = rawSpeech.trim()
        val norm = normalizeForMatching(original)

        // 1. Navigation / Volume / Power commands
        when {
            norm.contains("tang am luong") || norm.contains("am luong to") || norm == "to len" || norm == "volume up" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.VOL_UP, repeat = 3)
            norm.contains("giam am luong") || norm.contains("am luong nho") || norm == "nho xuong" || norm == "volume down" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.VOL_DOWN, repeat = 3)
            norm.contains("tat tieng") || norm.contains("im lang") || norm == "mute" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.MUTE)
            norm.contains("trang chu") || norm.contains("man hinh chinh") || norm == "ve nha" || norm == "home" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.HOME)
            norm == "quay lai" || norm == "tro ve" || norm == "tro lai" || norm == "back" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.BACK)
            norm.contains("tam dung") || norm.contains("dung lai") || norm.contains("phat tiep") ||
                norm == "play" || norm == "pause" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.PLAY_PAUSE)
            norm.contains("tat nguon") || norm.contains("tat tivi") || norm.contains("tat tv") || norm == "power" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.POWER)
            norm == "menu" || norm == "cai dat" ->
                return ParsedVoiceCommand.NavKey(ParsedVoiceCommand.KeyType.MENU)
        }

        // 2. Context-aware TV Channel switching (stays INSIDE the currently active TV app!)
        NUMERIC_CHANNEL_REGEX.find(norm)?.let { match ->
            val digits = match.groupValues[1]
            return ParsedVoiceCommand.SwitchTvChannel(
                displayLabel = "Chuyển kênh số $digits",
                channelName = digits,
                channelDigits = digits
            )
        }

        TV_CHANNEL_REGEX.find(norm)?.let { match ->
            val rawChannel = match.groupValues[1].trim()
            val normalizedChannel = when {
                rawChannel.startsWith("vinh long") -> rawChannel.replace("vinh long", "thvl").replace(" ", "")
                rawChannel == "kplus" -> "k+"
                else -> rawChannel.replace(Regex("\\s+(?=\\d)"), "")
            }
            return ParsedVoiceCommand.SwitchTvChannel(
                displayLabel = "Chọn kênh ${normalizedChannel.uppercase()}",
                channelName = normalizedChannel
            )
        }

        if (norm.startsWith("chuyen kenh ") || norm.startsWith("kenh ")) {
            val channelText = norm.removePrefix("chuyen kenh ").removePrefix("kenh ").trim()
            if (channelText.isNotEmpty()) {
                return ParsedVoiceCommand.SwitchTvChannel(
                    displayLabel = "Chọn kênh $channelText",
                    channelName = channelText
                )
            }
        }

        // 3. Explicit YouTube video search ("mở youtube ...", "xem youtube ...", "tìm youtube ...")
        val ytPrefixes = listOf("mo youtube ", "xem youtube ", "tim youtube ", "youtube ")
        for (p in ytPrefixes) {
            if (norm.startsWith(p) && norm.length > p.length) {
                val query = original.substring(p.length).trim()
                return buildYouTubeSearch(query)
            }
        }
        if (norm == "mo youtube" || norm == "youtube" || norm == "open youtube" || norm.contains("mo du tup")) {
            return ParsedVoiceCommand.LaunchApp(
                displayLabel = "Mở YouTube",
                appKeyword = "youtube",
                appLinkUrl = "https://www.youtube.com"
            )
        }

        // 4. Explicit TV / Streaming App launches
        when {
            norm.contains("mo tv360") || norm == "tv360" || norm == "mo tv 360" || norm == "mo tivi" || norm == "mo tv" ->
                return ParsedVoiceCommand.LaunchApp("Mở TV360", "tv360", null)
            norm.contains("vtv go") || norm.contains("vtvgo") ->
                return ParsedVoiceCommand.LaunchApp("Mở VTV Go", "vtv go", null)
            norm.contains("fpt play") || norm.contains("fptplay") ->
                return ParsedVoiceCommand.LaunchApp("Mở FPT Play", "fpt play", null)
            norm.contains("netflix") ->
                return ParsedVoiceCommand.LaunchApp("Mở Netflix", "netflix", "https://www.netflix.com")
            norm.contains("coc coc") || norm.contains("trinh duyet") ->
                return ParsedVoiceCommand.LaunchApp("Mở Cốc Cốc", "coc coc", null)
            norm.contains("mytv") || norm.contains("my tv") ->
                return ParsedVoiceCommand.LaunchApp("Mở MyTV", "mytv", null)
            norm.contains("vieon") ->
                return ParsedVoiceCommand.LaunchApp("Mở VieON", "vieon", null)
            norm.startsWith("mo app ") || norm.startsWith("mo ung dung ") -> {
                val app = original.replaceFirst(Regex("(?i)^mở\\s+(app|ứng dụng)\\s+"), "").trim()
                if (app.isNotEmpty()) {
                    return ParsedVoiceCommand.LaunchApp("Mở $app", toAsciiSearchText(app), null)
                }
            }
        }

        // 5. Default outside TV app: open YouTube and search the spoken video/song/movie!
        val cleanQuery = original
            .replaceFirst(Regex("(?i)^(tìm kiếm|tìm|mở|xem|phát)\\s+"), "")
            .trim()
            .ifEmpty { original }

        return buildYouTubeSearch(cleanQuery)
    }

    private fun buildYouTubeSearch(query: String): ParsedVoiceCommand.YouTubeSearch {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return ParsedVoiceCommand.YouTubeSearch(
            originalQuery = query,
            asciiQuery = toAsciiSearchText(query),
            youtubeUrl = "https://www.youtube.com/results?search_query=$encoded"
        )
    }

    fun toAsciiSearchText(input: String): String {
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFD)
        val noMarks = normalized.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return noMarks.replace('đ', 'd').replace('Đ', 'D').trim()
    }

    private fun normalizeForMatching(input: String): String {
        return toAsciiSearchText(input).lowercase().replace(Regex("\\s+"), " ").trim()
    }
}
