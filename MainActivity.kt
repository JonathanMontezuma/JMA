package com.jma.montezuma.pos

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.PackageManager
import android.database.sqlite.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class CartLine(
    val id: Long,
    val name: String,
    val qty: Double,
    val price: Double,
    val tax: Double,
    val discount: Double
) {
    val gross get() = qty * price
    val discountAmount get() = gross * (discount / 100.0)
    val subtotal get() = gross - discountAmount
    val taxAmount get() = subtotal * (tax / 100.0)
    val total get() = subtotal + taxAmount
}

data class Receipt(
    val id: Long,
    val number: String,
    val seller: String,
    val customer: String,
    val email: String,
    val isAffiliate: Boolean,
    val method: String,
    val total: Double,
    val savings: Double,
    val received: Double,
    val change: Double,
    val pendingBalance: Double,
    val date: String,
    val lines: List<CartLine>
)

class PosDb(a: Activity) : SQLiteOpenHelper(a, "jma_montezuma.db", null, 7) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, salt TEXT NOT NULL, password TEXT NOT NULL, role TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)")
        d.execSQL("CREATE TABLE products(id INTEGER PRIMARY KEY, name TEXT NOT NULL, price REAL NOT NULL, stock REAL NOT NULL, weight REAL DEFAULT 0, barcode TEXT UNIQUE, tax REAL DEFAULT 0, discount REAL DEFAULT 0, active INTEGER DEFAULT 1)")
        d.execSQL("CREATE TABLE customers(id INTEGER PRIMARY KEY, cedula TEXT UNIQUE NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sales(id INTEGER PRIMARY KEY AUTOINCREMENT, number TEXT UNIQUE NOT NULL, seller TEXT NOT NULL, customer TEXT, email TEXT, total REAL NOT NULL, method TEXT NOT NULL, received REAL NOT NULL, change REAL NOT NULL, date TEXT NOT NULL, status TEXT DEFAULT 'OK')")
        d.execSQL("CREATE TABLE sale_items(id INTEGER PRIMARY KEY, sale_id INTEGER NOT NULL, product_id INTEGER, name TEXT NOT NULL, qty REAL NOT NULL, price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, line_total REAL NOT NULL)")
        d.execSQL("CREATE TABLE settings(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        d.execSQL("CREATE TABLE stock_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INTEGER NOT NULL, product_name TEXT NOT NULL, delta REAL NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sale_events(id INTEGER PRIMARY KEY AUTOINCREMENT, sale_id INTEGER NOT NULL, action TEXT NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE cash_closings(id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, date TEXT NOT NULL, expected REAL NOT NULL, counted REAL NOT NULL, difference REAL NOT NULL, note TEXT NOT NULL)")
        d.execSQL("CREATE TABLE credit_items(id INTEGER PRIMARY KEY AUTOINCREMENT, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, product_id INTEGER, product_name TEXT NOT NULL, qty REAL NOT NULL, unit_price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, total REAL NOT NULL, paid REAL NOT NULL DEFAULT 0, date TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDIENTE')")
    }

    override fun onUpgrade(d: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) {
            d.execSQL("ALTER TABLE users ADD COLUMN salt TEXT")
            d.execSQL("CREATE TABLE IF NOT EXISTS sale_items(id INTEGER PRIMARY KEY, sale_id INTEGER NOT NULL, product_id INTEGER, name TEXT NOT NULL, qty REAL NOT NULL, price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, line_total REAL NOT NULL)")
            d.execSQL("CREATE TABLE IF NOT EXISTS settings(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            d.execSQL("ALTER TABLE sales ADD COLUMN number TEXT")
            d.execSQL("ALTER TABLE sales ADD COLUMN email TEXT")
            d.execSQL("ALTER TABLE sales ADD COLUMN received REAL NOT NULL DEFAULT 0")
            d.execSQL("ALTER TABLE sales ADD COLUMN change REAL NOT NULL DEFAULT 0")
            d.execSQL("ALTER TABLE sales ADD COLUMN status TEXT DEFAULT 'OK'")
        }
        if (old < 3) d.execSQL("CREATE TABLE IF NOT EXISTS stock_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INTEGER NOT NULL, product_name TEXT NOT NULL, delta REAL NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        if (old < 4) d.execSQL("ALTER TABLE users ADD COLUMN active INTEGER NOT NULL DEFAULT 1")
        if (old < 5) d.execSQL("CREATE TABLE IF NOT EXISTS sale_events(id INTEGER PRIMARY KEY AUTOINCREMENT, sale_id INTEGER NOT NULL, action TEXT NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        if (old < 6) d.execSQL("CREATE TABLE IF NOT EXISTS cash_closings(id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, date TEXT NOT NULL, expected REAL NOT NULL, counted REAL NOT NULL, difference REAL NOT NULL, note TEXT NOT NULL)")
        if (old < 7) d.execSQL("CREATE TABLE IF NOT EXISTS credit_items(id INTEGER PRIMARY KEY AUTOINCREMENT, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, product_id INTEGER, product_name TEXT NOT NULL, qty REAL NOT NULL, unit_price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, total REAL NOT NULL, paid REAL NOT NULL DEFAULT 0, date TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDIENTE')")
    }

    private fun hash(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
    }

    fun countUsers() = readableDatabase.rawQuery("SELECT COUNT(*) FROM users", null).use { it.moveToFirst(); it.getInt(0) }

    fun createUser(u: String, p: String, role: String) {
        val minLen = if (role == "SELLER") 4 else 6
        require(u.isNotBlank() && p.length >= minLen)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.insertOrThrow("users", null, ContentValues().apply {
            put("username", u.trim())
            put("salt", salt.joinToString("") { "%02x".format(it) })
            put("password", hash(p, salt))
            put("role", role)
        })
    }

    private fun fromHex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun legacyHash(p: String) = java.security.MessageDigest.getInstance("SHA-256").digest(p.toByteArray()).joinToString("") { "%02x".format(it) }

    fun role(u: String, p: String): String? {
        val row = readableDatabase.rawQuery("SELECT id,salt,password,role,active FROM users WHERE username=?", arrayOf(u.trim())).use {
            if (!it.moveToFirst()) null else arrayOf(it.getLong(0).toString(), it.getString(1), it.getString(2), it.getString(3), it.getInt(4).toString())
        } ?: return null
        if (row[4] != "1") return null
        val valid = if (row[1] == null) legacyHash(p) == row[2] else hash(p, fromHex(row[1]!!)) == row[2]
        if (!valid) return null
        if (row[1] == null) {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            writableDatabase.update("users", ContentValues().apply {
                put("salt", salt.joinToString("") { b -> "%02x".format(b) })
                put("password", hash(p, salt))
            }, "id=?", arrayOf(row[0]))
        }
        return row[3]
    }

    fun isAdminPassword(p: String): Boolean = readableDatabase.rawQuery("SELECT username FROM users WHERE role='ADMIN' LIMIT 1", null).use {
        if (!it.moveToFirst()) false else role(it.getString(0), p) == "ADMIN"
    }

    fun addProduct(n: String, p: Double, s: Double, w: Double, b: String, t: Double, x: Double) {
        require(n.isNotBlank() && p >= 0 && s >= 0 && w >= 0 && t in 0.0..100.0 && x in 0.0..50.0)
        writableDatabase.insertOrThrow("products", null, ContentValues().apply {
            put("name", n.trim()); put("price", p); put("stock", s); put("weight", w)
            if (b.isBlank()) putNull("barcode") else put("barcode", b.trim())
            put("tax", t); put("discount", x)
        })
    }

    fun updateProduct(id: Long, name: String, price: Double, stock: Double, weight: Double, barcode: String, tax: Double, discount: Double) {
        require(name.isNotBlank() && price >= 0 && stock >= 0 && weight >= 0 && tax in 0.0..100.0 && discount in 0.0..50.0)
        writableDatabase.update("products", ContentValues().apply {
            put("name", name.trim()); put("price", price); put("stock", stock); put("weight", weight)
            if (barcode.isBlank()) putNull("barcode") else put("barcode", barcode.trim())
            put("tax", tax); put("discount", discount)
        }, "id=?", arrayOf(id.toString()))
    }

    fun deleteProduct(id: Long) { writableDatabase.execSQL("UPDATE products SET active=0 WHERE id=?", arrayOf(id)) }

    fun products(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,name,price,stock,barcode,tax,discount,weight FROM products WHERE active=1 ORDER BY name", null
    ).use { c -> buildList { while (c.moveToNext()) add(Array(8) { i -> c.getString(i) ?: "" }) } }

    fun product(id: Long, applyAffiliateDiscount: Boolean): CartLine? = readableDatabase.rawQuery(
        "SELECT id,name,price,tax,discount FROM products WHERE id=? AND active=1", arrayOf(id.toString())
    ).use {
        if (!it.moveToFirst()) null
        else CartLine(it.getLong(0), it.getString(1), 1.0, it.getDouble(2), it.getDouble(3), if (applyAffiliateDiscount) it.getDouble(4) else 0.0)
    }

    fun findProduct(q: String): Long? = readableDatabase.rawQuery(
        "SELECT id FROM products WHERE active=1 AND (barcode=? OR name LIKE ?) LIMIT 1", arrayOf(q, "%$q%")
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun addCustomer(c: String, n: String, e: String) {
        require(c.isNotBlank() && n.isNotBlank() && e.contains("@"))
        writableDatabase.insertOrThrow("customers", null, ContentValues().apply {
            put("cedula", c.trim()); put("name", n.trim()); put("email", e.trim())
        })
    }

    fun customers(): List<Array<String>> = readableDatabase.rawQuery("SELECT cedula,name,email FROM customers ORDER BY name", null).use { c ->
        buildList { while (c.moveToNext()) add(arrayOf(c.getString(0), c.getString(1), c.getString(2))) }
    }

    fun updateCustomer(oldCedula: String, cedula: String, name: String, email: String) {
        require(cedula.isNotBlank() && name.isNotBlank() && email.contains("@"))
        val d = writableDatabase; d.beginTransaction()
        try {
            d.update("customers", ContentValues().apply { put("cedula", cedula.trim()); put("name", name.trim()); put("email", email.trim()) }, "cedula=?", arrayOf(oldCedula))
            d.execSQL("UPDATE credit_items SET cedula=?, customer_name=? WHERE cedula=?", arrayOf(cedula.trim(), name.trim(), oldCedula))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun customer(c: String): Array<String>? = readableDatabase.rawQuery("SELECT name,email,cedula FROM customers WHERE cedula=?", arrayOf(c.trim())).use {
        if (it.moveToFirst()) arrayOf(it.getString(0), it.getString(1), it.getString(2)) else null
    }

    fun customerDebt(cedula: String): Double = readableDatabase.rawQuery("SELECT COALESCE(SUM(total - paid), 0) FROM credit_items WHERE cedula=? AND status='PENDIENTE'", arrayOf(cedula)).use {
        it.moveToFirst(); it.getDouble(0)
    }

    fun pendingCreditItems(cedula: String): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,product_name,qty,total,paid,date FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC", arrayOf(cedula)
    ).use { c -> buildList { while (c.moveToNext()) add(arrayOf(c.getLong(0).toString(), c.getString(1), c.getDouble(2).toString(), c.getDouble(3).toString(), c.getDouble(4).toString(), c.getString(5))) } }

    fun payCreditItems(cedula: String, customerName: String, email: String, actor: String, itemIds: List<Long>, method: String): Receipt {
        require(itemIds.isNotEmpty())
        val d = writableDatabase; d.beginTransaction()
        try {
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val paidLines = mutableListOf<CartLine>(); var paidTotal = 0.0
            for (itemId in itemIds) {
                val row = d.rawQuery("SELECT product_id,product_name,qty,total,paid FROM credit_items WHERE id=? AND cedula=? AND status='PENDIENTE'", arrayOf(itemId.toString(), cedula)).use {
                    if (!it.moveToFirst()) null else arrayOf(it.getLong(0).toString(), it.getString(1), it.getDouble(2).toString(), it.getDouble(3).toString(), it.getDouble(4).toString())
                } ?: continue
                val rem = (row[3].toDouble() - row[4].toDouble()).coerceAtLeast(0.0)
                if (rem <= 0.0) continue
                d.execSQL("UPDATE credit_items SET paid=?, status='PAGADO' WHERE id=?", arrayOf(row[3].toDouble(), itemId))
                paidTotal += rem
                paidLines.add(CartLine(row[0].toLong(), "${row[1]} (Abono)", row[2].toDouble(), rem, 0.0, 0.0))
            }
            val pendingAfter = customerDebt(cedula)
            val number = "ABN-${SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())}"
            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", actor); put("customer", customerName); put("email", email)
                put("total", paidTotal); put("method", "ABONO_$method"); put("received", paidTotal); put("change", 0.0); put("date", now); put("status", "OK")
            })
            d.setTransactionSuccessful()
            return Receipt(id, number, actor, customerName, email, false, "ABONO $method", paidTotal, 0.0, paidTotal, 0.0, pendingAfter, now, paidLines)
        } finally { d.endTransaction() }
    }

    fun saveSale(seller: String, cedula: String?, customer: String?, email: String?, cart: List<CartLine>, method: String, received: Double, change: Double): Receipt {
        val d = writableDatabase; d.beginTransaction()
        try {
            if (method == "CREDITO") require(!cedula.isNullOrBlank() && !customer.isNullOrBlank())
            for (line in cart) {
                val stock = d.rawQuery("SELECT stock FROM products WHERE id=?", arrayOf(line.id.toString())).use { if (it.moveToFirst()) it.getDouble(0) else -1.0 }
                require(stock >= line.qty) { "Existencia insuficiente: ${line.name}" }
            }
            val total = cart.sumOf { it.total }
            val savings = if (customer != null) cart.sumOf { it.discountAmount } else 0.0
            val ts = System.currentTimeMillis()
            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))
            val dayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
            val countToday = d.rawQuery("SELECT COUNT(*) FROM sales WHERE date LIKE ?", arrayOf("$dayStr%")).use { it.moveToFirst(); it.getInt(0) } + 1
            val number = "JMA-${SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))}-${countToday.toString().padStart(4, '0')}"
            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", seller); put("customer", customer); put("email", email)
                put("total", total); put("method", method); put("received", received); put("change", change); put("date", dateStr)
            })
            cart.forEach { line ->
                d.insertOrThrow("sale_items", null, ContentValues().apply {
                    put("sale_id", id); put("product_id", line.id); put("name", line.name); put("qty", line.qty)
                    put("price", line.price); put("tax", line.tax); put("discount", line.discount); put("line_total", line.total)
                })
                d.execSQL("UPDATE products SET stock=stock-? WHERE id=?", arrayOf(line.qty, line.id))
                if (method == "CREDITO" && cedula != null && customer != null) {
                    d.insertOrThrow("credit_items", null, ContentValues().apply {
                        put("cedula", cedula); put("customer_name", customer); put("product_id", line.id); put("product_name", line.name)
                        put("qty", line.qty); put("unit_price", line.price); put("tax", line.tax); put("discount", line.discount)
                        put("total", line.total); put("paid", 0.0); put("date", dateStr); put("status", "PENDIENTE")
                    })
                }
            }
            val pending = if (cedula != null) customerDebt(cedula) else 0.0
            d.setTransactionSuccessful()
            return Receipt(id, number, seller, customer ?: "Consumidor final", email ?: "", customer != null, method, total, savings, received, change, pending, dateStr, cart.toList())
        } finally { d.endTransaction() }
    }

    fun todayStats(): Pair<Int, Double> {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date LIKE ?", arrayOf("$today%")).use {
            it.moveToFirst(); Pair(it.getInt(0), it.getDouble(1))
        }
    }

    fun activeProductsCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM products WHERE active=1", null).use { it.moveToFirst(); it.getInt(0) }
    fun customersCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM customers", null).use { it.moveToFirst(); it.getInt(0) }

    fun saleRecords(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,number,date,seller,total,method,status FROM sales ORDER BY id DESC LIMIT 100", null).use { c ->
        buildList { while (c.moveToNext()) add(Array(7) { i -> c.getString(i) ?: "" }) }
    }

    fun reverseSale(id: Long, action: String, reason: String, actor: String) {
        require(action == "ANULADA" || action == "DEVUELTA")
        require(reason.isNotBlank())
        val d = writableDatabase; d.beginTransaction()
        try {
            val status = d.rawQuery("SELECT status FROM sales WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getString(0) else null }
            require(status == "OK")
            val items = d.rawQuery("SELECT product_id,name,qty FROM sale_items WHERE sale_id=?", arrayOf(id.toString())).use { c ->
                buildList { while (c.moveToNext()) add(Triple(if (c.isNull(0)) -1L else c.getLong(0), c.getString(1), c.getDouble(2))) }
            }
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            items.forEach { item ->
                if (item.first > 0) {
                    d.execSQL("UPDATE products SET stock=stock+? WHERE id=?", arrayOf(item.third, item.first))
                    d.insert("stock_movements", null, ContentValues().apply {
                        put("product_id", item.first); put("product_name", item.second); put("delta", item.third)
                        put("reason", "$action: $reason"); put("actor", actor); put("date", date)
                    })
                }
            }
            d.execSQL("UPDATE sales SET status=? WHERE id=?", arrayOf(action, id))
            d.insertOrThrow("sale_events", null, ContentValues().apply { put("sale_id", id); put("action", action); put("reason", reason.trim()); put("actor", actor); put("date", date) })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun setting(k: String, default: String = "") = readableDatabase.rawQuery("SELECT v FROM settings WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else default }
    fun setSetting(k: String, v: String) = writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)

    fun reportForDates(from: String, to: String): String {
        require(from.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && to.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && from <= to)
        val start = "$from 00:00:00"; val end = "$to 23:59:59"; val d = readableDatabase
        val totals = d.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ?", arrayOf(start, end)).use { it.moveToFirst(); Pair(it.getInt(0), it.getDouble(1)) }
        val methods = d.rawQuery("SELECT method,COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ? GROUP BY method ORDER BY method", arrayOf(start, end)).use { c -> buildList { while (c.moveToNext()) add("${c.getString(0)}: ${c.getInt(1)} · ${money(c.getDouble(2))}") } }
        return "PERÍODO: $from al $to\nVentas: ${totals.first} · Total: ${money(totals.second)}\n${methods.joinToString("\n").ifBlank { "Sin ventas" }}"
    }

    fun cashExpected(): Double {
        val last = readableDatabase.rawQuery("SELECT date FROM cash_closings ORDER BY id DESC LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else "" }
        return readableDatabase.rawQuery("SELECT COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND method IN ('EFECTIVO','ABONO_EFECTIVO') AND date>?", arrayOf(last)).use { it.moveToFirst(); it.getDouble(0) }
    }

    fun saveCashClosing(actor: String, counted: Double, note: String): String {
        require(counted >= 0)
        val expected = cashExpected(); val diff = counted - expected
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        writableDatabase.insertOrThrow("cash_closings", null, ContentValues().apply { put("actor", actor); put("date", date); put("expected", expected); put("counted", counted); put("difference", diff); put("note", note.trim()) })
        return "Esperado: ${money(expected)} · Contado: ${money(counted)} · Diferencia: ${money(diff)}"
    }
}

private fun money(v: Double) = "USD " + String.format(Locale.US, "%.2f", v)

class MainActivity : Activity() {
    private lateinit var db: PosDb
    private val red = Color.rgb(200, 16, 46)
    private val bgGray = Color.rgb(244, 245, 247)
    private val ink = Color.rgb(24, 27, 32)
    private val muted = Color.rgb(107, 114, 128)
    private val reqCameraCode = 1001
    private var username = ""
    private var role = ""
    private var activeTab = "Inicio"
    private val cart = mutableListOf<CartLine>()
    private var selectedCustomer: Array<String>? = null
    private var selectedCedula: String? = null
    private var scanPurpose = ""
    private var productBarcodeField: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        db = PosDb(this)
        if (db.countUsers() == 0) firstAdmin() else login()
    }

    private fun roundBg(color: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1f), stroke)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun msg(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun logoBitmap(): Bitmap? = try {
        assets.open("jma_montezuma_logo.png").use { BitmapFactory.decodeStream(it) }
    } catch (_: Exception) { null }

    /**
     * Reserva exactamente el alto de la barra de estado y navegación sin que el
     * contenido o el header rojo se monten sobre hora/batería.
     */
    private fun bindSafeInsets(container: LinearLayout, topBar: View, bottomBar: View? = null) {
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val topParams = topBar.layoutParams
            topParams.height = sb.top
            topBar.layoutParams = topParams

            if (bottomBar != null) {
                bottomBar.setPadding(sb.left, dp(6f), sb.right, maxOf(nb.bottom, dp(10f)))
            } else {
                container.setPadding(sb.left, 0, sb.right, nb.bottom)
            }
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun authShell(title: String, isFirst: Boolean) {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(red); layoutParams = ViewGroup.LayoutParams(-1, -1) }
        val statusBar = View(this).apply { setBackgroundColor(red); layoutParams = LinearLayout.LayoutParams(-1, dp(24f)) }
        outer.addView(statusBar)

        val sc = ScrollView(this).apply { layoutParams = ViewGroup.LayoutParams(-1, -1) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(28f)) }
        sc.addView(col); outer.addView(sc); setContentView(outer)
        bindSafeInsets(outer, statusBar)

        val iv = ImageView(this).apply {
            val bmp = logoBitmap()
            if (bmp != null) setImageBitmap(bmp) else setImageResource(android.R.drawable.ic_menu_gallery)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(130f), dp(130f)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }
        col.addView(iv)
        col.addView(TextView(this).apply {
            text = "JMA MONTEZUMA"
            textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(6f), 0, dp(12f))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 24f); setPadding(dp(18f), dp(20f), dp(18f), dp(20f))
        }
        card.addView(TextView(this).apply { text = title; textSize = 22f; gravity = Gravity.CENTER; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(14f)) })

        val u = EditText(this).apply { hint = "Usuario / PIN"; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        val p = EditText(this).apply { hint = "Contraseña"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        card.addView(u)
        card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(8f)) })
        card.addView(p)

        u.showSoftInputOnFocus = false; u.inputType = InputType.TYPE_NULL
        val keys = listOf("1","2","3","4","5","6","7","8","9","BORRAR","0","⌫")
        for (r in 0 until 4) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            for (c in 0 until 3) {
                val k = keys[r * 3 + c]
                row.addView(Button(this).apply {
                    text = k; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { if (c > 0) leftMargin = dp(8f) }
                    setOnClickListener {
                        when (k) {
                            "BORRAR" -> u.setText("")
                            "⌫" -> if (u.text.isNotEmpty()) u.setText(u.text.dropLast(1))
                            else -> if (u.text.length < 8) u.setText(u.text.toString() + k)
                        }
                    }
                })
            }
            card.addView(row)
        }

        card.addView(Button(this).apply {
            text = "CONTINUAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            background = roundBg(red, 12f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) }
            setOnClickListener {
                try {
                    if (isFirst) {
                        db.createUser(u.text.toString(), p.text.toString(), "ADMIN")
                        msg("Administrador creado"); login()
                    } else {
                        val r = db.role(u.text.toString(), p.text.toString())
                        if (r == null) msg("Credenciales incorrectas")
                        else { username = u.text.toString().trim(); role = r; activeTab = "Inicio"; renderApp() }
                    }
                } catch (_: Exception) { msg("Revise usuario y contraseña") }
            }
        })
        col.addView(card)
    }

    private fun firstAdmin() = authShell("Configurar administrador", true)
    private fun login() = authShell("Iniciar sesión", false)

    private fun renderApp() {
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bgGray); layoutParams = ViewGroup.LayoutParams(-1, -1) }

        val statusBar = View(this).apply { setBackgroundColor(red); layoutParams = LinearLayout.LayoutParams(-1, dp(24f)) }
        shell.addView(statusBar)

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(red); setPadding(dp(14f), dp(10f), dp(14f), dp(12f)); gravity = Gravity.CENTER_VERTICAL }
        val leftHdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val bmp = logoBitmap()
        if (bmp != null) {
            titleRow.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(8f) } })
        }
        titleRow.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 17f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        leftHdr.addView(titleRow)
        leftHdr.addView(TextView(this).apply { text = db.setting("business_name", "JMA Montezuma"); textSize = 12f; setTextColor(Color.rgb(255, 225, 229)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        header.addView(leftHdr)

        val rightHdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        rightHdr.addView(TextView(this).apply { text = "$username · $role"; textSize = 11f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        rightHdr.addView(Button(this).apply {
            text = "Cerrar sesión"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE)
            background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 190, 200))
            layoutParams = LinearLayout.LayoutParams(-2, dp(34f)).apply { topMargin = dp(4f) }
            setOnClickListener { cart.clear(); selectedCustomer = null; selectedCedula = null; login() }
        })
        header.addView(rightHdr)
        shell.addView(header)

        val tabs = listOf("Inicio", "Ventas", "Artículos", "Clientes", "Informes", "Más")
        val tabSc = HorizontalScrollView(this).apply { setBackgroundColor(Color.WHITE); isHorizontalScrollBarEnabled = false }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8f), 0, dp(8f), 0) }
        tabs.forEach { t ->
            val selected = t == activeTab
            val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12f), dp(12f), dp(12f), 0) }
            wrap.addView(TextView(this).apply { text = t; textSize = 14f; setTextColor(if (selected) red else muted); setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL) })
            wrap.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(3f)).apply { topMargin = dp(8f) }; setBackgroundColor(if (selected) red else Color.TRANSPARENT) })
            wrap.setOnClickListener { activeTab = t; renderApp() }
            tabRow.addView(wrap)
        }
        tabSc.addView(tabRow)
        shell.addView(tabSc)

        val bodySc = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14f), dp(14f), dp(14f), dp(24f)) }
        bodySc.addView(body); shell.addView(bodySc)

        val footer = TextView(this).apply { text = "JMA Montezuma · Sistema local"; textSize = 11f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(0, dp(6f), 0, dp(10f)) }
        shell.addView(footer)

        when (activeTab) {
            "Inicio" -> renderHomeTab(body)
            "Ventas" -> renderSalesTab(body)
            "Artículos" -> renderProductsTab(body)
            "Clientes" -> renderCustomersTab(body)
            "Informes" -> renderReportsTab(body)
            else -> renderMoreTab(body)
        }

        setContentView(shell)
        bindSafeInsets(shell, statusBar, footer)
    }

    private fun statCard(parent: LinearLayout, label: String, value: String) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f, Color.rgb(230, 232, 236))
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) }
        }
        c.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(muted) })
        c.addView(TextView(this).apply { text = value; textSize = 24f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(4f), 0, 0) })
        parent.addView(c)
    }

    private fun renderHomeTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12f) } }
        top.addView(TextView(this).apply { text = "Panel principal"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(TextView(this).apply { text = "JMA Montezuma"; textSize = 12f; setTextColor(muted); background = roundBg(Color.WHITE, 12f); setPadding(dp(10f), dp(4f), dp(10f), dp(4f)) })
        body.addView(top)

        val (tx, sum) = db.todayStats()
        statCard(body, "Ventas de hoy", money(sum))
        statCard(body, "Transacciones", tx.toString())
        statCard(body, "Productos activos", db.activeProductsCount().toString())
        statCard(body, "Clientes registrados", db.customersCount().toString())

        val qa = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f, Color.rgb(230, 232, 236)); setPadding(dp(16f), dp(14f), dp(16f), dp(16f)) }
        qa.addView(TextView(this).apply { text = "Accesos rápidos"; textSize = 16f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(10f)) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply { text = "Nueva venta"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(red, 10f); setOnClickListener { activeTab = "Ventas"; renderApp() } })
        row.addView(Button(this).apply { text = "Agregar producto"; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8f) }; setOnClickListener { adminGate { showProductDialog(null) } } })
        qa.addView(row)
        qa.addView(Button(this).apply { text = "Registrar cliente"; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8f) }; setOnClickListener { showCustomerDialog(null) } })
        body.addView(qa)
    }

    private fun renderSalesTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
        top.addView(TextView(this).apply { text = "Nueva venta"; textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply { text = "Escanear producto"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f); setOnClickListener { startBarcodeScan("SALE") } })
        body.addView(top)

        val split = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(0, -2, 0.44f).apply { rightMargin = dp(8f) } }
        val q = EditText(this).apply { hint = "Buscar"; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); imeOptions = EditorInfo.IME_ACTION_DONE }
        left.addView(q)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fillProducts(filter: String) {
            listBox.removeAllViews()
            db.products().filter { filter.isBlank() || it[1].contains(filter, true) || it[4].contains(filter, true) }.forEach { p ->
                val item = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10f), 0, dp(10f)) }
                item.addView(TextView(this).apply { text = p[1]; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
                item.addView(TextView(this).apply { text = "${money(p[2].toDouble())} · Stock ${p[3]}"; textSize = 12f; setTextColor(muted) })
                item.addView(Button(this).apply {
                    text = "Agregar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(red, 8f)
                    layoutParams = LinearLayout.LayoutParams(-1, dp(36f)).apply { topMargin = dp(4f) }
                    setOnClickListener { addToCart(p[0].toLong()) }
                })
                listBox.addView(item)
            }
        }
        fillProducts("")
        q.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { fillProducts(s.toString()) }
            override fun afterTextChanged(s: Editable?) {}
        })
        left.addView(listBox)
        split.addView(left)

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); layoutParams = LinearLayout.LayoutParams(0, -2, 0.56f) }
        right.addView(TextView(this).apply { text = "Carrito"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })

        val custInput = EditText(this).apply { hint = "Cédula afiliado (opcional)"; setText(selectedCedula ?: ""); setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)) }
        right.addView(custInput)
        right.addView(Button(this).apply {
            text = if (selectedCustomer == null) "Consumidor Final · Aplicar cédula" else "Afiliado: ${selectedCustomer!![0]}"
            isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 8f)
            setOnClickListener {
                val found = db.customer(custInput.text.toString())
                selectedCustomer = found; selectedCedula = found?.get(2); cart.clear()
                msg(if (found == null) "Consumidor Final" else "Afiliado: ${found[0]}")
                renderApp()
            }
        })

        if (cart.isEmpty()) right.addView(TextView(this).apply { text = "Carrito vacío"; setTextColor(muted); setPadding(0, dp(10f), 0, dp(10f)) })
        cart.forEachIndexed { idx, line ->
            right.addView(Button(this).apply { text = "Quitar ${line.name} x${line.qty} (${money(line.total)})"; isAllCaps = false; setOnClickListener { cart.removeAt(idx); renderApp() } })
        }

        val sub = cart.sumOf { it.subtotal }; val tax = cart.sumOf { it.taxAmount }; val tot = cart.sumOf { it.total }
        right.addView(TextView(this).apply { text = "Subtotal: ${money(sub)}\nITBMS: ${money(tax)}"; setTextColor(ink); setPadding(0, dp(8f), 0, dp(4f)) })
        right.addView(TextView(this).apply { text = "Total: ${money(tot)}"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })

        val methods = arrayOf("EFECTIVO", "YAPPY", "CREDITO")
        var methodIdx = 0
        val methodBtn = Button(this).apply { text = "Método: ${methods[0]}"; isAllCaps = false; setOnClickListener { methodIdx = (methodIdx + 1) % methods.size; text = "Método: ${methods[methodIdx]}" } }
        right.addView(methodBtn)

        val got = EditText(this).apply { hint = "Recibido"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)) }
        val changeTv = TextView(this).apply { text = "Cambio: ${money(0.0)}"; setTextColor(muted); setPadding(0, dp(6f), 0, dp(8f)) }
        got.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val v = s.toString().toDoubleOrNull() ?: 0.0
                changeTv.text = "Cambio: ${money((v - tot).coerceAtLeast(0.0))}"
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        right.addView(got); right.addView(changeTv)

        right.addView(Button(this).apply {
            text = "COBRAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(red, 10f)
            setOnClickListener {
                if (cart.isEmpty()) { msg("Carrito vacío"); return@setOnClickListener }
                val m = methods[methodIdx]
                val rec = if (m == "EFECTIVO") (got.text.toString().toDoubleOrNull() ?: -1.0) else tot
                if (m == "EFECTIVO" && rec < tot) { msg("Monto insuficiente"); return@setOnClickListener }
                try {
                    val r = db.saveSale(username, selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1), cart.toList(), m, rec, (rec - tot).coerceAtLeast(0.0))
                    cart.clear(); showReceiptDialog(r); renderApp()
                } catch (e: Exception) { msg(e.message ?: "Error al cobrar") }
            }
        })
        split.addView(right); body.addView(split)
    }

    private fun renderProductsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Artículos e inventario"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f); bottomMargin = dp(8f) } }
        btns.addView(Button(this).apply { text = "Escanear"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f); setOnClickListener { startBarcodeScan("PRODUCT") } })
        btns.addView(Button(this).apply { text = "Agregar producto"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(red, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8f) }; setOnClickListener { adminGate { showProductDialog(null) } } })
        body.addView(btns)

        val search = EditText(this).apply { hint = "Buscar por nombre o código de barras"; setTextColor(ink); setHintTextColor(muted); background = roundBg(Color.WHITE, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        body.addView(search)

        val table = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        fun fill(filter: String) {
            table.removeAllViews()
            db.products().filter { filter.isBlank() || it[1].contains(filter, true) || it[4].contains(filter, true) }.forEach { p ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
                row.addView(TextView(this).apply { text = "${p[1]}\n${p[4]} · ${p[7]}"; textSize = 13f; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
                row.addView(TextView(this).apply { text = "${money(p[2].toDouble())}\nStock ${p[3]}"; textSize = 12f; setTextColor(muted); setPadding(dp(6f), 0, dp(6f), 0) })
                row.addView(Button(this).apply { text = "Editar"; isAllCaps = false; setOnClickListener { adminGate { showProductDialog(p) } } })
                row.addView(Button(this).apply { text = "Eliminar"; isAllCaps = false; setTextColor(red); setOnClickListener { adminGate { db.deleteProduct(p[0].toLong()); renderApp() } } })
                table.addView(row)
            }
        }
        fill("")
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { fill(s.toString()) }
            override fun afterTextChanged(s: Editable?) {}
        })
        body.addView(table)
    }

    private fun showProductDialog(existing: Array<String>?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val name = EditText(this).apply { hint = "Nombre del producto"; setText(existing?.get(1) ?: "") }
        val price = EditText(this).apply { hint = "Precio"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(2) ?: "") }
        val stock = EditText(this).apply { hint = "Stock inicial / actual"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(3) ?: "") }
        val weight = EditText(this).apply { hint = "Peso neto (texto libre)"; setText(existing?.get(7) ?: "") }
        val barcode = EditText(this).apply { hint = "Código de barras"; setText(existing?.get(4) ?: "") }
        productBarcodeField = barcode
        val tax = EditText(this).apply { hint = "ITBMS (%) opcional"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(5) ?: "0") }
        val disc = EditText(this).apply { hint = "Descuento afiliado (%)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(6) ?: "0") }
        listOf(name, price, stock, weight, barcode, tax, disc).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Agregar producto" else "Editar producto").setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    val wVal = weight.text.toString().replace(Regex("[^0-9.]"), "").ifBlank { "0" }.toDouble()
                    if (existing == null) db.addProduct(name.text.toString(), price.text.toString().toDouble(), stock.text.toString().toDouble(), wVal, barcode.text.toString(), tax.text.toString().ifBlank { "0" }.toDouble(), disc.text.toString().ifBlank { "0" }.toDouble())
                    else db.updateProduct(existing[0].toLong(), name.text.toString(), price.text.toString().toDouble(), stock.text.toString().toDouble(), wVal, barcode.text.toString(), tax.text.toString().ifBlank { "0" }.toDouble(), disc.text.toString().ifBlank { "0" }.toDouble())
                    msg("Guardado"); renderApp()
                } catch (_: Exception) { msg("Revise los datos del producto") }
            }.show()
    }

    private fun renderCustomersTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
        top.addView(TextView(this).apply { text = "Clientes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply { text = "Registrar cliente"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(red, 10f); setOnClickListener { showCustomerDialog(null) } })
        body.addView(top)

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        db.customers().forEach { c ->
            val debt = db.customerDebt(c[0])
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
            row.addView(TextView(this).apply { text = "${c[0]} · ${c[1]}\n${c[2]} · Adeudo ${money(debt)}"; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            row.addView(Button(this).apply { text = "Editar"; isAllCaps = false; setOnClickListener { showCustomerDialog(c) } })
            row.addView(Button(this).apply { text = "Crédito"; isAllCaps = false; setOnClickListener { showCreditDialog(c) } })
            card.addView(row)
        }
        body.addView(card)
    }

    private fun showCustomerDialog(existing: Array<String>?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val ced = EditText(this).apply { hint = "Cédula / ID"; setText(existing?.get(0) ?: "") }
        val name = EditText(this).apply { hint = "Nombre y apellido"; setText(existing?.get(1) ?: "") }
        val mail = EditText(this).apply { hint = "Correo electrónico"; setText(existing?.get(2) ?: "") }
        listOf(ced, name, mail).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Registrar cliente" else "Actualizar cliente").setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    if (existing == null) db.addCustomer(ced.text.toString(), name.text.toString(), mail.text.toString())
                    else db.updateCustomer(existing[0], ced.text.toString(), name.text.toString(), mail.text.toString())
                    msg("Cliente guardado"); renderApp()
                } catch (_: Exception) { msg("Datos inválidos") }
            }.show()
    }

    private fun showCreditDialog(cust: Array<String>) {
        val items = db.pendingCreditItems(cust[0])
        if (items.isEmpty()) { msg("Sin adeudo pendiente"); return }
        val selected = mutableSetOf<Long>()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        items.forEach { it ->
            val id = it[0].toLong(); val rem = it[3].toDouble() - it[4].toDouble()
            box.addView(CheckBox(this).apply { text = "${it[1]} (${money(rem)})"; setOnCheckedChangeListener { _, ch -> if (ch) selected.add(id) else selected.remove(id) } })
        }
        AlertDialog.Builder(this).setTitle("Abonar crédito · ${cust[1]}").setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Efectivo") { _, _ -> if (selected.isNotEmpty()) { showReceiptDialog(db.payCreditItems(cust[0], cust[1], cust[2], username, selected.toList(), "EFECTIVO")); renderApp() } }
            .setNeutralButton("Yappy") { _, _ -> if (selected.isNotEmpty()) { showReceiptDialog(db.payCreditItems(cust[0], cust[1], cust[2], username, selected.toList(), "YAPPY")); renderApp() } }.show()
    }

    private fun renderReportsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Informes y comprobantes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val from = EditText(this).apply { setText(today); background = roundBg(Color.WHITE, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val to = EditText(this).apply { setText(today); background = roundBg(Color.WHITE, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val out = TextView(this).apply { setTextColor(ink); setPadding(0, dp(10f), 0, dp(10f)) }
        body.addView(from); body.addView(to)
        body.addView(Button(this).apply { text = "Generar informe"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(red, 10f); setOnClickListener { out.text = db.reportForDates(from.text.toString(), to.text.toString()) } })
        body.addView(out)
        db.saleRecords().forEach { s ->
            body.addView(Button(this).apply {
                text = "${s[1]} · ${s[2]} · ${money(s[4].toDouble())} · ${s[5]} · ${s[6]}"; isAllCaps = false
                setOnClickListener {
                    if (s[6] != "OK") return@setOnClickListener
                    val reason = EditText(this@MainActivity).apply { hint = "Motivo" }
                    AlertDialog.Builder(this@MainActivity).setTitle("Anular ${s[1]}").setView(reason).setPositiveButton("Anular") { _, _ ->
                        adminGate { db.reverseSale(s[0].toLong(), "ANULADA", reason.text.toString(), username); renderApp() }
                    }.show()
                }
            })
        }
    }

    private fun renderMoreTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Configuración del negocio"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        fun cfgField(hint: String, key: String, def: String = "") = EditText(this).apply {
            this.hint = hint; setText(db.setting(key, def)); setTextColor(ink); setHintTextColor(muted)
            background = roundBg(Color.WHITE, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }
        }
        val bName = cfgField("Nombre comercial", "business_name", "JMA Montezuma")
        val bAddr = cfgField("Dirección", "business_address")
        val bPhone = cfgField("Teléfono", "business_phone")
        val bMail = cfgField("Correo", "business_email")
        val bCurr = cfgField("Moneda", "currency_symbol", "USD")
        val bYappy = cfgField("Número Yappy", "yappy_number")
        val rTitle = cfgField("Título del recibo", "receipt_title", "FACTURA")
        val rFooter = cfgField("Nota de agradecimiento", "receipt_footer", "Gracias por su compra")
        listOf(bName, bAddr, bPhone, bMail, bCurr, bYappy, rTitle, rFooter).forEach { body.addView(it) }

        body.addView(Button(this).apply {
            text = "Guardar configuración del negocio"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(red, 10f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) }
            setOnClickListener {
                db.setSetting("business_name", bName.text.toString()); db.setSetting("business_address", bAddr.text.toString())
                db.setSetting("business_phone", bPhone.text.toString()); db.setSetting("business_email", bMail.text.toString())
                db.setSetting("currency_symbol", bCurr.text.toString()); db.setSetting("yappy_number", bYappy.text.toString())
                db.setSetting("receipt_title", rTitle.text.toString()); db.setSetting("receipt_footer", rFooter.text.toString())
                msg("Configuración guardada"); renderApp()
            }
        })

        body.addView(Button(this).apply {
            text = "Cierre y arqueo de caja"; isAllCaps = false; setOnClickListener {
                val c = EditText(this@MainActivity).apply { hint = "Efectivo contado"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
                AlertDialog.Builder(this@MainActivity).setTitle("Esperado: ${money(db.cashExpected())}").setView(c)
                    .setPositiveButton("Guardar") { _, _ -> msg(db.saveCashClosing(username, c.text.toString().toDoubleOrNull() ?: 0.0, "")) }.show()
            }
        })
        body.addView(Button(this).apply {
            text = "Impresora Bluetooth 58 mm"; isAllCaps = false; setOnClickListener {
                val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
                val list = try { ad?.bondedDevices?.map { "${it.name ?: "BT"} (${it.address})" }?.toTypedArray() ?: emptyArray() } catch (_: SecurityException) { emptyArray() }
                AlertDialog.Builder(this@MainActivity).setTitle("Impresoras").setItems(list) { _, i ->
                    val addr = list[i].substringAfter("(").substringBefore(")")
                    db.setSetting("bt_printer_address", addr); msg("Guardada: $addr")
                }.setNegativeButton("Cerrar", null).show()
            }
        })
        body.addView(Button(this).apply {
            text = "Registrar vendedor (4 dígitos)"; isAllCaps = false; setOnClickListener {
                adminGate {
                    val u = EditText(this@MainActivity).apply { hint = "Usuario 4 dígitos"; inputType = InputType.TYPE_CLASS_NUMBER }
                    val p = EditText(this@MainActivity).apply { hint = "PIN 4 dígitos"; inputType = InputType.TYPE_CLASS_NUMBER }
                    val box = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; addView(u); addView(p) }
                    AlertDialog.Builder(this@MainActivity).setTitle("Nuevo vendedor").setView(box).setPositiveButton("Crear") { _, _ ->
                        try { db.createUser(u.text.toString(), p.text.toString(), "SELLER"); msg("Vendedor creado") } catch (_: Exception) { msg("Revise 4 dígitos") }
                    }.show()
                }
            }
        })
    }

    private fun addToCart(id: Long) {
        val line = db.product(id, selectedCustomer != null) ?: return
        val i = cart.indexOfFirst { it.id == id }
        if (i >= 0) cart[i] = cart[i].copy(qty = cart[i].qty + 1.0) else cart.add(line)
        renderApp()
    }

    private fun showReceiptDialog(r: Receipt) {
        val file = makePdf(r)
        val txt = "${r.number} · ${r.method}\nCliente: ${r.customer}\nTotal: ${money(r.total)}\nSaldo: ${money(r.pendingBalance)}"
        AlertDialog.Builder(this).setTitle("Comprobante").setMessage(txt)
            .setPositiveButton("Compartir PDF") { _, _ -> sharePdf(file, r.email, r) }
            .setNegativeButton("Cerrar", null).show()
    }

    private fun makePdf(r: Receipt): File {
        val f = File(File(filesDir, "receipts").apply { mkdirs() }, "${r.number}.pdf")
        val pdf = PdfDocument(); val page = pdf.startPage(PdfDocument.PageInfo.Builder(420, 740, 1).create())
        val paint = Paint().apply { color = Color.BLACK; textSize = 13f }
        var y = 40
        fun l(s: String) { page.canvas.drawText(s, 20f, y.toFloat(), paint); y += 22 }
        l(db.setting("receipt_title", "FACTURA") + " · " + db.setting("business_name", "JMA MONTEZUMA"))
        l("No: ${r.number} · ${r.date}")
        r.lines.forEach { l("${it.name} x${it.qty} -> ${money(it.total)}") }
        l("TOTAL: ${money(r.total)}")
        l(db.setting("receipt_footer", "Gracias por su compra"))
        pdf.finishPage(page); FileOutputStream(f).use { pdf.writeTo(it) }; pdf.close()
        return f
    }

    private fun sharePdf(file: File, email: String, r: Receipt) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"; putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Comprobante ${r.number}")
            if (email.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartir comprobante"))
    }

    private fun adminGate(next: () -> Unit) {
        if (role == "ADMIN") { next(); return }
        val p = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        AlertDialog.Builder(this).setTitle("PIN/Clave ADMIN").setView(p).setPositiveButton("OK") { _, _ ->
            if (db.isAdminPassword(p.text.toString())) next() else msg("Denegado")
        }.show()
    }

    private fun startBarcodeScan(purpose: String) {
        scanPurpose = purpose
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), reqCameraCode); return
        }
        launchZx()
    }

    private fun launchZx() {
        try {
            com.google.zxing.integration.android.IntentIntegrator(this).apply {
                setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.ALL_CODE_TYPES)
                setBeepEnabled(true); setOrientationLocked(false); initiateScan()
            }
        } catch (e: Exception) { msg("Cámara: ${e.message}") }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqCameraCode && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) launchZx()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val res = com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (res != null) {
            val code = res.contents.orEmpty()
            if (code.isNotBlank()) {
                if (scanPurpose == "PRODUCT") { productBarcodeField?.setText(code); msg("Código: $code") }
                else if (scanPurpose == "SALE") { db.findProduct(code)?.let { addToCart(it) } ?: msg("No encontrado: $code") }
            }
            scanPurpose = ""; return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }
}
