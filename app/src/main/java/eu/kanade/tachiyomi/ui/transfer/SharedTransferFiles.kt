package eu.kanade.tachiyomi.ui.transfer

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

internal fun Intent.sharedTransferUris(): List<Uri> = buildList {
    when (action) {
        Intent.ACTION_SEND -> {
            runCatching {
                IntentCompat.getParcelableExtra(this@sharedTransferUris, Intent.EXTRA_STREAM, Uri::class.java)
            }
                .getOrNull()?.let(::add)
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            runCatching {
                IntentCompat.getParcelableArrayListExtra(this@sharedTransferUris, Intent.EXTRA_STREAM, Uri::class.java)
                    .orEmpty().filterIsInstance<Uri>()
            }.getOrNull()?.let(::addAll)
        }
        else -> return@buildList
    }
    clipData?.let { data ->
        for (index in 0 until data.itemCount) {
            data.getItemAt(index).uri?.let(::add)
        }
    }
}.distinct()
