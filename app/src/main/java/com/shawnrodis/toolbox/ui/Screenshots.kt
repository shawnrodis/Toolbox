package com.shawnrodis.toolbox.ui

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import androidx.compose.runtime.mutableStateOf
import androidx.navigation.NavController
import com.shawnrodis.toolbox.Routes
import com.shawnrodis.toolbox.data.Diagnostics
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * v1.3.18: Settings > Screenshots > Capture all tabs — walks every
 * screen, lets it settle, and saves one PNG per screen to the
 * Downloads folder with a stable name (toolbox-home.png,
 * toolbox-settings.png, …), overwritten each run,
 * mirroring File Namer AI's capture feature.
 * Viewport only: a screen taller than the display is captured as
 * shown, not scroll-stepped. Ends back in Settings.
 */
object ScreenshotTour {
    val running = mutableStateOf(false)
    val status = mutableStateOf("")

    private val screens = listOf(
        Routes.HOME to "home",
        Routes.CURRENCY to "currency-converter",
        Routes.TIME to "time-converter",
        Routes.SHOPPING to "shopping-assistant",
        Routes.UNITCONV to "unit-converter",
        Routes.PTO to "pto-tracker",
        Routes.SPLIT to "split-bill",
        Routes.TIP to "tip-calculator",
        Routes.TALLY to "tally-counter",
        Routes.NOTES to "notes",
        Routes.MEMEGEN to "meme-generator",
        Routes.SKYTRACK to "flight-tracker",
        Routes.PDFTOOLS to "pdf-tools",
        Routes.SQUAREPIC to "square-pic",
        Routes.SETTINGS to "settings"
    )

    suspend fun captureAllTabs(activity: Activity, navController: NavController) {
        if (running.value) return
        running.value = true
        status.value = ""
        var saved = 0
        var currentSlug = ""
        val startedAt = System.currentTimeMillis()
        try {
            for ((route, slug) in screens) {
                currentSlug = slug
                status.value = "Capturing $slug… (${saved + 1} of ${screens.size})"
                navController.navigate(route) {
                    popUpTo(Routes.HOME) { inclusive = false }
                    launchSingleTop = true
                }
                // Let the navigation animation and the screen's first
                // composition finish before grabbing pixels.
                delay(900)
                val bitmap = captureWindow(activity)
                savePng(activity, bitmap, "toolbox-$slug.png")
                bitmap.recycle()
                saved++
            }
            Diagnostics.log(
                "info",
                "screenshot capture ok: $saved screen(s) in " +
                    "${System.currentTimeMillis() - startedAt}ms"
            )
            status.value = "Saved $saved screenshots to Downloads."
            toast(activity, "Saved $saved screenshots to Downloads.")
        } catch (e: Exception) {
            Diagnostics.log(
                "error",
                "screenshot capture failed at $currentSlug after $saved " +
                    "saved, ${System.currentTimeMillis() - startedAt}ms: " +
                    (e.message ?: e.javaClass.simpleName)
            )
            status.value = "Stopped after $saved screenshot(s): ${e.message}"
            toast(activity, "Screenshot capture failed.")
            try {
                navController.navigate(Routes.SETTINGS) {
                    popUpTo(Routes.HOME) { inclusive = false }
                    launchSingleTop = true
                }
            } catch (_: Exception) { /* already there */ }
        } finally {
            running.value = false
        }
    }

    private suspend fun captureWindow(activity: Activity): Bitmap =
        suspendCancellableCoroutine { cont ->
            val window = activity.window
            val decor = window.decorView
            val bitmap = Bitmap.createBitmap(
                decor.width.coerceAtLeast(1),
                decor.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            PixelCopy.request(window, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) cont.resume(bitmap)
                else cont.resumeWithException(
                    IllegalStateException("screen capture failed (code $result)")
                )
            }, Handler(Looper.getMainLooper()))
        }

    private suspend fun savePng(activity: Activity, bitmap: Bitmap, name: String) {
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = activity.contentResolver
                val collection =
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                // Stable filename: remove our previous capture of the
                // same name first, or MediaStore renames to "(1)".
                resolver.delete(
                    collection,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                        "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                    arrayOf(name, Environment.DIRECTORY_DOWNLOADS + "/")
                )
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values)
                    ?: throw IllegalStateException("could not create $name in Downloads")
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                } ?: throw IllegalStateException("could not write $name")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                // Android 8–9: no permission-free public Downloads;
                // use the app-specific Downloads folder instead.
                val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: throw IllegalStateException("no storage available")
                FileOutputStream(File(dir, name)).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
        }
    }
}
