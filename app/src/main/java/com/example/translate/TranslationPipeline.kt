package com.example.translate

import com.example.text.WritingSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * What a [TranslationResult] actually contains. Only [isTranslation] results hold a translation
 * of the speech; the others carry a short status message in translatedText for display and must
 * not be saved to history.
 */
enum class TranslationStatus(val isTranslation: Boolean) {
    TRANSLATED(true),
    // Source and target language are the same; the text is shown as-is.
    SAME_LANGUAGE(true),
    // ML Kit failed or timed out and the built-in phrase dictionary had a match.
    OFFLINE_FALLBACK(true),
    // The language pack for this pair is not downloaded.
    PACK_MISSING(false),
    // Auto-detect could not identify the spoken language yet.
    LANGUAGE_UNKNOWN(false),
    // ML Kit failed or timed out and no fallback was available.
    FAILED(false)
}

data class TranslationRequest(
    val text: String,
    val isFinal: Boolean,
    val utteranceId: Long,
    // Language the speech model heard (from the sound), or null
    val languageHint: String? = null
)

/**
 * Runs translation requests one at a time, in order, on a single consumer.
 *
 * - Finals are processed in the order they were submitted.
 * - Only the newest partial is kept; an older queued partial is replaced (item: never translate
 *   a backlog of stale drafts).
 * - A partial is dropped if a final for the same or a newer utterance has been submitted,
 *   whether it is still queued or already translating.
 */
class TranslationQueue(
    scope: CoroutineScope,
    private val process: suspend (TranslationRequest) -> TranslationResult?,
    private val emit: suspend (TranslationResult) -> Unit
) {
    private val lock = Any()
    private val pendingFinals = ArrayDeque<TranslationRequest>()
    private var pendingPartial: TranslationRequest? = null
    private var highestFinalId = Long.MIN_VALUE
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)

    /** Partials skipped because a newer partial or a final replaced them. */
    val droppedPartials = AtomicLong(0)

    init {
        scope.launch {
            for (signal in wakeUp) {
                while (true) {
                    val request = next() ?: break
                    val result = try {
                        process(request)
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        null
                    } catch (e: Exception) {
                        // process() logs its own failures; one bad request must not stop the queue.
                        null
                    } ?: continue
                    if (!request.isFinal && isSuperseded(request)) {
                        droppedPartials.incrementAndGet()
                        continue
                    }
                    emit(result)
                }
            }
        }
    }

    fun submit(request: TranslationRequest) {
        synchronized(lock) {
            if (request.isFinal) {
                pendingFinals.addLast(request)
                if (request.utteranceId > highestFinalId) highestFinalId = request.utteranceId
                val partial = pendingPartial
                if (partial != null && partial.utteranceId <= request.utteranceId) {
                    pendingPartial = null
                    droppedPartials.incrementAndGet()
                }
            } else {
                if (request.utteranceId <= highestFinalId) {
                    droppedPartials.incrementAndGet()
                    return
                }
                if (pendingPartial != null) droppedPartials.incrementAndGet()
                pendingPartial = request
            }
        }
        wakeUp.trySend(Unit)
    }

    private fun next(): TranslationRequest? = synchronized(lock) {
        pendingFinals.removeFirstOrNull() ?: pendingPartial.also { pendingPartial = null }
    }

    private fun isSuperseded(partial: TranslationRequest): Boolean = synchronized(lock) {
        partial.utteranceId <= highestFinalId
    }
}

/**
 * Runs [translate] with a time limit. On timeout or error, uses [fallback] if it returns text.
 * Returns the text to show (null if nothing is available) and what kind of result it is.
 */
