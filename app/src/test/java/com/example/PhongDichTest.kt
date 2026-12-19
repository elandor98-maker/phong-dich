package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.asr.OfflinePhraseRecognizer
import com.example.asr.SpeechRecognizerEngine
import com.example.data.AppSettings
import com.example.translate.LocalTranslatorEngine
import com.example.translate.PartialTranslationGate
import com.example.translate.SupportedLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Phòng dịch: đích khóa tiếng Việt, nguồn Auto/Trung/Anh/Việt, endpoint nhanh, partial có kiểm soát. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhongDichTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun targetLockedVietnameseAndSourceOnlyAutoZhEnVi() {
        val engine = LocalTranslatorEngine(context)
        assertEquals(listOf("auto", "zh", "en", "vi"), engine.availableLanguages.map { it.code })
        assertEquals(
            listOf("Tự nhận diện", "Tiếng Trung", "Tiếng Anh", "Tiếng Việt"),
            engine.availableLanguages.map { it.displayName }
        )
        assertEquals(listOf("vi"), engine.targetAvailableLanguages.map { it.code })
        assertEquals(listOf("zh", "en", "vi"), engine.packLanguages.map { it.code })
        assertEquals("vi", engine.targetLanguage.value.code)

        engine.setTargetLanguage(SupportedLanguage("en", "English", ""))
        assertEquals("vi", engine.targetLanguage.value.code)
        engine.setSourceLanguage(SupportedLanguage("ja", "Japanese", ""))
        assertTrue(engine.sourceLanguage.value.code in listOf("auto", "zh", "en", "vi"))
        engine.setSourceLanguage(engine.availableLanguages.first { it.code == "zh" })
        engine.swapLanguages()
        assertEquals("zh", engine.sourceLanguage.value.code)
        assertEquals("vi", engine.targetLanguage.value.code)
    }

    @Test
    fun silenceEndpointIsAbout045Seconds() {
        assertEquals(0.45f, AppSettings().silenceEndpointDelay, 0.001f)
        assertEquals(0.45f, SpeechRecognizerEngine.DEFAULT_SILENCE_ENDPOINT_DELAY, 0.001f)
        assertEquals(0.45f, OfflinePhraseRecognizer.VAD_MIN_SILENCE_SEC, 0.001f)
        val config = SpeechRecognizerEngine.buildEndpointConfig(0.45f, 15f)
        assertEquals(0.45f, config.rule2.minTrailingSilence, 0.001f)
    }

    @Test
    fun partialGateRejectsShortAndTooFrequentDrafts() {
        val gate = PartialTranslationGate()
        // Mẩu quá ngắn: chưa dịch, tránh sai nghĩa
        assertFalse(gate.shouldSend("hello", utteranceId = 1, nowMs = 0))
        assertFalse(gate.shouldSend("你好", utteranceId = 1, nowMs = 0))
        // Đủ dài thì dịch
        assertTrue(gate.shouldSend("hello my friend", utteranceId = 1, nowMs = 100))
        // Ngay sau đó thêm 1 từ: chờ nhịp, không dịch dồn
        assertFalse(gate.shouldSend("hello my friend today", utteranceId = 1, nowMs = 300))
        // Đủ nhịp thì dịch bản mới
        assertTrue(gate.shouldSend("hello my friend today", utteranceId = 1, nowMs = 800))
        // Trùng bản đã dịch: bỏ
        assertFalse(gate.shouldSend("hello my friend today", utteranceId = 1, nowMs = 2_000))
    }

    @Test
    fun partialGateWaitsLongerWhenDraftIsRewritten() {
        val gate = PartialTranslationGate()
        assertTrue(gate.shouldSend("we should go home now", utteranceId = 2, nowMs = 0))
        // Bộ nghe viết lại phần đầu (chưa ổn định): 700ms vẫn chưa dịch
        assertFalse(gate.shouldSend("they would stay here tonight", utteranceId = 2, nowMs = 700))
        assertTrue(gate.shouldSend("they would stay here tonight", utteranceId = 2, nowMs = 1_300))
        // Câu mới tính lại từ đầu
        assertTrue(gate.shouldSend("thank you very much", utteranceId = 3, nowMs = 1_400))
    }

    @Test
    fun offlineFallbackTranslatesToVietnamese() {
        val engine = LocalTranslatorEngine(context)
        assertEquals("Xin chào", engine.fallbackOfflineTranslate("你好", "zh", "vi"))
        assertEquals("Cảm ơn bạn", engine.fallbackOfflineTranslate("thank you", "en", "vi"))
    }

    @Test
    fun screenTextFilterPicksChineseAndEnglishOnly() {
        val f = com.example.service.ScreenTextFilter
        assertEquals("你好世界" to "zh", f.pick("你好世界"))
        assertEquals("hello my friend" to "en", f.pick("hello my friend"))
        // Phụ đề Việt của chính mình: bỏ, chống vòng lặp
        assertEquals(null, f.pick("Xin chào các bạn"))
        // Mẩu ngắn/rác: bỏ
        assertEquals(null, f.pick("OK"))
        assertEquals(null, f.pick("12:30"))
        assertEquals(null, f.pick("你"))
        // Chống trùng dòng đứng yên
        val gate = com.example.service.ScreenTextGate()
        assertTrue(gate.shouldSend("你好世界", 0))
        assertFalse(gate.shouldSend("你好世界", 5_000))
        assertTrue(gate.shouldSend("谢谢大家", 5_000))
    }

    @Test
    fun overlayDefaultsCompactNotCoveringScreen() {
        val s = AppSettings()
        assertEquals(15.0f, s.fontSizeSp, 0.001f)
        assertEquals(2, s.maxDisplayLines)
        assertFalse(s.showOriginalSpeech)
        assertEquals(3, com.example.overlay.MAX_OVERLAY_LINES)
        assertEquals(2, com.example.overlay.OverlaySettings().maxSubtitleLines)
    }
}
