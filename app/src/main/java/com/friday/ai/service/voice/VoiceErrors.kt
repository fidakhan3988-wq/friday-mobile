package com.friday.ai.service.voice

import com.friday.ai.data.remote.GroqApiException
import java.io.IOException

/**
 * Turns a failed answer into something worth hearing.
 *
 * "Something went wrong" was all Friday ever said, whatever the cause — so when
 * Groq retired her model there was no way to tell from the phone. Each cause
 * the user can act on gets its own sentence.
 */
object VoiceErrors {

    private const val UNAUTHORISED = 401
    private const val RATE_LIMITED = 429

    fun spoken(e: Throwable, russian: Boolean): String = when {
        e is GroqApiException && e.modelMissing ->
            if (russian) "Groq نے ماڈل بدل دیا ہے، میں دوسرے پر آ گئی ہوں۔ دوبارہ کہیں۔"
            else "Groq changed its models; I've switched over. Please say that again."
        e is GroqApiException && e.code == UNAUTHORISED ->
            if (russian) "Groq کی چابی ٹھیک نہیں ہے۔ سیٹنگ میں دیکھ لیں۔"
            else "The Groq key was rejected. Please check it in settings."
        e is GroqApiException && e.code == RATE_LIMITED ->
            if (russian) "Groq کہہ رہا ہے کہ رکیں، درخواستوں کی حد پوری ہو گئی ہے۔"
            else "Groq asks me to wait: the request limit is used up."
        e is IOException ->
            if (russian) "Groq سے رابطہ نہیں ہو رہا۔ انٹرنیٹ دیکھ لیں۔"
            else "I can't reach Groq. Check the connection."
        else ->
            if (russian) "Groq نے جواب نہیں دیا: ${e.message ?: e::class.simpleName}"
            else "Groq didn't answer: ${e.message ?: e::class.simpleName}"
    }

    /** Said when the model answered with nothing at all. */
    fun empty(russian: Boolean): String =
        if (russian) "جواب خالی آیا ہے۔ دوبارہ کوشش کریں۔" else "The model came back empty. Please try again."
}
