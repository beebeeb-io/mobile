package io.beebeeb.drive.kit

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

private val ClockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
private val DayMonthFormat = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val DayMonthYearFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
private val WeekdayFormat = DateTimeFormatter.ofPattern("EEEE", Locale.UK)

/** "09:12", 24 hour, in the phone's zone. */
fun Instant.clockTime(zone: ZoneId = ZoneId.systemDefault()): String =
    ClockFormat.format(atZone(zone))

/** "28 Oct" in this year, "28 Oct 2025" in any other. */
fun Instant.dayText(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val date = atZone(zone).toLocalDate()
    return if (date.year == now.atZone(zone).year) {
        DayMonthFormat.format(date)
    } else {
        DayMonthYearFormat.format(date)
    }
}

/**
 * The short date under a file name: "Just now", "Today, 09:12", "Yesterday",
 * the weekday inside the last week, then "28 Oct" (with the year when it is
 * not this year).
 */
@Composable
fun Instant.listText(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    if (abs(ChronoUnit.SECONDS.between(this, now)) < 60L) return stringResource(R.string.kit_just_now)
    val date = atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    if (date == today) return stringResource(R.string.kit_today, clockTime(zone))
    val days = ChronoUnit.DAYS.between(date, today)
    if (days == 1L) return stringResource(R.string.kit_yesterday)
    if (days in 2L..6L) return WeekdayFormat.format(date)
    return dayText(now, zone)
}

/** The date on a file's detail page: today and yesterday carry the time. */
@Composable
fun Instant.detailText(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val date = atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    return when {
        date == today -> stringResource(R.string.kit_today, clockTime(zone))
        date == today.minusDays(1L) -> stringResource(R.string.kit_yesterday_at, clockTime(zone))
        else -> DayMonthYearFormat.format(date)
    }
}
