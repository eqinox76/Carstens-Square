package dev.lelonio.square.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.regular.Quotes
import com.adamglin.phosphoricons.regular.X
import dev.lelonio.square.R
import dev.lelonio.square.data.PreferencesStore.LyricsStyle
import dev.lelonio.square.ui.glass.backdrop.Backdrop
import dev.lelonio.square.ui.glass.pressable

/** Round button in the lyrics control column to switch the lyrics display style. */
@Composable
fun LyricsStyleButton(backdrop: Backdrop, onClick: () -> Unit, modifier: Modifier = Modifier) {
    GlassSurface(
        backdrop = backdrop,
        shape = CircleShape,
        modifier = modifier
            .size(44.dp)
            .pressable(onClick, shape = CircleShape),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                PhosphorIcons.Regular.Quotes,
                contentDescription = stringResource(R.string.lyrics_options),
                tint = GlassInk,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Lyrics display style picker shown in place of the lyrics pane. */
@Composable
fun LyricsOptionsPanel(
    style: LyricsStyle,
    onStyle: (LyricsStyle) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 22.dp, end = 10.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.lyrics_options),
                style = MaterialTheme.typography.titleLarge,
                color = GlassInk,
                modifier = Modifier.weight(1f),
            )
            Icon(
                PhosphorIcons.Regular.X,
                contentDescription = stringResource(R.string.close),
                tint = GlassInk,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .pressable(onDismiss, shape = RoundedCornerShape(50))
                    .padding(10.dp)
                    .size(20.dp),
            )
        }
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(vertical = 10.dp),
        ) {
            Heading(stringResource(R.string.lyrics_style_title), top = 10.dp)
            Row(
                Modifier.padding(horizontal = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LyricsStyle.entries.forEach { option ->
                    val chosen = option == style
                    Text(
                        stringResource(
                            when (option) {
                                LyricsStyle.ANIMATED -> R.string.lyrics_style_animated
                                LyricsStyle.CLASSIC -> R.string.lyrics_style_classic
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (chosen) FontWeight.SemiBold else null,
                        color = if (chosen) Color.Black else GlassInk,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(50))
                            .background(if (chosen) GlassInk else GlassInk.copy(alpha = 0.12f))
                            .pressable({ onStyle(option) }, shape = RoundedCornerShape(50))
                            .padding(vertical = 9.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String, top: Dp = 0.dp) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelLarge,
        color = GlassInkDim,
        modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = top + 4.dp, bottom = 6.dp),
    )
}
