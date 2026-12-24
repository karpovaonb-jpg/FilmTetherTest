package film.tether
import android.content.*
import android.graphics.*
import android.media.ExifInterface
import android.provider.MediaStore
import java.io.File
import kotlin.math.*

class Lut(val n: Int, val v: FloatArray)   // порядок: R меняется быстрее всего

object Film {
  fun parse(text: String): Lut {
    val rows = text.lines().map { it.trim() }.filter { it.isNotEmpty() && (it[0].isDigit() || it[0] == '-' || it[0] == '.') }
      .map { l -> l.split(Regex("\\s+")).map { it.toFloat() } }
    val cube = text.contains("LUT_3D_SIZE")
    val body = if (!cube && rows.first().size > 3) rows.drop(1) else rows.filter { it.size == 3 }
    val n = Math.cbrt(body.size.toDouble()).roundToInt()
    require(n > 1 && n * n * n == body.size) { "это не 3D LUT" }
    var scale = 1f
    if (!cube) { val m = body.maxOf { it.max() }; var s = 255; while (s < m) s = s * 2 + 1; scale = s.toFloat() }
    val v = FloatArray(body.size * 3)
    for (i in body.indices) {
      // в .3dl быстрее всего меняется B, переставляем
      val j = if (cube) i else i / (n * n) + (i / n % n) * n + (i % n) * n * n
      for (c in 0..2) v[j * 3 + c] = body[i][c] / scale * 255f
    }
    return Lut(n, v)
  }

  private fun noise(x: Int, y: Int, seed: Int): Float {
    var h = x * 374761393 + y * 668265263 + seed
    h = (h xor (h ushr 13)) * 1274126177
    return ((h xor (h ushr 16)) and 1023) / 511.5f - 1f
  }

  private fun glow(src: Bitmap): Triple<FloatArray, Int, Int> {
    val w = src.width / 8; val h = src.height / 8
    val px = IntArray(w * h)
    Bitmap.createScaledBitmap(src, w, h, true).getPixels(px, 0, w, 0, 0, w, h)
    var a = FloatArray(w * h) { val c = px[it]
      max(0f, (Color.red(c) * .3f + Color.green(c) * .59f + Color.blue(c) * .11f - 200f) / 55f) }
    val r = max(2, w / 150)
    repeat(2) {
      for (horizontal in listOf(true, false)) {
        val s = a
        a = FloatArray(w * h) { i ->
          var sum = 0f
          for (d in -r..r) {
            val x = (i % w + if (horizontal) d else 0).coerceIn(0, w - 1)
            val y = (i / w + if (horizontal) 0 else d).coerceIn(0, h - 1)
            sum += s[y * w + x]
          }
          sum / (2 * r + 1)
        }
      }
    }
    return Triple(a, w, h)
  }

  @Synchronized
  fun process(ctx: Context, jpeg: ByteArray) {
    val p = ctx.getSharedPreferences("s", 0)
    fun k(key: String, def: Int) = p.getInt(key, def) / 100f
    val strength = k("lut", 100); val grain = k("grain", 30) * 40f; val hal = k("hal", 30); val vig = k("vig", 15)
    val cell = 1f + k("size", 25) * 6f
    val lutFile = File(ctx.filesDir, "lut")
    val lut = if (lutFile.exists()) parse(lutFile.readText()) else null
    val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inMutable = true })
      ?: error("битый JPEG")
    val w = bmp.width; val h = bmp.height
    val (g, gw, gh) = glow(bmp)
    val seed = System.nanoTime().toInt()
    val cores = Runtime.getRuntime().availableProcessors()
    (0 until cores).map { t -> Thread {
      val row = IntArray(w)
      val c = FloatArray(3)
      for (y in t until h step cores) {
        synchronized(bmp) { bmp.getPixels(row, 0, w, 0, y, w, 1) }
        for (x in 0 until w) {
          val px = row[x]
          val fx = min(x / 8f, gw - 1.001f); val fy = min(y / 8f, gh - 1.001f)
          val ix = fx.toInt(); val iy = fy.toInt(); val i = iy * gw + ix
          val top = g[i] + (g[i + 1] - g[i]) * (fx - ix)
          val bot = g[i + gw] + (g[i + gw + 1] - g[i + gw]) * (fx - ix)
          val m = (top + (bot - top) * (fy - iy)) * hal
          c[0] = min(255f, Color.red(px) + m * 130f)
          c[1] = min(255f, Color.green(px) + m * 40f)
          c[2] = min(255f, Color.blue(px) + m * 10f)
          if (lut != null) apply(lut, c, strength)
          val lum = (c[0] * .3f + c[1] * .59f + c[2] * .11f) / 255f
          // зерно: плавный шум, сильнее в средних тонах
          val nx = x / cell; val ny = y / cell; val x0 = nx.toInt(); val y0 = ny.toInt()
          val a = noise(x0, y0, seed); val b = noise(x0 + 1, y0, seed)
          val d = noise(x0, y0 + 1, seed); val e = noise(x0 + 1, y0 + 1, seed)
          val u = a + (b - a) * (nx - x0); val l = d + (e - d) * (nx - x0)
          val gr = (u + (l - u) * (ny - y0)) * grain * (1f - abs(lum - .5f))
          val dx = x.toFloat() / w - .5f; val dy = y.toFloat() / h - .5f
          val shade = 1f - vig * (dx * dx + dy * dy) * 1.4f
          row[x] = Color.rgb((c[0] * shade + gr).toInt().coerceIn(0, 255),
            (c[1] * shade + gr).toInt().coerceIn(0, 255), (c[2] * shade + gr).toInt().coerceIn(0, 255))
        }
        synchronized(bmp) { bmp.setPixels(row, 0, w, 0, y, w, 1) }
      }
    }.apply { start() } }.forEach { it.join() }
    save(ctx, bmp, jpeg)
  }

  private fun apply(l: Lut, c: FloatArray, strength: Float) {
    val n = l.n
    val r = c[0] / 255f * (n - 1); val g = c[1] / 255f * (n - 1); val b = c[2] / 255f * (n - 1)
    val r0 = min(r.toInt(), n - 2); val g0 = min(g.toInt(), n - 2); val b0 = min(b.toInt(), n - 2)
    val fr = r - r0; val fg = g - g0; val fb = b - b0
    val base = (r0 + g0 * n + b0 * n * n) * 3
    for (ch in 0..2) {
      fun at(o: Int) = l.v[base + o * 3 + ch]
      fun mix(o: Int) = at(o) + (at(o + 1) - at(o)) * fr
      val low = mix(0) + (mix(n) - mix(0)) * fg
      val high = mix(n * n) + (mix(n * n + n) - mix(n * n)) * fg
      c[ch] += (low + (high - low) * fb - c[ch]) * strength
    }
  }

  private fun save(ctx: Context, bmp: Bitmap, src: ByteArray) {
    val cr = ctx.contentResolver
    val values = ContentValues().apply {
      put(MediaStore.Images.Media.DISPLAY_NAME, "film_${System.currentTimeMillis()}.jpg")
      put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
      put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Film")
    }
    val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
    cr.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
    val old = ExifInterface(src.inputStream())
    cr.openFileDescriptor(uri, "rw")!!.use { fd ->
      val new = ExifInterface(fd.fileDescriptor)
      for (tag in listOf("Orientation", "DateTime", "DateTimeOriginal", "Make", "Model", "FNumber", "ExposureTime", "ISOSpeedRatings", "FocalLength"))
        old.getAttribute(tag)?.let { new.setAttribute(tag, it) }
      new.saveAttributes()
    }
  }
}
