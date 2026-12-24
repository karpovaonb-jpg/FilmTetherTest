package film.tether
import android.app.*
import android.content.*
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.*
import java.io.File

class MainActivity : Activity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val p = getSharedPreferences("s", 0)
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 120, 40, 40) }
    fun button(t: String, f: () -> Unit) = box.addView(Button(this).apply { text = t; setOnClickListener { f() } })
    fun slider(t: String, key: String, def: Int) {
      box.addView(TextView(this).apply { text = t })
      box.addView(SeekBar(this).apply {
        max = 100; progress = p.getInt(key, def)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) { p.edit().putInt(key, v).apply() }
          override fun onStartTrackingTouch(s: SeekBar?) {}
          override fun onStopTrackingTouch(s: SeekBar?) {}
        })
      })
    }
    button("Выбрать LUT (.cube / .3dl)") { pick(1, "*/*") }
    slider("Сила LUT", "lut", 100); slider("Зерно", "grain", 30); slider("Размер зерна", "size", 25)
    slider("Галация", "hal", 30); slider("Виньетка", "vig", 15)
    button("Проверить на фото из галереи") { pick(2, "image/jpeg") }
    button("Старт") { start() }
    button("Стоп") { stopService(Intent(this, TetherService::class.java)) }
    setContentView(ScrollView(this).apply { addView(box) })
    requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 0)
  }
  private fun pick(code: Int, type: String) =
    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType(type).addCategory(Intent.CATEGORY_OPENABLE), code)

  override fun onActivityResult(code: Int, res: Int, data: Intent?) {
    val uri = data?.data ?: return
    val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
    Thread {
      val msg = try {
        if (code == 1) { Film.parse(String(bytes)); File(filesDir, "lut").writeBytes(bytes); "LUT загружен" }
        else { Film.process(applicationContext, bytes); "Готово: Pictures/Film" }
      } catch (e: Throwable) { "Ошибка: ${e.message}" }
      runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }.start()
  }
  private fun start() {
    val usb = getSystemService(UsbManager::class.java)
    val d = usb.deviceList.values.firstOrNull { it.vendorId == 1356 }
      ?: return Toast.makeText(this, "Камера не найдена", Toast.LENGTH_SHORT).show()
    if (usb.hasPermission(d)) startForegroundService(Intent(this, TetherService::class.java))
    else usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, Intent("film.USB").setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
  }
}
