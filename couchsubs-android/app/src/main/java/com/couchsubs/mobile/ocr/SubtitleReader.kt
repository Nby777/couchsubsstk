// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.ocr

import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.core.GrayFrame
import com.couchsubs.mobile.core.Reading
import com.couchsubs.mobile.core.TextBox
import com.couchsubs.mobile.core.TextLine
import com.couchsubs.mobile.core.TextWord
import kotlin.math.abs
import kotlin.math.sqrt
import com.couchsubs.mobile.remoteplay.VideoFrame
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/** Karenin altyazı bölgesinden kopyalanmış parlaklık (Y) düzlemi: yazı tanımaya bu gider, kare hemen bırakılır. */
class RegionPixels(
    val nv21: ByteArray, val width: Int, val height: Int, val signature: Long,
    /** Bölgenin yarım çözünürlüklü U ve V düzlemleri (önce U, sonra V); kare renk taşımıyorsa null. */
    val chroma: ByteArray? = null,
    /** Bölgenin karedeki sol üst köşesi (piksel). */
    val left: Int = 0, val top: Int = 0,
) {
    /** Kumanda simgelerinin kesileceği gri kare (NV21'in başı parlaklık düzlemidir; kopya alınmaz). */
    val gray: GrayFrame get() = GrayFrame(nv21, width, height)

    /**
     * (x, y) noktasının rengi (0xRRGGBB; BT.601, sınırlı aralık): ekran yazısının özgün zemin ve yazı rengi için. Renk
     * yoksa null; stil gri tonla bulunur.
     */
    val color: ((Int, Int) -> Int)?
        get() {
            val uv = chroma ?: return null
            val cw = width / 2
            val plane = cw * (height / 2)
            return { x, y ->
                val luma = (nv21[y * width + x].toInt() and 0xff) - 16
                val i = (y / 2) * cw + (x / 2).coerceAtMost(cw - 1)
                val u = (uv[i].toInt() and 0xff) - 128
                val v = (uv[plane + i].toInt() and 0xff) - 128
                val c = 1.164 * luma
                fun ch(value: Double) = value.toInt().coerceIn(0, 255)
                (ch(c + 1.596 * v) shl 16) or (ch(c - 0.392 * u - 0.813 * v) shl 8) or ch(c + 2.017 * u)
            }
        }
}

/**
 * Altyazı bölgesini Google ML Kit (cihaz üstü, Latin modeli uygulamayla gelir) ile okur. Renk gerekmez: yalnız parlaklık
 * düzlemi kopyalanır, renk düzlemleri nötr (128) bırakılır; bu hem hızlıdır hem beyaz/sarı altyazıyı aynı okur.
 */
