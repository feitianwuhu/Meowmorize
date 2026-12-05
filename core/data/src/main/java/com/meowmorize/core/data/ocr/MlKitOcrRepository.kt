package com.meowmorize.core.data.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.meowmorize.core.domain.repository.OcrAvailability
import com.meowmorize.core.domain.repository.OcrError
import com.meowmorize.core.domain.repository.OcrRepository
import com.meowmorize.core.domain.repository.OcrResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

/**
 * ML Kit 端侧 OCR（中文 + 拉丁）。
 *
 * 用的是 **bundled（自带模型）** 版本，而不是 `play-services-mlkit-*` 瘦客户端：
 * 后者要求设备装有 Google Play 服务，国产 ROM 上基本等于「功能不可用」。
 * 自带模型版把识别模型打进 APK（约 20MB），完全离线，代价是包体积。
 *
 * 两个刻意的实现选择：
 *
 * 1. **自己解码成 Bitmap，再交给 `InputImage.fromBitmap`**，不再走 `fromFilePath`。
 *    后者把 URI 交给 ML Kit 自己读，`file://` 与 `content://` 走的是不同分支，
 *    在部分 ROM 上会直接抛 `IllegalArgumentException`；那条异常一旦发生在
 *    ML Kit 的工作线程上就接不住。自己解码等于把这段不确定的路砍掉。
 * 2. **失败一律带原因**：只回一句「识别失败」等于把线索丢掉，下次只能靠猜。
 */
@Singleton
class MlKitOcrRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) : OcrRepository {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 自带模型版不依赖外部服务，恒为可用。
     * 保留这个接口，是为了让上层不必区分「模型在包里」还是「模型在系统里」。
     */
    override fun availability(): OcrAvailability = OcrAvailability.READY

    override suspend fun recognize(uriString: String): OcrResult = withContext(Dispatchers.IO) {
        val bitmap = decode(uriString)
        if (bitmap == null) {
            return@withContext OcrResult(
                error = OcrError.FAILED,
                detail = "图片解码失败（格式不支持或文件读不到）",
            )
        }

        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val text = suspendCancellableCoroutine { continuation ->
                recognizer.process(image)
                    .addOnSuccessListener { result -> continuation.resume(result.text) }
                    .addOnFailureListener { error -> continuation.resumeWithException(error) }
            }
            if (text.isNullOrBlank()) {
                OcrResult(
                    error = OcrError.NO_TEXT,
                    detail = "图片 ${bitmap.width}×${bitmap.height}，没有找到文字",
                )
            } else {
                OcrResult(text = text)
            }
        } catch (error: Throwable) {
            OcrResult(error = OcrError.FAILED, detail = describe(error))
        } finally {
            // 识别结束，这块内存立刻还回去——它可能值十几 MB
            runCatching { bitmap.recycle() }
        }
    }

    /**
     * 按最长边采样解码。
     *
     * 走 `contentResolver.openInputStream` 而不是 `decodeFile`：`file://` 与 `content://`
     * （相册、其它应用分享进来的图）都能读，不必先判断 scheme。
     * 原图可能是 200MP，按原尺寸解会直接把堆吃穿。
     */
    private fun decode(uriString: String): Bitmap? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_DIMENSION) sample *= 2
        return runCatching {
            resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        }.getOrNull()
    }

    /** 把异常压成一行：类名 + 首行消息，够定位又不至于把界面撑爆。 */
    private fun describe(error: Throwable): String {
        val head = error.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        val name = error.javaClass.simpleName.ifBlank { error.javaClass.name }
        val text = if (head.isBlank()) name else "$name: $head"
        return text.take(120)
    }

    private companion object {
        /** 识别用的最长边：文字识别不需要更高分辨率，而像素数是平方增长。 */
        const val MAX_DIMENSION = 2000
    }
}
