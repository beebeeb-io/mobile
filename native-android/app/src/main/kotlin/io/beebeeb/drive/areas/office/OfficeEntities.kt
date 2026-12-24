package io.beebeeb.drive.areas.office

/** XML entities in the parts of a Word or PowerPoint file, decoded to plain text. */
internal object OfficeEntities {
    private val ENTITY = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);")

    fun decode(text: String): String {
        if ('&' !in text) return text
        return ENTITY.replace(text) { match ->
            val token = match.groupValues[1]
            when {
                token == "amp" -> "&"
                token == "lt" -> "<"
                token == "gt" -> ">"
                token == "quot" -> "\""
                token == "apos" -> "'"
                token.startsWith("#x") || token.startsWith("#X") ->
                    token.drop(2).toIntOrNull(16)?.let(::char) ?: match.value
                token.startsWith("#") -> token.drop(1).toIntOrNull()?.let(::char) ?: match.value
                else -> match.value
            }
        }
    }

    private fun char(code: Int): String? =
        if (code in 1..0x10FFFF && code !in 0xD800..0xDFFF) String(Character.toChars(code)) else null
}
