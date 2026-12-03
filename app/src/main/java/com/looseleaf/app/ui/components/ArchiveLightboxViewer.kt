package com.looseleaf.app.ui.components

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import coil.Coil
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Precision
import coil.size.Scale
import coil.size.Size
import com.looseleaf.app.R
import com.looseleaf.app.theme.ArchiveFontFamilies
import com.looseleaf.app.theme.ArchiveShapes
import com.looseleaf.app.theme.ArchiveTextStyles
import com.looseleaf.app.theme.DarkArchiveColors
import com.looseleaf.app.theme.LooseLeafTheme
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 随行暗房全屏相纸灯箱 (ArchiveLightboxViewer)
 * 支持多图 HorizontalPager 左右切图、双指缩放、双击还原、未放大时下滑关闭、保存相册与系统分享。
 */
@Composable
fun ArchiveLightboxViewer(
    imageUrl: String,
    metadataText: String? = null,
    onDismiss: () -> Unit,
    requestOriginalResolution: Boolean = false
) = ArchiveLightboxViewer(
    imageUrls = listOf(imageUrl),
    initialIndex = 0,
    metadataTexts = listOf(metadataText),
    onDismiss = onDismiss,
    requestOriginalResolution = requestOriginalResolution
)

@Composable
fun ArchiveLightboxViewer(
    imageUrls: List<String>,
    initialIndex: Int = 0,
    metadataTexts: List<String?> = emptyList(),
    onDismiss: () -> Unit,
    requestOriginalResolution: Boolean = false
) {
    if (imageUrls.isEmpty()) return
    val colors = LooseLeafTheme.colors
    val darkroomInk = DarkArchiveColors.inkPrimary
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val safeInitial = initialIndex.coerceIn(0, imageUrls.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { imageUrls.size })

    var currentPageZoomed by remember { mutableStateOf(false) }
    var dismissDragOffsetY by remember { mutableFloatStateOf(0f) }
    var isSavingOrSharing by remember { mutableStateOf(false) }

    val currentUrl = imageUrls.getOrElse(pagerState.currentPage) { imageUrls.first() }
    val currentMeta = metadataTexts.getOrNull(pagerState.currentPage)

    val bgAlpha = (0.96f - (abs(dismissDragOffsetY) / 900f)).coerceIn(0.45f, 0.96f)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.cameraViewfinderBg.copy(alpha = bgAlpha))
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !currentPageZoomed,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = dismissDragOffsetY
                    }
            ) { page ->
                val url = imageUrls[page]
                val meta = metadataTexts.getOrNull(page)
                var scale by remember(url) { mutableFloatStateOf(1f) }
                var offsetX by remember(url) { mutableFloatStateOf(0f) }
                var offsetY by remember(url) { mutableFloatStateOf(0f) }
                val animatedScale by animateFloatAsState(
                    targetValue = scale,
                    animationSpec = tween(durationMillis = 220),
                    label = stringResource(R.string.archive_lightbox_viewer_label_01)
                )

                androidx.compose.runtime.LaunchedEffect(pagerState.currentPage, scale) {
                    if (pagerState.currentPage == page) {
                        currentPageZoomed = scale > 1.05f
                    }
                }

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 8.dp, vertical = 64.dp)
                        .pointerInput(page) {
                            detectVerticalDragGestures(
                                onDragEnd = {
                                    if (scale <= 1.05f && abs(dismissDragOffsetY) > 220f) {
                                        onDismiss()
                                    } else {
                                        dismissDragOffsetY = 0f
                                    }
                                },
                                onDragCancel = { dismissDragOffsetY = 0f },
                                onVerticalDrag = { _, dragAmount ->
                                    if (scale <= 1.05f) {
                                        dismissDragOffsetY += dragAmount
                                    }
                                }
                            )
                        }
                        .pointerInput(page) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 4f)
                                if (scale > 1.05f) {
                                    val maxOffsetX = (size.width * (scale - 1)) / 2
                                    val maxOffsetY = (size.height * (scale - 1)) / 2
                                    offsetX = (offsetX + pan.x * scale).coerceIn(-maxOffsetX, maxOffsetX)
                                    offsetY = (offsetY + pan.y * scale).coerceIn(-maxOffsetY, maxOffsetY)
                                } else {
                                    offsetX = 0f
                                    offsetY = 0f
                                }
                            }
                        }
                        .pointerInput(page) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.05f) {
                                        scale = 1f
                                        offsetX = 0f
                                        offsetY = 0f
                                    } else {
                                        scale = 2.5f
                                    }
                                },
                                onTap = {
                                    if (scale <= 1.05f) {
                                        onDismiss()
                                    }
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val density = LocalDensity.current.density
                    val targetSize = remember(maxWidth, maxHeight, density) {
                        LightboxDecodeSize.compute(
                            widthDp = maxWidth.value,
                            heightDp = maxHeight.value,
                            density = density
                        )
                    }
                    val imageRequest = remember(url, targetSize, requestOriginalResolution) {
                        ImageRequest.Builder(context)
                            .data(url)
                            .crossfade(true)
                            .diskCacheKey(url)
                            .apply {
                                if (requestOriginalResolution) {
                                    size(Size.ORIGINAL)
                                } else {
                                    size(targetSize.width, targetSize.height)
                                    scale(Scale.FIT)
                                }
                            }
                            .precision(Precision.INEXACT)
                            .allowHardware(true)
                            .build()
                    }

                    AsyncImage(
                        model = imageRequest,
                        contentDescription = meta ?: "Full Photo",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = animatedScale,
                                scaleY = animatedScale,
                                translationX = offsetX,
                                translationY = offsetY
                            )
                    )
                }
            }

            // 顶栏：页码 + 操作按钮
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (imageUrls.size > 1) {
                    Text(
                        text = "${pagerState.currentPage + 1} / ${imageUrls.size}",
                        style = ArchiveTextStyles.meta,
                        fontFamily = ArchiveFontFamilies.MonoScale,
                        color = darkroomInk.copy(alpha = 0.85f),
                        modifier = Modifier
                            .clip(ArchiveShapes.full)
                            .background(darkroomInk.copy(alpha = 0.14f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                } else {
                    Box(modifier = Modifier.size(1.dp))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "保存",
                        style = ArchiveTextStyles.meta,
                        color = darkroomInk,
                        modifier = Modifier
                            .clip(ArchiveShapes.full)
                            .background(darkroomInk.copy(alpha = 0.16f))
                            .clickable(enabled = !isSavingOrSharing) {
                                scope.launch {
                                    isSavingOrSharing = true
                                    val saved = saveLightboxPhotoToGallery(context, currentUrl)
                                    isSavingOrSharing = false
                                    ArchiveToastManager.show(
                                        if (saved) "已保存至系统相册" else "保存相纸失败",
                                        isError = !saved
                                    )
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                    Text(
                        text = "分享",
                        style = ArchiveTextStyles.meta,
                        color = darkroomInk,
                        modifier = Modifier
                            .clip(ArchiveShapes.full)
                            .background(darkroomInk.copy(alpha = 0.16f))
                            .clickable(enabled = !isSavingOrSharing) {
                                scope.launch {
                                    isSavingOrSharing = true
                                    val shared = shareLightboxPhoto(context, currentUrl)
                                    isSavingOrSharing = false
                                    if (!shared) {
                                        ArchiveToastManager.show("无法分享此照片", isError = true)
                                    }
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(darkroomInk.copy(alpha = 0.16f))
                    ) {
                        Icon(
                            imageVector = FolioGlyphs.Close,
                            contentDescription = stringResource(R.string.archive_lightbox_viewer_contentDescription_01),
                            tint = darkroomInk,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            if (!currentMeta.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 20.dp, vertical = 18.dp)
                        .clip(ArchiveShapes.full)
                        .background(darkroomInk.copy(alpha = 0.12f))
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = currentMeta,
                        style = ArchiveTextStyles.meta,
                        letterSpacing = 0.6.sp,
                        color = darkroomInk.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

private suspend fun loadBitmapForExport(context: Context, imageUrl: String): Bitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val loader = Coil.imageLoader(context)
        val req = ImageRequest.Builder(context)
            .data(imageUrl)
            .size(Size.ORIGINAL)
            .allowHardware(false)
            .build()
        val res = loader.execute(req)
        ((res as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
    }.getOrNull()
}

private suspend fun saveLightboxPhotoToGallery(context: Context, imageUrl: String): Boolean =
    withContext(Dispatchers.IO) {
        val bitmap = loadBitmapForExport(context, imageUrl) ?: return@withContext false
        val fileName = "looseleaf_${System.currentTimeMillis()}.jpg"
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LooseLeaf")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return@withContext false
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    } ?: return@withContext false
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Throwable) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "LooseLeaf"
                )
                dir.mkdirs()
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("image/jpeg"), null)
            }
            true
        }.getOrDefault(false)
    }

private suspend fun shareLightboxPhoto(context: Context, imageUrl: String): Boolean {
    val shareFile = withContext(Dispatchers.IO) {
        val bitmap = loadBitmapForExport(context, imageUrl) ?: return@withContext null
        runCatching {
            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
            val outFile = File(dir, "share_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            outFile
        }.getOrNull()
    } ?: return false

    return runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享照片"))
        true
    }.getOrDefault(false)
}
