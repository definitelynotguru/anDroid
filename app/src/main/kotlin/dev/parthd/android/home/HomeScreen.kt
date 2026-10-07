package dev.parthd.android.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme

@Composable
fun HomeScreen() {
    val colors = FactoryTheme.colors
    val type = FactoryTheme.type
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.page)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicText(
                text = stringResource(R.string.home_empty_title),
                style = type.title.copy(color = colors.textPrimary, textAlign = TextAlign.Center),
            )
            BasicText(
                text = stringResource(R.string.home_empty_body),
                style = type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
            )
        }
    }
}
