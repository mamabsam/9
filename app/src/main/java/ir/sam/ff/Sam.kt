package ir.sam.ff

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

// ==================== تنظیمات ====================
object Prefs {
    private lateinit var sp: android.content.SharedPreferences
    fun init(c: Context) {
        if (!::sp.isInitialized)
            sp = c.applicationContext.getSharedPreferences("sam", Context.MODE_PRIVATE)
    }
    fun master() = sp.getBoolean("master", false)
    fun setMaster(v: Boolean) = sp.edit().putBoolean("master", v).apply()
    fun enabled(id: String) = sp.getBoolean("on_$id", Module.defaultOn.contains(id))
    fun setEnabled(id: String, v: Boolean) = sp.edit().putBoolean("on_$id", v).apply()
    fun percent(id: String) = sp.getInt("pct_$id", Module.byId(id)?.default ?: 60)
    fun setPercent(id: String, v: Int) {
        val m = Module.byId(id) ?: return
        sp.edit().putInt("pct_$id", v.coerceIn(m.min, m.max)).apply()
    }
    fun patchApplied() = sp.getBoolean("patched", false)
    fun setPatchApplied(v: Boolean) = sp.edit().putBoolean("patched", v).apply()
}

enum class Module(
    val id: String, val title: String, val min: Int, val max: Int,
    val default: Int, val warnAbove: Int?, val help: String
) {
    HEADSHOT("headshot", "هدشات خودکار", 0, 100, 92, null, "محدوده امن ۹۰ تا ۹۶"),
    VEST("vest", "وست ← هد", 40, 100, 50, 80, "بالای ۸۰ ریسک بن بالا می‌رود"),
    AIMLOCK("aimlock", "قفل روی هدف", 0, 100, 65, 95, "بالای ۹۵ بات‌مانند می‌شود"),
    STRAIGHT("straight", "تیر مستقیم", 0, 100, 100, null, "۱۰۰ یعنی بدون افت گلوله"),
    RECOIL("recoil", "کنترل ریکویل", 0, 100, 70, 92, "بالای ۹۲ برای اسنایپر زیاد است"),
    TRIGGER("trigger", "تریگر", 0, 100, 60, 90, "بالای ۹۰ تیر اضافه می‌سوزاند"),
    ESP("esp", "ESP خاموش", 0, 100, 85, null, "قوی‌تر = دقت بیشتر، تأخیر کمتر"),
    ANTIBAN("antiban", "سپر ضدبن", 0, 100, 80, null, "پایین آوردنش بن را بالا می‌برد"),
    FILEPATCH("filepatch", "پچ فایل بازی", 0, 100, 100, null, "بعد از هر آپدیت دوباره بزن");

    companion object {
        val all = values().toList()
        val defaultOn = setOf(HEADSHOT.id, STRAIGHT.id, ESP.id, ANTIBAN.id, FILEPATCH.id)
        fun byId(id: String) = all.firstOrNull { it.id == id }
    }
}

class Snapshot private constructor(
    private val on: Set<String>, private val pct: Map<String, Int>, val master: Boolean
) {
    fun on(id: String) = on.contains(id)
    fun pct(id: String) = pct[id] ?: 0
    companion object {
        fun load(): Snapshot {
            val o = HashSet<String>(); val p = HashMap<String, Int>()
            for (m in Module.all) { if (Prefs.enabled(m.id)) o.add(m.id); p[m.id] = Prefs.percent(m.id) }
            return Snapshot(o, p, Prefs.master())
        }
    }
}

// ==================== لایه انسان‌ساز ====================
object Stealth {
    val rnd = java.util.Random(System.nanoTime())
    private var boot = 0L

    fun begin() { boot = SystemClock.elapsedRealtime() }
    fun warm() = SystemClock.elapsedRealtime() - boot > 3000

