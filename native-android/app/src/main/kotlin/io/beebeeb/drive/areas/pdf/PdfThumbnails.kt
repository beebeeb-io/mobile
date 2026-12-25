package io.beebeeb.drive.areas.pdf

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize

/**
 * The row of small pages under the page (DA-1505). It scrolls sideways, the current page is outlined, a tap jumps to
 * that page, and the row keeps the current page in the middle as the pages turn.
 */
@Composable
fun PdfThumbs(
    engine: PdfEngine,
    cache: PdfCache,
    sizes: List<PdfPageSize>,
    page: Int,
    onPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (sizes.size < 2) return
    val c = Ak.colors
    val density = LocalDensity.current
    val state = rememberLazyListState()
    val thumbPx = with(density) { 36.dp.roundToPx() }.coerceAtLeast(36)
    LaunchedEffect(page, sizes.size) {
        val target = (page - 2).coerceIn(0, (sizes.size - 1).coerceAtLeast(0))
        state.animateScrollToItem(target)
    }
    LazyRow(
        state = state,
        modifier = modifier.fillMaxWidth().height(64.dp).background(c.surface),
        contentPadding = PaddingValues(horizontal = AkSize.gutter),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(count = sizes.size, key = { it }) { index ->
            val current = index == page
            val label = stringResource(R.string.pdf_page_no, index + 1)
            Box(
                modifier = Modifier
                    .size(48.dp, 56.dp)
                    .clickable(role = Role.Button) { onPage(index) }
                    .semantics {
                        contentDescription = label
                        selected = current
                    },
                contentAlignment = Alignment.Center,
            ) {
                val shape = RoundedCornerShape(2.dp)
                Box(
                    modifier = Modifier
                        .size(36.dp, 48.dp)
                        .shadow(if (current) 0.dp else 1.dp, shape)
                        .background(Color.White, shape)
                        .then(if (current) Modifier.border(2.dp, c.ink, shape) else Modifier),
                ) {
                    PdfPageImage(
                        engine = engine,
                        cache = cache,
                        page = index,
                        widthPx = thumbPx,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}
