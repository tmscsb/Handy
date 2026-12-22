package app.handy.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.handy.R

object Type {
    val title = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold)
    val heading = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
    val label = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val body = TextStyle(fontSize = 15.sp, lineHeight = 22.sp)
    val small = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    val group = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.4.sp)
}

/** The Handy wordmark: three layers, because its outline changes between light and dark. */
@Composable
fun HandyLogo(modifier: Modifier = Modifier) {
    val name = stringResource(R.string.app_name)
    Box(modifier.semantics { contentDescription = name }) {
        Image(painterResource(R.drawable.logo_stroke), null, colorFilter = ColorFilter.tint(colors.logoStroke), modifier = Modifier.matchParentSize())
        Image(painterResource(R.drawable.logo_fill), null, colorFilter = ColorFilter.tint(colors.pink))
        Image(painterResource(R.drawable.logo_shine), null, modifier = Modifier.matchParentSize())
    }
}

/** A titled, outlined block of rows, like desktop Handy's SettingsGroup. */
@Composable
fun Group(title: String? = null, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        if (title != null) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title.uppercase(), style = Type.group, color = colors.ink3, modifier = Modifier.weight(1f).semantics { heading() })
                action()
            }
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, colors.line, RoundedCornerShape(12.dp)), content = content)
    }
}

@Composable
fun Divider() = HorizontalDivider(color = colors.line)

@Composable
fun SettingRow(title: String, modifier: Modifier = Modifier, body: String? = null, enabled: Boolean = true, control: @Composable () -> Unit = {}) {
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp).alpha(if (enabled) 1f else 0.5f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = Type.label, color = colors.text)
            if (body != null) Text(body, style = Type.small, color = colors.ink2, modifier = Modifier.padding(top = 1.dp))
        }
        control()
    }
}

@Composable
fun ToggleRow(title: String, checked: Boolean, body: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    SettingRow(title, Modifier.toggleable(checked, enabled, Role.Switch, onValueChange = onChange), body, enabled) {
        Switch(
            checked, onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = colors.accent, checkedBorderColor = colors.accent,
                uncheckedThumbColor = colors.ink3, uncheckedTrackColor = colors.wash, uncheckedBorderColor = colors.line,
            ),
        )
    }
}

/** A row whose value is picked from a short menu. */
@Composable
fun <T> ChoiceRow(title: String, value: T, options: List<Pair<T, String>>, body: String? = null, onChange: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingRow(title, Modifier.clickable(role = Role.DropdownList) { open = true }, body) {
        Box {
            Row(
                Modifier.clip(RoundedCornerShape(8.dp)).background(colors.wash).border(1.dp, colors.line, RoundedCornerShape(8.dp))
                    .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(options.find { it.first == value }?.second.orEmpty(), style = Type.small, color = colors.text, maxLines = 1)
                Icon(Icons.Rounded.UnfoldMore, null, Modifier.padding(start = 4.dp).size(16.dp), tint = colors.ink3)
            }
            DropdownMenu(open, onDismissRequest = { open = false }, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, colors.line)) {
                for ((option, label) in options) {
                    DropdownMenuItem(
                        text = { Text(label, style = Type.label) },
                        trailingIcon = { if (option == value) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = colors.accent) },
                        onClick = {
                            open = false
                            onChange(option)
                        },
                    )
                }
            }
        }
    }
}

enum class ButtonStyle { PRIMARY, SECONDARY, GHOST }

@Composable
fun HandyButton(text: String, modifier: Modifier = Modifier, style: ButtonStyle = ButtonStyle.PRIMARY, enabled: Boolean = true, icon: ImageVector? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    val (fill, ink, edge) = when (style) {
        ButtonStyle.PRIMARY -> Triple(colors.accent, Color.White, colors.accent)
        ButtonStyle.SECONDARY -> Triple(colors.wash, colors.text, colors.line)
        ButtonStyle.GHOST -> Triple(Color.Transparent, colors.ink2, Color.Transparent)
    }
    Row(
        modifier.alpha(if (enabled) 1f else 0.5f).clip(shape).background(fill).border(1.dp, edge, shape)
            .clickable(enabled, role = Role.Button, onClick = onClick).defaultMinSize(minHeight = 40.dp).padding(PaddingValues(horizontal = 16.dp, vertical = 8.dp)),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(18.dp), tint = ink)
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = Type.label, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 44dp target around a small icon. */
@Composable
fun SmallIcon(icon: ImageVector, description: String, tint: Color = colors.ink3, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).clickable(enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, description, Modifier.size(20.dp), tint = tint) }
}

/** Handy's radio: a ring, filled pink when picked. */
@Composable
fun RadioMark(selected: Boolean) {
    Box(
        Modifier.size(20.dp).border(if (selected) 6.dp else 1.5.dp, if (selected) colors.accent else colors.lineStrong, CircleShape),
    )
}

@Composable
fun Tag(text: String) = Text(
    text, style = Type.group, color = colors.ink2,
    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(colors.wash).padding(horizontal = 7.dp, vertical = 3.dp),
)

@Composable
fun AskDialog(text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    text = { Text(text, style = Type.body, color = colors.text) },
    confirmButton = {
        TextButton(onClick = {
            onDismiss()
            onConfirm()
        }) { Text(confirm, color = colors.error, style = Type.label) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = colors.ink2, style = Type.label) } },
    shape = RoundedCornerShape(16.dp),
)

@Composable
fun Gap(height: Int) = Spacer(Modifier.height(height.dp))