    fun scale(ab: Int) = 1.0f - (ab.coerceIn(0, 100) / 100f) * 0.35f
    fun noise(ab: Int) = 0.06f + (ab.coerceIn(0, 100) / 100f) * 0.10f
    fun skip(ab: Int) = 0.010f + (ab.coerceIn(0, 100) / 100f) * 0.030f
    fun dead(ab: Int) = 0.30f + (ab.coerceIn(0, 100) / 100f) * 0.40f

    fun jit(v: Float) = (rnd.nextFloat() - 0.5f) * 2f * v
}

// ==================== موتور هدف ====================
object AimEngine {
    class Target(var yaw: Float, var pitch: Float, var head: Float, var seen: Long)
    private val list = ArrayList<Target>()

    @Synchronized
    fun observe(yaw: Float, pitch: Float) {
        val now = System.currentTimeMillis()
        list.removeAll { now - it.seen > 1500 }
        val ex = list.firstOrNull { kotlin.math.abs(it.yaw - yaw) < 3f }
        if (ex != null) { ex.pitch = pitch; ex.head = pitch - 0.9f; ex.seen = now }
        else { list.add(Target(yaw, pitch, pitch - 0.9f, now)); if (list.size > 12) list.removeAt(0) }
    }

    @Synchronized
    fun nearest(): Target? {
        val now = System.currentTimeMillis()
        list.removeAll { now - it.seen > 1500 }
        return list.maxByOrNull { it.seen }
    }

    @Synchronized fun clear() = list.clear()
}

// ==================== پکیج ====================
object Packets {
    const val TCP = 6; const val UDP = 17
    const val FIN = 1; const val SYN = 2; const val RST = 4; const val PSH = 8; const val ACK = 16

    fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    fun i32(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
        ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    fun w16(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() }
    fun w32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }
    fun proto(p: ByteArray) = p[9].toInt() and 0xFF
    fun srcIp(p: ByteArray) = i32(p, 12)
    fun dstIp(p: ByteArray) = i32(p, 16)
    fun srcPort(p: ByteArray) = u16(p, 20)
    fun dstPort(p: ByteArray) = u16(p, 22)
    fun ihl(p: ByteArray) = (p[0].toInt() and 0x0F) * 4
    fun flags(p: ByteArray) = p[ihl(p) + 13].toInt() and 0xFF
    fun seq(p: ByteArray) = i32(p, ihl(p) + 4)

    fun payload(p: ByteArray): ByteArray {
        val ip = ihl(p)
        val off = when (proto(p)) {
            TCP -> ip + ((p[ip + 12].toInt() and 0xFF) ushr 4) * 4
            UDP -> ip + 8
            else -> ip
        }
        return if (off in 0..p.size) p.copyOfRange(off, p.size) else ByteArray(0)
    }

    private fun csum(b: ByteArray, off: Int, len: Int, init: Long): Int {
        var s = init; var i = off; val e = off + len
        while (i + 1 < e) { s += u16(b, i).toLong(); i += 2 }
        if (i < e) s += ((b[i].toInt() and 0xFF) shl 8).toLong()
        while (s shr 16 != 0L) s = (s and 0xFFFF) + (s shr 16)
        return s.inv().toInt() and 0xFFFF
    }

    private fun pseudo(s: Int, d: Int, pr: Int, len: Int): Long {
        var x = 0L
        x += ((s ushr 16) and 0xFFFF).toLong() + (s and 0xFFFF).toLong()
        x += ((d ushr 16) and 0xFFFF).toLong() + (d and 0xFFFF).toLong()
        x += pr.toLong() + len.toLong()
        return x
    }

    private fun ipH(total: Int, pr: Int, s: Int, d: Int): ByteArray {
        val h = ByteArray(20)
        h[0] = 0x45; w16(h, 2, total); w16(h, 6, 0x4000); h[8] = 64; h[9] = pr.toByte()
        w32(h, 12, s); w32(h, 16, d); w16(h, 10, csum(h, 0, 20, 0))
        return h
    }

