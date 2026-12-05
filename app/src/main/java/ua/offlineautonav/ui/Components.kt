package ua.offlineautonav.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ua.offlineautonav.ui.theme.LocalNav

/** Бейдж-пігулка джерела зі світінням. */
@Composable
fun SourceBadge(text: String, color: Color, active: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, onClick: (() -> Unit)? = null) {
    val c = LocalNav.current
    val shape = RoundedCornerShape(50)
    val borderColor = if (active) color else c.border
    val textColor = if (active) color else c.sub.copy(alpha = 0.6f)
    Box(
        modifier = Modifier
            .then(if (active) Modifier.shadow(8.dp, shape, ambientColor = color, spotColor = color) else Modifier)
            .clip(shape)
            .background(if (active) color.copy(alpha = if (c.dark) 0.14f else 0.10f) else c.card)
            .border(BorderStroke(if (active) 2.dp else 1.dp, borderColor), shape)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                NavIcon(icon, textColor, 16.dp)
                Spacer(Modifier.width(5.dp))
            }
            Text(text, color = textColor, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
fun NavCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalNav.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(c.card)
            .border(1.dp, c.border, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            title.uppercase(), color = c.text, fontWeight = FontWeight.Bold, fontSize = 16.sp, letterSpacing = 0.5.sp,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
        )
        content()
    }
}

/** Велика автомобільна кнопка (зручна для натискання в русі). */
@Composable
fun BigButton(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalNav.current.cardHigh,
    textColor: Color = LocalNav.current.text,
    borderColor: Color? = null,
    height: Dp = 54.dp,
    fontSize: TextUnit = 15.sp,
    enabled: Boolean = true,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .heightIn(min = height)
            .clip(shape)
            .background(if (enabled) color else color.copy(alpha = 0.4f))
            .border(1.5.dp, borderColor ?: LocalNav.current.border, shape)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                NavIcon(icon, textColor, 22.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text, color = textColor, fontWeight = FontWeight.Bold, fontSize = fontSize,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun ToggleRow(title: String, subtitle: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = LocalNav.current
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 15.sp)
            if (subtitle != null) Text(subtitle, color = c.orange, fontSize = 12.sp)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = c.green.copy(alpha = 0.8f), checkedThumbColor = Color.White,
                uncheckedTrackColor = c.cardHigh, uncheckedThumbColor = c.sub
            )
        )
    }
}

/** Шкала статусу джерела. */
@Composable
fun StatusBar(label: String, fraction: Float, color: Color) {
    val c = LocalNav.current
    Column(Modifier.fillMaxWidth()) {
        Text(label, color = c.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(c.cardHigh)) {
            Box(
                Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(8.dp)
                    .clip(RoundedCornerShape(4.dp)).background(color)
            )
        }
    }
}

/** Плитка вибору (профіль пристрою / джерело). */
@Composable
fun SelectTile(
    text: String, selected: Boolean, modifier: Modifier = Modifier, accent: Color = LocalNav.current.cyan,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null, onClick: () -> Unit
) {
    val c = LocalNav.current
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .then(if (selected) Modifier.shadow(6.dp, shape, ambientColor = accent, spotColor = accent) else Modifier)
            .clip(shape)
            .background(if (selected) accent.copy(alpha = 0.10f) else c.cardHigh)
            .border(if (selected) 2.dp else 1.dp, if (selected) accent else c.border, shape)
            .clickable { onClick() }
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (icon != null) {
                NavIcon(icon, if (selected) accent else c.sub, 30.dp)
                Spacer(Modifier.height(6.dp))
            }
            Text(text, color = if (selected) c.text else c.sub, fontSize = 13.sp, textAlign = TextAlign.Center, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
        }
    }
}

/** Круглий знак обмеження швидкості. */
@Composable
fun LimitSign(limit: Int?, size: Dp = 52.dp, alert: Boolean = false) {
    val c = LocalNav.current
    Box(
        Modifier.size(size).clip(CircleShape).background(Color.White)
            .border(size * 0.12f, if (alert) c.orange else Color(0xFFE53935), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(limit?.toString() ?: "—", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.36f).sp)
    }
}

@Composable
fun Dot(color: Color) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(color))
}

@Composable
fun HSpace(w: Dp) = Spacer(Modifier.width(w))

@Composable
fun VSpace(h: Dp) = Spacer(Modifier.height(h))
