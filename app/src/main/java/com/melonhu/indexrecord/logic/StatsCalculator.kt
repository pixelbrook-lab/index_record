package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

enum class DistributionRange(val label: String) {
    LAST_7_DAYS("近7天"),
    LAST_30_DAYS("近30天"),
    LAST_12_WEEKS("近12周"),
    FULL_YEAR("全年"),
    ALL_TIME("全部时间");

    companion object {
        fun fromStoredValue(value: Any?): DistributionRange =
            entries.firstOrNull { it.name == value } ?: LAST_30_DAYS
    }
}

enum class StatsChartMetric {
    RECORD_COUNT,
    WORD_COUNT,
    AVG_WORDS_PER_ITEM;

    companion object {
        fun fromStoredValue(value: Any?): StatsChartMetric =
            entries.firstOrNull { it.name == value } ?: RECORD_COUNT
    }
}

enum class StatsWeekStart(val firstDayOfWeek: DayOfWeek) {
    SUNDAY(DayOfWeek.SUNDAY),
    MONDAY(DayOfWeek.MONDAY);

    companion object {
        fun fromStoredValue(value: Any?): StatsWeekStart =
            entries.firstOrNull { it.name == value } ?: SUNDAY
    }
}

data class BarData(
    val key: String,
    val label: String,
    val fullLabel: String,
    val appCounts: Map<String, Int>,
    val totalCount: Int,
    val appWords: Map<String, Long> = emptyMap(),
    val totalWords: Long = 0L
) {
    val averageWords: Long
        get() = if (totalCount > 0) Math.round(totalWords.toDouble() / totalCount.toDouble()) else 0L

    fun metricValue(metric: StatsChartMetric): Long = when (metric) {
        StatsChartMetric.RECORD_COUNT -> totalCount.toLong()
        StatsChartMetric.WORD_COUNT -> totalWords
        StatsChartMetric.AVG_WORDS_PER_ITEM -> averageWords
    }
}

data class DistributionChartData(
    val range: DistributionRange,
    val bars: List<BarData>,
    val maxCount: Int
)

data class DayCell(
    val date: LocalDate,
    val appCounts: Map<String, Int>
)

data class ComputedStats(
    val todayWordCount: Long = 0,
    val todayRecordCount: Int = 0,
    val totalRecordCount: Long = 0,
    val totalWordCount: Long = 0,
    val currentStreakDays: Int = 0,
    val maxStreakDays: Int = 0,

    val distribution7Days: DistributionChartData = DistributionChartData(DistributionRange.LAST_7_DAYS, emptyList(), 0),
    val distribution30Days: DistributionChartData = DistributionChartData(DistributionRange.LAST_30_DAYS, emptyList(), 0),
    val distribution12Weeks: DistributionChartData = DistributionChartData(DistributionRange.LAST_12_WEEKS, emptyList(), 0),
    val distributionFullYear: DistributionChartData = DistributionChartData(DistributionRange.FULL_YEAR, emptyList(), 0),
    val distributionAllTime: DistributionChartData = DistributionChartData(DistributionRange.ALL_TIME, emptyList(), 0),

    val hourlyDistribution: List<BarData> = emptyList(),
    val maxHourlyCount: Int = 0,
    val peakHour: Int? = null,

    val weeks: Int = 52,
    val columns: List<List<DayCell>> = emptyList(),
    val maxTotalPerDay: Int = 0,
    val topApps: List<Pair<String, Int>> = emptyList()
)

data class ComputedStatsBundle(
    val primaryOnly: ComputedStats = ComputedStats(),
    val withReplies: ComputedStats = ComputedStats()
)

object WordCountUtils {
    private val MARKDOWN_IMAGE_REGEX = Regex("""!\[.*?\]\(.*?\)""")
    private val MARKDOWN_LINK_REGEX = Regex("""\[(.*?)\]\(.*?\)""")
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")

    fun countWords(title: String?, content: String?): Long {
        var count = 0L
        if (!title.isNullOrBlank()) {
            count += countText(title)
        }
        if (!content.isNullOrBlank()) {
            count += countText(content)
        }
        return count
    }