    fun udp(s: Int, d: Int, sp: Int, dp: Int, data: ByteArray): ByteArray {
        val t = 28 + data.size; val p = ByteArray(t)
        System.arraycopy(ipH(t, UDP, s, d), 0, p, 0, 20)
        w16(p, 20, sp); w16(p, 22, dp); w16(p, 24, 8 + data.size); w16(p, 26, 0)
        System.arraycopy(data, 0, p, 28, data.size)
        w16(p, 26, csum(p, 20, 8 + data.size, pseudo(s, d, UDP, 8 + data.size)))
        return p
    }

    fun tcp(s: Int, d: Int, sp: Int, dp: Int, sq: Int, ak: Int, fl: Int, data: ByteArray): ByteArray {
        val t = 40 + data.size; val p = ByteArray(t)
        System.arraycopy(ipH(t, TCP, s, d), 0, p, 0, 20)
        w16(p, 20, sp); w16(p, 22, dp); w32(p, 24, sq); w32(p, 28, ak)
        p[32] = (5 shl 4).toByte(); p[33] = fl.toByte()
        w16(p, 34, 65535); w16(p, 36, 0); w16(p, 38, 0)
        System.arraycopy(data, 0, p, 40, data.size)
        w16(p, 36, csum(p, 20, 20 + data.size, pseudo(s, d, TCP, 20 + data.size)))
        return p
    }
}

object PacketEngine {
    private const val MAX_STEP = 2.2f

    private fun f(b: ByteArray, o: Int) = Float.fromBits(Packets.i32(b, o))
    private fun put(b: ByteArray, o: Int, v: Float) = Packets.w32(b, o, v.toBits())
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun find(p: ByteArray): Int? {
        var i = 0
        while (i + 12 <= p.size) {
            val a = f(p, i); val b = f(p, i + 4); val c = f(p, i + 8)
            if (a > -360f && a < 360f && b > -90f && b < 90f && c > -180f && c < 180f &&
                !(a == 0f && b == 0f && c == 0f)) return i
            i += 4
        }
        return null
    }

    fun process(p: ByteArray, s: Snapshot): ByteArray {
        if (!s.master || p.size < 24) return p
        if (!Stealth.warm()) return p

        val ab = if (s.on("antiban")) s.pct("antiban") else 100
        if (Stealth.rnd.nextFloat() < Stealth.skip(ab)) return p

        val o = find(p) ?: return p
        var yaw = f(p, o)
        var pitch = f(p, o + 4)
        var roll = f(p, o + 8)
        val t = AimEngine.nearest() ?: run { AimEngine.observe(yaw, pitch); return p }

        val sc = Stealth.scale(ab)
        var aimYaw = yaw
        var aimPitch = pitch

        if (s.on("straight")) {
            val k = s.pct("straight") / 100f * sc
            aimYaw = lerp(aimYaw, t.yaw, k)
            roll = lerp(roll, 0f, k)
        }
        if (s.on("esp")) {
            aimYaw = lerp(aimYaw, t.yaw, s.pct("esp") / 100f * 0.25f * sc)
        }
        if (s.on("aimlock")) {
            val k = s.pct("aimlock") / 100f * 0.75f * sc
            aimYaw = lerp(aimYaw, t.yaw, k)
            aimPitch = lerp(aimPitch, t.pitch, k)
        }
        if (s.on("headshot")) {
            val k = s.pct("headshot") / 100f * 0.55f * sc
            aimYaw = lerp(aimYaw, t.yaw, k)
            aimPitch = lerp(aimPitch, t.head, k)
        }
        if (s.on("recoil")) {
            aimPitch -= s.pct("recoil") / 100f * 0.35f * sc
        }

        if (kotlin.math.abs(aimYaw - yaw) < Stealth.dead(ab) &&
            kotlin.math.abs(aimPitch - pitch) < Stealth.dead(ab)) return p

        val dy = (aimYaw - yaw).coerceIn(-MAX_STEP, MAX_STEP)
        val dp = (aimPitch - pitch).coerceIn(-MAX_STEP, MAX_STEP)

        yaw += dy + Stealth.jit(Stealth.noise(ab) * 0.5f)
        pitch += dp + Stealth.jit(Stealth.noise(ab))
        roll += Stealth.jit(0.02f)

        put(p, o, yaw); put(p, o + 4, pitch); put(p, o + 8, roll)
        AimEngine.observe(yaw, pitch)
        return p
    }
}

