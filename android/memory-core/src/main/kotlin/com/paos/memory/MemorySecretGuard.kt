package com.paos.memory

/**
 * Deterministic guard preventing secrets, credentials, OTPs, API keys, and financial tokens
 * from ever being stored in long-term memory (Phase 3.6 Section 6).
 */
data class SecretCheckResult(
    val allowed: Boolean,
    val reasonCode: String? = null
)

object MemorySecretGuard {
    private val secretPatterns: List<Pair<String, Regex>> = listOf(
        "SECRET_API_KEY" to Regex("""\b(sk-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z_\-]{20,}|ghp_[A-Za-z0-9]{20,}|gho_[A-Za-z0-9]{20,}|xox[baprs]-[A-Za-z0-9\-]{10,}|AKIA[0-9A-Z]{16})\b"""),
        "SECRET_BEARER_TOKEN" to Regex("""(?i)\b(bearer\s+[A-Za-z0-9\-._~+/]+=*|api[_\-\s]?key\s*[:=]\s*\S{6,}|access[_\-\s]?token\s*[:=]\s*\S{6,}|refresh[_\-\s]?token\s*[:=]\s*\S{6,}|client[_\-\s]?secret\s*[:=]\s*\S{6,})"""),
        "SECRET_JWT" to Regex("""\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\b"""),
        "SECRET_PRIVATE_KEY" to Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        "SECRET_PASSWORD" to Regex("""(?i)(\b(password|passwd|pwd|passcode|pin\s*code)\b\s*[:=：是]?\s*\S{3,}|(密码|口令|开机密码|登录密码|支付密码)\s*[:=：是]?\s*\S{3,})"""),
        "SECRET_VERIFICATION_CODE" to Regex("""(?i)((验证码|动态码|校验码|otp|verification\s*code|2fa\s*code|one[\-\s]?time\s*code)\s*[:=：是]?\s*\d{4,8}|\b\d{4,8}\b.{0,12}(验证码|动态码|otp|verification\s*code))"""),
        "SECRET_FINANCIAL_CREDENTIAL" to Regex("""(?i)((银行卡号|信用卡号|卡号|cvv|cvc|card\s*number|bank\s*account)\s*[:=：是]?\s*[0-9\-\s]{3,}|(?<!\d)(?:4\d{3}|5[1-5]\d{2}|62\d{2}|3[47]\d{2})[\-\s]?\d{4}[\-\s]?\d{4}[\-\s]?\d{3,4}(?!\d))""")
    )

    fun check(subject: String, content: String, tags: List<String> = emptyList()): SecretCheckResult {
        val combined = buildString {
            append(subject)
            append('\n')
            append(content)
            if (tags.isNotEmpty()) {
                append('\n')
                append(tags.joinToString(" "))
            }
        }
        for ((code, regex) in secretPatterns) {
            if (regex.containsMatchIn(combined)) {
                return SecretCheckResult(allowed = false, reasonCode = code)
            }
        }
        return SecretCheckResult(allowed = true)
    }

    fun checkEntry(entry: MemoryEntry): SecretCheckResult =
        check(entry.subject, entry.content, entry.tags)

    fun checkCandidate(candidate: MemoryCandidate): SecretCheckResult =
        check(candidate.subject, candidate.content, candidate.tags)
}
