package dev.autobridge.navigation

/** The parts of a posted notification a provider may look at, free of Android types. */
data class NavNotification(
    val packageName: String,
    val ongoing: Boolean,
    val category: String?,
    /** Title, text and any other text, most prominent first. */
    val texts: List<String>,
    val icon: NavIcon? = null
)

/**
 * One navigation app's notifications. Another app (Waze, OsmAnd) is another implementation added
 * to [NavProviders.ALL], once it has been tested against that app's real notifications.
 */
interface NavNotificationProvider {
    val id: NavProviderId
    val packageNames: Set<String>

    /** Whether this notification is the app's turn-by-turn one, not some other ongoing notice. */
    fun isNavigation(notification: NavNotification): Boolean

    fun parse(notification: NavNotification): NavInfo?
}

object GoogleMapsProvider : NavNotificationProvider {
    override val id = NavProviderId.GOOGLE_MAPS
    override val packageNames = setOf("com.google.android.apps.maps")
    private const val CATEGORY_NAVIGATION = "navigation"

    override fun isNavigation(notification: NavNotification): Boolean {
        if (notification.packageName !in packageNames || !notification.ongoing) return false
        if (notification.category == CATEGORY_NAVIGATION) return true
        // No category: only a turn distance plus a trip summary reads as navigation, so location
        // sharing ("for 1 hr") or an offline map download is left alone.
        val info = NavTextParser.parse(id, notification.texts) ?: return false
        return info.nextDistance != null && (info.remainingDurationSec != null || info.etaText != null)
    }

    override fun parse(notification: NavNotification): NavInfo? =
        NavTextParser.parse(id, notification.texts)?.copy(icon = notification.icon)
}

object NavProviders {
    val ALL: List<NavNotificationProvider> = listOf(GoogleMapsProvider)

    fun forPackage(packageName: String): NavNotificationProvider? = ALL.firstOrNull { packageName in it.packageNames }
}
