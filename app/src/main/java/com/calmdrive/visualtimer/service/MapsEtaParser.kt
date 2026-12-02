package com.calmdrive.visualtimer.service

/**
 * Pure Kotlin parser for Google Maps ongoing turn-by-turn navigation notifications.
 * Kept free of Android framework dependencies so it can be exhaustively unit-tested.
 */
object MapsEtaParser {

    data class ParsedEta(
        val etaMinutes: Int,
        val matchedText: String
    )

    private val lessThanOneMinRegex = Regex(
        """(?:<\s*1|less\s+than\s+1)\s*(?:min|mins|minute|minutes|m)\b""",
        RegexOption.IGNORE_CASE
    )

    // Matches "1 hr 22 min", "1 h 5 m", "2 hours 10 mins", "1hr 20min"
    private val hrMinRegex = Regex(
        """\b(\d{1,2})\s*(?:hr|hrs|hour|hours|h)\s*(?:(\d{1,2})\s*(?:min|mins|minute|minutes|m)\b)?""",
        RegexOption.IGNORE_CASE
    )

    // Matches "22 min", "22 mins", "22 minutes" (intentionally excludes bare "m" to avoid
    // matching metric turn distances like "100 m" or "500 m")
    private val minOnlyRegex = Regex(
        """\b(\d{1,3})\s*(?:min|mins|minute|minutes)\b""",
        RegexOption.IGNORE_CASE
    )

    // Signals that distinguish active turn-by-turn navigation from non-navigation Maps notifications
    // (such as "Rate your visit", "Share your location", "Traffic alert nearby", etc.)
    private val navCueRegex = Regex(
        """(?:\b(?:mi|km|ft|yd|eta|arrive|arriving|arrival|exit\s+navigation|head\s+|turn\s+|continue|merge|keep\s+(?:left|right)|destination)\b|\d{1,2}:\d{2}\s*(?:am|pm))""",
        RegexOption.IGNORE_CASE
    )

    private val etaLineHintRegex = Regex(
        """(?:·|\b(?:mi|km|eta|arrive|arriving|arrival)\b|\d{1,2}:\d{2}\s*(?:am|pm))""",
        RegexOption.IGNORE_CASE
    )

    private val nonNavNoiseRegex = Regex(
        """\b(?:rate\s+your\s+visit|review\s+your|share\s+your\s+experience|answer\s+questions|offline\s+maps|timeline|local\s+guide|saved\s+places|add\s+photos?)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses the remaining ETA in whole minutes from the text fragments extracted
     * from a Google Maps notification.
     *
     * @param textFragments Ordered list of text strings from notification extras and RemoteViews.
     * @param isOngoing Whether the notification has FLAG_ONGOING_EVENT set.
     * @param isNavigationCategory Whether the notification category is CATEGORY_NAVIGATION.
     * @param hasExitNavigationAction Whether the notification exposes an "Exit navigation" action.
     * @return [ParsedEta] if this is an active navigation notification with a valid ETA, else null.
     */
    fun parseNavigationEta(
        textFragments: List<String>,
        isOngoing: Boolean,
        isNavigationCategory: Boolean = false,
        hasExitNavigationAction: Boolean = false
    ): ParsedEta? {
        val cleanedFragments = textFragments
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (cleanedFragments.isEmpty()) return null

        val combined = cleanedFragments.joinToString(" · ")

        // Reject obvious non-navigation Maps prompts even if they mention a number + "min"
        if (!isNavigationCategory && !hasExitNavigationAction && nonNavNoiseRegex.containsMatchIn(combined)) {
            return null
        }

        val looksLikeNavigation = isNavigationCategory ||
            hasExitNavigationAction ||
            (isOngoing && navCueRegex.containsMatchIn(combined)) ||
            (isOngoing && combined.contains("·"))

        if (!looksLikeNavigation) {
            return null
        }

        // Prioritize dedicated ETA lines (e.g. "22 min · 14 mi · 11:15 AM"), then remaining fragments, then combined text.
        val prioritized = cleanedFragments.filter { etaLineHintRegex.containsMatchIn(it) }
        val others = cleanedFragments.filterNot { etaLineHintRegex.containsMatchIn(it) }
        val candidates = prioritized + others + combined

        for (fragment in candidates) {
            extractMinutesFromText(fragment)?.let { mins ->
                return ParsedEta(etaMinutes = mins, matchedText = fragment)
            }
        }
        return null
    }

    /**
     * Extracts total ETA minutes from a single text line.
     */
    fun extractMinutesFromText(text: String): Int? {
        if (text.isBlank()) return null

        // Check "< 1 min" / "Less than 1 min" first
        if (lessThanOneMinRegex.containsMatchIn(text)) {
            return 1
        }

        // Check "1 hr 22 min", "1 h 5 m", or "2 hr"
        hrMinRegex.find(text)?.let { match ->
            val hrs = match.groupValues[1].toIntOrNull() ?: 0
            val mins = match.groupValues[2].toIntOrNull() ?: 0
            val total = hrs * 60 + mins
            if (total in 1..1440) {
                return total
            }
        }

        // Check "22 min" / "22 mins" / "22 minutes"
        minOnlyRegex.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: 0
            if (mins in 1..1440) {
                return mins
            }
        }

        return null
    }
}
