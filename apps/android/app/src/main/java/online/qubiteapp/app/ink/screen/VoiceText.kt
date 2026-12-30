package online.qubiteapp.app.ink.screen

/** Чистые правила голосового ввода: склейка расшифровки и добавление в поле без отправки. */
object VoiceText {
    /** Собранная речь из завершённых кусков и текущего хвоста. */
    fun transcript(committed: List<String>, partial: String): String {
        var out = ""
        for (part in committed + partial) out = join(out, part)
        return out.trim()
    }

    /** Дописать распознанное в редактируемое поле, сохранив уже набранное. Ничего не отправляет. */
    fun insert(existing: String, spoken: String, limit: Int = 2_000): String {
        val add = spoken.trim().replace(Regex("\\s+"), " ")
        if (add.isEmpty()) return existing.take(limit)
        if (existing.isBlank()) return add.take(limit)
        val joined = when {
            existing.last().isWhitespace() -> existing + add
            add.first() in ".,;:!?)]}»" -> existing + add
            else -> "$existing $add"
        }
        return joined.take(limit)
    }

    private fun join(a: String, b: String): String {
        val left = a.trimEnd()
        val right = b.trimStart()
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left
        return if (right.first() in ".,;:!?)]}»") left + right else "$left $right"
    }
}
