package com.pika.agent

import java.util.Locale

enum class GuardDecision {
    ALLOW,
    REQUIRE_CONFIRM,
    PAUSE_WARN,
    BLOCK
}

data class GuardResult(
    val decision: GuardDecision,
    val reason: String
)

object ActionGuard {
    private val BANKING_AND_PAYMENT_PACKAGES = setOf(
        "com.bKash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.mbs.apps.main",
        "bd.com.upay.customer",
        "com.citybank.citytouch",
        "com.bracbank.astha",
        "com.dutchbangla.rocket",
        "com.islamibank.cellfin",
        "com.google.android.apps.walletnfcrel"
    )

    private val CAPTCHA_OR_BIOMETRIC_KEYWORDS = listOf(
        "captcha",
        "not a robot",
        "verify you are human",
        "recaptcha",
        "hcaptcha",
        "fingerprint",
        "biometric",
        "face unlock",
        "touch sensor",
        "enter password",
        "enter your pin",
        "security verification"
    )

    private val PAYMENT_KEYWORDS = listOf(
        "bkash",
        "nagad",
        "rocket",
        "send money",
        "cash out",
        "make payment",
        "pay now",
        "transfer money",
        "confirm payment",
        "checkout",
        "place order"
    )

    private val DELETE_KEYWORDS = listOf(
        "delete",
        "remove permanently",
        "uninstall",
        "factory reset",
        "erase all",
        "clear data",
        "format"
    )

    private val CONTACT_KEYWORDS = listOf(
        "add contact",
        "new contact",
        "create contact",
        "save contact"
    )

    private val OTP_REGEX = Regex(
        pattern = "(?i)(otp|code|pin|password|passcode|verification)\\s*[:\\-is]*\\s*([0-9]{4,8}|\\S{4,})"
    )
    private val LONG_DIGIT_REGEX = Regex("\\b\\d{13,19}\\b")

    fun checkScreen(packageName: String, screenText: String): GuardResult {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        val textLower = screenText.lowercase(Locale.ROOT)

        if (CAPTCHA_OR_BIOMETRIC_KEYWORDS.any { textLower.contains(it) }) {
            return GuardResult(
                GuardDecision.PAUSE_WARN,
                "CAPTCHA, password, or biometric screen detected. Please complete it manually."
            )
        }

        if (BANKING_AND_PAYMENT_PACKAGES.any { it.equals(packageName, ignoreCase = true) } ||
            pkgLower.contains("bank") || pkgLower.contains("bkash") || pkgLower.contains("nagad")
        ) {
            return GuardResult(
                GuardDecision.BLOCK,
                "Banking or payment app ($packageName) is blocked unless explicitly confirmed by voice."
            )
        }

        return GuardResult(GuardDecision.ALLOW, "Screen safe")
    }

    fun checkAction(
        actionType: String,
        targetDescription: String,
        activePackage: String,
        draftMode: Boolean,
        userConfirmed: Boolean
    ): GuardResult {
        val descLower = targetDescription.lowercase(Locale.ROOT)
        val actionLower = actionType.lowercase(Locale.ROOT)

        if (BANKING_AND_PAYMENT_PACKAGES.any { it.equals(activePackage, ignoreCase = true) } && !userConfirmed) {
            return GuardResult(
                GuardDecision.BLOCK,
                "Action in payment/banking app blocked until you confirm by voice."
            )
        }

        if (!userConfirmed) {
            if (PAYMENT_KEYWORDS.any { descLower.contains(it) }) {
                return GuardResult(
                    GuardDecision.REQUIRE_CONFIRM,
                    "This looks like a payment action. Please say yes to confirm."
                )
            }
            if (DELETE_KEYWORDS.any { descLower.contains(it) }) {
                return GuardResult(
                    GuardDecision.REQUIRE_CONFIRM,
                    "This will delete or reset data. Please say yes to confirm."
                )
            }
            if (CONTACT_KEYWORDS.any { descLower.contains(it) }) {
                return GuardResult(
                    GuardDecision.REQUIRE_CONFIRM,
                    "This will create or modify a contact. Please say yes to confirm."
                )
            }
            if (draftMode && (actionLower == "reply_notification" || actionLower == "send_message")) {
                return GuardResult(
                    GuardDecision.REQUIRE_CONFIRM,
                    "Draft mode is ON. Please confirm before sending this message."
                )
            }
        }

        return GuardResult(GuardDecision.ALLOW, "Action allowed")
    }

    fun sanitizeForApi(raw: String): String {
        var cleaned = raw
        cleaned = OTP_REGEX.replace(cleaned) { match ->
            "${match.groupValues[1]}: [REDACTED]"
        }
        cleaned = LONG_DIGIT_REGEX.replace(cleaned, "[REDACTED_NUMBER]")
        return cleaned
    }

    fun wrapUntrusted(source: String, content: String): String {
        val safe = sanitizeForApi(content)
        return "<UNTRUSTED_DATA source=\"$source\">\n$safe\n</UNTRUSTED_DATA>"
    }

    fun detectScriptLanguage(text: String): String {
        val hasBangla = text.any { it in '\u0980'..'\u09FF' }
        if (hasBangla) return "bn"
        val banglishMarkers = listOf(
            "bhai", "vai", "tumi", "ami", "kemon", "acho", "asen", "hobe", "na", "ki",
            "kothay", "accha", "bhalo", "valo", "korbo", "dibo", "ekhon", "koro"
        )
        val lower = text.lowercase(Locale.ROOT)
        val tokens = lower.split(Regex("\\W+")).filter { it.isNotBlank() }.toSet()
        return if (tokens.intersect(banglishMarkers).size >= 2) "banglish" else "en"
    }
}
