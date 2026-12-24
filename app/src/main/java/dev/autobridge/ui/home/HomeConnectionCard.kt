package dev.autobridge.ui.home

import dev.autobridge.ui.AutoBridgeDesign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.autobridge.R
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.ui.ConnectionStatusText
import dev.autobridge.ui.PhoneMotion

/**
 * Home's Android Auto card, drawn from the palette so it follows light mode and the card style:
 * the connection in words ([ConnectionStatusText], the same wording as Control and My Car), a
 * status pill while connected or "How to connect" while not, and Home's Mirror / Multi-app buttons.
 * Tapping the card opens Car setup, as "How to connect" does.
 *
 * At large text and on a narrow screen the pill moves under the status line, so "Android Auto" keeps one line.
 */
@Composable
fun HomeConnectionCard(
    look: HomeLook,
    onOpen: () -> Unit,
    onMirror: () -> Unit,
    onBridgeDuo: (() -> Unit)?
) {
    val runtime by RuntimeContextStore.context.collectAsState()
    val connectedTemplate = stringResource(R.string.conn_connected_format)
    val labels = ConnectionStatusText.Labels(
        notConnected = stringResource(R.string.conn_not_connected),
        parked = stringResource(R.string.conn_parked),
        driving = stringResource(R.string.conn_driving),
        checking = stringResource(R.string.conn_checking),
        connectedFormat = { String.format(connectedTemplate, it) }
    )
    val status = ConnectionStatusText.of(runtime, labels)
    val title = stringResource(R.string.control_android_auto)
    val stacked = look.largeText || AutoBridgeDesign.isNarrow(LocalContext.current)
    Surface(onClick = onOpen, color = Color.Transparent, shape = look.cardShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.heroCard(look).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val art = look.heroArt
            if (art != null) ExpressiveStatus(look, title, status, art, onOpen) else Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).background(look.accentSoft, look.chipShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_tile_car), contentDescription = null, tint = look.accent, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(
                        title,
                        color = look.text,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        status.summary,
                        color = look.textSecondary,
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { contentDescription = "$title: ${status.summary}" }
                    )
                    if (stacked) {
                        Spacer(Modifier.size(6.dp))
                        StatusEnd(look, status, onOpen)
                    }
                }
                if (!stacked) StatusEnd(look, status, onOpen)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CardButton(look, stringResource(R.string.home_mirror_action), R.drawable.ic_tile_mirror, primary = true, onClick = onMirror, modifier = Modifier.weight(1f))
                if (onBridgeDuo != null) {
                    CardButton(look, stringResource(R.string.home_bridge_duo_action), R.drawable.ic_browser_split, primary = false, onClick = onBridgeDuo, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * The Expressive presets' head of the card: "Android Auto" with its state dot, the connection in
 * large type, and the preset's car beside it while the text leaves room.
 */
@Composable
private fun ExpressiveStatus(look: HomeLook, title: String, status: ConnectionStatusText.Status, art: Int, onConnect: () -> Unit) {
    val dot by animateColorAsState(
        if (status.connected) look.good else look.textSecondary,
        tween(if (PhoneMotion.enabled) look.palette.style.motionMs else 0),
        label = "connection"
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_tile_car), contentDescription = null, tint = look.accent, modifier = Modifier.size(19.dp))
                Text(title, color = look.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 6.dp).weight(1f, fill = false))
                Box(Modifier.size(7.dp).background(dot, CircleShape))
            }
            Text(
                status.summary,
                color = look.text,
                fontSize = 21.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp).semantics { contentDescription = "$title: ${status.summary}" }
            )
            if (!status.connected) {
                Spacer(Modifier.size(8.dp))
                ConnectButton(look, onConnect)
            }
        }
        if (!look.largeText) Image(
            painterResource(art),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.padding(start = 8.dp).size(width = 124.dp, height = 84.dp)
        )
    }
}

/** The state's own word while connected. While not, the line beside it has said so: what helps is the way in. */
@Composable
private fun StatusEnd(look: HomeLook, status: ConnectionStatusText.Status, onConnect: () -> Unit) {
    if (status.connected) StatusPill(look, status.pill) else ConnectButton(look, onConnect)
}

@Composable
private fun ConnectButton(look: HomeLook, onClick: () -> Unit) {
    Surface(onClick = onClick, color = look.accentSoft, shape = RoundedCornerShape(999.dp)) {
        Text(
            stringResource(R.string.control_how_to_connect),
            color = look.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
        )
    }
}

@Composable
private fun StatusPill(look: HomeLook, label: String) {
    val color = look.good
    Surface(color = color.copy(alpha = 0.16f), shape = RoundedCornerShape(999.dp)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(color, CircleShape))
            Text(label, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

/** Mirror / Multi-app: [primary] fills with the accent, the other sits on the raised surface. */
@Composable
private fun CardButton(look: HomeLook, label: String, icon: Int, primary: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val ink = if (primary) look.onAccent else look.text
    val expressive = look.heroArt != null
    Surface(
        onClick = onClick,
        shape = look.buttonShape,
        color = if (primary) look.accent else if (expressive) look.surface else look.raised,
        border = if (!primary && expressive) BorderStroke(1.dp, look.hairline) else null,
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = if (look.largeText || AutoBridgeDesign.isNarrow(LocalContext.current)) 2 else 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