    fun countText(raw: String): Long {
        if (raw.isBlank()) return 0L
        var text = raw
        // Guard regex passes with cheap substring checks to avoid intermediate allocations on plain text.
        val imageStart = text.indexOf("![")
        if (imageStart >= 0 && text.indexOf("](", imageStart + 2) >= 0) {
            text = MARKDOWN_IMAGE_REGEX.replace(text, " ")
        }
        val linkStart = text.indexOf('[')
        if (linkStart >= 0 && text.indexOf("](", linkStart + 1) >= 0) {
            text = MARKDOWN_LINK_REGEX.replace(text, "$1")
        }
        val tagStart = text.indexOf('<')
        if (tagStart >= 0 && text.indexOf('>', tagStart + 1) > tagStart + 1) {
            text = HTML_TAG_REGEX.replace(text, " ")
        }

        var cjkCount = 0L
        var latinWordCount = 0L
        var inLatinWord = false

        for (i in 0 until text.length) {
            val ch = text[i]
            val code = ch.code
            val isCjk = (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF) ||
                (code in 0x3040..0x309F) || (code in 0x30A0..0x30FF) ||
                (code in 0xAC00..0xD7AF)
            if (isCjk) {
                cjkCount++
                inLatinWord = false
            } else if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch == '-') {
                if (!inLatinWord) {
                    latinWordCount++
                    inLatinWord = true
                }
            } else {
                inLatinWord = false
            }
        }
        return cjkCount + latinWordCount
    }
}

