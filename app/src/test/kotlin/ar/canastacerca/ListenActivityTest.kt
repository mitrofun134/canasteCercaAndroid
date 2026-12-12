package ar.canastacerca

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Голос для ассистента (T19): что отвечаем сайту на ошибки распознавания и на каком языке надписи. */
class ListenActivityTest {

    @Test fun errors() {
        assertEquals("nomatch", ListenActivity.errorFor(SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals("nomatch", ListenActivity.errorFor(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertEquals("denied", ListenActivity.errorFor(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
        assertEquals("network", ListenActivity.errorFor(SpeechRecognizer.ERROR_NETWORK))
        assertEquals("network", ListenActivity.errorFor(SpeechRecognizer.ERROR_SERVER))
        assertEquals("unavailable", ListenActivity.errorFor(SpeechRecognizer.ERROR_RECOGNIZER_BUSY))
        assertEquals("unavailable", ListenActivity.errorFor(12))
        assertTrue(ListenActivity.isLanguageError(12) && ListenActivity.isLanguageError(13))
    }

    @Test fun texts() {
        assertEquals("Te escucho…", ListenActivity.texts("es-AR").getValue("listening"))
        assertEquals("Te escucho…", ListenActivity.texts("").getValue("listening"))
        assertEquals("Слушаю…", ListenActivity.texts("ru-RU").getValue("listening"))
        assertEquals("Listening…", ListenActivity.texts("en").getValue("listening"))
        val keys = ListenActivity.texts("es").keys
        for (l in listOf("ru", "en")) assertEquals(keys, ListenActivity.texts(l).keys)
    }
}
