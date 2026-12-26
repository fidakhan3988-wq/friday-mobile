package com.friday.ai.core

/**
 * Maps WMO weather codes (what Open-Meteo returns) to something speakable.
 *
 * Kept separate and pure so the wording can be tested and tweaked without
 * touching networking.
 */
object WeatherCodes {

    /** Short description in Russian or English, chosen by [russian]. */
    fun describe(code: Int, russian: Boolean): String = when (code) {
        0 -> if (russian) "صاف" else "clear"
        1 -> if (russian) "زیادہ تر صاف" else "mostly clear"
        2 -> if (russian) "جزوی ابر آلود" else "partly cloudy"
        3 -> if (russian) "ابر آلود" else "overcast"
        45, 48 -> if (russian) "دھند" else "fog"
        51, 53, 55 -> if (russian) "بوندا باندی" else "drizzle"
        56, 57 -> if (russian) "جمنے والی بوندا باندی" else "freezing drizzle"
        61 -> if (russian) "ہلکی بارش" else "light rain"
        63 -> if (russian) "بارش" else "rain"
        65 -> if (russian) "تیز بارش" else "heavy rain"
        66, 67 -> if (russian) "جمنے والی بارش" else "freezing rain"
        71 -> if (russian) "ہلکی برف" else "light snow"
        73 -> if (russian) "برف" else "snow"
        75 -> if (russian) "تیز برف" else "heavy snow"
        77 -> if (russian) "برف کے دانے" else "snow grains"
        80, 81 -> if (russian) "بارش کے جھکڑ" else "rain showers"
        82 -> if (russian) "تیز بارش کے جھکڑ" else "violent rain showers"
        85, 86 -> if (russian) "برف کے جھکڑ" else "snow showers"
        95 -> if (russian) "گرج چمک" else "thunderstorm"
        96, 99 -> if (russian) "ژالہ باری کے ساتھ گرج چمک" else "thunderstorm with hail"
        else -> if (russian) "موسم واضح نہیں" else "unclear conditions"
    }

    /**
     * Builds the one-sentence answer Friday speaks. Deliberately short —
     * spoken replies are capped at a sentence.
     */
    fun summarize(
        place: String,
        temperature: Double,
        feelsLike: Double,
        code: Int,
        russian: Boolean
    ): String {
        val t = Math.round(temperature).toInt()
        val feels = Math.round(feelsLike).toInt()
        val condition = describe(code, russian)
        val mentionFeels = Math.abs(feels - t) >= 3

        return if (russian) {
            buildString {
                if (russian) append("В $place сейчас $t°, $condition") else if (place.contains("Ташкент")) append("$place میں اب $t°، $condition") else append("In $place it is $t°, $condition")
                if (mentionFeels) { if (russian) append(", ощущается как $feels°") else if (place.contains("Ташкент")) append("، محسوس ہوتا ہے $feels°") else append(", feels like $feels°") }
                append(".")
            }
        } else {
            buildString {
                append("It's $t° in $place, $condition")
                if (mentionFeels) append(", feels like $feels°")
                append(".")
            }
        }
    }
}