internal class StatsAccumulator(
    private val weeks: Int = 52,
    private val today: LocalDate,
    private val currentMonth: YearMonth,
    private val weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
) {
    private var recordCount = 0L
    private var todayWordCount = 0L
    private var todayRecordCount = 0
    private var totalWordCount = 0L
    private val activeDates = HashSet<LocalDate>()

    private val hourlyMap = Array(24) { HashMap<String, Int>() }
    private val hourlyWordsMap = Array(24) { HashMap<String, Long>() }
    private val dailyMap = HashMap<LocalDate, HashMap<String, Int>>()
    private val dailyWordsMap = HashMap<LocalDate, HashMap<String, Long>>()
    private val monthlyMap = HashMap<YearMonth, HashMap<String, Int>>()
    private val monthlyWordsMap = HashMap<YearMonth, HashMap<String, Long>>()
    private val perAppTotalAll = HashMap<String, Int>()

    private var earliestDate: LocalDate? = null
    private var lastDailyDate: LocalDate? = null
    private var lastDailyMap: HashMap<String, Int>? = null
    private var lastDailyWordsMap: HashMap<String, Long>? = null
    private var lastMonthlyYm: YearMonth? = null
    private var lastMonthlyMap: HashMap<String, Int>? = null
    private var lastMonthlyWordsMap: HashMap<String, Long>? = null

    fun add(pkg: String, date: LocalDate, hour: Int, ym: YearMonth, words: Long) {
        recordCount++
        totalWordCount += words
        if (date == today) {
            todayWordCount += words
            todayRecordCount++
        }

        activeDates.add(date)
        val earliest = earliestDate
        if (earliest == null || date.isBefore(earliest)) earliestDate = date

        perAppTotalAll[pkg] = (perAppTotalAll[pkg] ?: 0) + 1

        val hMap = hourlyMap[hour]
        hMap[pkg] = (hMap[pkg] ?: 0) + 1
        val hWordsMap = hourlyWordsMap[hour]
        hWordsMap[pkg] = (hWordsMap[pkg] ?: 0L) + words

        val dMap: HashMap<String, Int>
        val dWordsMap: HashMap<String, Long>
        if (date == lastDailyDate) {
            dMap = lastDailyMap!!
            dWordsMap = lastDailyWordsMap!!
        } else {
            dMap = dailyMap.getOrPut(date) { HashMap() }
            dWordsMap = dailyWordsMap.getOrPut(date) { HashMap() }
            lastDailyDate = date
            lastDailyMap = dMap
            lastDailyWordsMap = dWordsMap
        }
        dMap[pkg] = (dMap[pkg] ?: 0) + 1
        dWordsMap[pkg] = (dWordsMap[pkg] ?: 0L) + words

        val mMap: HashMap<String, Int>
        val mWordsMap: HashMap<String, Long>
        if (ym == lastMonthlyYm) {
            mMap = lastMonthlyMap!!
            mWordsMap = lastMonthlyWordsMap!!
        } else {
            mMap = monthlyMap.getOrPut(ym) { HashMap() }
            mWordsMap = monthlyWordsMap.getOrPut(ym) { HashMap() }
            lastMonthlyYm = ym
            lastMonthlyMap = mMap
            lastMonthlyWordsMap = mWordsMap
        }
        mMap[pkg] = (mMap[pkg] ?: 0) + 1
        mWordsMap[pkg] = (mWordsMap[pkg] ?: 0L) + words
    }

    fun merge(other: StatsAccumulator) {
        if (other.recordCount == 0L) return
        recordCount += other.recordCount
        todayWordCount += other.todayWordCount
        todayRecordCount += other.todayRecordCount
        totalWordCount += other.totalWordCount
        activeDates.addAll(other.activeDates)

        val otherEarliest = other.earliestDate
        if (otherEarliest != null) {
            val currentEarliest = earliestDate
            if (currentEarliest == null || otherEarliest.isBefore(currentEarliest)) {
                earliestDate = otherEarliest
            }
        }

        for (h in 0 until 24) {
            mergeCounts(hourlyMap[h], other.hourlyMap[h])
            mergeWordCounts(hourlyWordsMap[h], other.hourlyWordsMap[h])
        }
        for ((date, counts) in other.dailyMap) {
            mergeCounts(dailyMap.getOrPut(date) { HashMap() }, counts)
        }
        for ((date, words) in other.dailyWordsMap) {
            mergeWordCounts(dailyWordsMap.getOrPut(date) { HashMap() }, words)
        }
        for ((ym, counts) in other.monthlyMap) {
            mergeCounts(monthlyMap.getOrPut(ym) { HashMap() }, counts)
        }
        for ((ym, words) in other.monthlyWordsMap) {
            mergeWordCounts(monthlyWordsMap.getOrPut(ym) { HashMap() }, words)
        }
        mergeCounts(perAppTotalAll, other.perAppTotalAll)
        lastDailyDate = null
        lastDailyMap = null
        lastDailyWordsMap = null
        lastMonthlyYm = null
        lastMonthlyMap = null
        lastMonthlyWordsMap = null
    }

    private fun mergeCounts(target: HashMap<String, Int>, source: HashMap<String, Int>) {
        for ((pkg, count) in source) {
            target[pkg] = (target[pkg] ?: 0) + count
        }
    }

    private fun mergeWordCounts(target: HashMap<String, Long>, source: HashMap<String, Long>) {
        for ((pkg, words) in source) {
            target[pkg] = (target[pkg] ?: 0L) + words
        }
    }

    private fun buildDailyDistribution(range: DistributionRange, days: Int): DistributionChartData {
        val start = today.minusDays((days - 1).toLong())
        val bars = ArrayList<BarData>(days)
        var maxCount = 0
        for (i in 0 until days) {
            val d = start.plusDays(i.toLong())
            val appCounts = dailyMap[d] ?: emptyMap()
            val appWords = dailyWordsMap[d] ?: emptyMap()
            val total = appCounts.values.sum()
            val totalWords = appWords.values.sum()
            if (total > maxCount) maxCount = total
            bars.add(
                BarData(
                    key = d.toString(),
                    label = d.format(StatsCalculator.MM_DD_FORMATTER),
                    fullLabel = d.format(StatsCalculator.YYYY_MM_DD_FORMATTER),
                    appCounts = appCounts,
                    totalCount = total,
                    appWords = appWords,
                    totalWords = totalWords
                )
            )
        }
        return DistributionChartData(range, bars, maxCount)
    }

    fun build(): ComputedStats {
        // 1. Current streak and Max streak
        val currentStreak = if (activeDates.contains(today)) {
            var count = 0
            var d = today
            while (activeDates.contains(d)) {
                count++
                d = d.minusDays(1)
            }
            count
        } else if (activeDates.contains(today.minusDays(1))) {
            var count = 0
            var d = today.minusDays(1)
            while (activeDates.contains(d)) {
                count++
                d = d.minusDays(1)
            }
            count
        } else {
            0
        }

        val sortedDates = activeDates.sorted()
        var maxStreak = 0
        var currentRun = 0
        var prevDate: LocalDate? = null
        for (d in sortedDates) {
            if (prevDate == null || d == prevDate.plusDays(1)) {
                currentRun++
            } else {
                currentRun = 1
            }
            if (currentRun > maxStreak) {
                maxStreak = currentRun
            }
            prevDate = d
        }

        val currentWeekStart = today.with(TemporalAdjusters.previousOrSame(weekStart.firstDayOfWeek))

        // 2. 条目统计分布图: 近7天 / 近30天
        val distribution7Days = buildDailyDistribution(DistributionRange.LAST_7_DAYS, 7)
        val distribution30Days = buildDailyDistribution(DistributionRange.LAST_30_DAYS, 30)

        // 2. 条目统计分布图: 近12周 (按每周起始日对齐)
        val start12Weeks = currentWeekStart.minusWeeks(11)
        val bars12Weeks = ArrayList<BarData>(12)
        var maxCount12Weeks = 0
        for (i in 0 until 12) {
            val ws = start12Weeks.plusWeeks(i.toLong())
            val we = ws.plusDays(6)
            val appCounts = HashMap<String, Int>()
            val appWords = HashMap<String, Long>()
            for (d in 0 until 7) {
                val day = ws.plusDays(d.toLong())
                dailyMap[day]?.let { mergeCounts(appCounts, it) }
                dailyWordsMap[day]?.let { mergeWordCounts(appWords, it) }
            }
            val total = appCounts.values.sum()
            val totalWords = appWords.values.sum()
            if (total > maxCount12Weeks) maxCount12Weeks = total
            val endLabel = if (ws.year != we.year) {
                we.format(StatsCalculator.YYYY_MM_DD_FORMATTER)
            } else {
                we.format(StatsCalculator.MM_DD_FORMATTER)
            }
            bars12Weeks.add(
                BarData(
                    key = ws.toString(),
                    label = ws.format(StatsCalculator.MM_DD_FORMATTER),
                    fullLabel = "${ws.format(StatsCalculator.YYYY_MM_DD_FORMATTER)} - $endLabel",
                    appCounts = appCounts,
                    totalCount = total,
                    appWords = appWords,
                    totalWords = totalWords
                )
            )
        }
        val distribution12Weeks = DistributionChartData(DistributionRange.LAST_12_WEEKS, bars12Weeks, maxCount12Weeks)

        // 2. 条目统计分布图: 全年 (近12个月)
        val startFullYear = currentMonth.minusMonths(11)
        val barsFullYear = ArrayList<BarData>(12)
        var maxCountFullYear = 0
        for (i in 0 until 12) {
            val ym = startFullYear.plusMonths(i.toLong())
            val appCounts = monthlyMap[ym] ?: emptyMap()
            val appWords = monthlyWordsMap[ym] ?: emptyMap()
            val total = appCounts.values.sum()
            val totalWords = appWords.values.sum()
            if (total > maxCountFullYear) maxCountFullYear = total
            barsFullYear.add(
                BarData(
                    key = ym.toString(),
                    label = "${ym.monthValue}月",
                    fullLabel = "${ym.year}年${ym.monthValue}月",
                    appCounts = appCounts,
                    totalCount = total,
                    appWords = appWords,
                    totalWords = totalWords
                )
            )
        }
        val distributionFullYear = DistributionChartData(DistributionRange.FULL_YEAR, barsFullYear, maxCountFullYear)

        // 2. 条目统计分布图: 全部时间 (按月)
        val startAllTime = if (earliestDate != null) {
            YearMonth.from(earliestDate).let {
                if (ChronoUnit.MONTHS.between(it, currentMonth) < 5) currentMonth.minusMonths(5) else it
            }
        } else {
            currentMonth.minusMonths(5)
        }
        val totalMonthsAllTime = (ChronoUnit.MONTHS.between(startAllTime, currentMonth) + 1).toInt().coerceAtLeast(1)
        val barsAllTime = ArrayList<BarData>(totalMonthsAllTime)
        var maxCountAllTime = 0
        for (i in 0 until totalMonthsAllTime) {
            val ym = startAllTime.plusMonths(i.toLong())
            val appCounts = monthlyMap[ym] ?: emptyMap()
            val appWords = monthlyWordsMap[ym] ?: emptyMap()
            val total = appCounts.values.sum()
            val totalWords = appWords.values.sum()
            if (total > maxCountAllTime) maxCountAllTime = total
            val showYear = ym.monthValue == 1 || i == 0
            val label = if (showYear) "${ym.year}\n${ym.monthValue}月" else "${ym.monthValue}月"
            barsAllTime.add(
                BarData(
                    key = ym.toString(),
                    label = label,
                    fullLabel = "${ym.year}年${ym.monthValue}月",
                    appCounts = appCounts,
                    totalCount = total,
                    appWords = appWords,
                    totalWords = totalWords
                )
            )
        }
        val distributionAllTime = DistributionChartData(DistributionRange.ALL_TIME, barsAllTime, maxCountAllTime)

        // 3. 时段分布 (0-24点)
        val hourlyBars = ArrayList<BarData>(24)
        var maxHourlyCount = 0
        var peakHour = -1
        for (h in 0 until 24) {
            val appCounts = hourlyMap[h]
            val appWords = hourlyWordsMap[h]
            val total = appCounts.values.sum()
            val totalWords = appWords.values.sum()
            if (total > maxHourlyCount) {
                maxHourlyCount = total
                peakHour = h
            }
            hourlyBars.add(
                BarData(
                    key = h.toString(),
                    label = "$h",
                    fullLabel = String.format("%02d:00 - %02d:59", h, h),
                    appCounts = appCounts,
                    totalCount = total,
                    appWords = appWords,
                    totalWords = totalWords
                )
            )
        }
        val resolvedPeakHour = peakHour.takeIf { it >= 0 && maxHourlyCount > 0 }

        // 4. 热力图 (最近 52 周，按每周起始日对齐)
        val alignedStart = currentWeekStart.minusWeeks((weeks - 1).toLong())

        var maxTotalPerDay = 0
        val columns = ArrayList<List<DayCell>>(weeks)
        for (w in (weeks - 1) downTo 0) {
            val col = ArrayList<DayCell>(7)
            for (d in 0 until 7) {
                val date = alignedStart.plusDays((w * 7 + d).toLong())
                val counts = dailyMap[date] ?: emptyMap()
                val total = counts.values.sum()
                if (total > maxTotalPerDay) maxTotalPerDay = total
                col.add(DayCell(date, counts))
            }
            columns.add(col)
        }

        val topApps = perAppTotalAll.entries
            .sortedByDescending { it.value }
            .take(10)
            .map { it.key to it.value }

        return ComputedStats(
            todayWordCount = todayWordCount,
            todayRecordCount = todayRecordCount,
            totalRecordCount = recordCount,
            totalWordCount = totalWordCount,
            currentStreakDays = currentStreak,
            maxStreakDays = maxStreak,
            distribution7Days = distribution7Days,
            distribution30Days = distribution30Days,
            distribution12Weeks = distribution12Weeks,
            distributionFullYear = distributionFullYear,
            distributionAllTime = distributionAllTime,
            hourlyDistribution = hourlyBars,
            maxHourlyCount = maxHourlyCount,
            peakHour = resolvedPeakHour,
            weeks = weeks,
            columns = columns,
            maxTotalPerDay = maxTotalPerDay,
            topApps = topApps
        )
    }
}

