package dev.autobridge.duoscreen.input

/** Whether the experimental Android Auto native input applies right now, and if not, why. */
enum class NativeInputStatus {
    OFF,
    UNSUPPORTED_BUILD,
    BLOCKED_BY_SAFETY,

    /** Shizuku, root or ADB is ready: the existing backend keeps the pane. */
    EXISTING_BACKEND_IN_USE,

    /** No pane holds AutoBridge's built-in browser, the only content this input reaches. */
    NO_OWN_PANE,
    ACTIVE;

    companion object {
        fun resolve(
            enabled: Boolean,
            hasContent: Boolean,
            gateOpen: Boolean,
            privilegedAvailable: Boolean,
            hasOwnPane: Boolean,
        ): NativeInputStatus = when {
            !enabled -> OFF
            !hasContent -> UNSUPPORTED_BUILD
            !gateOpen -> BLOCKED_BY_SAFETY
            privilegedAvailable -> EXISTING_BACKEND_IN_USE
            !hasOwnPane -> NO_OWN_PANE
            else -> ACTIVE
        }
    }
}
