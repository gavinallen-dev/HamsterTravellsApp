package com.example.hamstertravelsapp

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * Refreshes the widget from the daily channel: field2 carries the 12 hour rolling distance and
 * field4 the cumulative total. Figures are reported against the current reporting window (see
 * [ReportingWindow]), with the preceding windows used as the comparison baseline.
 */
class HamsterWidgetWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    companion object {
        val KEY_LAST_NIGHT_PEAK = doublePreferencesKey("last_night_peak")
        val KEY_TOTAL_DISTANCE = doublePreferencesKey("total_distance")
        val KEY_PERCENTAGE = doublePreferencesKey("percentage")

        /**
         * created_at of the newest reading behind the displayed figures, preformatted in UTC and
         * split so the widget can stack the date over the time.
         */
        val KEY_DATA_DATE = stringPreferencesKey("data_date")
        val KEY_DATA_TIME = stringPreferencesKey("data_time")

        /**
         * Metres run in each hour of the reporting window, oldest hour first, comma separated.
         * Feeds the widget's activity strip. All zeroes when the window was covered but nothing
         * was run, and empty only when there were no readings to compare - the widget draws the
         * first as a flat baseline and omits the strip entirely for the second, so a quiet night
         * is distinguishable from a silent sensor.
         */
        val KEY_HOURLY_ACTIVITY = stringPreferencesKey("hourly_activity")

        private const val TRANSACTION_CHANNEL_ID = "1061276"
        private const val DAILY_CHANNEL_ID = "3540677"
        private const val DAILY_READ_API_KEY = "51BNZU5YHL8CMLXK"

        /** Windows before the reporting window that form the trend baseline. */
        private const val BASELINE_WINDOWS = 7

        /** Hourly buckets in the activity strip - one reporting window's worth. */
        private const val ACTIVITY_HOURS = 24

        private const val HOUR_MS = 60L * 60 * 1000

        /** ThingSpeak caps a single feeds.json response at 8000 entries. */
        private const val MAX_RESULTS = 8000

        private const val TAG = "HamsterWidgetWorker"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val windowEnd = ReportingWindow.reportingWindowEnd()
            val rangeStart = ReportingWindow.startOfWindow(windowEnd, BASELINE_WINDOWS)

            val url = "https://api.thingspeak.com/channels/$DAILY_CHANNEL_ID/feeds.json" +
                "?api_key=$DAILY_READ_API_KEY" +
                "&results=$MAX_RESULTS" +
                "&start=${ReportingWindow.toThingSpeakParam(rangeStart)}" +
                "&end=${ReportingWindow.toThingSpeakParam(windowEnd)}"

            val body = httpGet(url) ?: return@withContext Result.retry()
            val feeds = JSONObject(body).optJSONArray("feeds")
            if (feeds == null) {
                Log.e(TAG, "Daily channel response had no feeds array")
                return@withContext Result.failure()
            }

            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            val peakByWindow = mutableMapOf<Int, Double>()
            var maxTotal = 0.0
            var latestReading = 0L

            for (i in 0 until feeds.length()) {
                val feed = feeds.optJSONObject(i) ?: continue
                val timestamp = sdf.parse(feed.optString("created_at"))?.time ?: continue

                val total = feed.positiveDouble("field4")
                val daily = feed.positiveDouble("field2")
                if ((total == null) && (daily == null)) continue

                // Track the newest reading behind the figures, so the widget can stamp what it
                // is showing rather than when the worker happened to run.
                latestReading = maxOf(latestReading, timestamp)

                total?.let { maxTotal = maxOf(maxTotal, it) }
                daily?.let {
                    val windowIndex = ReportingWindow.windowIndexOf(timestamp, windowEnd)
                    if (windowIndex >= 0) {
                        peakByWindow[windowIndex] = maxOf(peakByWindow[windowIndex] ?: 0.0, it)
                    }
                }
            }

            if (peakByWindow.isEmpty() && (maxTotal == 0.0)) {
                Log.e(TAG, "No usable readings in the reporting range")
                return@withContext Result.failure()
            }

            // Index 0 is the reporting window; later indices are the baseline windows behind it.
            val reportingPeak = peakByWindow[0] ?: 0.0
            val baselinePeaks = (1..BASELINE_WINDOWS).mapNotNull { index -> peakByWindow[index] }
            val baselineAverage = if (baselinePeaks.isNotEmpty()) {
                baselinePeaks.average()
            } else {
                reportingPeak
            }