private class DayTimeCache(private val zone: ZoneId) {
    val today: LocalDate = LocalDate.now(zone)
    val currentMonth: YearMonth = YearMonth.now(zone)
    private var dayStartMillis = 0L
    private var dayEndMillis = 0L
    private var uniformDay = false
    var date: LocalDate = today
        private set
    var yearMonth: YearMonth = currentMonth
        private set

    fun resolveHour(captureTime: Long): Int {
        if (captureTime < dayStartMillis || captureTime >= dayEndMillis) {
            val d = Instant.ofEpochMilli(captureTime).atZone(zone).toLocalDate()
            date = d
            yearMonth = YearMonth.from(d)
            val start = d.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            dayStartMillis = start
            dayEndMillis = end
            uniformDay = (end - start) == 86_400_000L
        }
        return if (uniformDay) {
            ((captureTime - dayStartMillis) / 3_600_000L).toInt().coerceIn(0, 23)
        } else {
            Instant.ofEpochMilli(captureTime).atZone(zone).hour.coerceIn(0, 23)
        }
    }
}

internal class DualStatsAccumulator(
    weeks: Int = 52,
    zone: ZoneId = ZoneId.systemDefault(),
    weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
) {
    private val timeCache = DayTimeCache(zone)
    private val primaryOnly = StatsAccumulator(weeks, timeCache.today, timeCache.currentMonth, weekStart)
    private val withReplies = StatsAccumulator(weeks, timeCache.today, timeCache.currentMonth, weekStart)
    private val pkgCache = HashMap<String, String>()

    fun addPrecounted(
        platform: String,
        recordType: String,
        sourceApp: String?,
        captureTime: Long,
        wordCount: Long
    ) {
        val rawPkg = StatsCalculator.resolveSourceApp(platform, sourceApp)
        val pkg = pkgCache.getOrPut(rawPkg) { rawPkg }
        val hour = timeCache.resolveHour(captureTime)
        val date = timeCache.date
        val ym = timeCache.yearMonth

        withReplies.add(pkg, date, hour, ym, wordCount)
        if (RecordContentPolicy.isPrimaryContent(platform, recordType)) {
            primaryOnly.add(pkg, date, hour, ym, wordCount)
        }
    }

    fun add(record: UniversalRecord) {
        addPrecounted(
            platform = record.platform,
            recordType = record.recordType,
            sourceApp = record.sourceApp,
            captureTime = record.captureTime,
            wordCount = WordCountUtils.countWords(record.title, record.content)
        )
    }

    fun merge(other: DualStatsAccumulator) {
        primaryOnly.merge(other.primaryOnly)
        withReplies.merge(other.withReplies)
    }

    fun build(): ComputedStatsBundle = ComputedStatsBundle(
        primaryOnly = primaryOnly.build(),
        withReplies = withReplies.build()
    )
}