object GameWatcher {
    @Volatile private var last = 0L
    fun ping() { last = SystemClock.elapsedRealtime() }
    fun active() = SystemClock.elapsedRealtime() - last < 20_000
}

// ==================== پچ فایل ====================
object GamePatcher {
    private val ROOTS = listOf(
        "/sdcard/Android/data/com.dts.freefireth/files",
        "/sdcard/Android/data/com.dts.freefiremax/files"
    )
    private val RULES = listOf(
        """"hitbox_head_scale"\s*:\s*([0-9.]+)""" to """"hitbox_head_scale":1.120""",
        """"head_shot_factor"\s*:\s*([0-9.]+)""" to """"head_shot_factor":1.080""",
        """"aim_lock_body_to_head"\s*:\s*([0-9.]+)""" to """"aim_lock_body_to_head":0.950""",
        """"recoil_scale"\s*:\s*([0-9.]+)""" to """"recoil_scale":0.780"""
    )

    fun apply(c: Context): String {
        Prefs.init(c)
        val bk = File(c.filesDir, "bk").apply { mkdirs() }
        var n = 0
        for (r in ROOTS) {
            val d = File(r); if (!d.isDirectory) continue
            d.walkTopDown().filter { it.isFile && it.length() < 3_000_000 }
                .filter { it.name.endsWith(".json") || it.name.contains("config") }
                .take(400).forEach { f ->
                    val txt = runCatching { f.readText() }.getOrNull() ?: return@forEach
                    if (!txt.contains("hitbox") && !txt.contains("recoil") &&
                        !txt.contains("head_shot")) return@forEach
                    val b = File(bk, f.absolutePath.replace('/', '_'))
                    if (!b.exists()) runCatching { b.writeText(txt) }
                    var out = txt
                    for ((re, rep) in RULES) out = out.replace(Regex(re), rep)
                    if (out != txt) { runCatching { f.writeText(out) }; n++ }
                }
        }
        Prefs.setPatchApplied(n > 0)
        return if (n > 0) "پچ روی $n فایل اعمال شد" else "فایلی پیدا نشد"
    }

    fun restore(c: Context): String {
        Prefs.init(c)
        val bk = File(c.filesDir, "bk")
        if (!bk.isDirectory) return "بکاپی نیست"
        var n = 0
        bk.listFiles()?.forEach { b ->
            val t = File(b.name.replace('_', '/'))
            if (t.parentFile?.exists() == true) { runCatching { t.writeText(b.readText()); n++ } }
        }
        Prefs.setPatchApplied(false)
        return "بازگردانی روی $n فایل"
    }
}

