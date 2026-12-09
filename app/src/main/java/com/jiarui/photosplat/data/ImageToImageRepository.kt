package com.jiarui.photosplat.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 图文生图（风格化）数据源。
 *
 * 真实的后端接口还没提供，这里先用 Mock 实现：
 * 延迟 3 秒模拟网络往返，再用 Canvas 做一层可见的滤镜（提饱和 + 冷暖叠加），
 * 让 UI 能完整跑通「上传中 → 出图」的链路。
 *
 * 等真实 API 就绪时，只改这个文件，Controller / UI 不需要动。
 */
object ImageToImageRepository {

    /** 模拟一次风格化：输入原图与提示词，返回处理后的图。 */
    suspend fun generateStyle(image: Bitmap, prompt: String): Bitmap =
        withContext(Dispatchers.Default) {
            // 模拟真实网络耗时
            delay(3000)

            val w = image.width.coerceAtLeast(1)
            val h = image.height.coerceAtLeast(1)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)

            // 1) 提饱和 / 轻微偏色，作为「风格化」的基底
            val matrix = ColorMatrix().apply { setSaturation(1.6f) }
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        1.08f, 0f, 0f, 0f, 12f,
                        0f, 1.04f, 0f, 0f, 8f,
                        0f, 0f, 1.18f, 0f, 20f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(matrix)
            }
            canvas.drawBitmap(image, 0f, 0f, paint)

            // 2) 冷暖对角渐变叠加，模拟「氛围」变化
            val overlay = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(0x33FF9A5A, 0x225A9AFF),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), overlay)

            out
        }
}
