package com.isptv.launcher

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** Bengali dates for the Home screen. */
object BanglaDate {
    private val weekdays = listOf("রবিবার", "সোমবার", "মঙ্গলবার", "বুধবার", "বৃহস্পতিবার", "শুক্রবার", "শনিবার")
    private val englishMonths = listOf("জানুয়ারি", "ফেব্রুয়ারি", "মার্চ", "এপ্রিল", "মে", "জুন",
        "জুলাই", "আগস্ট", "সেপ্টেম্বর", "অক্টোবর", "নভেম্বর", "ডিসেম্বর")
    private val banglaMonths = listOf("বৈশাখ", "জ্যৈষ্ঠ", "আষাঢ়", "শ্রাবণ", "ভাদ্র", "আশ্বিন",
        "কার্তিক", "অগ্রহায়ণ", "পৌষ", "মাঘ", "ফাল্গুন", "চৈত্র")
    // One season for every two months.
    private val seasons = listOf("গ্রীষ্মকাল", "বর্ষাকাল", "শরৎকাল", "হেমন্তকাল", "শীতকাল", "বসন্তকাল")

    fun digits(value: Any): String =
        value.toString().map { if (it in '0'..'9') '০' + (it - '0') else it }.joinToString("")

    fun english(now: Calendar): String =
        weekdays[now.get(Calendar.DAY_OF_WEEK) - 1] + ", " + digits(now.get(Calendar.DAY_OF_MONTH)) + " " +
            englishMonths[now.get(Calendar.MONTH)] + " " + digits(now.get(Calendar.YEAR))

    /** Bangladesh's revised calendar (2019): 1 Boishakh is always 14 April. */
    fun bangla(now: Calendar): String {
        val utc = TimeZone.getTimeZone("UTC")
        fun day(year: Int, month: Int, date: Int) =
            GregorianCalendar(utc).apply { clear(); set(year, month, date) }.timeInMillis / 86_400_000L
        val year = now.get(Calendar.YEAR)
        val today = day(year, now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH))
        val start = if (today >= day(year, Calendar.APRIL, 14)) year else year - 1
        var left = (today - day(start, Calendar.APRIL, 14)).toInt()
        // Falgun gets a 30th day when its February belongs to a leap year.
        val falgun = if (GregorianCalendar().isLeapYear(start + 1)) 30 else 29
        val lengths = intArrayOf(31, 31, 31, 31, 31, 31, 30, 30, 30, 30, falgun, 30)
        var month = 0
        while (left >= lengths[month]) {
            left -= lengths[month]
            month++
        }
        return digits(left + 1) + " " + banglaMonths[month] + " " + digits(start - 593) + " বঙ্গাব্দ  •  " +
            seasons[month / 2]
    }
}

/** Current weather from Open-Meteo. Calls block, so use them off the UI thread. */
object Weather {
    class Place(val name: String, val latitude: Double, val longitude: Double)

    val cities = listOf(
        Place("ঢাকা", 23.81, 90.41), Place("চট্টগ্রাম", 22.36, 91.78), Place("রাজশাহী", 24.37, 88.60),
        Place("খুলনা", 22.85, 89.54), Place("বরিশাল", 22.70, 90.37), Place("সিলেট", 24.89, 91.87),
        Place("রংপুর", 25.74, 89.28), Place("ময়মনসিংহ", 24.75, 90.42), Place("কুমিল্লা", 23.46, 91.18),
        Place("গাজীপুর", 24.00, 90.42), Place("নারায়ণগঞ্জ", 23.62, 90.50), Place("নোয়াখালী", 22.87, 91.10),
        Place("ফেনী", 23.02, 91.40), Place("কক্সবাজার", 21.43, 92.01), Place("বগুড়া", 24.85, 89.37),
        Place("যশোর", 23.17, 89.21)
    )

    private fun get(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 6000
            connection.readTimeout = 6000
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    /** Approximate place from the internet connection. It can be a different city from the real one. */
    fun locate(): Place {
        val data = get("https://ipwho.is/?fields=success,city,latitude,longitude")
        check(data.optBoolean("success"))
        return Place(data.getString("city"), data.getDouble("latitude"), data.getDouble("longitude"))
    }

    /** Returns temperature in Celsius, humidity in percent and the WMO weather code. */
    fun current(place: Place): Triple<Int, Int, Int> {
        val data = get("https://api.open-meteo.com/v1/forecast?latitude=${place.latitude}" +
            "&longitude=${place.longitude}&current=temperature_2m,relative_humidity_2m,weather_code")
            .getJSONObject("current")
        return Triple(Math.round(data.getDouble("temperature_2m")).toInt(),
            data.getInt("relative_humidity_2m"), data.getInt("weather_code"))
    }

    fun describe(code: Int): String = when (code) {
        0 -> "☀ পরিষ্কার"
        1, 2 -> "⛅ আংশিক মেঘলা"
        3 -> "☁ মেঘলা"
        45, 48 -> "🌫 কুয়াশা"
        in 51..57 -> "🌦 গুঁড়ি গুঁড়ি বৃষ্টি"
        in 61..67, in 80..82 -> "🌧 বৃষ্টি"
        in 71..77, 85, 86 -> "❄ তুষারপাত"
        in 95..99 -> "⛈ বজ্রঝড়"
        else -> "আবহাওয়া"
    }
}