            val percentageValue = if (baselineAverage > 0.0) {
                (reportingPeak / baselineAverage) * 100.0
            } else {
                100.0
            }

            val windowStart = windowEnd - ReportingWindow.WINDOW_MS
            val hasWindowReading = peakByWindow.containsKey(0) || (latestReading > windowStart)
            val hourlyActivity = fetchHourlyActivity(windowEnd, hasWindowReading)

            // Reported in UTC to match the midday window boundaries and the in-app chart axes.
            val hasReading = latestReading > 0L
            val dataDate = if (hasReading) utcFormat("MMM d", latestReading) else "--"
            val dataTime = if (hasReading) utcFormat("HH:mm", latestReading) else ""

            val manager = GlanceAppWidgetManager(applicationContext)
            for (glanceId in manager.getGlanceIds(HamsterWidget::class.java)) {
                updateAppWidgetState(
                    applicationContext,
                    PreferencesGlanceStateDefinition,
                    glanceId,
                ) { prefs ->
                    prefs.toMutablePreferences().apply {
                        this[KEY_LAST_NIGHT_PEAK] = reportingPeak
                        this[KEY_TOTAL_DISTANCE] = maxTotal
                        this[KEY_PERCENTAGE] = percentageValue
                        this[KEY_DATA_DATE] = dataDate
                        this[KEY_DATA_TIME] = dataTime
                        this[KEY_HOURLY_ACTIVITY] = hourlyActivity
                    }
                }
                HamsterWidget().update(applicationContext, glanceId)
            }

            Log.d(
                TAG,
                "Worker success: window peak=$reportingPeak, total=$maxTotal, " +
                    "baseline=$baselineAverage over ${baselinePeaks.size} windows, " +
                    "data as at $dataDate $dataTime",
            )
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Worker failed", e)
            Result.failure()
        }
    }

    /**
     * Metres run in each hour of the reporting window ending at [windowEnd], oldest hour first,
     * comma separated for storage.
     *
     * Fetched directly from the transactional channel (1061276) where each batch of running is
     * logged as a single "sprint" with a distance in field2. Each sprint distance is added to the
     * hour bucket in which it occurred.
     *
     * Returns all zeroes when the window was covered by the sensor but no sprints were logged,
     * and an empty string only when there were no sensor readings for the window at all.
     * The widget draws the first as a flat baseline (quiet night) and omits the strip entirely
     * for the second (silent sensor).
     */
    private fun fetchHourlyActivity(windowEnd: Long, hasWindowReading: Boolean): String {
        if (!hasWindowReading) return ""

        val windowStart = windowEnd - ReportingWindow.WINDOW_MS
        val url = "https://api.thingspeak.com/channels/$TRANSACTION_CHANNEL_ID/feeds.json" +
            "?results=$MAX_RESULTS" +
            "&start=${ReportingWindow.toThingSpeakParam(windowStart)}" +
            "&end=${ReportingWindow.toThingSpeakParam(windowEnd)}"

        val body = httpGet(url) ?: return ""
        val feeds = JSONObject(body).optJSONArray("feeds")

        val perHour = DoubleArray(ACTIVITY_HOURS)

        if (feeds != null) {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            for (i in 0 until feeds.length()) {
                val feed = feeds.optJSONObject(i) ?: continue
                val timestamp = sdf.parse(feed.optString("created_at"))?.time ?: continue
                if ((timestamp <= windowStart) || (timestamp > windowEnd)) continue

                val sprint = feed.positiveDouble("field2") ?: continue
                val hour = ((timestamp - windowStart) / HOUR_MS).toInt()
                    .coerceIn(0, ACTIVITY_HOURS - 1)
                perHour[hour] += sprint
            }
        }

        return perHour.joinToString(",") { metres -> metres.roundToInt().toString() }
    }

    /** Formats [millis] in UTC, so displayed times line up with the midday window boundaries. */
    private fun utcFormat(pattern: String, millis: Long): String =
        SimpleDateFormat(pattern, Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(millis))

    /** Returns the response body, or null when the request did not succeed. */
    private fun httpGet(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.e(TAG, "Request failed with HTTP ${connection.responseCode}")
                null
            } else {
                BufferedReader(InputStreamReader(connection.inputStream)).use { reader ->
                    reader.readText()
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Reads a ThingSpeak field, treating missing, null and non-positive values as absent. */
    private fun JSONObject.positiveDouble(field: String): Double? {
        val raw = optString(field)
        if (raw.isEmpty() || (raw == "null")) return null
        return raw.toDoubleOrNull()?.takeIf { value -> value > 0.0 }
    }
}
