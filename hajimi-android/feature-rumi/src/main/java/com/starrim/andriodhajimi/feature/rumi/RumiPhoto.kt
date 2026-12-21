package com.starrim.andriodhajimi.feature.rumi

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max

internal object RumiPhotoCodec {
    const val limit = 768 * 1024
    private const val MAX_EDGE = 1280

    fun isValid(bytes: ByteArray): Boolean {
        if (bytes.size !in 1..limit) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outMimeType == "image/jpeg" && bounds.outWidth in 1..MAX_EDGE && bounds.outHeight in 1..MAX_EDGE
    }

    suspend fun read(resolver: ContentResolver, uri: Uri): ByteArray = withContext(Dispatchers.IO) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            require(w > 0 && h > 0 && w.toLong() * h <= 120_000_000)
            val ratio = max(w, h).toDouble() / MAX_EDGE
            if (ratio > 1.0) decoder.setTargetSize(max(1, (w / ratio).toInt()), max(1, (h / ratio).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        try {
            // Only the decoded pixels are saved. Never store the source URI or camera metadata.
            val output = ByteArrayOutputStream()
            for (quality in listOf(88, 75, 58, 42)) {
                output.reset()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output))
                if (output.size() <= limit) return@withContext output.toByteArray()
            }
            error("图片过大")
        } finally {
            bitmap.recycle()
        }
    }
}

@Composable
internal fun NotePhoto(repository: RumiRepository, uuid: String?, pending: ByteArray? = null) {
    val image by produceState<ImageBitmap?>(null, uuid, pending) {
        value = null
        value = withContext(Dispatchers.IO) {
            val bytes = pending ?: uuid?.let { repository.majulaPhoto(it) } ?: return@withContext null
            if (!RumiPhotoCodec.isValid(bytes)) return@withContext null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
    }
    val visible = image
    if (visible == null) Text("正在读取照片…")
    else Image(
        bitmap = visible,
        contentDescription = "速记照片",
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(16.dp)),
    )
}
