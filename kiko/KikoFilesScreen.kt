package com.nuvio.tv.kiko

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.io.File

/** Route of the Local Files screen inside NuvioTV. */
const val KIKO_ROUTE = "kiko_files"

private fun findActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * Local Files inside NuvioTV. OK plays a video in NuvioTV's own player ([onPlayInNuvio]); a long press
 * plays the folder in the simple fallback player.
 */
@Composable
fun KikoFilesScreen(onPlayInNuvio: (File) -> Unit) {
    val context = LocalContext.current
    val playInNuvio by rememberUpdatedState(onPlayInNuvio)
    var canGoUp by remember { mutableStateOf(false) }
    val browserRef = remember { arrayOfNulls<KikoBrowserView>(1) }

    BackHandler(enabled = canGoUp) { browserRef[0]?.goUp() }

    DisposableEffect(context) {
        val owner = findActivity(context) as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) browserRef[0]?.refresh()
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { viewContext ->
            KikoCrash.install(viewContext)
            KikoBrowserView(
                context = viewContext,
                onPlay = { files, index, simplePlayer ->
                    if (simplePlayer) {
                        viewContext.startActivity(
                            Intent(viewContext, KikoPlayerActivity::class.java).apply {
                                putExtra(KikoPlayerActivity.EXTRA_PATHS, files.map { it.absolutePath }.toTypedArray())
                                putExtra(KikoPlayerActivity.EXTRA_INDEX, index)
                            }
                        )
                    } else {
                        playInNuvio(files[index])
                    }
                },
                onCanGoUpChanged = { canGoUp = it }
            ).also {
                browserRef[0] = it
                it.refresh()
            }
        }
    )
}