class SubtitleReader(language: String = "en") : AutoCloseable {
    // Oyunun dili Japoncaysa Japonca modeli (uygulamayla gelir); diğer diller (en, de, fr, es) Latin modeliyle okunur
    // (Mac/iPhone VisionReader(language:) ile aynı seçim).
    private val recognizer = when (language) {
        "ja" -> TextRecognition.getClient(com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions.Builder().build())
        "zh" -> TextRecognition.getClient(com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    companion object {
        /**
         * Ayarlar › Okuma › "Farklı renkli ya da küçük konuşan adını algıla" (varsayılan kapalı): satırın ilk bir iki
         * sözcüğü geri kalandan belirgin renkte ya da daha küçükse (RDR2: gri küçük "Dutch" + beyaz cümle) "Ad: cümle" olur.
         */
        @Volatile var speakerColorNames: Boolean = false

        /**
         * Sözcüklerin yazı rengi: kutularındaki en parlak %30 pikselin ortalaması (R, G, B, parlaklık); yeterli piksel yoksa
         * null. Renk düzlemi yoksa gri tonla bakılır.
         */
        private fun ink(pixels: RegionPixels, words: List<TextWord>, color: ((Int, Int) -> Int)?): IntArray? {
            val samples = ArrayList<IntArray>()
            for (word in words) {
                val box = word.box
                val x0 = (box.left * pixels.width).toInt().coerceIn(0, pixels.width - 1)
                val x1 = (box.right * pixels.width).toInt().coerceIn(x0 + 1, pixels.width)
                val y0 = (box.top * pixels.height).toInt().coerceIn(0, pixels.height - 1)
                val y1 = (box.bottom * pixels.height).toInt().coerceIn(y0 + 1, pixels.height)
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val luma = pixels.nv21[y * pixels.width + x].toInt() and 0xff
                        samples.add(intArrayOf(luma, color?.invoke(x, y) ?: ((luma shl 16) or (luma shl 8) or luma)))
                        x += 2
                    }
                    y += 2
                }
            }
            if (samples.size < 12) return null
            samples.sortByDescending { it[0] }
            val top = samples.take(maxOf(6, samples.size * 3 / 10))
            val red = top.map { (it[1] shr 16) and 0xff }.average().toInt()
            val green = top.map { (it[1] shr 8) and 0xff }.average().toInt()
            val blue = top.map { it[1] and 0xff }.average().toInt()
            return intArrayOf(red, green, blue, top.map { it[0] }.average().toInt())
        }

        /** Satırın başındaki kaç sözcük konuşan adı: 0, 1 ya da 2. Renk belirgin farklıysa ya da ad belirgin küçük ve renk biraz farklıysa. */
        private fun nameWordCount(words: List<TextWord>, pixels: RegionPixels, color: ((Int, Int) -> Int)?): Int {
            for (count in 1..2) {
                if (words.size < count + 2) break
                val name = words.take(count)
                val rest = words.drop(count)
                val looksLikeName = name.all { word ->
                    val text = word.text.trim()
                    text.length >= 2 && text.first().isUpperCase() && text.none { it in ".,!?;:…0123456789" }
                }
                if (!looksLikeName) continue
                val a = ink(pixels, name, color) ?: continue
                val b = ink(pixels, rest, color) ?: continue
                val distance = sqrt(((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2])).toDouble())
                val lumaGap = abs(a[3] - b[3])
                val nameHeight = name.map { it.box.bottom - it.box.top }.average()
                val restHeight = rest.map { it.box.bottom - it.box.top }.average()
                val strong = distance >= 55 || lumaGap >= 35
                val small = restHeight > 0 && nameHeight <= 0.75 * restHeight && distance >= 25
                if (strong || small) return count
            }
            return 0
        }

        /**
         * Karenin altyazı bölgesi (okuma sonrası): adı ayrı renkte ya da küçük yazılmış satırlar "Ad: cümle" biçimine
         * çevrilir; sonraki aşamalar [SpeakerPrefix] ile adı ayırıp renklendirir.
         */
        private fun markNames(lines: List<TextLine>, pixels: RegionPixels): List<TextLine> {
            if (!speakerColorNames) return lines
            val color = pixels.color
            return lines.map { line ->
                val words = line.words ?: return@map line
                if (words.size < 3 || line.text.contains(':')) return@map line
                val count = nameWordCount(words, pixels, color)
                if (count == 0) return@map line
                val name = words.take(count).joinToString(" ") { it.text.trim() }
                val rest = words.drop(count).joinToString(" ") { it.text.trim() }
                line.copy(text = "$name: $rest", words = null)
            }
        }