object StatsCalculator {
    internal val MM_DD_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")
    internal val YYYY_MM_DD_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年MM月dd日")

    fun resolveSourceApp(platform: String, sourceApp: String?): String {
        val direct = sourceApp?.trim() ?: ""
        if (direct.isNotEmpty()) return direct
        val normalized = platform.trim().lowercase().let { if (it == "x") "twitter" else it }
        return com.melonhu.indexrecord.data.PlatformCatalog.defaultPackage(normalized)
            .ifBlank { platform.ifBlank { "unknown" } }
    }

    fun resolveSourceApp(record: UniversalRecord): String =
        resolveSourceApp(record.platform, record.sourceApp)

    fun computeState(
        records: List<UniversalRecord>,
        weeks: Int = 52,
        zone: ZoneId = ZoneId.systemDefault(),
        includeRepliesAndComments: Boolean = false,
        weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
    ): ComputedStats {
        val timeCache = DayTimeCache(zone)
        val accumulator = StatsAccumulator(weeks, timeCache.today, timeCache.currentMonth, weekStart)
        val pkgCache = HashMap<String, String>()

        for (r in records) {
            if (!includeRepliesAndComments && !RecordContentPolicy.isPrimaryContent(r)) continue
            val rawPkg = resolveSourceApp(r.platform, r.sourceApp)
            val pkg = pkgCache.getOrPut(rawPkg) { rawPkg }
            val hour = timeCache.resolveHour(r.captureTime)
            val words = WordCountUtils.countWords(r.title, r.content)
            accumulator.add(pkg, timeCache.date, hour, timeCache.yearMonth, words)
        }

        return accumulator.build()
    }
}
