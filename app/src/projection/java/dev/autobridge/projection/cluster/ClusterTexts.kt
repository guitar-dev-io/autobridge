package dev.autobridge.projection.cluster

import android.content.Context
import dev.autobridge.R
import dev.autobridge.aareceiver.DisplayRole
import dev.autobridge.aareceiver.NavigationInfo
import dev.autobridge.aareceiver.Turn

/** The words for what the receiver is doing. Null when [role]'s live picture is on screen. */
object ClusterTexts {
    data class Status(val title: String, val body: String)

    fun status(context: Context, state: ClusterState, role: DisplayRole): Status? {
        if (state.phase == ClusterState.Phase.LIVE && role in state.showing) return null
        if (role == DisplayRole.CLUSTER && state.clusterRefused) {
            return Status(context.getString(R.string.cluster_refused_title), context.getString(R.string.cluster_refused_text))
        }
        return when (state.phase) {
            ClusterState.Phase.OFF, ClusterState.Phase.CONNECTING ->
                Status(context.getString(R.string.cluster_connecting_title), context.getString(R.string.cluster_connecting_text))
            ClusterState.Phase.LIVE ->
                Status(context.getString(R.string.cluster_waiting_title), context.getString(R.string.cluster_waiting_text))
            ClusterState.Phase.RETRYING ->
                Status(context.getString(R.string.cluster_retrying_title), problem(context, state.problem))
            ClusterState.Phase.FAILED ->
                Status(context.getString(R.string.cluster_failed_title), problem(context, state.problem))
        }
    }

    fun problem(context: Context, problem: ClusterState.Problem?): String = context.getString(
        when (problem) {
            ClusterState.Problem.NO_IDENTITY -> R.string.cluster_problem_no_identity
            ClusterState.Problem.IDENTITY_EXPIRED -> R.string.cluster_problem_identity_expired
            ClusterState.Problem.IDENTITY_REJECTED -> R.string.cluster_problem_identity_rejected
            ClusterState.Problem.NO_ADDRESS -> R.string.cluster_problem_no_address
            ClusterState.Problem.CAR_CONNECTED -> R.string.cluster_problem_car
            ClusterState.Problem.NO_ANDROID_AUTO -> R.string.cluster_problem_no_aa
            ClusterState.Problem.NOT_LISTENING -> R.string.cluster_problem_not_listening
            ClusterState.Problem.UNREACHABLE -> R.string.cluster_problem_unreachable
            ClusterState.Problem.VERSION_REFUSED -> R.string.cluster_problem_version
            ClusterState.Problem.PHONE_CLOSED -> R.string.cluster_problem_closed
            ClusterState.Problem.LINK_LOST, null -> R.string.cluster_problem_lost
            ClusterState.Problem.PROTOCOL, ClusterState.Problem.DECODER -> R.string.cluster_problem_protocol
        }
    )

    fun arrow(turn: Turn): String = when (turn) {
        Turn.UNKNOWN, Turn.STRAIGHT -> "↑"
        Turn.KEEP_LEFT, Turn.SLIGHT_LEFT -> "↖"
        Turn.KEEP_RIGHT, Turn.SLIGHT_RIGHT, Turn.MERGE -> "↗"
        Turn.LEFT -> "←"
        Turn.RIGHT -> "→"
        Turn.SHARP_LEFT -> "↙"
        Turn.SHARP_RIGHT -> "↘"
        Turn.U_TURN_LEFT -> "↶"
        Turn.U_TURN_RIGHT -> "↷"
        Turn.ROUNDABOUT -> "↻"
        Turn.FERRY -> "⛴"
        Turn.DESTINATION -> "⚑"
    }

    /** The phone's own wording of the distance, else metres. */
    fun distance(info: NavigationInfo): String = info.distanceText ?: info.distanceMeters?.let { "$it m" }.orEmpty()
}