        /**
         * Karenin (Y düzlemi) bölgesini NV21 gri görüntüye kopyalar (en ve boy çift sayıya yuvarlanır). [reuse]: boyu
         * tutuyorsa dizileri yeniden kullanılır (artık kullanılmayan önceki kopya; bütün kare kopyası her turda yeni ~4 MB
         * ayırmasın).
         */
        fun copyRegion(frame: VideoFrame, region: CropRegion, reuse: RegionPixels? = null): RegionPixels? {
            val frameWidth = frame.width
            val frameHeight = frame.height
            if (frameWidth <= 0 || frameHeight <= 0 || frame.rowStride < frameWidth) return null
            val left = (region.left * frameWidth).toInt().coerceIn(0, frameWidth) and 1.inv()
            val top = (region.top * frameHeight).toInt().coerceIn(0, frameHeight) and 1.inv()
            val width = ((region.right - region.left) * frameWidth).toInt().coerceAtMost(frameWidth - left) and 1.inv()
            val height = ((region.bottom - region.top) * frameHeight).toInt().coerceAtMost(frameHeight - top) and 1.inv()
            if (width < 16 || height < 16) return null
            // Yerel taraf arabelleği her karede yeniden yazar: konum ve sınır başkasının işini bozmasın diye kopya.
            val buffer = frame.buffer.duplicate()
            val rowStride = frame.rowStride
            if ((top + height - 1).toLong() * rowStride + left + width > buffer.capacity()) return null
            val out = reuse?.nv21?.takeIf { it.size == width * height * 3 / 2 } ?: ByteArray(width * height * 3 / 2)
            var signature = 1125899906842597L
            for (y in 0 until height) {
                val base = y * width
                buffer.position((top + y) * rowStride + left)
                buffer.get(out, base, width)
                // Kare değişmediyse yeniden okunmasın diye kaba bir imza (her 8. piksel).
                if (y % 8 == 0) for (x in 0 until width step 8) signature = 31 * signature + (out[base + x].toInt() and 0xf0)
            }
            java.util.Arrays.fill(out, width * height, out.size, 128.toByte())
            // Renk düzlemleri ayrı tutulur (yazı tanıma gri okur; renk yalnız stil içindir).
            val chroma = frame.chroma?.let { planes ->
                val cw = width / 2
                val ch = height / 2
                val result = reuse?.chroma?.takeIf { it.size == 2 * cw * ch } ?: ByteArray(2 * cw * ch)
                val u = planes.u.duplicate()
                val v = planes.v.duplicate()
                val end = ((top / 2 + ch - 1) * planes.stride + left / 2 + cw).toLong()
                if (end > u.capacity() || end > v.capacity()) null else {
                    for (y in 0 until ch) {
                        val at = (top / 2 + y) * planes.stride + left / 2
                        u.position(at); u.get(result, y * cw, cw)
                        v.position(at); v.get(result, cw * ch + y * cw, cw)
                    }
                    result
                }
            }
            return RegionPixels(out, width, height, signature, chroma, left, top)
        }
    }

    /** Bölgeyi okur (bloklar; okuma iş parçacığında çağrılır). Satır kutuları bölgeye oranladır. */
    fun read(pixels: RegionPixels): Reading {
        val input = InputImage.fromByteArray(pixels.nv21, pixels.width, pixels.height, 0, InputImage.IMAGE_FORMAT_NV21)
        val text = Tasks.await(recognizer.process(input), 5, TimeUnit.SECONDS)
        val lines = mutableListOf<TextLine>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox?.let {
                    TextBox(
                        it.left.toDouble() / pixels.width, it.top.toDouble() / pixels.height,
                        it.right.toDouble() / pixels.width, it.bottom.toDouble() / pixels.height,
                    )
                }
                // Sözcük yerleri yazının içindeki kumanda simgesini bulmaya yarar (ButtonIcons); yeri eksik sözcük varsa hiçbiri verilmez.
                val words = line.elements.mapNotNull { element ->
                    element.boundingBox?.let {
                        TextWord(element.text, TextBox(
                            it.left.toDouble() / pixels.width, it.top.toDouble() / pixels.height,
                            it.right.toDouble() / pixels.width, it.bottom.toDouble() / pixels.height,
                        ))
                    }
                }
                lines.add(TextLine(line.text, box, words = if (words.isNotEmpty() && words.size == line.elements.size) words else null,
                    confidence = line.confidence))
            }
        }
        // Yukarıdan aşağı (ML Kit blok sırası her zaman öyle değil).
        return Reading(markNames(lines, pixels).sortedBy { it.box?.top ?: 0.0 })
    }

    override fun close() = recognizer.close()
}
