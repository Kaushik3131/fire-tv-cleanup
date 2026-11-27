package com.gathin.tvremote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Charcoal, soft white, one cool accent for "connected", amber for warnings. */
object Palette {
    val Bg = Color(0xFF131315)
    val Surface = Color(0xFF1C1C1F)
    val Raised = Color(0xFF26262A)
    val Ring = Color(0xFF2E2E33)
    val Line = Color(0xFF34343A)
    val Text = Color(0xFFF4F4F6)
    val Dim = Color(0xFF9B9BA3)
    val Faint = Color(0xFF63636B)
    val Accent = Color(0xFF8FD6FF)      // calm sky blue: connected, primary actions
    val Ok = Color(0xFF7EE0A8)
    val Amber = Color(0xFFFFB648)
    val Red = Color(0xFFFF6B5E)
}

val Inter = FontFamily(
    Font(R.font.inter, FontWeight.Normal),
    Font(R.font.inter, FontWeight.Medium),
    Font(R.font.inter, FontWeight.SemiBold),
    Font(R.font.inter, FontWeight.Bold),
)

@Composable
fun RemoteTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Palette.Bg, surface = Palette.Surface, primary = Palette.Accent,
            onPrimary = Palette.Bg, onBackground = Palette.Text, onSurface = Palette.Text,
            surfaceVariant = Palette.Raised, onSurfaceVariant = Palette.Dim, outline = Palette.Line,
        ),
        typography = MaterialTheme.typography.copy(
            bodyLarge = TextStyle(fontFamily = Inter, fontSize = 16.sp),
            bodyMedium = TextStyle(fontFamily = Inter, fontSize = 14.sp),
            labelLarge = TextStyle(fontFamily = Inter, fontSize = 15.sp, fontWeight = FontWeight.Medium),
        ),
        content = content,
    )
}

@Composable
fun Label(text: String, size: Int = 14, color: Color = Palette.Text, weight: FontWeight = FontWeight.Normal,
          modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(text, modifier = modifier, color = color, fontSize = size.sp, fontWeight = weight, fontFamily = Inter,
        maxLines = maxLines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        lineHeight = (size * 1.3f).sp)
}

/** Rounded pill button. */
@Composable
fun Pill(text: String, modifier: Modifier = Modifier, primary: Boolean = false, color: Color? = null,
         enabled: Boolean = true, onClick: () -> Unit) {
    val bg = when {
        !enabled -> Palette.Raised.copy(alpha = 0.5f)
        primary -> color ?: Palette.Accent
        else -> Palette.Raised
    }
    val fg = if (primary && enabled) Palette.Bg else if (enabled) (color ?: Palette.Text) else Palette.Faint
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(PaddingValues(horizontal = 18.dp, vertical = 12.dp)),
        contentAlignment = Alignment.Center,
    ) { Label(text, 15, fg, FontWeight.SemiBold, maxLines = 1) }
}

@Composable
fun StatusDot(color: Color) {
    Box(Modifier.size(8.dp).clip(CircleShape).background(color))
}

@Composable
fun Field(value: String, onChange: (String) -> Unit, label: String, number: Boolean = false,
          modifier: Modifier = Modifier) {
    OutlinedTextField(
        value = value, onValueChange = onChange, singleLine = true, modifier = modifier.fillMaxWidth(),
        label = { Text(label, fontFamily = Inter) },
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else KeyboardType.Uri),
        textStyle = TextStyle(fontFamily = Inter, fontSize = 18.sp, color = Palette.Text),
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Palette.Accent, unfocusedBorderColor = Palette.Line,
            focusedLabelColor = Palette.Accent, unfocusedLabelColor = Palette.Dim, cursorColor = Palette.Accent,
        ),
    )
}

@Composable
fun Row2(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) { content() }
}

@Composable
fun Gap(h: Int) = Spacer(Modifier.height(h.dp))

@Composable
fun HGap(w: Int) = Spacer(Modifier.width(w.dp))

@Composable
fun noRipple() = remember { MutableInteractionSource() }
