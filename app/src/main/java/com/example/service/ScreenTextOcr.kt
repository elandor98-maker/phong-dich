package com.example.service

/**
 * Phòng dịch: lọc chữ OCR trên màn hình trước khi dịch.
 * Chỉ lấy chữ Trung/Anh thật: bỏ chữ Việt có dấu (phụ đề của chính mình,
 * tránh vòng lặp tự dịch lại), bỏ mẩu quá ngắn/rác, chống trùng liên tiếp.
 */
object ScreenTextFilter {
    // Dấu tiếng Việt đặc trưng (không xuất hiện trong tiếng Anh/Trung)
    private val vietnameseMarks = "ăâđêôơưàảãáạằẳẵắặầẩẫấậèẻẽéẹềểễếệìỉĩíịòỏõóọồổỗốộờởỡớợùủũúụừửữứựỳỷỹýỵ"

    fun hasHan(text: String): Boolean = text.any { it in '一'..'鿿' }

    fun looksVietnamese(text: String): Boolean =
        text.lowercase().any { it in vietnameseMarks }

    /** Chuẩn hóa để so trùng: bỏ khoảng trắng thừa + dấu câu cuối. */
    fun normalize(text: String): String =
        text.trim().replace(Regex("\\s+"), " ").trimEnd('.', '。', '!', '！', '?', '？', ',', '，')

    /**
     * Trả về (chữ sạch, mã ngôn ngữ "zh"/"en") nếu đáng dịch, null nếu bỏ.
     * Trung: ≥2 chữ Hán. Anh: ≥3 từ chữ cái. Chữ Việt có dấu: bỏ.
     */
    fun pick(raw: String): Pair<String, String>? {
        val text = normalize(raw)
        if (text.length < 2) return null
        if (looksVietnamese(text)) return null
        val hanCount = text.count { it in '一'..'鿿' }
        if (hanCount >= 2) return text to "zh"
        val words = text.split(' ').filter { w -> w.count { it.isLetter() } >= 2 }
        if (words.size >= 3 && text.all { it.isLetter() || it.isDigit() || it in " .,!?;:'\"-()&/%" }) {
            return text to "en"
        }
        return null
    }
}

/** Chống dịch trùng một dòng chữ đứng yên trên màn hình. */
class ScreenTextGate(private val minIntervalMs: Long = 900L) {
    private var lastNormalized: String = ""
    private var lastSentMs: Long = -minIntervalMs

    @Synchronized
    fun shouldSend(text: String, nowMs: Long): Boolean {
        val normalized = ScreenTextFilter.normalize(text)
        if (normalized == lastNormalized) return false
        if (nowMs - lastSentMs < minIntervalMs) return false
        lastNormalized = normalized
        lastSentMs = nowMs
        return true
    }
}
