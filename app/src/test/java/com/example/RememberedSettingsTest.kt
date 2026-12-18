package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppSettings
import com.example.data.SettingsRepository
import com.example.overlay.SubtitleAlignment
import com.example.translate.LocalTranslatorEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RememberedSettingsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun firstLaunchListensWithAutoDetectAndShowsVietnamese() {
        val engine = LocalTranslatorEngine(context)
        engine.setSourceLanguage(engine.availableLanguages.first { it.code == "auto" })
        assertEquals("auto", engine.sourceLanguage.value.code)
        assertEquals("vi", engine.targetLanguage.value.code)
    }

    @Test
    fun chosenSourceIsKeptAndTargetStaysVietnameseAfterRestart() {
        val first = LocalTranslatorEngine(context)
        first.setSourceLanguage(first.availableLanguages.first { it.code == "zh" })
        // Đích khác tiếng Việt bị bỏ qua
        first.setTargetLanguage(com.example.translate.SupportedLanguage("ar", "Arabic", ""))

        val second = LocalTranslatorEngine(context)
        assertEquals("zh", second.sourceLanguage.value.code)
        assertEquals("vi", second.targetLanguage.value.code)
    }

    @Test
    fun swapDoesNotChangeLockedVietnameseTarget() {
        val first = LocalTranslatorEngine(context)
        first.setSourceLanguage(first.availableLanguages.first { it.code == "en" })
        first.swapLanguages()

        val second = LocalTranslatorEngine(context)
        assertEquals("en", second.sourceLanguage.value.code)
        assertEquals("vi", second.targetLanguage.value.code)
    }

    @Test
    fun subtitlePositionStartsOnAutoAndIsSaved() = runBlocking {
        assertEquals(SubtitleAlignment.AUTO, SubtitleAlignment.fromCode(AppSettings().subtitleAlignment))
        val repo = SettingsRepository(context)
        repo.updateSubtitleAlignment(SubtitleAlignment.CENTER.code)
        assertEquals(SubtitleAlignment.CENTER, SubtitleAlignment.fromCode(repo.settingsFlow.first().subtitleAlignment))
        repo.updateSubtitleAlignment(SubtitleAlignment.RIGHT.code)
        assertEquals(SubtitleAlignment.RIGHT, SubtitleAlignment.fromCode(repo.settingsFlow.first().subtitleAlignment))
    }

    @Test
    fun unknownPositionCodeFallsBackToAuto() {
        assertEquals(SubtitleAlignment.AUTO, SubtitleAlignment.fromCode(42))
    }
}