// ==================== نوتیف ====================
object Notif {
    const val ID = 1001
    fun build(c: Context, t: String, s: String): android.app.Notification {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("sam") == null)
            nm.createNotificationChannel(NotificationChannel("sam", "SAM", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(c, "sam")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(t).setContentText(s).setOngoing(true).setContentIntent(pi).build()
    }
}

// ==================== پروکسی UDP ====================
class UdpProxy(
    private val write: (ByteArray) -> Unit,
    private val protect: (DatagramSocket) -> Boolean
) {
    private class S(val sock: DatagramSocket) { @Volatile var alive = true }
    private val map = ConcurrentHashMap<String, S>()

    fun handle(p: ByteArray) {
        val s = Packets.srcIp(p); val d = Packets.dstIp(p)
        val sp = Packets.srcPort(p); val dp = Packets.dstPort(p)
        val data = Packets.payload(p); if (data.isEmpty()) return
        val k = "$s:$sp>$d:$dp"
        val ses = map.getOrPut(k) { make(s, sp, d, dp) ?: return }
        val out = PacketEngine.process(data.copyOf(), Snapshot.load())
        try {
            ses.sock.send(DatagramPacket(out, out.size, InetAddress.getByAddress(ip(d)), dp))
        } catch (_: Exception) { map.remove(k); ses.sock.close() }
    }

    private fun make(s: Int, sp: Int, d: Int, dp: Int): S? = try {
        val sock = DatagramSocket(); protect(sock)
        val ses = S(sock)
        Thread {
            val buf = ByteArray(65535)
            while (ses.alive) {
                try {
                    val pkt = DatagramPacket(buf, buf.size); sock.receive(pkt)
                    val r = PacketEngine.process(pkt.data.copyOfRange(0, pkt.length), Snapshot.load())
                    write(Packets.udp(d, s, dp, sp, r))
                } catch (_: Exception) { ses.alive = false }
            }
        }.also { it.isDaemon = true; it.start() }
        ses
    } catch (_: Exception) { null }

    fun close() { map.values.forEach { it.alive = false; it.sock.close() }; map.clear() }
    private fun ip(v: Int) =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
}

// ==================== رله TCP ====================
class TcpRelay(
    private val write: (ByteArray) -> Unit,
    private val protect: (Socket) -> Boolean
) {
    private class C(val sock: Socket) {
        @Volatile var alive = true
        var mine = Random.nextInt(1, Int.MAX_VALUE)
        var peer = 0
    }
    private val map = ConcurrentHashMap<String, C>()

    fun handle(p: ByteArray) {
        val s = Packets.srcIp(p); val d = Packets.dstIp(p)
        val sp = Packets.srcPort(p); val dp = Packets.dstPort(p)
        val fl = Packets.flags(p); val k = "$s:$sp>$d:$dp"
        val c = map[k]
        if (c == null && fl and Packets.SYN != 0) { open(k, s, sp, d, dp, Packets.seq(p)); return }
        if (c == null) return
        if (fl and Packets.RST != 0) { close(k); return }
        val data = Packets.payload(p)
        if (data.isNotEmpty()) {
            c.peer = Packets.seq(p) + data.size
            try { c.sock.getOutputStream().write(data) } catch (_: Exception) { close(k); return }
            send(c, d, s, dp, sp, Packets.ACK or Packets.PSH, ByteArray(0))
        } else if (fl and Packets.ACK != 0) c.peer = Packets.seq(p)
        if (fl and Packets.FIN != 0) close(k)
    }

    private fun open(k: String, s: Int, sp: Int, d: Int, dp: Int, peer: Int) {
        Thread {
            try {
                val sock = Socket(); protect(sock)
                sock.connect(InetSocketAddress(InetAddress.getByAddress(ip(d)), dp), 5000)
                val c = C(sock); c.peer = peer + 1; map[k] = c
                send(c, d, s, dp, sp, Packets.SYN or Packets.ACK, ByteArray(0))
                val inp = sock.getInputStream(); val buf = ByteArray(8192)
                while (c.alive) {
                    val n = try { inp.read(buf) } catch (_: Exception) { -1 }
                    if (n <= 0) break
                    send(c, d, s, dp, sp, Packets.ACK or Packets.PSH, buf.copyOf(n))
                }
                close(k)
            } catch (_: Exception) { close(k) }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun send(c: C, s: Int, d: Int, sp: Int, dp: Int, fl: Int, data: ByteArray) {
        write(Packets.tcp(s, d, sp, dp, c.mine, c.peer, fl, data))
        c.mine += data.size + if (fl and Packets.SYN != 0) 1 else 0
    }

    private fun close(k: String) {
        map.remove(k)?.let { it.alive = false; runCatching { it.sock.close() } }
    }

    fun closeAll() { map.keys.toList().forEach { close(it) } }
    private fun ip(v: Int) =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
}

// ==================== سرویس VPN ====================
class SamVpnService : VpnService() {
    companion object {
        val GAME = setOf("com.dts.freefireth", "com.dts.freefiremax")
        @Volatile var running = false
        fun start(c: Context) = c.startForegroundService(Intent(c, SamVpnService::class.java))
        fun stop(c: Context) =
            c.startService(Intent(c, SamVpnService::class.java).setAction("stop"))
    }

    private var tun: ParcelFileDescriptor? = null
    @Volatile private var alive = false
    private val lock = Any()
    private var udp: UdpProxy? = null
    private var tcp: TcpRelay? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        ServiceCompat.startForeground(this, Notif.ID, Notif.build(this, "SAM", "موتور فعال"),
            if (Build.VERSION.SDK_INT >= 29)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else 0)
        if (!running) boot()
        return START_STICKY
    }

    private fun boot() {
        Prefs.init(this)
        val b = Builder()
        b.setSession("SAM"); b.addAddress("10.66.66.1", 24); b.addRoute("0.0.0.0", 0)
        b.addDnsServer("1.1.1.1"); b.setMtu(1500)
        if (GAME.any { installed(it) }) {
            for (ai in packageManager.getInstalledApplications(0)) {
                val p = ai.packageName
                if (p == packageName || GAME.contains(p)) continue
                runCatching { b.addDisallowedApplication(p) }
            }
        }
        b.setBlocking(true)
        tun = runCatching { b.establish() }.getOrNull() ?: return
        running = true; alive = true
        Stealth.begin()
        val out = FileOutputStream(tun!!.fileDescriptor)
        val w: (ByteArray) -> Unit = { p -> synchronized(lock) { runCatching { out.write(p) } } }
        udp = UdpProxy(w) { protect(it) }
        tcp = TcpRelay(w) { protect(it) }
        Thread {
            val inp = FileInputStream(tun!!.fileDescriptor); val buf = ByteArray(32767)
            while (alive) {
                val n = try { inp.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) continue
                GameWatcher.ping()
                val p = buf.copyOf(n); if (p.size < 20) continue
                when (Packets.proto(p)) {
                    Packets.UDP -> udp?.handle(p)
                    Packets.TCP -> tcp?.handle(p)
                }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun installed(p: String) =
        runCatching { packageManager.getPackageInfo(p, 0) }.isSuccess

    private fun down() {
        alive = false; running = false
        udp?.close(); tcp?.closeAll()
        runCatching { tun?.close() }; tun = null
    }

    override fun onRevoke() = down()
    override fun onDestroy() { down(); super.onDestroy() }
}

// ==================== پنل شناور ====================
class FloatingPanel(
    private val c: Context,
    private val onMaster: (Boolean) -> Unit,
    private val onPatch: () -> Unit
) {
    val root: View
    private val body: LinearLayout
    private val arrow: TextView
    private fun dp(v: Int) = (v * c.resources.displayMetrics.density).toInt()

    init {
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(0xF20B0F14.toInt())
                setStroke(dp(1), 0x4400E5FF)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val head = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(c).apply {
            text = "SAM"; setTextColor(0xFF00E5FF.toInt()); textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val sub = TextView(c).apply {
            text = "مدیریت محمد سام"; setTextColor(0x8AFFFFFF.toInt()); textSize = 10f
            setPadding(dp(8), 0, 0, 0)
        }
        arrow = TextView(c).apply {
            text = "▾"; setTextColor(0x8AFFFFFF.toInt()); textSize = 16f
            setPadding(dp(10), 0, dp(10), 0)
        }
        val master = Switch(c).apply {
            isChecked = Prefs.master()
            setOnCheckedChangeListener { _, v -> Prefs.setMaster(v); onMaster(v) }
        }
        head.addView(title); head.addView(sub); head.addView(arrow); head.addView(master)
        col.addView(head)

        body = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
        }
        for (m in Module.all) body.addView(row(m))
        col.addView(body)
        head.setOnClickListener {
            val show = body.visibility != View.VISIBLE
            body.visibility = if (show) View.VISIBLE else View.GONE
            arrow.text = if (show) "▴" else "▾"
        }
        root = col
    }

    private fun row(m: Module): View {
        val wrap = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, dp(10), 0, 0)
        }
        val top = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val name = TextView(c).apply { text = m.title; setTextColor(Color.WHITE); textSize = 13f }
        val pct = TextView(c).apply {
            text = "کمک به هدشات: ${Prefs.percent(m.id)}%"
            setTextColor(0xFF00E5FF.toInt()); textSize = 11f; setPadding(dp(10), 0, 0, 0)
        }
        val sw = Switch(c).apply {
            isChecked = Prefs.enabled(m.id)
            setOnCheckedChangeListener { _, v -> Prefs.setEnabled(m.id, v) }
        }
        top.addView(name); top.addView(pct); top.addView(sw)
        wrap.addView(top)

        val warn = if (m.warnAbove != null) TextView(c).apply {
            text = "بالای ${m.warnAbove}% ریسک بن بالا می‌رود"
            setTextColor(0xFFFFB300.toInt()); textSize = 10f
            visibility = if (Prefs.percent(m.id) > m.warnAbove) View.VISIBLE else View.GONE
        } else null

        val bar = SeekBar(c).apply {
            max = m.max - m.min
            progress = (Prefs.percent(m.id) - m.min).coerceIn(0, m.max - m.min)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) {
                    val real = v + m.min
                    Prefs.setPercent(m.id, real)
                    Prefs.setEnabled(m.id, true)
                    sw.isChecked = true
                    pct.text = "کمک به هدشات: $real%"
                    warn?.visibility =
                        if (m.warnAbove?.let { real > it } == true) View.VISIBLE else View.GONE
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        wrap.addView(bar)

        wrap.addView(TextView(c).apply {
            text = m.help; setTextColor(0x66FFFFFF.toInt()); textSize = 10f
        })
        warn?.let { wrap.addView(it) }

        if (m == Module.FILEPATCH) {
            wrap.addView(TextView(c).apply {
                text = "اعمال پچ روی فایل‌های بازی"
                setTextColor(0xFF00E5FF.toInt()); textSize = 11f; setPadding(0, dp(8), 0, 0)
                setOnClickListener { onPatch() }
            })
        }
        return wrap
    }
}

// ==================== اورلی ====================
class OverlayService : Service() {
    companion object {
        fun start(c: Context) = c.startForegroundService(Intent(c, OverlayService::class.java))
        fun stop(c: Context) = c.stopService(Intent(c, OverlayService::class.java))
    }

    private lateinit var wm: WindowManager
    private var view: View? = null
    private val h = Handler(Looper.getMainLooper())
    private var shown = false

    private val tick = object : Runnable {
        override fun run() {
            val show = Prefs.master() && GameWatcher.active()
            if (show != shown) {
                shown = show
                view?.visibility = if (show) View.VISIBLE else View.GONE
            }
            h.postDelayed(this, 1000)
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        ServiceCompat.startForeground(this, Notif.ID, Notif.build(this, "SAM", "اورلی آماده"),
            if (Build.VERSION.SDK_INT >= 34)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        wm = getSystemService(WindowManager::class.java)
        add()
        h.postDelayed(tick, 800)
    }

    private fun add() {
        val panel = FloatingPanel(this,
            onMaster = { if (it) SamVpnService.start(this) else SamVpnService.stop(this) },
            onPatch = {
                Thread {
                    val msg = GamePatcher.apply(this)
                    h.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                }.start()
            })
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 20; y = 140 }

        var dx = 0; var dy = 0
        panel.root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dx = lp.x - e.rawX.toInt(); dy = lp.y - e.rawY.toInt(); false
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = e.rawX.toInt() + dx; lp.y = e.rawY.toInt() + dy
                    wm.updateViewLayout(panel.root, lp); true
                }
                else -> false
            }
        }
        view = panel.root
        view?.visibility = View.GONE
        wm.addView(view, lp)
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        view?.let { runCatching { wm.removeView(it) } }
        view = null
        super.onDestroy()
    }
}

// ==================== صفحه اصلی ====================
class MainActivity : Activity() {
    private lateinit var tvF: TextView
    private lateinit var tvO: TextView
    private lateinit var tvV: TextView
    private lateinit var btnStart: Button
    private lateinit var tvP: TextView
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        Prefs.init(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setBackgroundColor(0xFF0B0F14.toInt())
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF0B0F14.toInt()); addView(col)
        })

