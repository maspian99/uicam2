@file:OptIn(ExperimentalFoundationApi::class)

package com.uicam.app

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** live != null berarti foto Live (pasangan video bernama sama). */
data class Media(val uri: Uri, val isVideo: Boolean, val name: String, val date: Long, val live: Uri?)

suspend fun loadMedia(ctx: Context): List<Media> = withContext(Dispatchers.IO) {
    val cr = ctx.contentResolver
    val sel = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
    val cols = arrayOf(
        MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED
    )
    val liveVideos = mutableMapOf<String, Uri>()
    val out = mutableListOf<Media>()
    try {
        val vBase = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        cr.query(vBase, cols, sel, arrayOf("VID_%", "LIVE_%"), null)?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(vBase, c.getLong(0))
                val name = c.getString(1) ?: ""
                val base = name.substringBeforeLast('.')
                if (base.startsWith("LIVE_")) liveVideos[base] = uri
                else out.add(Media(uri, true, name, c.getLong(2), null))
            }
        }
        val iBase = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        cr.query(iBase, cols, sel, arrayOf("IMG_%", "LIVE_%"), null)?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(iBase, c.getLong(0))
                val name = c.getString(1) ?: ""
                val base = name.substringBeforeLast('.')
                out.add(Media(uri, false, name, c.getLong(2), if (base.startsWith("LIVE_")) liveVideos[base] else null))
            }
        }
    } catch (e: Exception) { }
    out.sortedWith(compareByDescending<Media> { it.date }.thenByDescending { it.name })
}

fun decodeBitmap(ctx: Context, uri: Uri, maxPx: Int): Bitmap? {
    val cr = ctx.contentResolver
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
    var s = 1
    while (o.outWidth / s > maxPx * 2 || o.outHeight / s > maxPx * 2) s *= 2
    val bmp = cr.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s })
    } ?: return null
    val deg = try {
        cr.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
    } catch (e: Exception) { 0 }
    return if (deg == 0) bmp
    else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
}

private val thumbCache = LruCache<String, Bitmap>(100)

@Suppress("DEPRECATION")
fun loadThumb(ctx: Context, m: Media, px: Int): Bitmap? {
    val key = "${m.uri}_$px"
    thumbCache.get(key)?.let { return it }
    val bmp = try {
        if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(m.uri, Size(px, px), null)
        else if (m.isVideo) MediaStore.Video.Thumbnails.getThumbnail(
            ctx.contentResolver, ContentUris.parseId(m.uri), MediaStore.Video.Thumbnails.MINI_KIND, null
        )
        else decodeBitmap(ctx, m.uri, px)
    } catch (e: Exception) { null }
    if (bmp != null) thumbCache.put(key, bmp)
    return bmp
}

@Composable
fun GalleryScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var items by remember { mutableStateOf<List<Media>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var open by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(Unit) { items = loadMedia(ctx); loading = false }
    BackHandler { if (open != null) open = null else onClose() }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Galeri uiCam", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text("Tutup", color = Color(0xFFFFD60A), modifier = Modifier.clickable { onClose() })
            }
            if (!loading && items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Belum ada foto atau video", color = Color.White.copy(0.6f))
                }
            } else {
                LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize()) {
                    itemsIndexed(items) { i, m -> GridCell(m) { open = i } }
                }
            }
        }
        open?.let { start -> Viewer(items, start) { open = null } }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier) {
    Text(
        text, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
        modifier = modifier.padding(4.dp).background(Color.Black.copy(0.55f), RoundedCornerShape(50))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

@Composable
private fun GridCell(m: Media, onClick: () -> Unit) {
    val ctx = LocalContext.current
    var bmp by remember(m.uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(m.uri) { bmp = withContext(Dispatchers.IO) { loadThumb(ctx, m, 320) } }
    Box(Modifier.aspectRatio(1f).padding(1.dp).background(Color(0xFF1E1E1E)).clickable { onClick() }) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (m.live != null) Badge("LIVE", Modifier.align(Alignment.TopStart))
        else if (m.isVideo) Badge("▶ VIDEO", Modifier.align(Alignment.BottomStart))
    }
}

@Composable
private fun Viewer(items: List<Media>, start: Int, onClose: () -> Unit) {
    val pager = rememberPagerState(initialPage = start.coerceIn(0, (items.size - 1).coerceAtLeast(0))) { items.size }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
            Page(items[page], pager.currentPage == page)
        }
        Text(
            "✕", color = Color.White, fontSize = 22.sp,
            modifier = Modifier.statusBarsPadding().padding(16.dp).clickable { onClose() }
        )
        Text(
            "${pager.currentPage + 1} / ${items.size}", color = Color.White.copy(0.7f), fontSize = 13.sp,
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(16.dp)
        )
    }
}

@Composable
private fun Page(m: Media, current: Boolean) {
    val ctx = LocalContext.current
    var bmp by remember(m.uri) { mutableStateOf<Bitmap?>(null) }
    var playing by remember(m.uri) { mutableStateOf(false) }
    LaunchedEffect(m.uri) {
        bmp = withContext(Dispatchers.IO) {
            if (m.isVideo) loadThumb(ctx, m, 1080) else decodeBitmap(ctx, m.uri, 2048)
        }
    }
    LaunchedEffect(current) { if (!current) playing = false }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        if (m.isVideo) {
            if (current) VideoSurface(m.uri, loop = true)
        } else if (m.live != null) {
            if (playing) VideoSurface(m.live, loop = false) { playing = false }
            // tahan layar untuk memutar, lepas untuk berhenti
            Box(
                Modifier.fillMaxSize().pointerInput(m.uri) {
                    detectTapGestures(onPress = { playing = true; tryAwaitRelease(); playing = false })
                }
            )
            Text(
                "◉ LIVE", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp)
                    .background(Color.White.copy(0.18f), RoundedCornerShape(50))
                    .clickable { playing = true }
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            )
            Text(
                "Tahan layar untuk memutar", color = Color.White.copy(0.5f), fontSize = 11.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp)
            )
        }
    }
}

@Composable
private fun VideoSurface(uri: Uri, loop: Boolean, onDone: () -> Unit = {}) {
    AndroidView(
        factory = { c ->
            VideoView(c).apply {
                setVideoURI(uri)
                setOnPreparedListener { it.isLooping = loop; start() }
                setOnCompletionListener { onDone() }
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}
