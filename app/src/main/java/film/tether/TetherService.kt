package film.tether
import android.app.*
import android.content.Intent
import android.hardware.usb.*
import android.os.PowerManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.concurrent.Executors

class TetherService : Service() {
  @Volatile private var run = false
  private val worker = Executors.newSingleThreadExecutor()
  private lateinit var con: UsbDeviceConnection
  private lateinit var epIn: UsbEndpoint
  private lateinit var epOut: UsbEndpoint
  private lateinit var epEv: UsbEndpoint
  private var tid = 0
  private var count = 0
  override fun onBind(i: Intent?) = null

  private fun note(t: String) {
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel("t", "Tether", NotificationManager.IMPORTANCE_LOW))
    startForeground(1, Notification.Builder(this, "t").setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle(t).build())
  }
  override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
    if (run) return START_NOT_STICKY
    run = true; note("Подключаюсь…")
    Thread {
      val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "film:usb")
      lock.acquire()
      try { loop() } catch (e: Exception) { note("Ошибка: ${e.message}. Нажмите Стоп и Старт") }
      finally { lock.release(); run = false }
    }.start()
    return START_NOT_STICKY
  }
  override fun onDestroy() { run = false }

  private fun loop() {
    val usb = getSystemService(UsbManager::class.java)
    val dev = usb.deviceList.values.first { it.vendorId == 1356 }
    val itf = (0 until dev.interfaceCount).map { dev.getInterface(it) }.firstOrNull { it.interfaceClass == 6 }
      ?: error("включите на камере PC Remote")
    for (n in 0 until itf.endpointCount) {
      val e = itf.getEndpoint(n)
      if (e.type == UsbConstants.USB_ENDPOINT_XFER_INT) epEv = e
      else if (e.direction == UsbConstants.USB_DIR_IN) epIn = e else epOut = e
    }
    con = usb.openDevice(dev)
    try {
      con.claimInterface(itf, true)
      tid = 0
      cmd(0x1002, 1)                                   // OpenSession
      cmd(0x9201, 1, 0, 0); cmd(0x9201, 2, 0, 0)       // Sony handshake
      cmd(0x9202, 0x12C); cmd(0x9201, 3, 0, 0)
      note("Жду снимки")
      val ev = ByteArray(64)
      while (run) {
        val n = con.bulkTransfer(epEv, ev, ev.size, 1000)
        if (n < 0) { if (dev.deviceName !in usb.deviceList) error("камера отключена"); continue }
        val b = ByteBuffer.wrap(ev).order(LITTLE_ENDIAN)
        if (n < 16 || b.getShort(6).toInt() and 0xFFFF != 0xC201) continue
        val handle = b.getInt(12)
        cmd(0x1008, handle)                             // GetObjectInfo
        val data = cmd(0x1009, handle)                  // GetObject
        if (data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) worker.execute {
          try { Film.process(applicationContext, data); if (run) note("Обработано: ${++count}") }
          catch (e: Throwable) { if (run) note("Ошибка обработки: ${e.message}") }
        }
      }
      cmd(0x1003)                                       // CloseSession
    } finally { con.close() }
  }

  private fun read(buf: ByteArray): Int {
    val n = con.bulkTransfer(epIn, buf, buf.size, 5000)
    if (n < 0) error("обрыв USB")
    return n
  }
  private fun cmd(code: Int, vararg params: Int): ByteArray {
    val len = 12 + 4 * params.size
    val out = ByteBuffer.allocate(len).order(LITTLE_ENDIAN)
    out.putInt(len).putShort(1).putShort(code.toShort()).putInt(tid++)
    params.forEach { out.putInt(it) }
    if (con.bulkTransfer(epOut, out.array(), len, 5000) != len) error("не отправилась команда")
    val buf = ByteArray(16384)
    val data = ByteArrayOutputStream()
    while (true) {
      var n = read(buf)
      if (n < 12) continue
      val h = ByteBuffer.wrap(buf).order(LITTLE_ENDIAN)
      val total = h.getInt(0)
      if (h.getShort(4).toInt() == 3) {
        val r = h.getShort(6).toInt() and 0xFFFF
        if (r != 0x2001 && r != 0x201E) error("камера ответила %04X на %04X".format(r, code))
        return data.toByteArray()
      }
      data.write(buf, 12, n - 12)
      var got = n
      while (got < total) { n = read(buf); data.write(buf, 0, n); got += n }
    }
  }
}
