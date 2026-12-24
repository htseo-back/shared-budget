package com.taxioo.sharedbudget

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/** 공휴일 캘린더의 종일 일정 날짜만 읽는다. 제목·개인 일정은 저장하거나 전송하지 않는다. */
object HolidayCalendar {
    fun read(context: Context, today: LocalDate): Set<LocalDate> {
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return emptySet()
        return runCatching {
            val calendarIds = mutableListOf<Long>()
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.ACCOUNT_NAME),
                null, null, null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = "${cursor.getString(1).orEmpty()} ${cursor.getString(2).orEmpty()}".lowercase(Locale.ROOT)
                    if (listOf("공휴일", "휴일", "holiday").any { it in name }) calendarIds.add(cursor.getLong(0))
                }
            }
            val dates = mutableSetOf<LocalDate>()
            if (calendarIds.isNotEmpty()) {
                val from = today.withDayOfYear(1)
                val until = from.plusYears(2)
                val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
                    ContentUris.appendId(this, from.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
                    ContentUris.appendId(this, until.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
                }.build()
                val placeholders = calendarIds.joinToString(",") { "?" }
                context.contentResolver.query(
                    uri, arrayOf(CalendarContract.Instances.BEGIN, CalendarContract.Instances.END),
                    "${CalendarContract.Instances.ALL_DAY}=1 AND ${CalendarContract.Instances.CALENDAR_ID} IN ($placeholders) " +
                        "AND (${CalendarContract.Instances.STATUS} IS NULL OR ${CalendarContract.Instances.STATUS} != ${CalendarContract.Events.STATUS_CANCELED})",
                    calendarIds.map { it.toString() }.toTypedArray(), null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        // Android 종일 일정의 시작·끝은 UTC 날짜, 끝은 미포함이다. 반복 일정은 Instances가 펼쳐 준다.
                        var date = maxOf(from, Instant.ofEpochMilli(cursor.getLong(0)).atZone(ZoneOffset.UTC).toLocalDate())
                        val end = minOf(until, Instant.ofEpochMilli(cursor.getLong(1)).atZone(ZoneOffset.UTC).toLocalDate())
                        while (date < end) { dates.add(date); date = date.plusDays(1) }
                    }
                }
            }
            dates.toSet()
        }.getOrDefault(emptySet())
    }
}
