package eu.kanade.tachiyomi.ui.download

import android.text.format.DateUtils
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun ProtectedDownloadCountdown(deadline: Long, modifier: Modifier = Modifier) {
    val seconds by produceState(0L, deadline) {
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            value = if (remaining > 0) (remaining - 1) / 1_000 + 1 else 0
            if (remaining <= 0) break
            delay(1_000)
        }
    }
    if (seconds > 0) {
        Text(
            stringResource(MR.strings.download_protection_countdown, DateUtils.formatElapsedTime(seconds)),
            modifier = modifier,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
