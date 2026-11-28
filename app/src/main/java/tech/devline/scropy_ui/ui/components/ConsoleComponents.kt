package tech.devline.scropy_ui.ui.components

import android.graphics.Picture
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.caverock.androidsvg.SVG

private val iconPictures = LruCache<String, Picture>(48)

private class SvgPainter(private val picture: Picture) : Painter() {
    override val intrinsicSize = Size(picture.width.toFloat(), picture.height.toFloat())

    override fun DrawScope.onDraw() {
        drawIntoCanvas { canvas ->
            val nativeCanvas = canvas.nativeCanvas
            val checkpoint = nativeCanvas.save()
            try {
                nativeCanvas.scale(size.width / picture.width, size.height / picture.height)
                nativeCanvas.drawPicture(picture)
            } finally {
                nativeCanvas.restoreToCount(checkpoint)
            }
        }
    }
}

@Composable
fun SvgIcon(
    name: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    val context = LocalContext.current
    val painter = remember(name, context.assets) {
        val picture = iconPictures.get(name) ?: SVG.getFromAsset(context.assets, "icons/$name.svg")
            .renderToPicture().also { iconPictures.put(name, it) }
        SvgPainter(picture)
    }
    Image(
        painter = painter,
        contentDescription = contentDescription,
        modifier = modifier.size(20.dp),
        colorFilter = ColorFilter.tint(tint),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsoleTopBar(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                subtitle?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) { SvgIcon("arrow-left", "Back") }
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
fun ConsoleSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(java.util.Locale.ROOT),
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
fun ConsoleEmptyState(
    icon: String,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {},
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 440.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(20.dp)) {
                Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                    SvgIcon(icon, null, Modifier.size(32.dp), MaterialTheme.colorScheme.primary)
                }
            }
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(description, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            action()
        }
    }
}

@Composable
fun ConsoleNotice(message: String, isError: Boolean = false, modifier: Modifier = Modifier) {
    val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, color.copy(alpha = 0.22f)),
    ) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SvgIcon(if (isError) "alert" else "info", null, tint = color)
            Text(message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface)
        }
    }
}
