package com.siconnect.sender.remote

import java.net.URLEncoder
import java.text.Normalizer

/**
 * Parses Vietnamese & English spoken voice commands into concrete TV remote actions
 * (launch YouTube / TV apps, search videos/movies, volume, navigation, media, or text input).
 */
sealed class ParsedVoiceCommand {
    data class NavKey(val key: KeyType, val repeat: Int = 1) : ParsedVoiceCommand()
    data class LaunchApp(
        val displayLabel: String,
        val appLinkUrl: String?,
        val searchQueryForTv: String
    ) : ParsedVoiceCommand()
    data class SearchOrType(val originalText: String, val asciiText: String) : ParsedVoiceCommand()

    enum class KeyType {
        HOME, BACK, POWER, MUTE, VOL_UP, VOL_DOWN, PLAY_PAUSE, MENU
    }
}

object VoiceCommandProcessor {

    fun parse(rawSpeech: String): ParsedVoiceCommand {
        val original = rawSpeech.trim()
        val norm = normalizeForMatching(original)

        // 1. Volume & Power & Nav commands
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

        // 2. YouTube launch / search commands
        val ytPrefixes = listOf("mo youtube ", "xem youtube ", "tim youtube ", "youtube ")
        for (p in ytPrefixes) {
            if (norm.startsWith(p) && norm.length > p.length) {
                val query = original.substring(p.length).trim()
                val encoded = URLEncoder.encode(query, "UTF-8")
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Tìm trên YouTube: $query",
                    appLinkUrl = "https://www.youtube.com/results?search_query=$encoded",
                    searchQueryForTv = toAsciiSearchText(query)
                )
            }
        }
        if (norm == "mo youtube" || norm == "youtube" || norm == "open youtube" || norm.contains("mo du tup")) {
            return ParsedVoiceCommand.LaunchApp(
                displayLabel = "Mở YouTube",
                appLinkUrl = "https://www.youtube.com",
                searchQueryForTv = "youtube"
            )
        }

        // 3. Popular Vietnam TV / Streaming apps
        when {
            norm.contains("mo tv360") || norm == "tv360" || norm == "mo tv 360" || norm == "mo tivi" || norm == "mo tv" ->
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Mở TV360 / Xem TV",
                    appLinkUrl = null,
                    searchQueryForTv = "tv360"
                )
            norm.contains("vtv go") || norm.contains("vtvgo") ->
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Mở VTV Go",
                    appLinkUrl = null,
                    searchQueryForTv = "vtv go"
                )
            norm.contains("fpt play") || norm.contains("fptplay") ->
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Mở FPT Play",
                    appLinkUrl = null,
                    searchQueryForTv = "fpt play"
                )
            norm.contains("netflix") ->
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Mở Netflix",
                    appLinkUrl = "https://www.netflix.com",
                    searchQueryForTv = "netflix"
                )
            norm.contains("coc coc") || norm.contains("trinh duyet") ->
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Mở Cốc Cốc",
                    appLinkUrl = null,
                    searchQueryForTv = "coc coc"
                )
            norm.startsWith("mo ") && norm.length > 3 -> {
                val appName = original.substring(3).trim()
                return ParsedVoiceCommand.LaunchApp(
                    displayLabel = "Mở $appName",
                    appLinkUrl = null,
                    searchQueryForTv = toAsciiSearchText(appName)
                )
            }
        }

        // 4. Default: search / dictate text into active TV field
        val cleanQuery = when {
            norm.startsWith("tim kiem ") -> original.substring(9).trim()
            norm.startsWith("tim ") -> original.substring(4).trim()
            else -> original
        }
        return ParsedVoiceCommand.SearchOrType(
            originalText = cleanQuery,
            asciiText = toAsciiSearchText(cleanQuery)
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