suspend fun translateWithFallback(
    timeoutMs: Long,
    translate: suspend () -> String,
    fallback: () -> String?
): Pair<String?, TranslationStatus> {
    val translated = try {
        withTimeoutOrNull(timeoutMs) { translate() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (e: Exception) {
        null
    }
    if (translated != null) return translated to TranslationStatus.TRANSLATED
    val fallbackText = fallback()
    return if (fallbackText != null) {
        fallbackText to TranslationStatus.OFFLINE_FALLBACK
    } else {
        null to TranslationStatus.FAILED
    }
}

/**
 * Picks the source language in auto-detect mode from language-ID candidates
 * (language code to confidence, codes already mapped to translatable languages).
 *
 * The best candidate is used when its confidence reaches the threshold. Otherwise the last
 * confidently detected language is kept. Returns null if nothing has been detected confidently yet.
 */
class LanguageDetectionGate {
    @Volatile var lastConfidentLanguage: String? = null
        private set

    /** Remembers [code] as the current language (e.g. one heard by the speech model). */
    fun remember(code: String) {
        lastConfidentLanguage = code
    }

    fun resolve(candidates: List<Pair<String, Float>>, confidenceThreshold: Float): String? {
        val best = candidates.maxByOrNull { it.second }
        if (best != null && best.second >= confidenceThreshold) {
            lastConfidentLanguage = best.first
            return best.first
        }
        return lastConfidentLanguage
    }

    /**
     * Like [resolve], but only languages for which [isUsable] is true (pack downloaded, or the
     * target language) can be chosen or remembered.
     *
     * A line that is confidently in an unusable language:
     * - uses the remembered language if [text] is written in that language's script. The
     *   recognizer often writes misheard Japanese with Chinese characters (ありがとう as 谢谢);
     *   such lines are translated as Japanese instead of being skipped.
     * - otherwise returns the unusable language for this line only, so it is reported as missing
     *   and not shown. Music and noise read as Chinese during English speech end up here.
     * The remembered language is never replaced by an unusable one.
     */
    fun resolveAmong(
        candidates: List<Pair<String, Float>>,
        confidenceThreshold: Float,
        text: String,
        isUsable: (String) -> Boolean
    ): String? {
        val usable = candidates.filter { isUsable(it.first) }
        val bestUsable = usable.maxByOrNull { it.second }
        if (bestUsable == null || bestUsable.second < confidenceThreshold) {
            val bestOverall = candidates.maxByOrNull { it.second }
            if (bestOverall != null && bestOverall.second >= confidenceThreshold && !isUsable(bestOverall.first)) {
                val remembered = lastConfidentLanguage
                if (remembered != null && isUsable(remembered) && WritingSystem.majorityOf(text) == WritingSystem.ofLanguage(remembered)) {
                    return remembered
                }
                return bestOverall.first
            }
        }
        return resolve(usable, confidenceThreshold)
    }

    fun reset() {
        lastConfidentLanguage = null
    }
}

/**
 * Decides whether a translation result may replace what is on screen.
 * A result is accepted only if its utterance is the same or newer than the last shown one,
 * and a partial never replaces the final of the same utterance.
 */
class SubtitleOrderGate {
    private var lastUtteranceId = Long.MIN_VALUE
    private var lastWasFinal = false

    @Synchronized
    fun accept(utteranceId: Long, isFinal: Boolean): Boolean {
        if (utteranceId < lastUtteranceId) return false
        if (utteranceId == lastUtteranceId && lastWasFinal && !isFinal) return false
        lastUtteranceId = utteranceId
        lastWasFinal = isFinal
        return true
    }

    fun accept(result: TranslationResult): Boolean = accept(result.utteranceId, result.isFinal)
}

/**
 * Cổng dịch bản nháp (partial) của Phòng dịch: dịch sớm nhưng có kiểm soát để tránh sai.
 *
 * Bản nháp bộ nghe còn sửa chữ liên tục; dịch mọi mẩu 1-2 từ vừa chậm vừa sai nghĩa và
 * làm phụ đề nhảy loạn. Cổng này chỉ cho qua khi:
 * - đủ dài để có nghĩa (Trung ≥4 chữ Hán, Anh/Việt ≥3 từ; câu đã có dấu kết thúc thì nới);
 * - cách lần dịch nháp trước ít nhất [minIntervalMs], trừ khi chữ mới nối tiếp ổn định
 *   sau bản trước và dài thêm rõ rệt;
 * - nếu bản nháp viết lại phần đầu (chưa ổn định) thì chờ lâu hơn ([unstableWaitMs])
 *   thay vì dịch ngay bản có thể bị sửa tiếp.
 * Câu chốt (final) không qua cổng này, luôn dịch ngay và thay bản nháp.
 */
class PartialTranslationGate(
    private val minIntervalMs: Long = 650L,
    private val unstableWaitMs: Long = 1_200L
) {
    private var lastUtteranceId = Long.MIN_VALUE
    private var lastSentText = ""
    private var lastSentAtMs = Long.MIN_VALUE

    @Synchronized
    fun shouldSend(text: String, utteranceId: Long, nowMs: Long): Boolean {
        val normalized = text.trim().replace(WHITESPACE, " ")
        if (normalized.isEmpty()) return false
        if (utteranceId != lastUtteranceId) {
            lastUtteranceId = utteranceId
            lastSentText = ""
            lastSentAtMs = Long.MIN_VALUE
        }
        if (normalized == lastSentText) return false
        if (!longEnough(normalized)) return false
        if (lastSentAtMs != Long.MIN_VALUE) {
            val sinceLast = nowMs - lastSentAtMs
            val stableGrowth = normalized.startsWith(lastSentText) &&
                normalized.length - lastSentText.length >= MIN_STABLE_GROWTH_CHARS
            val common = commonPrefixLength(normalized, lastSentText)
            val unstable = lastSentText.isNotEmpty() && common * 5 < lastSentText.length * 3
            val wait = when {
                stableGrowth -> minIntervalMs / 2
                unstable -> unstableWaitMs
                else -> minIntervalMs
            }
            if (sinceLast < wait) return false
        }
        lastSentText = normalized
        lastSentAtMs = nowMs
        return true
    }

    /** Câu chốt đã tới: bản nháp của câu này không dịch nữa. */
    @Synchronized
    fun onFinal(utteranceId: Long) {
        if (utteranceId >= lastUtteranceId) {
            lastUtteranceId = utteranceId
            lastSentText = ""
            lastSentAtMs = Long.MIN_VALUE
        }
    }

    private fun longEnough(text: String): Boolean {
        val ended = text.last() in SENTENCE_ENDINGS
        val han = text.count { it.code in 0x4E00..0x9FFF }
        if (han > 0) return han >= if (ended) 2 else 4
        val words = text.split(' ').count { word -> word.any { it.isLetterOrDigit() } }
        return words >= if (ended) 2 else 3
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val max = minOf(a.length, b.length)
        var i = 0
        while (i < max && a[i] == b[i]) i++
        return i
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
        val SENTENCE_ENDINGS = setOf('.', '!', '?', '。', '！', '？', '…')
        const val MIN_STABLE_GROWTH_CHARS = 8
    }
}