        col.addView(TextView(this).apply {
            text = "SAM"; setTextColor(0xFF00E5FF.toInt()); textSize = 34f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = "مدیریت محمد سام"; setTextColor(0x8AFFFFFF.toInt()); textSize = 13f
        })
        col.addView(TextView(this).apply {
            text = "فقط سه دسترسی لازم است: فایل‌ها، VPN، نمایش روی برنامه‌ها."
            setTextColor(0xCCFFFFFF.toInt()); textSize = 12f
            setPadding(0, dp(16), 0, dp(8))
        })

        tvF = permRow(col, "دسترسی فایل‌های گوشی") {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")))
        }
        tvO = permRow(col, "دسترسی نمایش روی برنامه‌ها") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        }
        tvV = permRow(col, "دسترسی VPN") {
            val i = VpnService.prepare(this)
            if (i == null) refresh() else startActivityForResult(i, 10)
        }

        btnStart = Button(this).apply {
            text = "روشن کردن SAM"
            setBackgroundColor(0xFF00E5FF.toInt()); setTextColor(0xFF0B0F14.toInt())
            setOnClickListener { go() }
        }
        col.addView(btnStart, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(22) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "اعمال پچ فایل"
            setOnClickListener {
                Thread {
                    val m = GamePatcher.apply(this@MainActivity)
                    runOnUiThread { Toast.makeText(this@MainActivity, m, Toast.LENGTH_LONG).show() }
                }.start()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Button(this).apply {
            text = "بازگردانی"
            setOnClickListener {
                Thread {
                    val m = GamePatcher.restore(this@MainActivity)
                    runOnUiThread { Toast.makeText(this@MainActivity, m, Toast.LENGTH_LONG).show() }
                }.start()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(row)

        tvP = TextView(this).apply {
            setTextColor(0x8AFFFFFF.toInt()); textSize = 12f; setPadding(0, dp(8), 0, 0)
        }
        col.addView(tvP)

        col.addView(TextView(this).apply {
            text = "اورلی فقط داخل بازی ظاهر می‌شود. بعد از هر آپدیت بازی پچ را دوباره بزن."
            setTextColor(0x66FFFFFF.toInt()); textSize = 11f; setPadding(0, dp(18), 0, 0)
        })
    }

    private fun permRow(parent: LinearLayout, label: String, onGrant: () -> Unit): TextView {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val t = TextView(this).apply { text = label; setTextColor(Color.WHITE); textSize = 13f }
        val st = TextView(this).apply { text = "—"; textSize = 12f; setPadding(dp(8), 0, dp(8), 0) }
        r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        r.addView(st)
        r.addView(Button(this).apply { text = "دادن"; setOnClickListener { onGrant() } })
        parent.addView(r, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        return st
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val f = Environment.isExternalStorageManager()
        val o = Settings.canDrawOverlays(this)
        val v = VpnService.prepare(this) == null
        tvF.text = if (f) "داده شد" else "داده نشده"
        tvO.text = if (o) "داده شد" else "داده نشده"
        tvV.text = if (v) "داده شد" else "داده نشده"
        tvF.setTextColor(if (f) 0xFF00E5FF.toInt() else 0xFFFF5252.toInt())
        tvO.setTextColor(if (o) 0xFF00E5FF.toInt() else 0xFFFF5252.toInt())
        tvV.setTextColor(if (v) 0xFF00E5FF.toInt() else 0xFFFF5252.toInt())
        btnStart.isEnabled = f && o && v
        tvP.text = if (Prefs.patchApplied()) "پچ اعمال شده" else "پچ اعمال نشده"
    }

    private fun go() {
        Prefs.setMaster(true)
        OverlayService.start(this)
        SamVpnService.start(this)
        Toast.makeText(this, "SAM روشن شد — وارد بازی شو", Toast.LENGTH_SHORT).show()
    }

    override fun onActivityResult(r: Int, c: Int, d: Intent?) {
        super.onActivityResult(r, c, d); refresh()
    }
}
