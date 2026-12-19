package inc.`fun`.joyride.skydive

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Safety guardrails that pause autonomous execution and require explicit user confirmation
 * before performing high-risk actions:
 * 1. UPI / Banking / Payment confirmations
 * 2. OTP, Password, or PIN screens
 * 3. Final Post / Share / Publish buttons on social media apps
 */
internal object SafetyGuardrails {

    data class CheckResult(
        val requiresConfirmation: Boolean,
        val category: String = "",
        val promptMessage: String = ""
    )

    private val paymentPackages = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp", // BHIM
        "com.amazon.mShop.android.shopping",
        "com.dreamplug.androidapp", // CRED
    )

    private val socialPackages = setOf(
        "com.instagram.android",
        "com.zhiliaoapp.musically", // TikTok
        "com.google.android.youtube",
        "com.twitter.android",
        "com.facebook.katana",
        "com.linkedin.android",
        "com.snapchat.android",
    )

    private val paymentActionKeywords = listOf(
        "pay ", "pay now", "send money", "confirm payment", "proceed to pay",
        "upi pin", "transfer", "place order", "complete purchase", "checkout"
    )

    private val sensitiveScreenKeywords = listOf(
        "enter otp", "one time password", "verification code", "enter pin",
        "upi pin", "cvv", "enter password", "security code"
    )

    private val socialPublishKeywords = listOf(
        "share", "post", "publish", "upload", "tweet", "post reel", "share reel"
    )

    fun inspectAction(
        packageName: String?,
        targetLabel: String?,
        root: AccessibilityNodeInfo?,
        isTextEntry: Boolean = false
    ): CheckResult {
        val pkg = packageName?.lowercase().orEmpty()
        val label = targetLabel?.lowercase()?.trim().orEmpty()

        // 1. OTP / Password / PIN check
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (isTextEntry && focused != null && (focused.isPassword || SkydiveEditor.sensitive(focused.inputType))) {
            return CheckResult(
                requiresConfirmation = true,
                category = "sensitive_input",
                promptMessage = "Password or PIN field detected. Please enter this yourself or confirm."
            )
        }
        val treeText = UiTreeSerializer.serialize(root, maxNodes = 40).lowercase()
        if (sensitiveScreenKeywords.any { it in treeText || it in label }) {
            return CheckResult(
                requiresConfirmation = true,
                category = "otp_or_pin",
                promptMessage = "OTP, PIN, or password screen detected. Waiting for your confirmation."
            )
        }

        // 2. UPI / Banking / Payment confirmation check
        if ((pkg in paymentPackages || "bank" in pkg || "upi" in pkg) &&
            paymentActionKeywords.any { it in label || it in treeText }
        ) {
            return CheckResult(
                requiresConfirmation = true,
                category = "payment",
                promptMessage = "Payment action detected ($targetLabel). Confirm before proceeding?"
            )
        }
        if (paymentActionKeywords.any { label == it || label.startsWith(it) }) {
            return CheckResult(
                requiresConfirmation = true,
                category = "payment",
                promptMessage = "Confirm payment action \"$targetLabel\"?"
            )
        }

        // 3. Social media final Post / Share / Publish check
        if (pkg in socialPackages && socialPublishKeywords.any { label == it || label.startsWith("$it ") }) {
            return CheckResult(
                requiresConfirmation = true,
                category = "social_publish",
                promptMessage = "Ready to share? Say confirm or tap Share yourself to publish."
            )
        }

        return CheckResult(requiresConfirmation = false)
    }
}
