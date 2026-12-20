package com.jma.montezuma.pos

import android.Manifest
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.PackageManager
import android.database.sqlite.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
        val cleanUser = u.trim()
        val cleanPin = p.trim()
        require(cleanUser.matches(Regex("\\d{4}")))
        require(cleanPin.matches(Regex("\\d{4}")))
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.insertOrThrow("users", null, ContentValues().apply {
            put("username", cleanUser)
            put("salt", salt.joinToString("") { "%02x".format(it) })
            put("password", hash(cleanPin, salt))
            put("role", role)
            put("active", 1)
        })
    }

    fun sellers(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,username,role,active FROM users WHERE role='SELLER' ORDER BY id DESC", null
    ).use { c -> buildList { while (c.moveToNext()) add(arrayOf(c.getLong(0).toString(), c.getString(1), c.getString(2), c.getInt(3).toString())) } }

    fun setUserActive(id: Long, active: Boolean) {
        writableDatabase.update("users", ContentValues().apply { put("active", if (active) 1 else 0) }, "id=?", arrayOf(id.toString()))
    }

    fun deleteUser(id: Long) {
        writableDatabase.delete("users", "id=? AND role='SELLER'", arrayOf(id.toString()))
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

    fun deleteCustomer(cedula: String) {
        writableDatabase.delete("customers", "cedula=?", arrayOf(cedula))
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
            return Receipt(id, number, actor, customerName, email, true, "ABONO $method", paidTotal, 0.0, paidTotal, 0.0, pendingAfter, now, paidLines)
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
            val isAffiliate = customer != null
            val linesApplied = cart.map { if (isAffiliate) it else it.copy(discount = 0.0) }
            val total = linesApplied.sumOf { it.total }
            val savings = if (isAffiliate) linesApplied.sumOf { it.discountAmount } else 0.0
            val ts = System.currentTimeMillis()
            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))
            val dayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
            val countToday = d.rawQuery("SELECT COUNT(*) FROM sales WHERE date LIKE ?", arrayOf("$dayStr%")).use { it.moveToFirst(); it.getInt(0) } + 1
            val number = "JMA-${SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))}-${countToday.toString().padStart(4, '0')}"
            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", seller); put("customer", customer); put("email", email)
                put("total", total); put("method", method); put("received", received); put("change", change); put("date", dateStr)
            })
            linesApplied.forEach { line ->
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
            return Receipt(id, number, seller, customer ?: "Consumidor final", email ?: "", isAffiliate, method, total, savings, received, change, pending, dateStr, linesApplied)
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
    private val reqReceiptLogoCode = 2002
    private val reqRestoreJsonCode = 2003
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

    private fun firstAdmin() = authShell("Configurar administrador", true)
    private fun login() = authShell("Iniciar sesión", false)

    private fun roundBg(color: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1.5f), stroke)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun msg(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun logoBitmap(): Bitmap? {
        for (name in listOf("jma_montezuma_logo.png", "icon.png", "logo.png")) {
            try { assets.open(name).use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        }
        for (resName in listOf("jma_montezuma_logo", "ic_launcher")) {
            val id = resources.getIdentifier(resName, "drawable", packageName).takeIf { it != 0 }
                ?: resources.getIdentifier(resName, "mipmap", packageName).takeIf { it != 0 }
            if (id != null) {
                BitmapFactory.decodeResource(resources, id)?.let { return it }
            }
        }
        return null
    }

    private fun receiptBitmap(): Bitmap? {
        val rawUri = db.setting("receipt_logo_uri", "")
        if (rawUri.isNotBlank()) {
            try {
                contentResolver.openInputStream(Uri.parse(rawUri))?.use { stream ->
                    BitmapFactory.decodeStream(stream)?.let { return it }
                }
            } catch (_: Exception) { }
        }
        return logoBitmap()
    }

    private fun fmtInvoiceMoney(v: Double): String {
        val cur = db.setting("currency_symbol", "B/.").trim()
        val formatted = String.format(Locale.US, "%.2f", v).replace('.', ',')
        return if (cur.equals("USD", true) || cur == "$") "$$formatted" else "$cur$formatted"
    }

    private fun bindSafeInsets(container: LinearLayout, headerOrTop: View, bottomBar: View? = null, baseTopPad: Int = 0) {
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            headerOrTop.setPadding(
                headerOrTop.paddingLeft,
                sb.top + dp(baseTopPad.toFloat()),
                headerOrTop.paddingRight,
                headerOrTop.paddingBottom
            )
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
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(red)
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }
        val sc = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(-1, -1)
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(16f), dp(16f), dp(28f))
        }
        sc.addView(col)
        outer.addView(sc)
        setContentView(outer)
        bindSafeInsets(outer, col, baseTopPad = 14)

        val iv = ImageView(this).apply {
            val bmp = logoBitmap()
            if (bmp != null) setImageBitmap(bmp) else setImageResource(android.R.drawable.ic_menu_gallery)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(130f), dp(130f)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }
        col.addView(iv)
        col.addView(TextView(this).apply {
            text = "JMA MONTEZUMA"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(6f), 0, dp(12f))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.WHITE, 24f)
            setPadding(dp(18f), dp(20f), dp(18f), dp(20f))
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(14f))
        })

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        var activeField = "USER"
        var userPin = ""
        var passPin = ""

        fun makePinBox(hintText: String, onSelect: () -> Unit): TextView = TextView(this).apply {
            hint = hintText
            textSize = 16f
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            isClickable = true
            isFocusable = false
            setOnClickListener {
                onSelect()
                imm?.hideSoftInputFromWindow(windowToken, 0)
            }
        }

        lateinit var uBox: TextView
        lateinit var pBox: TextView

        fun refreshBoxes() {
            uBox.text = userPin
            pBox.text = "*".repeat(passPin.length)
            uBox.background = roundBg(bgGray, 10f, if (activeField == "USER") red else Color.TRANSPARENT)
            pBox.background = roundBg(bgGray, 10f, if (activeField == "PASS") red else Color.TRANSPARENT)
        }

        uBox = makePinBox("Usuario (4 dígitos)") { activeField = "USER"; refreshBoxes() }
        pBox = makePinBox("Contraseña (4 dígitos)") { activeField = "PASS"; refreshBoxes() }
        refreshBoxes()

        card.addView(uBox)
        card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(8f)) })
        card.addView(pBox)

        window.decorView.post { imm?.hideSoftInputFromWindow(outer.windowToken, 0) }

        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "BORRAR", "0", "⌫")
        for (r in 0 until 4) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            }
            for (c in 0 until 3) {
                val k = keys[r * 3 + c]
                row.addView(Button(this).apply {
                    text = k
                    isAllCaps = false
                    setTextColor(ink)
                    background = roundBg(bgGray, 10f)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { if (c > 0) leftMargin = dp(8f) }
                    setOnClickListener {
                        if (activeField == "PASS") {
                            when (k) {
                                "BORRAR" -> passPin = ""
                                "⌫" -> if (passPin.isNotEmpty()) passPin = passPin.dropLast(1)
                                else -> if (passPin.length < 4) passPin += k
                            }
                        } else {
                            when (k) {
                                "BORRAR" -> userPin = ""
                                "⌫" -> if (userPin.isNotEmpty()) userPin = userPin.dropLast(1)
                                else -> if (userPin.length < 4) userPin += k
                            }
                        }
                        refreshBoxes()
                    }
                })
            }
            card.addView(row)
        }

        card.addView(Button(this).apply {
            text = "CONTINUAR"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = roundBg(red, 12f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) }
            setOnClickListener {
                if (userPin.length != 4 || passPin.length != 4) {
                    msg("Ingrese 4 dígitos en usuario y 4 dígitos en contraseña")
                    return@setOnClickListener
                }
                try {
                    if (isFirst) {
                        db.createUser(userPin, passPin, "ADMIN")
                        msg("Administrador creado")
                        login()
                    } else {
                        val r = db.role(userPin, passPin)
                        if (r == null) {
                            msg("Credenciales incorrectas")
                        } else {
                            username = userPin
                            role = r
                            activeTab = "Inicio"
                            renderApp()
                        }
                    }
                } catch (_: Exception) {
                    msg("Revise usuario y contraseña de 4 dígitos")
                }
            }
        })
        col.addView(card)
    }

    private fun sellerDisplay(): String {
        val custom = db.setting("seller_name_$username", "")
        return if (custom.isNotBlank()) "$custom ($username)" else username
    }

    private fun renderApp() {
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bgGray); layoutParams = ViewGroup.LayoutParams(-1, -1) }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(red); setPadding(dp(14f), dp(14f), dp(14f), dp(12f)); gravity = Gravity.CENTER_VERTICAL }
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
        rightHdr.addView(TextView(this).apply { text = "${sellerDisplay()} · $role"; textSize = 11f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        rightHdr.addView(Button(this).apply {
            text = "Cerrar sesión"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE)
            background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 190, 200))
            layoutParams = LinearLayout.LayoutParams(-2, dp(34f)).apply { topMargin = dp(4f) }
            setOnClickListener { cart.clear(); selectedCustomer = null; selectedCedula = null; login() }
        })
        header.add
