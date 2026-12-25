package com.jma.montezuma.pos

import android.Manifest
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.*
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.database.sqlite.*
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.content.FileProvider
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

private const val SUPABASE_AFILIADOS_URL = "https://unyvcingpbhhrfukcuqz.supabase.co/rest/v1/afiliados"
private const val SUPABASE_ANON_KEY =
    "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6InVueXZjaW5ncGJoaHJmdWtjdXF6Iiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTc4MTkzMjcsImV4cCI6MjExMzM5NTMyN30.RPg3rGl68Bgz1jRogvAUwmPHt2-VCbPJ3gWD77MYzHQ"

private val PRODUCT_CATEGORIES = listOf(
    "Alimentos", "Verduras", "Medicamentos", "Escolar", "Detergentes", "Electrodomésticos", "Otros"
)
private val WEEKDAY_CODES = listOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
private val WEEKDAY_LABELS = listOf("Lun", "Mar", "Mié", "Jue", "Vie", "Sáb", "Dom")
private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private const val PRD_JSON_PREFIX = "PRD_JSON|"
private const val CART_STATE_PREFIX = "CART_STATE|"
private const val CUSTOMER_DISPLAY_PORT = 8765

private fun currentSystemDayCode(): String {
    return when (Calendar.getInstance().get(Calendar.DAY_OF_WEEK)) {
        Calendar.MONDAY -> "MON"
        Calendar.TUESDAY -> "TUE"
        Calendar.WEDNESDAY -> "WED"
        Calendar.THURSDAY -> "THU"
        Calendar.FRIDAY -> "FRI"
        Calendar.SATURDAY -> "SAT"
        else -> "SUN"
    }
}

private fun isDiscountDayActive(discountDaysCsv: String): Boolean {
    val clean = discountDaysCsv.trim()
    if (clean.isEmpty()) return true
    val days = clean.split(",").map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }
    if (days.isEmpty()) return true
    return currentSystemDayCode() in days
}

data class CartLine(
    val id: Long,
    val name: String,
    val qty: Double,
    val price: Double,
    val tax: Double,
    val discount: Double,
    val discountScope: String = "AFILIADO",
    val discountDays: String = "",
    val minDiscountAmount: Double = 0.0,
    val minDiscountScope: String = "AFILIADO",
    val promoBuy: Int = 0,
    val promoPay: Int = 0,
    val promoScope: String = "AFILIADO",
    val secondDiscountPct: Double = 0.0,
    val secondScope: String = "AFILIADO",
    val description: String = "",
    val isInstant: Boolean = false
) {
    val paidQty: Double
        get() {
            val qInt = qty.toInt()
            val isExactUnits = kotlin.math.abs(qty - qInt.toDouble()) < 0.0001 && qInt > 0
            if (isExactUnits && promoBuy > 1 && promoPay in 1 until promoBuy) {
                val groups = qInt / promoBuy
                val rem = qInt % promoBuy
                return (groups * promoPay + rem).toDouble()
            }
            return qty
        }
    val secondDiscountAmount: Double
        get() {
            val qInt = qty.toInt()
            val isExactUnits = kotlin.math.abs(qty - qInt.toDouble()) < 0.0001 && qInt > 0
            if (!isExactUnits || secondDiscountPct <= 0.0 || qInt < 2) return 0.0
            val pairs = qInt / 2
            return pairs * price * (secondDiscountPct / 100.0)
        }
    val gross get() = (paidQty * price - secondDiscountAmount).coerceAtLeast(0.0)
    val discountAmount get() = gross * (discount / 100.0)
    val subtotal get() = (gross - discountAmount).coerceAtLeast(0.0)
    val taxAmount get() = subtotal * (tax / 100.0)
    val total get() = subtotal + taxAmount

    fun resolvedDescription(): String {
        if (description.isNotBlank()) return description.trim()
        val parts = mutableListOf<String>()
        if (promoBuy > 1 && promoPay in 1 until promoBuy) parts.add("${promoBuy}x${promoPay}")
        if (discount > 0.0) parts.add("Desc. ${discount.toInt()}%")
        if (secondDiscountPct > 0.0) parts.add("2do -${secondDiscountPct.toInt()}%")
        return if (parts.isEmpty()) "Estándar" else parts.joinToString(" · ")
    }
}

data class Receipt(
    val id: Long,
    val number: String,
    val seller: String,
    val customer: String,
    val cedula: String,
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

data class GiftCardRecord(
    val cardNumber: String,
    val cedula: String,
    val customerName: String,
    val customerEmail: String,
    val balance: Double,
    val template: String,
    val createdAt: String
)

private fun numericInvoiceBarcode(number: String, date: String): String {
    val dateDigits = date.filter { it.isDigit() }.take(8)
    val numDigits = number.filter { it.isDigit() }
    return when {
        numDigits.startsWith(dateDigits) && dateDigits.isNotEmpty() -> numDigits
        dateDigits.isNotEmpty() -> dateDigits + numDigits.takeLast(6).ifEmpty { "0001" }
        else -> numDigits.ifEmpty { "00000001" }
    }
}

private fun evaluateCartLines(
    cart: List<CartLine>,
    isAffiliate: Boolean,
    globalMinThreshold: Double
): List<CartLine> {
    val dayOkGlobal = isDiscountDayActive("")
    val cartBaseSum = cart.sumOf { (it.qty * it.price).coerceAtLeast(0.0) }

    return cart.map { line ->
        val dayOk = isDiscountDayActive(line.discountDays)
        val scopeOk = line.discountScope == "GENERAL" || isAffiliate
        val otherItemsEstimate = (cartBaseSum - (line.qty * line.price)).coerceAtLeast(0.0)

        val itemMinOk = line.minDiscountAmount > 0.0 &&
            otherItemsEstimate >= line.minDiscountAmount &&
            (line.minDiscountScope == "GENERAL" || isAffiliate)

        val globalMinOk = globalMinThreshold > 0.0 &&
            cart.sumOf { it.total } >= globalMinThreshold &&
            dayOkGlobal

        val discOk = (dayOk && scopeOk) || itemMinOk || globalMinOk
        line.copy(
            discount = if (discOk) line.discount else 0.0,
            promoBuy = if (line.promoScope == "GENERAL" || isAffiliate) line.promoBuy else 0,
            promoPay = if (line.promoScope == "GENERAL" || isAffiliate) line.promoPay else 0,
            secondDiscountPct = if (line.secondScope == "GENERAL" || isAffiliate) line.secondDiscountPct else 0.0
        )
    }
}

class PosDb(a: Activity) : SQLiteOpenHelper(a, "jma_montezuma.db", null, 12) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, salt TEXT NOT NULL, password TEXT NOT NULL, role TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)")
        d.execSQL("CREATE TABLE products(id INTEGER PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL DEFAULT 'Alimentos', price REAL NOT NULL, stock REAL DEFAULT 0, weight REAL DEFAULT 0, barcode TEXT UNIQUE, tax REAL DEFAULT 0, discount REAL DEFAULT 0, discount_scope TEXT NOT NULL DEFAULT 'AFILIADO', discount_days TEXT NOT NULL DEFAULT '', min_discount_amount REAL NOT NULL DEFAULT 0, min_discount_scope TEXT NOT NULL DEFAULT 'AFILIADO', promo_buy INTEGER NOT NULL DEFAULT 0, promo_pay INTEGER NOT NULL DEFAULT 0, promo_scope TEXT NOT NULL DEFAULT 'AFILIADO', second_discount REAL NOT NULL DEFAULT 0, second_scope TEXT NOT NULL DEFAULT 'AFILIADO', active INTEGER DEFAULT 1)")
        d.execSQL("CREATE TABLE customers(id INTEGER PRIMARY KEY, cedula TEXT UNIQUE NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sales(id INTEGER PRIMARY KEY AUTOINCREMENT, number TEXT UNIQUE NOT NULL, seller TEXT NOT NULL, customer TEXT, cedula TEXT, email TEXT, total REAL NOT NULL, method TEXT NOT NULL, received REAL NOT NULL, change REAL NOT NULL, date TEXT NOT NULL, status TEXT DEFAULT 'OK')")
        d.execSQL("CREATE TABLE sale_items(id INTEGER PRIMARY KEY, sale_id INTEGER NOT NULL, product_id INTEGER, name TEXT NOT NULL, qty REAL NOT NULL, price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, line_total REAL NOT NULL)")
        d.execSQL("CREATE TABLE settings(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        d.execSQL("CREATE TABLE stock_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INTEGER NOT NULL, product_name TEXT NOT NULL, delta REAL NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sale_events(id INTEGER PRIMARY KEY AUTOINCREMENT, sale_id INTEGER NOT NULL, action TEXT NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE cash_closings(id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, date TEXT NOT NULL, expected REAL NOT NULL, counted REAL NOT NULL, difference REAL NOT NULL, note TEXT NOT NULL)")
        d.execSQL("CREATE TABLE credit_items(id INTEGER PRIMARY KEY AUTOINCREMENT, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, product_id INTEGER, product_name TEXT NOT NULL, qty REAL NOT NULL, unit_price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, total REAL NOT NULL, paid REAL NOT NULL DEFAULT 0, date TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDIENTE')")
        d.execSQL("CREATE TABLE return_records(id INTEGER PRIMARY KEY AUTOINCREMENT, original_number TEXT NOT NULL, return_number TEXT NOT NULL, seller TEXT NOT NULL, customer TEXT NOT NULL, refunded_cash REAL NOT NULL, new_total REAL NOT NULL, items_summary TEXT NOT NULL, date TEXT NOT NULL)")
        createGiftCardTables(d)
    }

    private fun createGiftCardTables(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE IF NOT EXISTS gift_cards(card_number TEXT PRIMARY KEY, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, customer_email TEXT NOT NULL, balance REAL NOT NULL DEFAULT 0, template TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)")
        d.execSQL("CREATE TABLE IF NOT EXISTS gift_card_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, card_number TEXT NOT NULL, kind TEXT NOT NULL, amount REAL NOT NULL, balance_after REAL NOT NULL, note TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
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
        if (old < 8) {
            d.execSQL("ALTER TABLE products ADD COLUMN promo_buy INTEGER NOT NULL DEFAULT 0")
            d.execSQL("ALTER TABLE products ADD COLUMN promo_pay INTEGER NOT NULL DEFAULT 0")
        }
        if (old < 9) {
            d.execSQL("ALTER TABLE products ADD COLUMN category TEXT NOT NULL DEFAULT 'Alimentos'")
            d.execSQL("ALTER TABLE products ADD COLUMN discount_scope TEXT NOT NULL DEFAULT 'AFILIADO'")
            d.execSQL("ALTER TABLE products ADD COLUMN promo_scope TEXT NOT NULL DEFAULT 'AFILIADO'")
            d.execSQL("ALTER TABLE products ADD COLUMN second_discount REAL NOT NULL DEFAULT 0")
            d.execSQL("ALTER TABLE products ADD COLUMN second_scope TEXT NOT NULL DEFAULT 'AFILIADO'")
            d.execSQL("ALTER TABLE sales ADD COLUMN cedula TEXT")
            d.execSQL("CREATE TABLE IF NOT EXISTS return_records(id INTEGER PRIMARY KEY AUTOINCREMENT, original_number TEXT NOT NULL, return_number TEXT NOT NULL, seller TEXT NOT NULL, customer TEXT NOT NULL, refunded_cash REAL NOT NULL, new_total REAL NOT NULL, items_summary TEXT NOT NULL, date TEXT NOT NULL)")
        }
        if (old < 10) d.execSQL("ALTER TABLE products ADD COLUMN discount_days TEXT NOT NULL DEFAULT ''")
        if (old < 11) createGiftCardTables(d)
        if (old < 12) {
            d.execSQL("ALTER TABLE products ADD COLUMN min_discount_amount REAL NOT NULL DEFAULT 0")
            d.execSQL("ALTER TABLE products ADD COLUMN min_discount_scope TEXT NOT NULL DEFAULT 'AFILIADO'")
        }
    }

    private fun hash(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
    }

    fun countUsers() = readableDatabase.rawQuery("SELECT COUNT(*) FROM users", null).use { it.moveToFirst(); it.getInt(0) }

    fun createUser(u: String, p: String, role: String) {
        val cleanUser = u.trim(); val cleanPin = p.trim(); val cleanRole = role.trim().uppercase(Locale.US)
        require(cleanUser.matches(Regex("\\d{4}"))); require(cleanPin.matches(Regex("\\d{4}")))
        require(cleanRole == "ADMIN" || cleanRole == "SELLER")
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.insertOrThrow("users", null, ContentValues().apply {
            put("username", cleanUser); put("salt", salt.joinToString("") { "%02x".format(it) })
            put("password", hash(cleanPin, salt)); put("role", cleanRole); put("active", 1)
        })
    }

    fun updateUserCredentials(id: Long, newUsername: String, newPin: String, newRole: String? = null) {
        val cleanUser = newUsername.trim(); val cleanPin = newPin.trim()
        require(cleanUser.matches(Regex("\\d{4}"))) { "El usuario debe tener 4 dígitos" }
        require(cleanPin.matches(Regex("\\d{4}"))) { "La contraseña debe tener 4 dígitos" }
        val d = writableDatabase; d.beginTransaction()
        try {
            val oldUser = d.rawQuery("SELECT username FROM users WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getString(0) else null } ?: throw IllegalArgumentException("Usuario no encontrado")
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            d.update("users", ContentValues().apply {
                put("username", cleanUser); put("salt", salt.joinToString("") { b -> "%02x".format(b) }); put("password", hash(cleanPin, salt))
                if (newRole != null) { val r = newRole.trim().uppercase(Locale.US); require(r == "ADMIN" || r == "SELLER"); put("role", r) }
            }, "id=?", arrayOf(id.toString()))
            if (oldUser != cleanUser) {
                val oldName = setting("seller_name_$oldUser", "")
                if (oldName.isNotBlank()) { setSetting("seller_name_$cleanUser", oldName); d.delete("settings", "k=?", arrayOf("seller_name_$oldUser")) }
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun staffUsers(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,username,role,active FROM users ORDER BY role ASC, id DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(arrayOf(c.getLong(0).toString(), c.getString(1), c.getString(2), c.getInt(3).toString())) }
    }

    fun setUserActive(id: Long, active: Boolean) = writableDatabase.update("users", ContentValues().apply { put("active", if (active) 1 else 0) }, "id=?", arrayOf(id.toString()))

    fun deleteUser(id: Long) {
        val adminCount = readableDatabase.rawQuery("SELECT COUNT(*) FROM users WHERE role='ADMIN' AND active=1", null).use { it.moveToFirst(); it.getInt(0) }
        val targetRole = readableDatabase.rawQuery("SELECT role,active FROM users WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) Pair(it.getString(0), it.getInt(1)) else null }
        if (targetRole?.first == "ADMIN" && targetRole.second == 1 && adminCount <= 1) throw IllegalStateException("Debe quedar al menos un administrador activo")
        writableDatabase.delete("users", "id=?", arrayOf(id.toString()))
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
            writableDatabase.update("users", ContentValues().apply { put("salt", salt.joinToString("") { b -> "%02x".format(b) }); put("password", hash(p, salt)) }, "id=?", arrayOf(row[0]))
        }
        return row[3]
    }

    fun verifyAdminCredentials(u: String, p: String): Boolean = role(u, p) == "ADMIN"

    private fun validateProductRules(category: String, tax: Double, discount: Double, minDiscountAmount: Double, promoBuy: Int, promoPay: Int, secondDiscount: Double) {
        require(category in PRODUCT_CATEGORIES) { "Seleccione una categoría válida" }
        require(tax in listOf(0.0, 7.0, 10.0, 15.0)) { "ITBMS solo permitido: 0, 7, 10 o 15%" }
        require(discount in 0.0..50.0) { "Descuento: 0 a 50%" }
        require(minDiscountAmount >= 0.0) { "Monto mínimo inválido" }
        if (promoBuy != 0 || promoPay != 0) require(promoBuy > 1 && promoPay in 1 until promoBuy) { "Promoción inválida (ej. Lleva 3, Paga 2)" }
        require(secondDiscount in 0.0..50.0) { "Descuento del 2do producto: 1 a 50%" }
    }

    fun addProduct(
        n: String, category: String, p: Double, s: Double, w: Double, b: String, t: Double,
        x: Double, discountScope: String, discountDays: String = "",
        minDiscountAmount: Double = 0.0, minDiscountScope: String = "AFILIADO",
        promoBuy: Int = 0, promoPay: Int = 0, promoScope: String = "AFILIADO",
        secondDiscount: Double = 0.0, secondScope: String = "AFILIADO"
    ) {
        require(n.isNotBlank() && p >= 0 && s >= 0 && w >= 0)
        validateProductRules(category, t, x, minDiscountAmount, promoBuy, promoPay, secondDiscount)
        writableDatabase.insertOrThrow("products", null, ContentValues().apply {
            put("name", n.trim()); put("category", category); put("price", p); put("stock", s); put("weight", w)
            if (b.isBlank()) putNull("barcode") else put("barcode", b.trim())
            put("tax", t); put("discount", x); put("discount_scope", discountScope); put("discount_days", discountDays.trim())
            put("min_discount_amount", minDiscountAmount); put("min_discount_scope", minDiscountScope)
            put("promo_buy", promoBuy); put("promo_pay", promoPay); put("promo_scope", promoScope)
            put("second_discount", secondDiscount); put("second_scope", secondScope)
        })
    }

    fun updateProduct(
        id: Long, name: String, category: String, price: Double, stock: Double, weight: Double, barcode: String,
        tax: Double, discount: Double, discountScope: String, discountDays: String = "",
        minDiscountAmount: Double = 0.0, minDiscountScope: String = "AFILIADO",
        promoBuy: Int = 0, promoPay: Int = 0, promoScope: String = "AFILIADO",
        secondDiscount: Double = 0.0, secondScope: String = "AFILIADO"
    ) {
        require(name.isNotBlank() && price >= 0 && stock >= 0 && weight >= 0)
        validateProductRules(category, tax, discount, minDiscountAmount, promoBuy, promoPay, secondDiscount)
        writableDatabase.update("products", ContentValues().apply {
            put("name", name.trim()); put("category", category); put("price", price); put("stock", stock); put("weight", weight)
            if (barcode.isBlank()) putNull("barcode") else put("barcode", barcode.trim())
            put("tax", tax); put("discount", discount); put("discount_scope", discountScope); put("discount_days", discountDays.trim())
            put("min_discount_amount", minDiscountAmount); put("min_discount_scope", minDiscountScope)
            put("promo_buy", promoBuy); put("promo_pay", promoPay); put("promo_scope", promoScope)
            put("second_discount", secondDiscount); put("second_scope", secondScope)
        }, "id=?", arrayOf(id.toString()))
    }

    fun upsertProductFromBt(obj: JSONObject, actor: String): String {
        val name = obj.optString("name", "").trim()
        require(name.isNotBlank()) { "Falta el nombre del producto" }
        val rawCat = obj.optString("category", "Alimentos").trim()
        val category = if (rawCat in PRODUCT_CATEGORIES) rawCat else "Alimentos"
        val price = obj.optDouble("price", 0.0).coerceAtLeast(0.0)
        val stockVal = obj.optDouble("stock", 0.0).coerceAtLeast(0.0)
        val stockMode = obj.optString("stockMode", "SET").trim().uppercase(Locale.US)
        val weight = obj.optDouble("weight", 0.0).coerceAtLeast(0.0)
        val barcode = obj.optString("barcode", "").trim()
        val taxRaw = obj.optDouble("tax", 0.0)
        val tax = if (taxRaw in listOf(0.0, 7.0, 10.0, 15.0)) taxRaw else 0.0
        val discount = obj.optDouble("discount", 0.0).coerceIn(0.0, 50.0)
        val discountScope = obj.optString("discountScope", "AFILIADO").trim().uppercase(Locale.US).let { if (it == "GENERAL") "GENERAL" else "AFILIADO" }
        val discountDays = obj.optString("discountDays", "").trim()
        val minDiscAmt = obj.optDouble("minDiscountAmount", 0.0).coerceAtLeast(0.0)
        val minDiscScope = obj.optString("minDiscountScope", "AFILIADO").trim().uppercase(Locale.US).let { if (it == "GENERAL") "GENERAL" else "AFILIADO" }
        val promoBuy = obj.optInt("promoBuy", 0).coerceAtLeast(0)
        val promoPay = obj.optInt("promoPay", 0).coerceAtLeast(0)
        val promoScope = obj.optString("promoScope", "AFILIADO").trim().uppercase(Locale.US).let { if (it == "GENERAL") "GENERAL" else "AFILIADO" }
        val secDisc = obj.optDouble("secondDiscount", 0.0).coerceIn(0.0, 50.0)
        val secScope = obj.optString("secondScope", "AFILIADO").trim().uppercase(Locale.US).let { if (it == "GENERAL") "GENERAL" else "AFILIADO" }

        val d = writableDatabase
        d.beginTransaction()
        try {
            val existingRow = if (barcode.isNotEmpty()) {
                d.rawQuery("SELECT id,stock FROM products WHERE barcode=? LIMIT 1", arrayOf(barcode)).use {
                    if (it.moveToFirst()) Pair(it.getLong(0), it.getDouble(1)) else null
                }
            } else {
                d.rawQuery("SELECT id,stock FROM products WHERE LOWER(name)=LOWER(?) AND active=1 LIMIT 1", arrayOf(name)).use {
                    if (it.moveToFirst()) Pair(it.getLong(0), it.getDouble(1)) else null
                }
            }

            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            if (existingRow != null) {
                val (id, curStock) = existingRow
                val newStock = if (stockMode == "ADD") curStock + stockVal else stockVal
                validateProductRules(category, tax, discount, minDiscAmt, promoBuy, promoPay, secDisc)
                d.update("products", ContentValues().apply {
                    put("name", name); put("category", category); put("price", price); put("stock", newStock); put("weight", weight)
                    if (barcode.isBlank()) putNull("barcode") else put("barcode", barcode)
                    put("tax", tax); put("discount", discount); put("discount_scope", discountScope); put("discount_days", discountDays)
                    put("min_discount_amount", minDiscAmt); put("min_discount_scope", minDiscScope)
                    put("promo_buy", promoBuy); put("promo_pay", promoPay); put("promo_scope", promoScope)
                    put("second_discount", secDisc); put("second_scope", secScope); put("active", 1)
                }, "id=?", arrayOf(id.toString()))
                val delta = newStock - curStock
                if (kotlin.math.abs(delta) > 0.0001) {
                    d.insert("stock_movements", null, ContentValues().apply {
                        put("product_id", id); put("product_name", name); put("delta", delta)
                        put("reason", "Sync BT SPP ($stockMode)"); put("actor", actor); put("date", now)
                    })
                }
                d.setTransactionSuccessful()
                return "Actualizado por BT: $name"
            } else {
                validateProductRules(category, tax, discount, minDiscAmt, promoBuy, promoPay, secDisc)
                val newId = d.insertOrThrow("products", null, ContentValues().apply {
                    put("name", name); put("category", category); put("price", price); put("stock", stockVal); put("weight", weight)
                    if (barcode.isBlank()) putNull("barcode") else put("barcode", barcode)
                    put("tax", tax); put("discount", discount); put("discount_scope", discountScope); put("discount_days", discountDays)
                    put("min_discount_amount", minDiscAmt); put("min_discount_scope", minDiscScope)
                    put("promo_buy", promoBuy); put("promo_pay", promoPay); put("promo_scope", promoScope)
                    put("second_discount", secDisc); put("second_scope", secScope); put("active", 1)
                })
                if (stockVal > 0.0) {
                    d.insert("stock_movements", null, ContentValues().apply {
                        put("product_id", newId); put("product_name", name); put("delta", stockVal)
                        put("reason", "Alta por BT SPP"); put("actor", actor); put("date", now)
                    })
                }
                d.setTransactionSuccessful()
                return "Registrado por BT: $name"
            }
        } finally {
            d.endTransaction()
        }
    }

    fun deleteProduct(id: Long) = writableDatabase.execSQL("UPDATE products SET active=0 WHERE id=?", arrayOf(id))

    fun products(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,name,price,stock,barcode,tax,discount,weight,promo_buy,promo_pay,category,discount_scope,promo_scope,second_discount,second_scope,discount_days,min_discount_amount,min_discount_scope FROM products WHERE active=1 ORDER BY name", null
    ).use { c -> buildList { while (c.moveToNext()) add(Array(18) { i -> c.getString(i) ?: "" }) } }

    fun product(id: Long, isAffiliate: Boolean): CartLine? = readableDatabase.rawQuery(
        "SELECT id,name,price,tax,discount,promo_buy,promo_pay,discount_scope,promo_scope,second_discount,second_scope,category,weight,discount_days,min_discount_amount,min_discount_scope FROM products WHERE id=? AND active=1", arrayOf(id.toString())
    ).use {
        if (!it.moveToFirst()) null
        else {
            val baseDisc = it.getDouble(4); val discScope = it.getString(7) ?: "AFILIADO"; val discDays = it.getString(13) ?: ""
            val minAmt = it.getDouble(14); val minScope = it.getString(15) ?: "AFILIADO"
            val pb = it.getInt(5); val pp = it.getInt(6); val promoScope = it.getString(8) ?: "AFILIADO"
            val secDisc = it.getDouble(9); val secScope = it.getString(10) ?: "AFILIADO"
            val cat = it.getString(11) ?: ""; val weight = it.getDouble(12)
            val dayActive = isDiscountDayActive(discDays)
            val allowDisc = dayActive && (discScope == "GENERAL" || isAffiliate)
            val allowPromo = promoScope == "GENERAL" || isAffiliate
            val allowSec = secScope == "GENERAL" || isAffiliate
            val descParts = mutableListOf<String>()
            if (cat.isNotBlank()) descParts.add(cat)
            if (weight > 0.0) descParts.add("${weight} kg")
            if (allowPromo && pb > 1 && pp in 1 until pb) descParts.add("${pb}x${pp}")
            if (allowDisc && baseDisc > 0.0) descParts.add("Desc. ${baseDisc.toInt()}%")
            if (minAmt > 0.0 && baseDisc > 0.0) descParts.add("Mín ${String.format(Locale.US, "%.2f", minAmt)}")
            CartLine(
                id = it.getLong(0), name = it.getString(1), qty = 1.0, price = it.getDouble(2),
                tax = it.getDouble(3), discount = baseDisc, discountScope = discScope, discountDays = discDays,
                minDiscountAmount = minAmt, minDiscountScope = minScope,
                promoBuy = if (allowPromo) pb else 0, promoPay = if (allowPromo) pp else 0, promoScope = promoScope,
                secondDiscountPct = if (allowSec) secDisc else 0.0, secondScope = secScope,
                description = descParts.joinToString(" · ").ifBlank { "Estándar" }
            )
        }
    }

    fun findProduct(q: String): Long? {
        val clean = q.trim(); if (clean.isEmpty()) return null
        readableDatabase.rawQuery("SELECT id FROM products WHERE active=1 AND barcode=? LIMIT 1", arrayOf(clean)).use { if (it.moveToFirst()) return it.getLong(0) }
        val trimmedZeros = clean.trimStart('0')
        if (trimmedZeros.isNotEmpty() && trimmedZeros != clean) {
            readableDatabase.rawQuery("SELECT id FROM products WHERE active=1 AND (barcode=? OR LTRIM(barcode, '0')=?) LIMIT 1", arrayOf(trimmedZeros, trimmedZeros)).use { if (it.moveToFirst()) return it.getLong(0) }
        }
        return readableDatabase.rawQuery("SELECT id FROM products WHERE active=1 AND name LIKE ? LIMIT 1", arrayOf("%$clean%")).use { if (it.moveToFirst()) it.getLong(0) else null }
    }

    fun addCustomer(c: String, n: String, e: String) {
        require(c.isNotBlank() && n.isNotBlank() && e.contains("@"))
        writableDatabase.insertOrThrow("customers", null, ContentValues().apply { put("cedula", c.trim()); put("name", n.trim()); put("email", e.trim()) })
    }

    fun upsertCustomerFromWeb(cedula: String, name: String, email: String) {
        val cleanCed = cedula.trim(); val cleanName = name.trim(); val cleanEmail = email.trim()
        if (cleanCed.isEmpty() || cleanName.isEmpty()) return
        val values = ContentValues().apply { put("cedula", cleanCed); put("name", cleanName); put("email", cleanEmail) }
        val d = writableDatabase
        if (d.update("customers", values, "cedula=?", arrayOf(cleanCed)) == 0) d.insertWithOnConflict("customers", null, values, SQLiteDatabase.CONFLICT_REPLACE)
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

    fun deleteCustomer(cedula: String) = writableDatabase.delete("customers", "cedula=?", arrayOf(cedula))

    fun customer(c: String): Array<String>? {
        val clean = c.trim()
        if (clean.isEmpty()) return null
        readableDatabase.rawQuery("SELECT name,email,cedula FROM customers WHERE cedula=?", arrayOf(clean)).use {
            if (it.moveToFirst()) return arrayOf(it.getString(0), it.getString(1), it.getString(2))
        }
        val norm = clean.replace("-", "").replace(" ", "")
        return readableDatabase.rawQuery(
            "SELECT name,email,cedula FROM customers WHERE REPLACE(REPLACE(cedula,'-',''),' ','')=? LIMIT 1",
            arrayOf(norm)
        ).use { if (it.moveToFirst()) arrayOf(it.getString(0), it.getString(1), it.getString(2)) else null }
    }

    fun createGiftCard(cedula: String, suffix5: String, balance: Double, template: String, actor: String): GiftCardRecord {
        val cust = customer(cedula) ?: throw IllegalArgumentException("El cliente no está afiliado; no se puede crear tarjeta de regalo")
        val cleanSuffix = suffix5.trim()
        require(cleanSuffix.matches(Regex("\\d{5}"))) { "Ingrese exactamente 5 dígitos para el número de tarjeta" }
        require(balance >= 0.0) { "Monto inválido" }
        val cardNumber = "721$cleanSuffix"
        val exists = readableDatabase.rawQuery("SELECT 1 FROM gift_cards WHERE card_number=?", arrayOf(cardNumber)).use { it.moveToFirst() }
        require(!exists) { "El número de tarjeta $cardNumber ya existe" }
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val d = writableDatabase; d.beginTransaction()
        try {
            d.insertOrThrow("gift_cards", null, ContentValues().apply {
                put("card_number", cardNumber); put("cedula", cust[2]); put("customer_name", cust[0])
                put("customer_email", cust[1]); put("balance", balance); put("template", template.trim()); put("created_at", now)
            })
            d.insertOrThrow("gift_card_movements", null, ContentValues().apply {
                put("card_number", cardNumber); put("kind", "CREACIÓN"); put("amount", balance)
                put("balance_after", balance); put("note", "Emisión inicial"); put("actor", actor); put("date", now)
            })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
        return GiftCardRecord(cardNumber, cust[2], cust[0], cust[1], balance, template.trim(), now)
    }

    fun giftCardByNumber(cardNumber: String): GiftCardRecord? = readableDatabase.rawQuery(
        "SELECT card_number,cedula,customer_name,customer_email,balance,template,created_at FROM gift_cards WHERE card_number=? LIMIT 1",
        arrayOf(cardNumber.trim())
    ).use {
        if (!it.moveToFirst()) null
        else GiftCardRecord(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getDouble(4), it.getString(5) ?: "", it.getString(6) ?: "")
    }

    fun giftCardsByCedula(cedula: String): List<GiftCardRecord> = readableDatabase.rawQuery(
        "SELECT card_number,cedula,customer_name,customer_email,balance,template,created_at FROM gift_cards WHERE cedula=? ORDER BY created_at DESC",
        arrayOf(cedula.trim())
    ).use { c -> buildList { while (c.moveToNext()) add(GiftCardRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getDouble(4), c.getString(5) ?: "", c.getString(6) ?: "")) } }

    fun giftCardMovements(cardNumber: String): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT kind,amount,balance_after,note,actor,date FROM gift_card_movements WHERE card_number=? ORDER BY id DESC LIMIT 30",
        arrayOf(cardNumber.trim())
    ).use { c -> buildList { while (c.moveToNext()) add(Array(6) { i -> c.getString(i) ?: "" }) } }

    fun updateGiftCardBalanceAndTemplate(cardNumber: String, newBalance: Double, newTemplate: String, actor: String): GiftCardRecord {
        require(newBalance >= 0.0) { "Saldo inválido" }
        val current = giftCardByNumber(cardNumber) ?: throw IllegalArgumentException("Tarjeta no encontrada")
        val diff = newBalance - current.balance
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val d = writableDatabase; d.beginTransaction()
        try {
            d.update("gift_cards", ContentValues().apply { put("balance", newBalance); put("template", newTemplate.trim()) }, "card_number=?", arrayOf(cardNumber))
            if (kotlin.math.abs(diff) > 0.0001) {
                d.insertOrThrow("gift_card_movements", null, ContentValues().apply {
                    put("card_number", cardNumber); put("kind", if (diff > 0) "RECARGA" else "AJUSTE")
                    put("amount", diff); put("balance_after", newBalance); put("note", "Actualización manual"); put("actor", actor); put("date", now)
                })
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
        return giftCardByNumber(cardNumber)!!
    }

    fun deleteGiftCard(cardNumber: String) {
        val d = writableDatabase; d.beginTransaction()
        try {
            d.delete("gift_card_movements", "card_number=?", arrayOf(cardNumber))
            d.delete("gift_cards", "card_number=?", arrayOf(cardNumber))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun debitGiftCardInternal(d: SQLiteDatabase, cardNumber: String, amount: Double, note: String, actor: String) {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val curBal = d.rawQuery("SELECT balance FROM gift_cards WHERE card_number=?", arrayOf(cardNumber)).use { if (it.moveToFirst()) it.getDouble(0) else -1.0 }
        require(curBal >= 0.0) { "Tarjeta de regalo no encontrada" }
        require(amount > 0.0 && curBal >= amount - 0.0001) { "Fondo insuficiente en tarjeta de regalo" }
        val newBal = (curBal - amount).coerceAtLeast(0.0)
        d.update("gift_cards", ContentValues().apply { put("balance", newBal) }, "card_number=?", arrayOf(cardNumber))
        d.insertOrThrow("gift_card_movements", null, ContentValues().apply {
            put("card_number", cardNumber); put("kind", "CONSUMO"); put("amount", -amount)
            put("balance_after", newBal); put("note", note); put("actor", actor); put("date", now)
        })
    }

    fun customerDebt(cedula: String): Double = readableDatabase.rawQuery("SELECT COALESCE(SUM(total - paid), 0) FROM credit_items WHERE cedula=? AND status='PENDIENTE'", arrayOf(cedula)).use { it.moveToFirst(); it.getDouble(0) }
    fun pendingCreditItems(cedula: String): List<Array<String>> = readableDatabase.rawQuery("SELECT id,product_name,qty,total,paid,date FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC", arrayOf(cedula)).use { c -> buildList { while (c.moveToNext()) add(arrayOf(c.getLong(0).toString(), c.getString(1), c.getDouble(2).toString(), c.getDouble(3).toString(), c.getDouble(4).toString(), c.getString(5))) } }

    fun payCreditAmount(cedula: String, customerName: String, email: String, actor: String, amountToPay: Double, cashReceived: Double, method: String): Receipt {
        val d = writableDatabase; d.beginTransaction()
        try {
            val totalDebt = customerDebt(cedula)
            require(totalDebt > 0.0) { "El cliente no tiene adeudo pendiente" }
            require(amountToPay > 0.0 && amountToPay <= totalDebt + 0.009) { "Monto inválido" }
            val isCash = method.uppercase(Locale.US) == "EFECTIVO"
            val effectiveReceived = if (isCash) { require(cashReceived >= amountToPay - 0.009) { "Efectivo insuficiente" }; cashReceived } else amountToPay
            val changeDue = if (isCash) (effectiveReceived - amountToPay).coerceAtLeast(0.0) else 0.0
            val payAll = kotlin.math.abs(amountToPay - totalDebt) <= 0.01 || amountToPay >= totalDebt
            var remainingToApply = if (payAll) totalDebt else amountToPay
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val lines = mutableListOf<CartLine>()
            d.rawQuery("SELECT id,product_id,product_name,qty,total,paid FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC", arrayOf(cedula)).use { c ->
                while (c.moveToNext() && remainingToApply > 0.0001) {
                    val itemId = c.getLong(0); val prodId = if (c.isNull(1)) 0L else c.getLong(1)
                    val prodName = c.getString(2); val qty = c.getDouble(3)
                    val itemTotal = c.getDouble(4); val itemPaid = c.getDouble(5)
                    val itemPending = (itemTotal - itemPaid).coerceAtLeast(0.0)
                    if (itemPending <= 0.0) continue
                    val applied = minOf(itemPending, remainingToApply)
                    val newPaid = itemPaid + applied
                    val newStatus = if (itemTotal - newPaid <= 0.01) "PAGADO" else "PENDIENTE"
                    d.execSQL("UPDATE credit_items SET paid=?, status=? WHERE id=?", arrayOf(if (newStatus == "PAGADO") itemTotal else newPaid, newStatus, itemId))
                    lines.add(CartLine(prodId, prodName, qty, applied, 0.0, 0.0, description = if (payAll) "Cancelación deuda" else "Abono parcial"))
                    remainingToApply -= applied
                }
            }
            val appliedTotal = lines.sumOf { it.total }; val pendingAfter = customerDebt(cedula)
            val number = "${if (payAll) "CAN" else "ABN"}-${SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())}"
            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", actor); put("customer", customerName); put("cedula", cedula); put("email", email)
                put("total", appliedTotal); put("method", if (payAll) "CANCELACION_$method" else "ABONO_$method")
                put("received", effectiveReceived); put("change", changeDue); put("date", now); put("status", "OK")
            })
            d.setTransactionSuccessful()
            return Receipt(id, number, actor, customerName, cedula, email, email.isNotBlank(), if (payAll) "CANCELACIÓN $method" else "ABONO $method", appliedTotal, 0.0, effectiveReceived, changeDue, pendingAfter, now, lines)
        } finally { d.endTransaction() }
    }

    fun saveSale(
    seller: String,
    cedula: String?,
    customer: String?,
    email: String?,
    cart: List<CartLine>,
    method: String,
    received: Double,
    change: Double,
    creditInitialPayment: Double = 0.0,
    giftCardNumber: String? = null,
    giftCardAmount: Double = 0.0
): Receipt {
    val d = writableDatabase; d.beginTransaction()
    try {
        if (method == "CREDITO") require(!cedula.isNullOrBlank() && !customer.isNullOrBlank())
        for (line in cart) {
            if (line.isInstant) continue
            val stock = d.rawQuery("SELECT stock FROM products WHERE id=?", arrayOf(line.id.toString())).use { if (it.moveToFirst()) it.getDouble(0) else -1.0 }
            require(stock >= line.qty) { "Existencia insuficiente: ${line.name}" }
        }
        val isAffiliate = customer != null
        val minDiscThreshold = setting("min_discount_amount", "0").replace(',', '.').toDoubleOrNull() ?: 0.0
        val linesApplied = evaluateCartLines(cart, isAffiliate, minDiscThreshold)
        val total = linesApplied.sumOf { it.total }
        if (method == "TARJETA_REGALO") {
            require(!cedula.isNullOrBlank() && !customer.isNullOrBlank()) { "Tarjeta de regalo requiere un cliente afiliado" }
            val cardNum = giftCardNumber?.trim().orEmpty()
            val card = giftCardByNumber(cardNum) ?: throw IllegalArgumentException("Tarjeta de regalo no encontrada")
            require(card.cedula == cedula.trim() && card.customerName.equals(customer.trim(), ignoreCase = true)) { "La tarjeta no pertenece a este afiliado" }
            require(giftCardAmount > 0.0 && card.balance >= giftCardAmount - 0.0001) { "Fondo insuficiente en tarjeta de regalo" }
        }
        val savings = linesApplied.sumOf { line -> ((line.qty * line.price) - line.gross).coerceAtLeast(0.0) + line.discountAmount }
        val ts = System.currentTimeMillis()
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))
        val dayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
        val countToday = d.rawQuery("SELECT COUNT(*) FROM sales WHERE date LIKE ?", arrayOf("$dayStr%")).use { it.moveToFirst(); it.getInt(0) } + 1
        val number = "JMA-${SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))}-${countToday.toString().padStart(4, '0')}"

        val clampedInitialPay = if (method == "CREDITO") creditInitialPayment.coerceIn(0.0, total) else 0.0
        val recordedTotal = if (method == "CREDITO") clampedInitialPay else total

        val hasSavingsCol = d.rawQuery("PRAGMA table_info(sales)", null).use { c ->
            var found = false
            while (c.moveToNext()) {
                if (c.getString(c.getColumnIndexOrThrow("name")) == "savings") {
                    found = true
                    break
                }
            }
            found
        }

        val id = d.insertOrThrow("sales", null, ContentValues().apply {
            put("number", number); put("seller", seller); put("customer", customer); put("cedula", cedula); put("email", email)
            put("total", recordedTotal)
            if (hasSavingsCol) put("savings", savings)
            put("method", method); put("received", received); put("change", change); put("date", dateStr)
        })

        var remainingInitialPay = clampedInitialPay
        linesApplied.forEach { line ->
            val persistedDiscount = if (line.discount > 0.0) line.discount else ((line.qty * line.price) - line.gross).coerceAtLeast(0.0) + line.discountAmount
            d.insertOrThrow("sale_items", null, ContentValues().apply {
                put("sale_id", id)
                if (line.isInstant) putNull("product_id") else put("product_id", line.id)
                put("name", line.name); put("qty", line.qty)
                put("price", line.price); put("tax", line.tax); put("discount", persistedDiscount); put("line_total", line.total)
            })
            if (!line.isInstant) {
                d.execSQL("UPDATE products SET stock=stock-? WHERE id=?", arrayOf(line.qty, line.id))
            }
            if (method == "CREDITO" && cedula != null && customer != null) {
                val paidForItem = minOf(line.total, remainingInitialPay)
                remainingInitialPay = (remainingInitialPay - paidForItem).coerceAtLeast(0.0)
                val statusItem = if (line.total - paidForItem <= 0.01) "PAGADO" else "PENDIENTE"
                d.insertOrThrow("credit_items", null, ContentValues().apply {
                    put("cedula", cedula); put("customer_name", customer)
                    if (line.isInstant) putNull("product_id") else put("product_id", line.id)
                    put("product_name", line.name); put("qty", line.qty); put("unit_price", line.price)
                    put("tax", line.tax); put("discount", persistedDiscount); put("total", line.total)
                    put("paid", paidForItem); put("date", dateStr); put("status", statusItem)
                })
            }
        }
        if (method == "TARJETA_REGALO" && !giftCardNumber.isNullOrBlank() && giftCardAmount > 0.0) {
            debitGiftCardInternal(d, giftCardNumber.trim(), giftCardAmount, "Factura $number", seller)
        }
        val pending = if (cedula != null) customerDebt(cedula) else 0.0
        d.setTransactionSuccessful()
        return Receipt(
            id, number, seller, customer ?: "Consumidor final", cedula ?: "", email ?: "",
            isAffiliate, if (method == "CREDITO" && clampedInitialPay > 0.0) "CREDITO (ABONO ${money(clampedInitialPay)})" else method,
            total, savings, received, change, pending, dateStr, linesApplied
        )
    } finally {
        d.endTransaction()
    }
    }

    fun getReceiptBySaleId(saleId: Long): Receipt? {
    val cols = readableDatabase.rawQuery("PRAGMA table_info(sales)", null).use { c ->
        val set = mutableSetOf<String>()
        while (c.moveToNext()) set.add(c.getString(c.getColumnIndexOrThrow("name")))
        set
    }
    val hasSavingsCol = "savings" in cols
    val selectSql = if (hasSavingsCol) {
        "SELECT id,number,seller,customer,cedula,email,total,method,received,change,date,status,savings FROM sales WHERE id=? LIMIT 1"
    } else {
        "SELECT id,number,seller,customer,cedula,email,total,method,received,change,date,status FROM sales WHERE id=? LIMIT 1"
    }
    val rowSize = if (hasSavingsCol) 13 else 12
    val saleRow = readableDatabase.rawQuery(selectSql, arrayOf(saleId.toString())).use { c ->
        if (!c.moveToFirst()) null else Array(rowSize) { i -> c.getString(i) ?: "" }
    } ?: return null

    var itemsSavingsSum = 0.0
    val lines = readableDatabase.rawQuery("SELECT product_id,name,qty,price,tax,discount,line_total FROM sale_items WHERE sale_id=? ORDER BY id ASC", arrayOf(saleId.toString())).use { c ->
        buildList {
            while (c.moveToNext()) {
                val isInst = c.isNull(0); val pid = if (isInst) -c.getLong(0) else c.getLong(0)
                val name = c.getString(1); val qty = c.getDouble(2)
                val price = c.getDouble(3); val tax = c.getDouble(4); val disc = c.getDouble(5)
                val lineTotal = c.getDouble(6)
                val gross = qty * price
                val lineSaving = when {
                    disc > 0.0 -> disc
                    gross > lineTotal -> (gross - lineTotal).coerceAtLeast(0.0)
                    else -> 0.0
                }
                itemsSavingsSum += lineSaving
                add(CartLine(pid, name, qty, price, tax, disc, discountScope = "GENERAL", description = if (isInst) "Instantáneo" else if (disc > 0.0) "Desc. ${disc.toInt()}%" else "Estándar", isInstant = isInst))
            }
        }
    }

    val savedHeader = if (hasSavingsCol) (saleRow[12].toDoubleOrNull() ?: 0.0) else 0.0
    val savings = if (savedHeader > 0.0) savedHeader else itemsSavingsSum

    val ced = saleRow[4]; val email = saleRow[5]; val customer = saleRow[3].ifBlank { "Consumidor final" }
    val pending = if (ced.isNotBlank()) customerDebt(ced) else 0.0
    return Receipt(
        saleRow[0].toLong(), saleRow[1], saleRow[2], customer, ced, email,
        ced.isNotBlank() && !customer.equals("Consumidor final", ignoreCase = true),
        saleRow[7], saleRow[6].toDoubleOrNull() ?: 0.0, savings,
        saleRow[8].toDoubleOrNull() ?: 0.0, saleRow[9].toDoubleOrNull() ?: 0.0,
        pending, saleRow[10], lines
    )
}


    fun deleteSale(id: Long) {
        val d = writableDatabase; d.beginTransaction()
        try { d.delete("sale_items", "sale_id=?", arrayOf(id.toString())); d.delete("sale_events", "sale_id=?", arrayOf(id.toString())); d.delete("sales", "id=?", arrayOf(id.toString())); d.setTransactionSuccessful() } finally { d.endTransaction() }
    }

    fun findSaleForReturn(query: String): Triple<Long, String, List<CartLine>>? {
        val clean = query.trim().substringBefore("|").trim(); if (clean.isEmpty()) return null
        val saleRow = readableDatabase.rawQuery("SELECT id,number,seller,customer,cedula,email,total,method,date,status FROM sales WHERE number=? LIMIT 1", arrayOf(clean)).use { c ->
            if (!c.moveToFirst()) null else Array(10) { i -> c.getString(i) ?: "" }
        } ?: readableDatabase.rawQuery("SELECT id,number,seller,customer,cedula,email,total,method,date,status FROM sales WHERE status='OK' ORDER BY id DESC LIMIT 100", null).use { c ->
            var match: Array<String>? = null
            while (c.moveToNext()) {
                val num = c.getString(1) ?: ""; val dt = c.getString(8) ?: ""
                if (numericInvoiceBarcode(num, dt) == clean.filter { it.isDigit() }) { match = Array(10) { i -> c.getString(i) ?: "" }; break }
            }
            match
        } ?: return null
        if (saleRow[9] != "OK") return null
        val saleId = saleRow[0].toLong()
        val items = readableDatabase.rawQuery("SELECT product_id,name,qty,price,tax,discount FROM sale_items WHERE sale_id=?", arrayOf(saleId.toString())).use { c ->
            buildList { while (c.moveToNext()) add(CartLine(if (c.isNull(0)) 0L else c.getLong(0), c.getString(1), c.getDouble(2), c.getDouble(3), c.getDouble(4), c.getDouble(5), description = "Artículo facturado", isInstant = c.isNull(0))) }
        }
        return Triple(saleId, "${saleRow[1]} · ${saleRow[8]} · Cliente: ${saleRow[3]} · Pagado: ${money(saleRow[6].toDouble())}", items)
    }

    fun processReturnReceipt(originalSaleId: Long, actor: String, remainingLines: List<CartLine>, refundedCash: Double): Receipt {
        val d = writableDatabase; d.beginTransaction()
        try {
            val orig = d.rawQuery("SELECT number,customer,cedula,email,total FROM sales WHERE id=?", arrayOf(originalSaleId.toString())).use {
                if (!it.moveToFirst()) throw IllegalArgumentException("Recibo no encontrado")
                arrayOf(it.getString(0), it.getString(1) ?: "Consumidor final", it.getString(2) ?: "", it.getString(3) ?: "", it.getDouble(4).toString())
            }
            val origItems = d.rawQuery("SELECT product_id,name,qty FROM sale_items WHERE sale_id=?", arrayOf(originalSaleId.toString())).use { c -> buildList { while (c.moveToNext()) add(Triple(if (c.isNull(0)) 0L else c.getLong(0), c.getString(1), c.getDouble(2))) } }
            val returnedSummary = mutableListOf<String>()
            origItems.forEach { (pid, name, origQty) ->
                val keptQty = remainingLines.filter { !it.isInstant && it.id == pid && it.name == name }.sumOf { it.qty }
                val diff = (origQty - keptQty).coerceAtLeast(0.0)
                if (diff > 0.0 && pid > 0L) { d.execSQL("UPDATE products SET stock=stock+? WHERE id=?", arrayOf(diff, pid)); returnedSummary.add("$name x${diff.toInt()}") }
            }
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val retNumber = "DEV-${SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())}"
            val newTotal = remainingLines.sumOf { it.total }
            val newId = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", retNumber); put("seller", actor); put("customer", orig[1]); put("cedula", orig[2]); put("email", orig[3])
                put("total", newTotal); put("method", "DEVOLUCION_EFECTIVO"); put("received", refundedCash); put("change", 0.0); put("date", now); put("status", if (remainingLines.isEmpty()) "DEVUELTA" else "OK")
            })
            remainingLines.forEach { line ->
                d.insertOrThrow("sale_items", null, ContentValues().apply {
                    put("sale_id", newId)
                    if (line.isInstant) putNull("product_id") else put("product_id", line.id)
                    put("name", line.name); put("qty", line.qty)
                    put("price", line.price); put("tax", line.tax); put("discount", line.discount); put("line_total", line.total)
                })
            }
            d.execSQL("UPDATE sales SET status='DEVUELTA' WHERE id=?", arrayOf(originalSaleId))
            d.insertOrThrow("return_records", null, ContentValues().apply {
                put("original_number", orig[0]); put("return_number", retNumber); put("seller", actor); put("customer", orig[1])
                put("refunded_cash", refundedCash); put("new_total", newTotal)
                put("items_summary", if (returnedSummary.isEmpty()) "Devolución total" else returnedSummary.joinToString(", ")); put("date", now)
            })
            d.setTransactionSuccessful()
            return Receipt(newId, retNumber, actor, orig[1], orig[2], orig[3], orig[3].isNotBlank(), "DEVOLUCIÓN EN EFECTIVO", newTotal, 0.0, refundedCash, 0.0, 0.0, now, remainingLines)
        } finally { d.endTransaction() }
    }

    fun returnRecords(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,original_number,return_number,seller,customer,refunded_cash,new_total,items_summary,date FROM return_records ORDER BY id DESC LIMIT 100", null).use { c -> buildList { while (c.moveToNext()) add(Array(9) { i -> c.getString(i) ?: "" }) } }
    fun todayStats(): Pair<Int, Double> { val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()); return readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date LIKE ?", arrayOf("$today%")).use { it.moveToFirst(); Pair(it.getInt(0), it.getDouble(1)) } }
    fun activeProductsCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM products WHERE active=1", null).use { it.moveToFirst(); it.getInt(0) }
    fun customersCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM customers", null).use { it.moveToFirst(); it.getInt(0) }

    fun saleRecords(datePrefix: String = ""): List<Array<String>> {
        val sql = if (datePrefix.isBlank()) "SELECT id,number,date,seller,total,method,status,COALESCE(customer,'Consumidor final'),COALESCE(email,'') FROM sales ORDER BY id DESC LIMIT 200"
        else "SELECT id,number,date,seller,total,method,status,COALESCE(customer,'Consumidor final'),COALESCE(email,'') FROM sales WHERE date LIKE ? ORDER BY id DESC LIMIT 200"
        val args = if (datePrefix.isBlank()) null else arrayOf("$datePrefix%")
        return readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(Array(9) { i -> c.getString(i) ?: "" }) } }
    }

    fun reverseSale(id: Long, action: String, reason: String, actor: String) {
        require(action == "ANULADA" || action == "DEVUELTA"); require(reason.isNotBlank())
        val d = writableDatabase; d.beginTransaction()
        try {
            val status = d.rawQuery("SELECT status FROM sales WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getString(0) else null }
            require(status == "OK")
            val items = d.rawQuery("SELECT product_id,name,qty FROM sale_items WHERE sale_id=?", arrayOf(id.toString())).use { c -> buildList { while (c.moveToNext()) add(Triple(if (c.isNull(0)) -1L else c.getLong(0), c.getString(1), c.getDouble(2))) } }
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            items.forEach { item ->
                if (item.first > 0) {
                    d.execSQL("UPDATE products SET stock=stock+? WHERE id=?", arrayOf(item.third, item.first))
                    d.insert("stock_movements", null, ContentValues().apply { put("product_id", item.first); put("product_name", item.second); put("delta", item.third); put("reason", "$action: $reason"); put("actor", actor); put("date", date) })
                }
            }
            d.execSQL("UPDATE sales SET status=? WHERE id=?", arrayOf(action, id))
            d.insertOrThrow("sale_events", null, ContentValues().apply { put("sale_id", id); put("action", action); put("reason", reason.trim()); put("actor", actor); put("date", date) })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun setting(k: String, default: String = "") = readableDatabase.rawQuery("SELECT v FROM settings WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else default }
    fun setSetting(k: String, v: String) = writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)

    fun allExportableSettings(): Map<String, String> = readableDatabase.rawQuery(
        "SELECT k,v FROM settings WHERE k NOT LIKE 'seller_name_%'", null
    ).use { c ->
        val map = LinkedHashMap<String, String>()
        while (c.moveToNext()) {
            val k = c.getString(0) ?: continue
            if (k == "app_icon_path" || k == "receipt_logo_path") continue
            map[k] = c.getString(1) ?: ""
        }
        map
    }

    fun reportForDates(from: String, to: String): String {
        require(from.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && to.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && from <= to)
        val start = "$from 00:00:00"; val end = "$to 23:59:59"; val d = readableDatabase
        val totals = d.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ?", arrayOf(start, end)).use { it.moveToFirst(); Pair(it.getInt(0), it.getDouble(1)) }
        val methods = d.rawQuery("SELECT method,COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ? GROUP BY method ORDER BY method", arrayOf(start, end)).use { c -> buildList { while (c.moveToNext()) add("${c.getString(0)}: ${c.getInt(1)} · ${money(c.getDouble(2))}") } }
        return "PERÍODO: $from al $to\nVentas: ${totals.first} · Total: ${money(totals.second)}\n${methods.joinToString("\n").ifBlank { "Sin ventas" }}"
    }

    fun cashExpected(): Double {
        val last = readableDatabase.rawQuery("SELECT date FROM cash_closings ORDER BY id DESC LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else "" }
        return readableDatabase.rawQuery("SELECT COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND method IN ('EFECTIVO','ABONO_EFECTIVO','CANCELACION_EFECTIVO') AND date>?", arrayOf(last)).use { it.moveToFirst(); it.getDouble(0) }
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
    private val redPure = Color.rgb(214, 16, 42)
    private val redBright = Color.rgb(235, 29, 54)
    private val bgGray = Color.rgb(244, 245, 247)
    private val ink = Color.rgb(24, 27, 32)
    private val muted = Color.rgb(107, 114, 128)
    private val reqCameraCode = 1001
    private val reqReceiptLogoCode = 2002
    private val reqRestoreJsonCode = 2003
    private val reqAppIconCode = 2004
    private val reqSlidesMediaCode = 2005
    private var username = ""; private var role = ""; private var activeTab = "Ventas"
    private var selectedSalesCategory: String? = null; private var selectedInvoiceId: Long? = null
    private var invoiceFilterYear = ""; private var invoiceFilterMonth = ""; private var invoiceFilterDay = ""
    private var scannerMode = "CAMERA"; private var btConnectedDeviceName = ""; private var btServerRunning = false
    private var btServerSocket: BluetoothServerSocket? = null; private var btClientSocket: BluetoothSocket? = null
    private var btSenderAddress: String = ""
    private var btScanReaderRunning = false
    private val btStopFlag = AtomicBoolean(false); private val btExecutor = Executors.newSingleThreadExecutor()

    private var customerDisplayMode = "OFF"
    private var customerDisplayBtAddress = ""
    private var customerDisplayBtName = ""
    private var customerDisplayBtSocket: BluetoothSocket? = null
    private var customerDisplayServerSocket: ServerSocket? = null
    private val customerDisplayServerRunning = AtomicBoolean(false)
    private val customerDisplayLanClients = CopyOnWriteArrayList<PrintWriter>()
    private val customerDisplayExecutor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCustomerDisplayDialog: Dialog? = null
    private var activeCustomerDisplayUpdater: ((JSONObject, Boolean) -> Unit)? = null
    private var activeCustomerDisplayActivityNotify: (() -> Unit)? = null
    private var lastCartStateJson: String = ""

    private val cart = mutableListOf<CartLine>()
    private var salesLeftScrollY = 0
    private var salesRightScrollY = 0
    private var selectedCustomer: Array<String>? = null; private var selectedCedula: String? = null
    private var pendingCustomerSelectionAfterAffiliate = false; private var scanPurpose = ""
    private var productBarcodeField: EditText? = null; private var returnSearchField: EditText? = null
    private var onReturnBarcodeScanned: ((String) -> Unit)? = null; private var pendingAppIconSourceUri: Uri? = null
    private var receiptLogoPreviewInSettings: ImageView? = null
    private val syncExecutor = Executors.newSingleThreadExecutor(); private val isSyncing = AtomicBoolean(false)
    private val scanExecutor = Executors.newSingleThreadExecutor(); private val hidBuffer = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE); actionBar?.hide(); super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) window.statusBarColor = redPure
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; db = PosDb(this)
        btSenderAddress = db.setting("bt_peer_address", "")
        customerDisplayMode = db.setting("customer_display_mode", "OFF").uppercase(Locale.US)
        customerDisplayBtAddress = db.setting("customer_display_bt_address", "")
        customerDisplayBtName = db.setting("customer_display_bt_name", "")
        if (customerDisplayMode == "WIFI") startCustomerDisplayLanServer()
        if (db.countUsers() == 0) firstAdmin() else login()
    }

    override fun onDestroy() {
        stopBluetoothScanner()
        stopCustomerDisplayTransport()
        btExecutor.shutdownNow(); customerDisplayExecutor.shutdownNow(); scanExecutor.shutdownNow(); syncExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (scannerMode == "BT_HID" && username.isNotBlank() && event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode
            if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                val raw = hidBuffer.toString().trim(); hidBuffer.clear()
                if (raw.isNotEmpty()) { consumeExternalScanCode(raw); return true }
            } else { val ch = event.unicodeChar.toChar(); if (ch.code >= 32 && ch != '\u007F') hidBuffer.append(ch) }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun consumeExternalScanCode(rawCode: String) {
        val clean = rawCode.trim(); if (clean.isEmpty()) return
        if (clean.startsWith(CART_STATE_PREFIX)) {
            val jsonStr = clean.removePrefix(CART_STATE_PREFIX).trim()
            runOnUiThread { applyIncomingCartStateToDisplay(jsonStr) }
            return
        }
        scanExecutor.execute {
            if (clean.startsWith(PRD_JSON_PREFIX)) {
                val jsonPart = clean.removePrefix(PRD_JSON_PREFIX).trim()
                try {
                    val obj = JSONObject(jsonPart)
                    val statusMsg = db.upsertProductFromBt(obj, sellerDisplay())
                    runOnUiThread {
                        playScanBeep()
                        msg(statusMsg)
                        if (activeTab == "Artículos" || (activeTab == "Ventas" && selectedSalesCategory != null)) {
                            renderApp()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread { msg("Error PRD_JSON: ${e.message ?: "JSON inválido"}") }
                }
                return@execute
            }
            val foundId = db.findProduct(clean)
            runOnUiThread {
                when (scanPurpose) {
                    "PRODUCT_FORM", "PRODUCT" -> { playScanBeep(); productBarcodeField?.setText(clean); msg("Código escaneado: $clean") }
                    "RETURN_RECEIPT" -> { playScanBeep(); onReturnBarcodeScanned?.invoke(clean) }
                    else -> {
                        if (foundId != null) {
                            playScanBeep()
                            addToCart(foundId)
                            msg("Agregado por BT: $clean")
                        } else msg("Código no encontrado: $clean")
                    }
                }
            }
        }
    }

    private fun buildProductPayloadJson(p: Array<String>, stockMode: String = "SET"): String {
        val obj = JSONObject().apply {
            put("name", p[1])
            put("price", p[2].toDoubleOrNull() ?: 0.0)
            put("stock", p[3].toDoubleOrNull() ?: 0.0)
            put("stockMode", stockMode)
            put("barcode", p[4])
            put("tax", p[5].toDoubleOrNull() ?: 0.0)
            put("discount", p[6].toDoubleOrNull() ?: 0.0)
            put("weight", p[7].toDoubleOrNull() ?: 0.0)
            put("promoBuy", p[8].toIntOrNull() ?: 0)
            put("promoPay", p[9].toIntOrNull() ?: 0)
            put("category", p[10].ifBlank { "Alimentos" })
            put("discountScope", p[11].ifBlank { "AFILIADO" })
            put("promoScope", p[12].ifBlank { "AFILIADO" })
            put("secondDiscount", p[13].toDoubleOrNull() ?: 0.0)
            put("secondScope", p[14].ifBlank { "AFILIADO" })
            put("discountDays", p[15])
            put("minDiscountAmount", p[16].toDoubleOrNull() ?: 0.0)
            put("minDiscountScope", p[17].ifBlank { "AFILIADO" })
        }
        return "$PRD_JSON_PREFIX${obj}"
    }

    private fun sendProductOverBluetooth(p: Array<String>, stockMode: String = "SET") {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) { msg("Active el Bluetooth para enviar"); return }
        val targetAddr = btSenderAddress.ifBlank { db.setting("bt_peer_address", "") }.trim()
        val payload = buildProductPayloadJson(p, stockMode)
        btExecutor.execute {
            try {
                val activeSock = btClientSocket
                if (activeSock != null && activeSock.isConnected) {
                    val out = PrintWriter(OutputStreamWriter(activeSock.outputStream, Charsets.UTF_8), true)
                    out.println(payload)
                    out.flush()
                    runOnUiThread { msg("Enviado por BT: ${p[1]}") }
                    return@execute
                }
                if (targetAddr.isBlank()) {
                    runOnUiThread { msg("Seleccione el dispositivo destino en BT → Destino envío SPP") }
                    return@execute
                }
                val device = adapter.getRemoteDevice(targetAddr)
                val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
                sock.connect()
                sock.outputStream.use { os ->
                    val writer = PrintWriter(OutputStreamWriter(os, Charsets.UTF_8), true)
                    writer.println(payload)
                    writer.flush()
                }
                try { sock.close() } catch (_: Exception) { }
                runOnUiThread { msg("Enviado por BT: ${p[1]}") }
            } catch (_: SecurityException) {
                runOnUiThread { msg("Permiso Bluetooth denegado al enviar") }
            } catch (e: Exception) {
                runOnUiThread { msg("Error enviando BT: ${e.message ?: "conexión"}") }
            }
        }
    }

    private fun stopBluetoothScanner() {
        btStopFlag.set(true); btServerRunning = false; btScanReaderRunning = false; btConnectedDeviceName = ""
        try { btClientSocket?.close() } catch (_: Exception) { }
        try { btServerSocket?.close() } catch (_: Exception) { }
        btClientSocket = null; btServerSocket = null
    }

    private fun attachScanReaderIfNeeded(socket: BluetoothSocket) {
        if (btScanReaderRunning) return
        btScanReaderRunning = true
        btExecutor.execute {
            try {
                BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8)).use { reader ->
                    while (!btStopFlag.get()) {
                        val line = reader.readLine() ?: break
                        if (line.isNotBlank()) consumeExternalScanCode(line)
                    }
                }
            } catch (_: Exception) { } finally {
                btScanReaderRunning = false
            }
        }
    }

    private fun startBluetoothPhoneServer() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) { msg("Active el Bluetooth en este dispositivo"); return }
        if (btClientSocket?.isConnected == true && btServerRunning) {
            scannerMode = "BT_PHONE"; renderApp(); msg("Servidor BT ya activo con $btConnectedDeviceName"); return
        }
        stopBluetoothScanner(); btStopFlag.set(false); btServerRunning = true; scannerMode = "BT_PHONE"; renderApp(); msg("Esperando 2.º celular por Bluetooth...")
        btExecutor.execute {
            try {
                val server = adapter.listenUsingRfcommWithServiceIPv4OrInsecure(adapter); btServerSocket = server
                while (!btStopFlag.get()) {
                    val socket = try { server.accept() } catch (_: Exception) { null } ?: break
                    btClientSocket = socket
                    val devName = try { socket.remoteDevice?.name ?: "2do Celular" } catch (_: SecurityException) { "2do Celular" }
                    val devAddr = try { socket.remoteDevice?.address ?: "" } catch (_: SecurityException) { "" }
                    if (devAddr.isNotBlank()) { btSenderAddress = devAddr; db.setSetting("bt_peer_address", devAddr) }
                    runOnUiThread { btConnectedDeviceName = devName; renderApp(); msg("Conectado con $devName") }
                    attachScanReaderIfNeeded(socket)
                }
            } catch (_: SecurityException) { runOnUiThread { msg("Permiso Bluetooth denegado") } } catch (_: Exception) { } finally { btServerRunning = false; runOnUiThread { if (username.isNotBlank()) renderApp() } }
        }
    }

    private fun connectBluetoothPhoneClient(device: BluetoothDevice) {
        if (btClientSocket?.isConnected == true && btSenderAddress.equals(device.address, ignoreCase = true)) {
            scannerMode = "BT_PHONE"; attachScanReaderIfNeeded(btClientSocket!!); renderApp(); return
        }
        stopBluetoothScanner(); btStopFlag.set(false); scannerMode = "BT_PHONE"
        btSenderAddress = device.address; db.setSetting("bt_peer_address", device.address); renderApp()
        btExecutor.execute {
            try {
                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID); socket.connect(); btClientSocket = socket
                val devName = try { device.name ?: device.address } catch (_: SecurityException) { device.address }
                runOnUiThread { btConnectedDeviceName = devName; renderApp(); msg("Emparejado con $devName") }
                attachScanReaderIfNeeded(socket)
            } catch (_: Exception) { runOnUiThread { msg("No se pudo conectar con el 2.º celular") } } finally { btConnectedDeviceName = ""; runOnUiThread { if (username.isNotBlank()) renderApp() } }
        }
    }

    private fun BluetoothAdapter.listenUsingRfcommWithServiceIPv4OrInsecure(adapter: BluetoothAdapter): BluetoothServerSocket =
        try { adapter.listenUsingRfcommWithServiceRecord("JMA_POS_SCANNER", SPP_UUID) } catch (_: Exception) { adapter.listenUsingInsecureRfcommWithServiceRecord("JMA_POS_SCANNER", SPP_UUID) }

    // ================= PANTALLA DEL CLIENTE & DIAPOSITIVAS =================

    private fun localHotspotIp(): String {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "192.168.43.1"
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("172.") || ip.startsWith("10.")) return ip
                    }
                }
            }
            "192.168.43.1"
        } catch (_: Exception) { "192.168.43.1" }
    }

    private fun stopCustomerDisplayTransport() {
        customerDisplayServerRunning.set(false)
        try { customerDisplayServerSocket?.close() } catch (_: Exception) { }
        customerDisplayServerSocket = null
        try { customerDisplayBtSocket?.close() } catch (_: Exception) { }
        customerDisplayBtSocket = null
        customerDisplayLanClients.forEach { try { it.close() } catch (_: Exception) { } }
        customerDisplayLanClients.clear()
    }

    private fun startCustomerDisplayLanServer() {
        stopCustomerDisplayTransport()
        customerDisplayServerRunning.set(true)
        customerDisplayExecutor.execute {
            try {
                val server = ServerSocket(CUSTOMER_DISPLAY_PORT)
                customerDisplayServerSocket = server
                while (customerDisplayServerRunning.get()) {
                    val client: Socket = try { server.accept() } catch (_: Exception) { null } ?: break
                    customerDisplayExecutor.execute {
                        try {
                            val out = PrintWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8), true)
                            customerDisplayLanClients.add(out)
                            if (lastCartStateJson.isNotBlank()) out.println("$CART_STATE_PREFIX$lastCartStateJson")
                            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                            while (customerDisplayServerRunning.get()) {
                                val line = reader.readLine() ?: break
                                if (line == "PING") out.println("PONG")
                            }
                        } catch (_: Exception) { } finally {
                            try { client.close() } catch (_: Exception) { }
                        }
                    }
                }
            } catch (_: Exception) { } finally { customerDisplayServerRunning.set(false) }
        }
    }

    private fun connectCustomerDisplayBluetooth(device: BluetoothDevice) {
        if (scannerMode == "BT_PHONE" && btClientSocket?.isConnected == true) {
            msg("El canal BT está en uso por inventario. Use Wi-Fi Hotspot o desconecte inventario BT.")
            return
        }
        stopCustomerDisplayTransport()
        customerDisplayMode = "BT"
        customerDisplayBtAddress = device.address
        customerDisplayBtName = try { device.name ?: device.address } catch (_: SecurityException) { device.address }
        db.setSetting("customer_display_mode", "BT")
        db.setSetting("customer_display_bt_address", customerDisplayBtAddress)
        db.setSetting("customer_display_bt_name", customerDisplayBtName)
        customerDisplayExecutor.execute {
            try {
                val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
                sock.connect()
                customerDisplayBtSocket = sock
                runOnUiThread {
                    msg("Pantalla cliente conectada por BT: $customerDisplayBtName")
                    emitCustomerDisplayState(force = true)
                }
            } catch (_: Exception) {
                runOnUiThread { msg("No se pudo conectar la pantalla cliente por BT") }
            }
        }
    }

    private fun connectCustomerDisplayLanClient(hostIp: String) {
        val cleanIp = hostIp.trim()
        if (cleanIp.isEmpty()) { msg("Ingrese la IP del Hotspot del POS principal"); return }
        stopCustomerDisplayTransport()
        customerDisplayMode = "WIFI"
        db.setSetting("customer_display_mode", "WIFI")
        db.setSetting("customer_display_host_ip", cleanIp)
        customerDisplayExecutor.execute {
            try {
                val sock = Socket(cleanIp, CUSTOMER_DISPLAY_PORT)
                val out = PrintWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8), true)
                customerDisplayLanClients.add(out)
                runOnUiThread {
                    msg("Conectado a POS principal ($cleanIp:$CUSTOMER_DISPLAY_PORT)")
                    openCustomerDisplayWindow()
                }
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith(CART_STATE_PREFIX)) {
                        val jsonStr = line.removePrefix(CART_STATE_PREFIX).trim()
                        runOnUiThread { applyIncomingCartStateToDisplay(jsonStr) }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { msg("Error conectando por Wi-Fi: ${e.message ?: "red"}") }
            }
        }
    }

    private fun buildCartStatePayload(clearedAfterSale: Boolean = false): JSONObject {
        val isAffiliate = selectedCustomer != null
        val minDiscThreshold = db.setting("min_discount_amount", "0").replace(',', '.').toDoubleOrNull() ?: 0.0
        val appliedCart = evaluateCartLines(cart, isAffiliate, minDiscThreshold)
        val itemsArr = JSONArray()
        var totalUnits = 0.0
        var subtotalSum = 0.0
        var taxSum = 0.0
        var grandTotal = 0.0

        cart.forEachIndexed { idx, raw ->
            val eff = appliedCart.getOrElse(idx) { raw }
            val hasTax = eff.tax > 0.0
            val hasDisc = (eff.discount > 0.0) || (eff.secondDiscountPct > 0.0) || (eff.promoBuy > 1 && eff.promoPay in 1 until eff.promoBuy)
            val taxLabel = when {
                hasTax && hasDisc -> "+${eff.tax.toInt()}% y -${eff.discount.toInt().coerceAtLeast(eff.secondDiscountPct.toInt())}%"
                hasDisc -> "-${eff.discount.toInt().coerceAtLeast(eff.secondDiscountPct.toInt())}%"
                hasTax -> "${eff.tax.toInt()}%"
                else -> "0"
            }
            val qtyNum = if (eff.qty % 1.0 == 0.0) eff.qty.toInt().toString() else String.format(Locale.US, "%.2f", eff.qty)
            itemsArr.put(JSONObject().apply {
                put("qty", qtyNum)
                put("name", eff.name)
                put("description", raw.resolvedDescription())
                put("unitPrice", String.format(Locale.US, "%.2f", eff.price))
                put("taxLabel", taxLabel)
                put("lineTotal", String.format(Locale.US, "%.2f", eff.total))
            })
            totalUnits += eff.qty
            subtotalSum += eff.subtotal
            taxSum += eff.taxAmount
            grandTotal += eff.total
        }

        val affiliateLabel = selectedCustomer?.get(0)?.takeIf { it.isNotBlank() } ?: "Consumidor final"
        val unitsStr = if (totalUnits % 1.0 == 0.0) totalUnits.toInt().toString() else String.format(Locale.US, "%.2f", totalUnits)

        return JSONObject().apply {
            put("affiliate", affiliateLabel)
            put("itemCount", unitsStr)
            put("subtotal", String.format(Locale.US, "%.2f", subtotalSum))
            put("tax", String.format(Locale.US, "%.2f", taxSum))
            put("total", String.format(Locale.US, "%.2f", grandTotal))
            put("clearedAfterSale", clearedAfterSale)
            put("items", itemsArr)
        }
    }

    private fun emitCustomerDisplayState(clearedAfterSale: Boolean = false, force: Boolean = false) {
        val payload = buildCartStatePayload(clearedAfterSale)
        val jsonStr = payload.toString()
        if (!force && jsonStr == lastCartStateJson) return
        lastCartStateJson = jsonStr
        activeCustomerDisplayUpdater?.invoke(payload, clearedAfterSale)

        val wire = "$CART_STATE_PREFIX$jsonStr"
        when (customerDisplayMode) {
            "WIFI" -> {
                customerDisplayExecutor.execute {
                    val dead = mutableListOf<PrintWriter>()
                    customerDisplayLanClients.forEach { out ->
                        try { out.println(wire); out.flush() } catch (_: Exception) { dead.add(out) }
                    }
                    customerDisplayLanClients.removeAll(dead)
                }
            }
            "BT" -> {
                val sock = customerDisplayBtSocket ?: return
                btExecutor.execute {
                    try {
                        val out = PrintWriter(OutputStreamWriter(sock.outputStream, Charsets.UTF_8), true)
                        out.println(wire); out.flush()
                    } catch (_: Exception) { }
                }
            }
        }
    }

    private fun loadSlideItems(): JSONArray {
        val raw = db.setting("customer_slides_json", "[]")
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    private fun appendSlideMediaUris(data: Intent?) {
        if (data == null) return
        val arr = loadSlideItems()
        val existing = HashSet<String>().apply {
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("uri")?.let { add(it) }
        }
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
        }
        data.data?.let { uris.add(it) }

        var added = 0
        uris.forEach { uri ->
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
            val mime = contentResolver.getType(uri).orEmpty()
            val kind = if (mime.startsWith("video/")) "VIDEO" else "IMAGE"
            val s = uri.toString()
            if (s !in existing) {
                arr.put(JSONObject().apply { put("uri", s); put("type", kind) })
                existing.add(s)
                added++
            }
        }
        db.setSetting("customer_slides_json", arr.toString())
        msg(if (added > 0) "Agregados $added archivos a diapositivas (total ${arr.length()})" else "Sin archivos nuevos")
        if (activeTab == "Diapositivas") renderApp()
    }

    private fun showCustomerDisplayMenuDialog() {
        val ip = localHotspotIp()
        val items = arrayOf(
            "Conectar por Bluetooth (elegir dispositivo)",
            "Servidor Wi-Fi Hotspot (este POS: $ip:$CUSTOMER_DISPLAY_PORT)",
            "Conectar a POS por Wi-Fi Hotspot (ingresar IP)",
            "Abrir vista de pantalla cliente (solo lectura)",
            "Configurar diapositivas (fotos y videos sin límite)",
            "Desactivar pantalla cliente"
        )
        AlertDialog.Builder(this)
            .setTitle("Pantalla para el cliente")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
                        val bonded = try { adapter?.bondedDevices?.toList().orEmpty() } catch (_: SecurityException) { emptyList() }
                        if (bonded.isEmpty()) msg("Empareje el dispositivo de pantalla en Ajustes de Bluetooth")
                        else {
                            val labels = bonded.map { d -> val n = try { d.name ?: "BT" } catch (_: SecurityException) { "BT" }; "$n (${d.address})" }.toTypedArray()
                            AlertDialog.Builder(this).setTitle("Seleccionar pantalla BT").setItems(labels) { _, idx -> connectCustomerDisplayBluetooth(bonded[idx]) }.show()
                        }
                    }
                    1 -> {
                        customerDisplayMode = "WIFI"
                        db.setSetting("customer_display_mode", "WIFI")
                        startCustomerDisplayLanServer()
                        emitCustomerDisplayState(force = true)
                        msg("Servidor Hotspot activo en $ip:$CUSTOMER_DISPLAY_PORT")
                    }
                    2 -> {
                        val inp = EditText(this).apply {
                            hint = "IP del POS principal (ej. 192.168.43.1)"
                            setText(db.setting("customer_display_host_ip", ip))
                        }
                        AlertDialog.Builder(this).setTitle("Conectar a POS por Wi-Fi").setView(inp)
                            .setPositiveButton("Conectar") { _, _ -> connectCustomerDisplayLanClient(inp.text.toString()) }
                            .setNegativeButton("Cancelar", null).show()
                    }
                    3 -> openCustomerDisplayWindow()
                    4 -> { activeTab = "Diapositivas"; renderApp() }
                    5 -> {
                        customerDisplayMode = "OFF"
                        db.setSetting("customer_display_mode", "OFF")
                        stopCustomerDisplayTransport()
                        activeCustomerDisplayDialog?.dismiss()
                        msg("Pantalla cliente desactivada")
                    }
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun openCustomerDisplayWindow() {
        activeCustomerDisplayDialog?.dismiss()
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val slideContainer = FrameLayout(this).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) }
        val slideImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = FrameLayout.LayoutParams(-1, -1); visibility = View.GONE }
        val slideSurface = SurfaceView(this).apply { layoutParams = FrameLayout.LayoutParams(-1, -1); visibility = View.GONE }
        slideContainer.addView(slideImage)
        slideContainer.addView(slideSurface)
        root.addView(slideContainer)

        val cartLayer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20f), dp(20f), dp(20f), dp(20f))
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
        }
        val affiliateTv = TextView(this).apply { textSize = 20f; setTextColor(redPure); setTypeface(null, Typeface.BOLD) }
        val itemsScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10f); bottomMargin = dp(10f) } }
        val itemsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        itemsScroll.addView(itemsList)
        val totalsTv = TextView(this).apply { textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD) }
        cartLayer.addView(affiliateTv)
        cartLayer.addView(itemsScroll)
        cartLayer.addView(totalsTv)
        root.addView(cartLayer)

        var slideIndex = 0
        var mediaPlayer: MediaPlayer? = null
        var isShowingCart = false
        var postSaleHold = false
        lateinit var playCurrentSlide: () -> Unit

        val advanceSlideRunnable = object : Runnable {
            override fun run() {
                if (isShowingCart || postSaleHold) return
                val slides = loadSlideItems()
                if (slides.length() == 0) return
                slideIndex = (slideIndex + 1) % slides.length()
                playCurrentSlide()
            }
        }

        val resumeAfterSaleRunnable = Runnable {
            postSaleHold = false
            if (!isShowingCart && loadSlideItems().length() > 0) {
                cartLayer.visibility = View.GONE
                slideContainer.visibility = View.VISIBLE
                playCurrentSlide()
            }
        }

        fun releasePlayer() {
            try { mediaPlayer?.stop() } catch (_: Exception) { }
            try { mediaPlayer?.release() } catch (_: Exception) { }
            mediaPlayer = null
        }

        playCurrentSlide = {
            mainHandler.removeCallbacks(advanceSlideRunnable)
            releasePlayer()
            val slides = loadSlideItems()
            if (slides.length() == 0) {
                slideImage.visibility = View.GONE
                slideSurface.visibility = View.GONE
            } else {
                if (slideIndex >= slides.length()) slideIndex = 0
                val item = slides.optJSONObject(slideIndex)
                if (item != null) {
                    val uri = Uri.parse(item.optString("uri", ""))
                    val type = item.optString("type", "IMAGE")
                    if (type == "VIDEO") {
                        slideImage.visibility = View.GONE
                        slideSurface.visibility = View.VISIBLE
                        try {
                            val mp = MediaPlayer().apply {
                                setDataSource(this@MainActivity, uri)
                                setVolume(0f, 0f)
                                setOnCompletionListener {
                                    slideIndex = (slideIndex + 1) % slides.length()
                                    playCurrentSlide()
                                }
                                setOnPreparedListener { start() }
                                prepareAsync()
                            }
                            mediaPlayer = mp
                        } catch (_: Exception) {
                            mainHandler.postDelayed(advanceSlideRunnable, 10_000L)
                        }
                    } else {
                        slideSurface.visibility = View.GONE
                        slideImage.visibility = View.VISIBLE
                        try {
                            contentResolver.openInputStream(uri)?.use { stream ->
                                slideImage.setImageBitmap(BitmapFactory.decodeStream(stream))
                            }
                        } catch (_: Exception) { }
                        mainHandler.postDelayed(advanceSlideRunnable, 10_000L)
                    }
                }
            }
        }

        fun renderPayload(payload: JSONObject, clearedAfterSale: Boolean) {
            val items = payload.optJSONArray("items") ?: JSONArray()
            val hasItems = items.length() > 0
            val affiliate = payload.optString("affiliate", "Consumidor final")
            val itemCount = payload.optString("itemCount", "0")
            val subtotal = payload.optString("subtotal", "0.00")
            val tax = payload.optString("tax", "0.00")
            val total = payload.optString("total", "0.00")

            affiliateTv.text = "Afiliado: $affiliate"
            itemsList.removeAllViews()
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8f), 0, dp(8f))
                }
                row.addView(TextView(this).apply {
                    text = "${it.optString("qty")} × ${it.optString("name")}  |  USD ${it.optString("lineTotal")}"
                    textSize = 17f; setTextColor(ink); setTypeface(null, Typeface.BOLD)
                })
                row.addView(TextView(this).apply {
                    text = "${it.optString("description")} · P.Unit: USD ${it.optString("unitPrice")} · Imp: ${it.optString("taxLabel")}"
                    textSize = 13f; setTextColor(muted)
                })
                itemsList.addView(row)
            }
            totalsTv.text = "Artículos: $itemCount   |   Subtotal: USD $subtotal   |   ITBMS: USD $tax   |   Total: USD $total"

            mainHandler.removeCallbacks(resumeAfterSaleRunnable)
            if (hasItems) {
                isShowingCart = true
                postSaleHold = false
                mainHandler.removeCallbacks(advanceSlideRunnable)
                releasePlayer()
                slideContainer.visibility = View.GONE
                cartLayer.visibility = View.VISIBLE
            } else {
                isShowingCart = false
                if (clearedAfterSale && loadSlideItems().length() > 0) {
                    postSaleHold = true
                    cartLayer.visibility = View.VISIBLE
                    slideContainer.visibility = View.GONE
                    mainHandler.postDelayed(resumeAfterSaleRunnable, 10_000L)
                } else if (loadSlideItems().length() > 0) {
                    postSaleHold = false
                    cartLayer.visibility = View.GONE
                    slideContainer.visibility = View.VISIBLE
                    playCurrentSlide()
                } else {
                    cartLayer.visibility = View.VISIBLE
                    slideContainer.visibility = View.GONE
                }
            }
        }

        activeCustomerDisplayUpdater = { payload, cleared -> renderPayload(payload, cleared) }
        activeCustomerDisplayActivityNotify = {
            if (postSaleHold) {
                mainHandler.removeCallbacks(resumeAfterSaleRunnable)
                postSaleHold = false
                renderPayload(buildCartStatePayload(false), false)
            }
        }

        val initialPayload = if (lastCartStateJson.isNotBlank()) {
            try { JSONObject(lastCartStateJson) } catch (_: Exception) { buildCartStatePayload(false) }
        } else buildCartStatePayload(false)
        renderPayload(initialPayload, false)

        dialog.setOnDismissListener {
            activeCustomerDisplayUpdater = null
            activeCustomerDisplayActivityNotify = null
            mainHandler.removeCallbacks(advanceSlideRunnable)
            mainHandler.removeCallbacks(resumeAfterSaleRunnable)
            releasePlayer()
            activeCustomerDisplayDialog = null
        }
        activeCustomerDisplayDialog = dialog
        dialog.setContentView(root)
        dialog.show()
    }

    private fun applyIncomingCartStateToDisplay(jsonStr: String) {
        try {
            val obj = JSONObject(jsonStr)
            lastCartStateJson = obj.toString()
            if (activeCustomerDisplayDialog == null) openCustomerDisplayWindow()
            activeCustomerDisplayUpdater?.invoke(obj, obj.optBoolean("clearedAfterSale", false))
        } catch (_: Exception) { }
    }

    private fun renderSlidesTab(body: LinearLayout) {
        val slides = loadSlideItems()
        body.addView(TextView(this).apply { text = "Diapositivas pantalla cliente (${slides.length()})"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        body.addView(TextView(this).apply {
            text = "Fotos: 10 s · Videos: sin audio hasta terminar · Pausa inmediata al entrar artículos · Reanuda tras 10 s sin actividad luego de cobrar."
            textSize = 13f; setTextColor(muted); setPadding(0, dp(4f), 0, dp(10f))
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Subir fotos / videos"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                startActivityForResult(intent, reqSlidesMediaCode)
            }
        })
        row.addView(Button(this).apply {
            text = "Limpiar lista"; isAllCaps = false; setTextColor(redPure); background = roundBg(Color.WHITE, 10f, redPure)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { db.setSetting("customer_slides_json", "[]"); renderApp() }
        })
        body.addView(row)
        val listCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        for (i in 0 until slides.length()) {
            val it = slides.optJSONObject(i) ?: continue
            listCard.addView(TextView(this).apply {
                text = "${i + 1}. [${it.optString("type")}] ${it.optString("uri").takeLast(45)}"
                textSize = 12.5f; setTextColor(ink); setPadding(0, dp(4f), 0, dp(4f))
            })
        }
        body.addView(listCard)
    }

    private fun showBluetoothPairingDialog() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { msg("Bluetooth no disponible"); return }
        val bonded = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: SecurityException) { emptyList() }
        val labels = bonded.map { d -> val n = try { d.name ?: "Dispositivo BT" } catch (_: SecurityException) { "Dispositivo BT" }; "$n (${d.address})" }.toTypedArray()
        val options = arrayOf(
            "Escáner inalámbrico (HID / teclado BT)",
            "Recibir códigos y productos (Servidor BT)",
            "Conectar a 2.º celular emparejado",
            "Destino de envío SPP (elegir equipo)",
            "Usar cámara del dispositivo",
            "Desconectar Bluetooth"
        )
        AlertDialog.Builder(this).setTitle("Configurar escáner Bluetooth").setItems(options) { _, which ->
            when (which) {
                0 -> { stopBluetoothScanner(); scannerMode = "BT_HID"; msg("Modo escáner inalámbrico activo."); renderApp() }
                1 -> startBluetoothPhoneServer()
                2 -> if (bonded.isEmpty()) msg("Empareje el 2.º celular en Ajustes de Bluetooth primero") else AlertDialog.Builder(this).setTitle("Seleccionar 2.º celular").setItems(labels) { _, idx -> connectBluetoothPhoneClient(bonded[idx]) }.setNegativeButton("Cancelar", null).show()
                3 -> if (bonded.isEmpty()) msg("Empareje el dispositivo en Ajustes de Bluetooth primero") else AlertDialog.Builder(this).setTitle("Destino para enviar PRD_JSON").setItems(labels) { _, idx -> btSenderAddress = bonded[idx].address; db.setSetting("bt_peer_address", btSenderAddress); msg("Destino guardado: ${labels[idx]}") }.setNegativeButton("Cancelar", null).show()
                4 -> { stopBluetoothScanner(); scannerMode = "CAMERA"; renderApp(); startBarcodeScan("SALE") }
                5 -> { stopBluetoothScanner(); scannerMode = "CAMERA"; renderApp() }
            }
        }.setNegativeButton("Cerrar", null).show()
    }

    private fun showBluetoothPrinterSearchDialog() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { msg("Bluetooth no disponible"); return }
        if (!adapter.isEnabled) { msg("Active el Bluetooth para buscar impresoras"); return }
        val found = LinkedHashMap<String, String>()
        try { adapter.bondedDevices?.forEach { d -> found[d.address] = "${d.name ?: "BT"} (${d.address})" } } catch (_: SecurityException) { }
        val listAdapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, found.values.toMutableList())
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (BluetoothDevice.ACTION_FOUND == intent?.action) {
                    val dev: BluetoothDevice? = @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    val addr = dev?.address ?: return
                    val name = try { dev.name ?: "Impresora BT" } catch (_: SecurityException) { "Impresora BT" }
                    if (!found.containsKey(addr)) { found[addr] = "$name ($addr)"; listAdapter.clear(); listAdapter.addAll(found.values); listAdapter.notifyDataSetChanged() }
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
        try { registerReceiver(receiver, filter) } catch (_: Exception) { }
        try { adapter.startDiscovery() } catch (_: SecurityException) { }
        val dlg = AlertDialog.Builder(this).setTitle("Buscar impresora Bluetooth 58mm").setAdapter(listAdapter) { _, idx ->
            try { adapter.cancelDiscovery() } catch (_: Exception) { }
            val addr = found.keys.elementAtOrNull(idx) ?: return@setAdapter
            db.setSetting("bt_printer_address", addr); msg("Impresora guardada: $addr"); renderApp()
        }.setNegativeButton("Cerrar", null).create()
        dlg.setOnDismissListener {
            try { adapter.cancelDiscovery() } catch (_: Exception) { }
            try { unregisterReceiver(receiver) } catch (_: Exception) { }
        }
        dlg.show()
    }

    private fun buildBackupJson(): String {
        val customersArr = JSONArray()
        db.customers().forEach { c ->
            customersArr.put(JSONObject().apply {
                put("cedula", c[0])
                put("name", c[1])
                put("email", c[2])
            })
        }
        val productsArr = JSONArray()
        db.products().forEach { p ->
            productsArr.put(JSONObject().apply {
                put("name", p[1])
                put("price", p[2].toDoubleOrNull() ?: 0.0)
                put("stock", p[3].toDoubleOrNull() ?: 0.0)
                put("stockMode", "SET")
                put("barcode", p[4])
                put("tax", p[5].toDoubleOrNull() ?: 0.0)
                put("discount", p[6].toDoubleOrNull() ?: 0.0)
                put("weight", p[7].toDoubleOrNull() ?: 0.0)
                put("promoBuy", p[8].toIntOrNull() ?: 0)
                put("promoPay", p[9].toIntOrNull() ?: 0)
                put("category", p[10].ifBlank { "Alimentos" })
                put("discountScope", p[11].ifBlank { "AFILIADO" })
                put("promoScope", p[12].ifBlank { "AFILIADO" })
                put("secondDiscount", p[13].toDoubleOrNull() ?: 0.0)
                put("secondScope", p[14].ifBlank { "AFILIADO" })
                put("discountDays", p[15])
                put("minDiscountAmount", p[16].toDoubleOrNull() ?: 0.0)
                put("minDiscountScope", p[17].ifBlank { "AFILIADO" })
            })
        }
        val settingsObj = JSONObject()
        db.allExportableSettings().forEach { (k, v) -> settingsObj.put(k, v) }
        return JSONObject().apply {
            put("version", 1)
            put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("business", db.setting("business_name", "JMA Montezuma"))
            put("customers", customersArr)
            put("products", productsArr)
            put("settings", settingsObj)
        }.toString(2)
    }

    private fun restoreBackupJson(raw: String): String {
        val root = JSONObject(raw)
        val customersArr = root.optJSONArray("customers") ?: JSONArray()
        val productsArr = root.optJSONArray("products") ?: JSONArray()
        val settingsObj = root.optJSONObject("settings")

        var restoredCustomers = 0
        var restoredProducts = 0
        var restoredSettings = 0

        val d = db.writableDatabase
        d.beginTransaction()
        try {
            for (i in 0 until customersArr.length()) {
                val c = customersArr.optJSONObject(i) ?: continue
                val ced = c.optString("cedula", "").trim()
                val name = c.optString("name", "").trim()
                val email = c.optString("email", "").trim()
                if (ced.isNotEmpty() && name.isNotEmpty()) {
                    db.upsertCustomerFromWeb(ced, name, email)
                    restoredCustomers++
                }
            }
            for (i in 0 until productsArr.length()) {
                val p = productsArr.optJSONObject(i) ?: continue
                if (p.optString("name", "").isNotBlank()) {
                    db.upsertProductFromBt(p, sellerDisplay())
                    restoredProducts++
                }
            }
            if (settingsObj != null) {
                val keys = settingsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.startsWith("seller_name_") || k == "app_icon_path" || k == "receipt_logo_path") continue
                    db.setSetting(k, settingsObj.optString(k, ""))
                    restoredSettings++
                }
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        btSenderAddress = db.setting("bt_peer_address", btSenderAddress)
        return "Restaurado: $restoredCustomers clientes, $restoredProducts artículos, $restoredSettings ajustes"
    }

    private fun triggerWebSync(showToastWhenEmpty: Boolean = false) {
        if (!isSyncing.compareAndSet(false, true)) return
        syncExecutor.execute {
            try {
                val synced = syncAfiliadosFromSupabase()
                runOnUiThread { if (synced > 0) { msg("Sincronizados $synced afiliados desde la web"); if (username.isNotBlank()) renderApp() } else if (showToastWhenEmpty) msg("No hay afiliados nuevos por sincronizar") }
            } catch (e: Exception) { runOnUiThread { if (showToastWhenEmpty) msg("Error al sincronizar: ${e.message ?: "red"}") } } finally { isSyncing.set(false) }
        }
    }

    private fun syncAfiliadosFromSupabase(): Int {
        val getConn = (URL("$SUPABASE_AFILIADOS_URL?synced_to_pos=eq.false&select=id,cedula,nombre,email").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 12_000; readTimeout = 12_000
            setRequestProperty("apikey", SUPABASE_ANON_KEY); setRequestProperty("Authorization", "Bearer $SUPABASE_ANON_KEY")
        }
        val rows = try {
            val code = getConn.responseCode
            val body = (if (code in 200..299) getConn.inputStream else getConn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code"); JSONArray(body)
        } finally { getConn.disconnect() }
        var count = 0
        for (i in 0 until rows.length()) {
            val obj = rows.getJSONObject(i); val id = obj.optString("id", "").trim(); val cedula = obj.optString("cedula", "").trim(); val nombre = obj.optString("nombre", "").trim(); val email = obj.optString("email", "").trim()
            if (id.isEmpty() || cedula.isEmpty() || nombre.isEmpty()) continue
            db.upsertCustomerFromWeb(cedula, nombre, email)
            if (markAfiliadoSyncedOnSupabase(id)) count++
        }
        return count
    }

    private fun markAfiliadoSyncedOnSupabase(id: String): Boolean {
        val conn = (URL("$SUPABASE_AFILIADOS_URL?id=eq.$id").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 12_000; readTimeout = 12_000
            setRequestProperty("apikey", SUPABASE_ANON_KEY); setRequestProperty("Authorization", "Bearer $SUPABASE_ANON_KEY")
            setRequestProperty("Content-Type", "application/json"); setRequestProperty("Prefer", "return=minimal"); setRequestProperty("X-HTTP-Method-Override", "PATCH")
        }
        return try { conn.outputStream.use { it.write("""{"synced_to_pos":true}""".toByteArray(Charsets.UTF_8)) }; conn.responseCode in 200..299 } finally { conn.disconnect() }
    }

    private fun firstAdmin() = authShell("Configurar administrador", true)
    private fun login() = authShell("Iniciar sesión", false)
    private fun roundBg(color: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat(); if (stroke != null) setStroke(dp(1.5f), stroke) }
    private fun cellBg(bgColor: Int = Color.WHITE, borderColor: Int = Color.rgb(209, 213, 219)) = GradientDrawable().apply { setColor(bgColor); setStroke(dp(1f), borderColor) }
    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Int) = dp(v.toFloat())
    private fun msg(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun customAppIconBitmap(): Bitmap? { val path = db.setting("app_icon_path", ""); if (path.isNotBlank()) { val f = File(path); if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { return it } }; return null }
    private fun logoBitmap(): Bitmap? {
        customAppIconBitmap()?.let { return it }
        for (name in listOf("jma_montezuma_logo.png", "icon.png", "logo.png")) try { assets.open(name).use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        for (resName in listOf("jma_montezuma_logo", "ic_launcher")) { val id = resources.getIdentifier(resName, "drawable", packageName).takeIf { it != 0 } ?: resources.getIdentifier(resName, "mipmap", packageName).takeIf { it != 0 }; if (id != null) BitmapFactory.decodeResource(resources, id)?.let { return it } }
        return null
    }
    private fun uploadedReceiptLogoBitmap(): Bitmap? {
        val localPath = db.setting("receipt_logo_path", ""); if (localPath.isNotBlank()) { val f = File(localPath); if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { return it } }
        val rawUri = db.setting("receipt_logo_uri", ""); if (rawUri.isNotBlank()) try { contentResolver.openInputStream(Uri.parse(rawUri))?.use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        return null
    }
    private fun receiptBitmap(): Bitmap? = uploadedReceiptLogoBitmap() ?: logoBitmap()
    private fun receiptLogoSizePx(): Pair<Int, Int> = when (db.setting("receipt_logo_size", "MEDIANO")) { "PEQUEÑO" -> dp(100f) to dp(48f); "GRANDE" -> dp(210f) to dp(105f); else -> dp(150f) to dp(74f) }

    private fun saveCroppedReceiptLogo(sourceUri: Uri, cropRatioHeight: Float = 0.65f) {
        val rawBmp = contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) } ?: return
        val baseW = rawBmp.width.coerceAtLeast(1)
        val baseH = rawBmp.height.coerceAtLeast(1)
        val targetH = (baseH * cropRatioHeight.coerceIn(0.35f, 1.0f)).toInt().coerceAtLeast(1)
        val top = ((baseH - targetH) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(rawBmp, 0, top, baseW, targetH)
        val outFile = File(filesDir, "receipt_logo.png")
        FileOutputStream(outFile).use { cropped.compress(Bitmap.CompressFormat.PNG, 95, it) }
        db.setSetting("receipt_logo_path", outFile.absolutePath)
        db.setSetting("receipt_logo_uri", sourceUri.toString())
        receiptLogoPreviewInSettings?.setImageBitmap(cropped)
    }

    private fun invoiceFieldEnabled(key: String): Boolean = db.setting(key, "1") != "0"

    private fun cropRoundedSquareIcon(source: Bitmap, zoomPercent: Int, cornerPercent: Int, outSize: Int = 512, backgroundColor: Int = Color.WHITE): Bitmap {
        val zoom = (zoomPercent.coerceIn(50, 150)) / 100f; val baseSide = minOf(source.width, source.height).toFloat(); val cropSide = (baseSide / zoom).coerceAtMost(minOf(source.width, source.height).toFloat())
        val left = ((source.width - cropSide) / 2f).coerceAtLeast(0f); val top = ((source.height - cropSide) / 2f).coerceAtLeast(0f)
        val square = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888); val sqCanvas = Canvas(square); val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        sqCanvas.drawColor(backgroundColor); sqCanvas.drawBitmap(source, Rect(left.toInt(), top.toInt(), (left + cropSide).toInt(), (top + cropSide).toInt()), RectF(0f, 0f, outSize.toFloat(), outSize.toFloat()), paint)
        val result = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888); val canvas = Canvas(result); val radius = outSize * (cornerPercent.coerceIn(0, 50) / 100f)
        canvas.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, outSize.toFloat(), outSize.toFloat()), radius, radius, Path.Direction.CW) }); canvas.drawBitmap(square, 0f, 0f, paint); square.recycle(); return result
    }

    private fun saveAndPinAppIcon(sourceUri: Uri, zoomPercent: Int, cornerPercent: Int) {
        val rawBmp = contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) } ?: throw IllegalArgumentException("No se pudo leer la imagen")
        val rounded = cropRoundedSquareIcon(rawBmp, zoomPercent, cornerPercent, 512, Color.WHITE)
        val file = File(filesDir, "app_icon_rounded.png"); FileOutputStream(file).use { rounded.compress(Bitmap.CompressFormat.PNG, 100, it) }
        db.setSetting("app_icon_path", file.absolutePath); db.setSetting("app_icon_zoom", zoomPercent.toString()); db.setSetting("app_icon_radius", cornerPercent.toString())
        val shortcutInfo = ShortcutInfoCompat.Builder(this, "jma_montezuma_pos_icon").setShortLabel(db.setting("business_name", "JMA Montezuma").ifBlank { "JMA Montezuma" }).setIcon(IconCompat.createWithBitmap(rounded)).setIntent(Intent(this, MainActivity::class.java).apply { action = Intent.ACTION_MAIN; addCategory(Intent.CATEGORY_LAUNCHER) }).build()
        if (ShortcutManagerCompat.isRequestPinShortcutSupported(this)) { ShortcutManagerCompat.requestPinShortcut(this, shortcutInfo, null); msg("Icono redondeado guardado.") } else msg("Icono guardado para la app.")
    }

    private fun showAppIconEditorDialog(sourceUri: Uri) {
        val rawBmp = contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) } ?: run { msg("No se pudo cargar la imagen"); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(12f)) }
        val preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(150f), dp(150f)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(10f) } }
        val savedZoom = db.setting("app_icon_zoom", "100").toIntOrNull()?.coerceIn(50, 150) ?: 100; val savedRad = db.setting("app_icon_radius", "32").toIntOrNull()?.coerceIn(0, 50) ?: 32
        val zoomLabel = TextView(this).apply { setTextColor(ink) }; val zoomSeek = SeekBar(this).apply { max = 100; progress = savedZoom - 50 }
        val radLabel = TextView(this).apply { setTextColor(ink) }; val radSeek = SeekBar(this).apply { max = 50; progress = savedRad }
        fun refreshPreview() { val z = 50 + zoomSeek.progress; val r = radSeek.progress; zoomLabel.text = "Tamaño / recorte: $z%"; radLabel.text = "Esquinas redondeadas: $r%"; preview.setImageBitmap(cropRoundedSquareIcon(rawBmp, z, r, 320, Color.WHITE)) }
        refreshPreview()
        val listener = object : SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { refreshPreview() }; override fun onStartTrackingTouch(s: SeekBar?) {}; override fun onStopTrackingTouch(s: SeekBar?) {} }
        zoomSeek.setOnSeekBarChangeListener(listener); radSeek.setOnSeekBarChangeListener(listener)
        box.addView(preview); box.addView(zoomLabel); box.addView(zoomSeek); box.addView(radLabel); box.addView(radSeek)
        AlertDialog.Builder(this).setTitle("Ajustar App icono").setView(box).setNegativeButton("Cancelar", null).setPositiveButton("Aplicar") { _, _ -> try { saveAndPinAppIcon(sourceUri, 50 + zoomSeek.progress, radSeek.progress); renderApp() } catch (e: Exception) { msg(e.message ?: "Error") } }.show()
    }

    private fun generateBarcodeBitmap(content: String, widthPx: Int = 520, heightPx: Int = 110): Bitmap? = try {
        val matrix = MultiFormatWriter().encode(content, BarcodeFormat.CODE_128, widthPx, heightPx)
        Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888).apply { for (x in 0 until widthPx) for (y in 0 until heightPx) setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE) }
    } catch (_: Exception) { null }

    private fun fmtInvoiceMoney(v: Double): String { val cur = db.setting("currency_symbol", "B/.").trim(); val formatted = String.format(Locale.US, "%.2f", v).replace('.', ','); return if (cur.equals("USD", true) || cur == "$") "$$formatted" else "$cur$formatted" }
    private fun sellerNameOnly(rawSeller: String): String { val cleaned = rawSeller.substringBefore("(").trim(); return if (cleaned.matches(Regex("\\d+"))) "Administrador" else cleaned.ifBlank { "Administrador" } }

    private fun bindSafeInsets(container: LinearLayout, headerOrTop: View, bottomBar: View? = null, baseTopPad: Int = 0) {
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()); val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            headerOrTop.setPadding(headerOrTop.paddingLeft, sb.top + dp(baseTopPad.toFloat()), headerOrTop.paddingRight, headerOrTop.paddingBottom)
            if (bottomBar != null) bottomBar.setPadding(sb.left, dp(6f), sb.right, maxOf(nb.bottom, dp(10f))) else container.setPadding(sb.left, 0, sb.right, nb.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun authShell(title: String, isFirst: Boolean) {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(redPure); layoutParams = ViewGroup.LayoutParams(-1, -1) }
        val sc = ScrollView(this).apply { layoutParams = ViewGroup.LayoutParams(-1, -1); isFillViewport = true }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(16f), dp(16f), dp(28f)) }
        sc.addView(col); outer.addView(sc); setContentView(outer); bindSafeInsets(outer, col, baseTopPad = 14)
        uploadedReceiptLogoBitmap()?.let { bmp -> val (w, h) = receiptLogoSizePx(); col.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(w, h).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(4f) } }) }
        col.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); setPadding(0, dp(6f), 0, dp(12f)) })
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 24f); setPadding(dp(18f), dp(20f), dp(18f), dp(20f)) }
        card.addView(TextView(this).apply { text = title; textSize = 22f; gravity = Gravity.CENTER; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(14f)) })
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        var activeField = "USER"; var userPin = ""; var passPin = ""
        fun makePinBox(hintText: String, onSelect: () -> Unit): TextView = TextView(this).apply { hint = hintText; textSize = 16f; setTextColor(ink); setHintTextColor(muted); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); isClickable = true; isFocusable = false; setOnClickListener { onSelect(); imm?.hideSoftInputFromWindow(windowToken, 0) } }
        lateinit var uBox: TextView; lateinit var pBox: TextView
        fun refreshBoxes() { uBox.text = userPin; pBox.text = "*".repeat(passPin.length); uBox.background = roundBg(bgGray, 10f, if (activeField == "USER") redPure else Color.TRANSPARENT); pBox.background = roundBg(bgGray, 10f, if (activeField == "PASS") redPure else Color.TRANSPARENT) }
        uBox = makePinBox("Usuario (4 dígitos)") { activeField = "USER"; refreshBoxes() }; pBox = makePinBox("Contraseña (4 dígitos)") { activeField = "PASS"; refreshBoxes() }; refreshBoxes()
        card.addView(uBox); card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(8f)) }); card.addView(pBox)
        window.decorView.post { imm?.hideSoftInputFromWindow(outer.windowToken, 0) }
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "BORRAR", "0", "⌫")
        for (r in 0 until 4) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            for (c in 0 until 3) {
                val k = keys[r * 3 + c]
                row.addView(Button(this).apply {
                    text = k; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { if (c > 0) leftMargin = dp(8f) }
                    setOnClickListener {
                        if (activeField == "PASS") when (k) { "BORRAR" -> passPin = ""; "⌫" -> if (passPin.isNotEmpty()) passPin = passPin.dropLast(1); else -> if (passPin.length < 4) passPin += k }
                        else when (k) { "BORRAR" -> userPin = ""; "⌫" -> if (userPin.isNotEmpty()) userPin = userPin.dropLast(1); else -> if (userPin.length < 4) userPin += k }
                        refreshBoxes()
                    }
                })
            }
            card.addView(row)
        }
        card.addView(Button(this).apply {
            text = "CONTINUAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 12f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) }
            setOnClickListener {
                if (userPin.length != 4 || passPin.length != 4) { msg("Ingrese 4 dígitos en usuario y 4 dígitos en contraseña"); return@setOnClickListener }
                try {
                    if (isFirst) { db.createUser(userPin, passPin, "ADMIN"); msg("Administrador creado"); login() }
                    else { val r = db.role(userPin, passPin); if (r == null) msg("Credenciales incorrectas o usuario inactivo") else { username = userPin; role = r; activeTab = "Ventas"; selectedSalesCategory = null; renderApp(); triggerWebSync(false) } }
                } catch (_: Exception) { msg("Revise usuario y contraseña de 4 dígitos") }
            }
        })
        col.addView(card)
    }

    private fun sellerDisplay(): String { val custom = db.setting("seller_name_$username", ""); return if (custom.isNotBlank()) "$custom ($username)" else username }

    private fun adminCredentialsGate(title: String = "Autorización administrador", next: () -> Unit) {
        if (role == "ADMIN") { next(); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(10f), dp(16f), dp(10f)) }
        var activeField = "USER"; var uPin = ""; var pPin = ""
        val uBox = TextView(this).apply { hint = "Usuario admin (4 dígitos)"; textSize = 15f; setTextColor(ink); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val pBox = TextView(this).apply { hint = "Contraseña admin (4 dígitos)"; textSize = 15f; setTextColor(ink); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        fun refresh() { uBox.text = uPin; pBox.text = "*".repeat(pPin.length); uBox.background = roundBg(bgGray, 8f, if (activeField == "USER") redPure else Color.TRANSPARENT); pBox.background = roundBg(bgGray, 8f, if (activeField == "PASS") redPure else Color.TRANSPARENT) }
        uBox.setOnClickListener { activeField = "USER"; refresh() }; pBox.setOnClickListener { activeField = "PASS"; refresh() }; refresh()
        box.addView(uBox); box.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(6f)) }); box.addView(pBox)
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "BORRAR", "0", "⌫")
        for (r in 0 until 4) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
            for (c in 0 until 3) {
                val k = keys[r * 3 + c]
                row.addView(Button(this).apply {
                    text = k; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 8f); layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f).apply { if (c > 0) leftMargin = dp(6f) }
                    setOnClickListener {
                        if (activeField == "USER") when (k) { "BORRAR" -> uPin = ""; "⌫" -> if (uPin.isNotEmpty()) uPin = uPin.dropLast(1); else -> if (uPin.length < 4) uPin += k }
                        else when (k) { "BORRAR" -> pPin = ""; "⌫" -> if (pPin.isNotEmpty()) pPin = pPin.dropLast(1); else -> if (pPin.length < 4) pPin += k }
                        refresh()
                    }
                })
            }
            box.addView(row)
        }
        AlertDialog.Builder(this).setTitle(title).setView(box).setNegativeButton("Cancelar", null).setPositiveButton("Verificar") { _, _ -> if (db.verifyAdminCredentials(uPin, pPin)) next() else msg("Credenciales de administrador inválidas") }.show()
    }

    private fun renderApp() {
        actionBar?.hide()
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bgGray); layoutParams = ViewGroup.LayoutParams(-1, -1) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(redPure); setPadding(dp(12f), dp(14f), dp(12f), dp(12f)); gravity = Gravity.CENTER_VERTICAL }
        header.addView(Button(this).apply { text = "☰"; textSize = 17f; setTextColor(Color.WHITE); background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 200, 208)); layoutParams = LinearLayout.LayoutParams(dp(42f), dp(36f)).apply { rightMargin = dp(8f) }; setOnClickListener { openLeftMenuDialog() } })
        val midHdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        logoBitmap()?.let { bmp -> titleRow.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(8f) } }) }
        val bizName = db.setting("business_name", "JMA Montezuma").trim().ifBlank { "JMA Montezuma" }
        titleRow.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 16f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        midHdr.addView(titleRow)
        val sellerLabel = sellerNameOnly(sellerDisplay()).let { clean -> if (clean.equals("Administrador", ignoreCase = true) && role == "ADMIN") "Administrador ($username)" else sellerDisplay() }
        midHdr.addView(TextView(this).apply { text = if (!bizName.equals("JMA Montezuma", ignoreCase = true)) "$bizName · $sellerLabel" else "Usuario: $sellerLabel"; textSize = 11f; setTextColor(Color.rgb(255, 232, 236)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        header.addView(midHdr)
        header.addView(Button(this).apply { text = "Cerrar sesión"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE); background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 200, 208)); layoutParams = LinearLayout.LayoutParams(-2, dp(36f)); setOnClickListener { stopBluetoothScanner(); stopCustomerDisplayTransport(); cart.clear(); salesLeftScrollY = 0; salesRightScrollY = 0; selectedCustomer = null; selectedCedula = null; selectedSalesCategory = null; selectedInvoiceId = null; username = ""; role = ""; login() } })
        shell.addView(header)

        val tabs = listOf("Ventas", "Artículos", "Clientes", "Informes")
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.WHITE); layoutParams = LinearLayout.LayoutParams(-1, -2) }
        tabs.forEach { t ->
            val selected = t == activeTab
            val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setPadding(dp(4f), dp(12f), dp(4f), 0) }
            wrap.addView(TextView(this).apply { text = t; textSize = 13.5f; maxLines = 1; setTextColor(if (selected) redPure else muted); setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL) })
            wrap.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(3f)).apply { topMargin = dp(8f) }; setBackgroundColor(if (selected) redPure else Color.TRANSPARENT) })
            wrap.setOnClickListener { activeTab = t; renderApp() }
            tabRow.addView(wrap)
        }
        shell.addView(tabRow)

        val footer = TextView(this).apply { text = "JMA Montezuma · Sistema local"; textSize = 11f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(0, dp(6f), 0, dp(10f)) }

        if (activeTab == "Ventas") {
            val salesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, 0, 1f); setPadding(dp(14f), dp(14f), dp(14f), dp(8f)) }
            renderSalesTab(salesContainer)
            shell.addView(salesContainer)
        } else {
            val bodySc = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f); isFillViewport = true }
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14f), dp(14f), dp(14f), dp(24f)) }
            bodySc.addView(body); shell.addView(bodySc)
            when (activeTab) {
                "Inicio" -> renderHomeTab(body); "Personal" -> renderStaffTab(body)
                "Artículos" -> renderProductsTab(body); "Clientes" -> renderCustomersTab(body); "Informes" -> renderReportsTab(body)
                "Factura" -> renderInvoicesTab(body); "Devolucionado" -> renderReturnsTab(body)
                "Crear tarjeta" -> renderCreateGiftCardTab(body); "Tarjeta del clientes" -> renderGiftCardsManagerTab(body); "Consultar tarjeta" -> renderGiftCardLookupTab(body)
                "Diapositivas" -> renderSlidesTab(body)
                else -> renderMoreTab(body)
            }
        }
        shell.addView(footer)
        setContentView(shell); bindSafeInsets(shell, header, footer, baseTopPad = 12)
        emitCustomerDisplayState(clearedAfterSale = false)
    }

    private fun openLeftMenuDialog() {
        val dlg = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(120, 0, 0, 0)); setOnClickListener { dlg.dismiss() } }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); setPadding(dp(18f), dp(28f), dp(18f), dp(24f)); layoutParams = FrameLayout.LayoutParams(dp(300f), -1, Gravity.START); setOnClickListener {} }
        panel.addView(TextView(this).apply { text = "Menú"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(14f)) })
        fun menuBtn(label: String, onClick: () -> Unit) {
            panel.addView(Button(this).apply { text = label; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setTextColor(ink); background = roundBg(bgGray, 10f); setPadding(dp(14f), dp(12f), dp(14f), dp(12f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) }; setOnClickListener { dlg.dismiss(); onClick() } })
        }
        menuBtn("Inicio") { activeTab = "Inicio"; renderApp() }
        menuBtn("Pantalla para el cliente") { showCustomerDisplayMenuDialog() }
        menuBtn("Diapositivas pantalla cliente") { activeTab = "Diapositivas"; renderApp() }
        menuBtn("Personal y vendedores") { adminCredentialsGate("Acceso personal (Admin)") { activeTab = "Personal"; renderApp() } }
        menuBtn("Crear tarjeta de regalo 🎁") { adminCredentialsGate("Crear tarjeta de regalo (Admin)") { activeTab = "Crear tarjeta"; renderApp() } }
        menuBtn("Tarjeta del clientes") { adminCredentialsGate("Tarjeta del clientes (Admin)") { activeTab = "Tarjeta del clientes"; renderApp() } }
        menuBtn("Consultar tarjeta") { activeTab = "Consultar tarjeta"; renderApp() }
        menuBtn("Devolucionado") { adminCredentialsGate("Acceso devoluciones (Admin)") { activeTab = "Devolucionado"; renderApp() } }
        menuBtn("Factura") { activeTab = "Factura"; renderApp() }
        menuBtn("Ajuste y configuración de factura") { activeTab = "Más"; renderApp() }
        if (role == "ADMIN") menuBtn("App icono (Solo admin)") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }, reqAppIconCode) }
        menuBtn("Sincronizar afiliados web") { triggerWebSync(showToastWhenEmpty = true) }
        root.addView(panel); dlg.setContentView(root); dlg.show()
    }

    private fun statCard(parent: LinearLayout, label: String, value: String) {
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f, Color.rgb(230, 232, 236)); setPadding(dp(16f), dp(14f), dp(16f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
        c.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(muted) }); c.addView(TextView(this).apply { text = value; textSize = 24f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(4f), 0, 0) }); parent.addView(c)
    }

    private fun renderHomeTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Inicio"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(10f)) })
        val (tx, sum) = db.todayStats()
        statCard(body, "Venta de hoy", money(sum)); statCard(body, "Transacciones", tx.toString()); statCard(body, "Productos activos", db.activeProductsCount().toString()); statCard(body, "Clientes registrados", db.customersCount().toString())
    }

    private fun renderStaffTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Personal y vendedores"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val sellersCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val sellerName = EditText(this).apply { hint = "Nombre completo"; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val sellerUser = EditText(this).apply { hint = "Usuario (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val sellerPin = EditText(this).apply { hint = "Contraseña / PIN (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val roleLabels = arrayOf("Vendedor", "Administrador"); val roleCodes = arrayOf("SELLER", "ADMIN")
        val roleSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, roleLabels) }
        sellersCard.addView(sellerName); sellersCard.addView(sellerUser); sellersCard.addView(sellerPin); sellersCard.addView(roleSpinner)
        sellersCard.addView(Button(this).apply {
            text = "Registrar personal"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener { adminCredentialsGate("Registrar personal (Admin)") { try { val u = sellerUser.text.toString().trim(); val p = sellerPin.text.toString().trim(); val n = sellerName.text.toString().trim(); db.createUser(u, p, roleCodes[roleSpinner.selectedItemPosition]); if (n.isNotBlank()) db.setSetting("seller_name_$u", n); msg("${roleLabels[roleSpinner.selectedItemPosition]} registrado"); renderApp() } catch (_: Exception) { msg("Revise usuario y PIN de 4 dígitos") } } }
        })
        db.staffUsers().forEach { s ->
            val id = s[0].toLong(); val u = s[1]; val rCode = s[2]; val active = s[3] == "1"; val displayName = db.setting("seller_name_$u", "").ifBlank { u }
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            row.addView(TextView(this).apply { text = "$displayName · Usuario: $u · ${if (rCode == "ADMIN") "Administrador" else "Vendedor"} · ${if (active) "Activo" else "Inactivo"}"; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(Button(this).apply { text = "Editar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f); setOnClickListener { adminCredentialsGate("Editar usuario (Admin)") { val b = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }; val nInp = EditText(this@MainActivity).apply { hint = "Nombre"; setText(db.setting("seller_name_$u", "")) }; val uInp = EditText(this@MainActivity).apply { hint = "Nuevo usuario (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(u) }; val pInp = EditText(this@MainActivity).apply { hint = "Nueva contraseña (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }; val rSp = Spinner(this@MainActivity).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, roleLabels) }; rSp.setSelection(if (rCode == "ADMIN") 1 else 0); b.addView(nInp); b.addView(uInp); b.addView(pInp); b.addView(rSp); AlertDialog.Builder(this@MainActivity).setTitle("Editar usuario").setView(b).setPositiveButton("Guardar") { _, _ -> try { val newU = uInp.text.toString().trim(); db.updateUserCredentials(id, newU, pInp.text.toString(), roleCodes[rSp.selectedItemPosition]); if (nInp.text.isNotBlank()) db.setSetting("seller_name_$newU", nInp.text.toString().trim()); msg("Actualizado"); renderApp() } catch (e: Exception) { msg(e.message ?: "Error") } }.show() } } })
            actions.addView(Button(this).apply { text = if (active) "Desactivar" else "Activar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f); setOnClickListener { adminCredentialsGate("Cambiar estado (Admin)") { db.setUserActive(id, !active); renderApp() } } })
            actions.addView(Button(this).apply { text = "Eliminar"; isAllCaps = false; setTextColor(redPure); layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f); setOnClickListener { adminCredentialsGate("Eliminar usuario (Admin)") { try { db.deleteUser(id); renderApp() } catch (e: Exception) { msg(e.message ?: "No se pudo eliminar") } } } })
            row.addView(actions); sellersCard.addView(row)
        }
        body.addView(sellersCard)
    }

    private fun renderSalesTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) } }
        top.addView(TextView(this).apply { text = "Nueva venta"; textSize = 17f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply { text = if (scannerMode == "CAMERA") "Escanear" else if (scannerMode == "BT_HID") "BT Escáner" else "BT 2.º Cel"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) }; setOnClickListener { if (scannerMode == "CAMERA") startBarcodeScan("SALE") else msg("Modo $scannerMode activo") } })
        top.addView(Button(this).apply { text = "BT"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(ink, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) }; setOnClickListener { showBluetoothPairingDialog() } })
        top.addView(Button(this).apply { text = "Devolución"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 10f); setOnClickListener { adminCredentialsGate("Autorizar devolución") { showReturnLookupDialog() } } })
        body.addView(top)

        if (scannerMode != "CAMERA") {
            val btBanner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = roundBg(Color.rgb(254, 242, 242), 10f, redPure); setPadding(dp(12f), dp(8f), dp(12f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) } }
            val modeTxt = if (scannerMode == "BT_HID") "Escáner inalámbrico conectado · Caja lista" else "2.º celular BT (${btConnectedDeviceName.ifBlank { "esperando enlace" }}) · Caja lista"
            btBanner.addView(TextView(this).apply { text = modeTxt; textSize = 12.5f; setTextColor(redPure); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            btBanner.addView(Button(this).apply { text = "Cámara"; isAllCaps = false; textSize = 12f; setOnClickListener { stopBluetoothScanner(); scannerMode = "CAMERA"; renderApp() } })
            body.addView(btBanner)
        }

        val split = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }

        val leftScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(0, -1, 0.44f).apply { rightMargin = dp(8f) }; isFillViewport = false }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2) }
        leftScroll.addView(left)

        val barcodeSearchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6f) } }
        val barcodeSearchInp = EditText(this).apply { hint = "Buscar barra..."; inputType = InputType.TYPE_CLASS_NUMBER; textSize = 12.5f; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(7f), dp(8f), dp(7f)); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) } }
        val barcodeSearchBtn = Button(this).apply {
            text = "Ir"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); minimumWidth = 0; minWidth = 0; setPadding(dp(10f), 0, dp(10f), 0); layoutParams = LinearLayout.LayoutParams(-2, dp(36f))
            setOnClickListener {
                val code = barcodeSearchInp.text?.toString()?.trim().orEmpty()
                if (code.isEmpty()) { msg("Ingrese un número de barra"); return@setOnClickListener }
                val foundId = db.findProduct(code)
                if (foundId != null) { barcodeSearchInp.text.clear(); addToCart(foundId) }
                else msg("Código \"$code\" no está en inventario")
            }
        }
        barcodeSearchRow.addView(barcodeSearchInp); barcodeSearchRow.addView(barcodeSearchBtn)
        left.addView(barcodeSearchRow)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var fillCategories: () -> Unit
        lateinit var fillProductsInCategory: (String) -> Unit
        fillProductsInCategory = { cat ->
            listBox.removeAllViews()
            listBox.addView(Button(this).apply { text = "← Categorías"; isAllCaps = false; setTextColor(redPure); background = roundBg(Color.rgb(254, 242, 242), 8f); layoutParams = LinearLayout.LayoutParams(-1, dp(36f)).apply { bottomMargin = dp(6f) }; setOnClickListener { selectedSalesCategory = null; fillCategories() } })
            listBox.addView(TextView(this).apply { text = cat; textSize = 14f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(4f)) })
            val filtered = db.products().filter { it[10].equals(cat, ignoreCase = true) }
            if (filtered.isEmpty()) listBox.addView(TextView(this).apply { text = "Sin artículos en esta categoría"; textSize = 12f; setTextColor(muted) })
            filtered.forEach { p ->
                val pb = p[8].toIntOrNull() ?: 0; val pp = p[9].toIntOrNull() ?: 0
                val item = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
                item.addView(TextView(this).apply { text = p[1]; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
                item.addView(TextView(this).apply { text = "${money(p[2].toDouble())} · Stock ${p[3]}${if (pb > 1 && pp in 1 until pb) " · ${pb}x${pp}" else ""}"; textSize = 12f; setTextColor(muted) })
                item.addView(Button(this).apply { text = "Agregar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); layoutParams = LinearLayout.LayoutParams(-1, dp(36f)).apply { topMargin = dp(4f) }; setOnClickListener { addToCart(p[0].toLong()) } })
                listBox.addView(item)
            }
        }
        fillCategories = {
            listBox.removeAllViews(); listBox.addView(TextView(this).apply { text = "Categorías"; textSize = 14f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(6f)) })
            val allProds = db.products()
            PRODUCT_CATEGORIES.forEach { cat -> val count = allProds.count { it[10].equals(cat, ignoreCase = true) }; listBox.addView(Button(this).apply { text = "$cat ($count)"; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setTextColor(ink); background = roundBg(bgGray, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6f) }; setOnClickListener { selectedSalesCategory = cat; fillProductsInCategory(cat) } }) }
            listBox.addView(Button(this).apply { text = "+ Producto instantáneo"; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setTextColor(redPure); background = roundBg(Color.rgb(254, 242, 242), 10f, redPure); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f) }; setOnClickListener { showInstantProductDialog() } })
        }
        if (selectedSalesCategory == null) fillCategories() else fillProductsInCategory(selectedSalesCategory!!)
        left.addView(listBox); split.addView(leftScroll)

        val rightScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(0, -1, 0.56f); isFillViewport = false }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); layoutParams = LinearLayout.LayoutParams(-1, -2) }
        rightScroll.addView(right)

        right.addView(TextView(this).apply { text = "Caja"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val custInput = EditText(this).apply {
            hint = "Cédula afiliado (opcional)"
            setText(selectedCedula ?: "")
            setTextColor(ink)
            setHintTextColor(muted)
            background = roundBg(bgGray, 8f)
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            isEnabled = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener {
                requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        right.addView(custInput)
        right.addView(TextView(this).apply { text = selectedCustomer?.let { "Afiliado: ${it[0]} (${it[2]})" } ?: "Consumidor final"; textSize = 12f; setTextColor(muted); setPadding(0, dp(4f), 0, dp(4f)) })

        val custActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4f) } }
        custActions.addView(Button(this).apply {
            text = "Buscar ID"; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 8f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) }
            setOnClickListener {
                val ced = custInput.text.toString().trim()
                if (ced.isEmpty()) { selectedCustomer = null; selectedCedula = null; msg("Consumidor Final"); renderApp(); return@setOnClickListener }
                val found = db.customer(ced)
                if (found == null) msg("No se encontró afiliado con esa cédula")
                else AlertDialog.Builder(this@MainActivity).setTitle("Seleccionar afiliado").setMessage("Cédula: ${found[2]}\nNombre: ${found[0]}").setPositiveButton("Seleccionar") { _, _ -> selectedCustomer = found; selectedCedula = found[2]; msg("Descuentos de afiliado aplicados"); renderApp() }.setNegativeButton("Consumidor final") { _, _ -> selectedCustomer = null; selectedCedula = null; renderApp() }.show()
            }
        })
        custActions.addView(Button(this).apply {
            text = "Afiliar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { pendingCustomerSelectionAfterAffiliate = true; AlertDialog.Builder(this@MainActivity).setTitle("Afiliar cliente sin vaciar caja").setItems(arrayOf("Registro manual aquí", "Abrir formulario web (QR)")) { _, idx -> if (idx == 0) showCustomerDialog(null) { savedCed -> db.customer(savedCed)?.let { selectedCustomer = it; selectedCedula = it[2] }; renderApp() } else { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://jonathanmontezuma.github.io/JMA/registro.html"))); msg("Al regresar, toque Sincronizar web o Buscar ID") } }.show() }
        })
        right.addView(custActions)

        if (cart.isEmpty()) right.addView(TextView(this).apply { text = "Caja vacía"; setTextColor(muted); setPadding(0, dp(10f), 0, dp(10f)) })

        val isAffiliate = selectedCustomer != null
        val minDiscThreshold = db.setting("min_discount_amount", "0").replace(',', '.').toDoubleOrNull() ?: 0.0
        val appliedCart = evaluateCartLines(cart, isAffiliate, minDiscThreshold)
        val cartBaseSum = cart.sumOf { (it.qty * it.price).coerceAtLeast(0.0) }

        fun captureSalesScroll() {
            salesLeftScrollY = leftScroll.scrollY
            salesRightScrollY = rightScroll.scrollY
        }

        cart.forEachIndexed { idx, line ->
            val effectiveLine = appliedCart[idx]
            val otherItemsEstimate = (cartBaseSum - (line.qty * line.price)).coerceAtLeast(0.0)
            val pendingMinItem = line.minDiscountAmount > 0.0 && line.discount > 0.0 && otherItemsEstimate < line.minDiscountAmount
            val itemRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
            val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) } }
            infoCol.addView(TextView(this).apply { text = line.name; textSize = 13f; setTextColor(ink); setTypeface(null, Typeface.BOLD); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            val qtyStr = if (line.qty % 1.0 == 0.0) line.qty.toInt().toString() else String.format(Locale.US, "%.2f", line.qty)
            val statusNote = if (pendingMinItem) " · Desc. tras ${money(line.minDiscountAmount)}" else if (line.isInstant) " · Instantáneo" else ""
            infoCol.addView(TextView(this).apply { text = "${money(line.price)} × $qtyStr = ${money(effectiveLine.total)}$statusNote"; textSize = 12f; setTextColor(muted) })
            itemRow.addView(infoCol)
            fun miniBtn(label: String, bg: Int, fg: Int, marginEnd: Float, onClick: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; textSize = 14f; setTextColor(fg); background = roundBg(bg, 10f); setPadding(0, 0, 0, 0); minimumWidth = 0; minWidth = 0; layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply { if (marginEnd > 0f) rightMargin = dp(marginEnd) }; setOnClickListener { onClick() } }
            itemRow.addView(miniBtn("-", bgGray, ink, 4f) { captureSalesScroll(); val c = cart[idx]; if (c.qty - 1.0 <= 0.0) cart.removeAt(idx) else cart[idx] = c.copy(qty = c.qty - 1.0); renderApp() })
            itemRow.addView(miniBtn("+", bgGray, ink, 4f) { captureSalesScroll(); cart[idx] = cart[idx].copy(qty = cart[idx].qty + 1.0); renderApp() })
            itemRow.addView(miniBtn("×", Color.rgb(254, 242, 242), redPure, 0f) { captureSalesScroll(); cart.removeAt(idx); renderApp() })
            right.addView(itemRow)
        }

        val sub = appliedCart.sumOf { it.subtotal }; val tax = appliedCart.sumOf { it.taxAmount }; val tot = appliedCart.sumOf { it.total }
        val minDiscBanner = if (minDiscThreshold > 0.0 && tot >= minDiscThreshold) "\nDescuento automático activo (compra >= ${money(minDiscThreshold)})" else ""
        right.addView(TextView(this).apply { text = "Subtotal: ${money(sub)}\nITBMS: ${money(tax)}\nTotal: ${money(tot)}$minDiscBanner"; textSize = 14f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(8f), 0, dp(6f)) })

        val methods = arrayOf("EFECTIVO", "YAPPY", "CREDITO", "MIXTO", "TARJETA_REGALO"); var methodIdx = 0
        val creditPaymentInp = EditText(this).apply { hint = "Abono inicial en crédito (opcional)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; visibility = View.GONE }
        val yappySplitInp = EditText(this).apply { hint = "Monto en Yappy (ej. mitad del total)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; visibility = View.GONE }
        val giftCardNumInp = EditText(this).apply { hint = "Número tarjeta regalo (721*****)"; inputType = InputType.TYPE_CLASS_NUMBER; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; visibility = View.GONE }
        val giftCardAmtInp = EditText(this).apply { hint = "1. Monto a pagar con tarjeta"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; visibility = View.GONE }
        val giftYappyInp = EditText(this).apply { hint = "2. Yappy (opcional restante)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; visibility = View.GONE }
        val giftCashInp = EditText(this).apply { hint = "3. Efectivo (opcional restante)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; visibility = View.GONE }
        val cashRemainderTv = TextView(this).apply { text = "Restante en efectivo: ${money(tot)}"; textSize = 12.5f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(4f), 0, dp(2f)); visibility = View.GONE }
        val got = EditText(this).apply { hint = "Recibido"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val changeTv = TextView(this).apply { text = "Cambio: ${money(0.0)}"; setTextColor(muted); setPadding(0, dp(6f), 0, dp(8f)) }

        fun refreshMixtoAndChange() {
            val m = methods[methodIdx]
            val yappyVal = (yappySplitInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0).coerceIn(0.0, tot)
            val cashNeeded = (tot - yappyVal).coerceAtLeast(0.0)
            cashRemainderTv.text = "Restante en efectivo: ${money(cashNeeded)}"
            val recVal = got.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
            val target = when (m) {
                "CREDITO" -> (creditPaymentInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0)
                "MIXTO" -> cashNeeded
                "TARJETA_REGALO" -> {
                    val gAmt = giftCardAmtInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                    val gYap = giftYappyInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                    (tot - gAmt - gYap).coerceAtLeast(0.0)
                }
                else -> tot
            }
            val cashSource = if (m == "TARJETA_REGALO") (giftCashInp.text.toString().replace(',', '.').toDoubleOrNull() ?: recVal) else recVal
            changeTv.text = "Cambio: ${money((cashSource - target).coerceAtLeast(0.0))}"
        }

        val methodBtn = Button(this).apply {
            text = "Método: ${methods[0]}"; isAllCaps = false
            setOnClickListener {
                methodIdx = (methodIdx + 1) % methods.size; val m = methods[methodIdx]
                text = when (m) { "MIXTO" -> "Método: MIXTO (YAPPY + EFECTIVO)"; "TARJETA_REGALO" -> "Método: TARJETA DE REGALO"; else -> "Método: $m" }
                creditPaymentInp.visibility = if (m == "CREDITO") View.VISIBLE else View.GONE
                val isMixto = m == "MIXTO"; yappySplitInp.visibility = if (isMixto) View.VISIBLE else View.GONE; cashRemainderTv.visibility = if (isMixto) View.VISIBLE else View.GONE
                val isGift = m == "TARJETA_REGALO"
                giftCardNumInp.visibility = if (isGift) View.VISIBLE else View.GONE; giftCardAmtInp.visibility = if (isGift) View.VISIBLE else View.GONE
                giftYappyInp.visibility = if (isGift) View.VISIBLE else View.GONE; giftCashInp.visibility = if (isGift) View.VISIBLE else View.GONE
                got.visibility = if (isGift) View.GONE else View.VISIBLE
                if (isMixto && yappySplitInp.text.isNullOrBlank()) yappySplitInp.setText(String.format(Locale.US, "%.2f", tot / 2.0))
                got.hint = if (isMixto) "Efectivo recibido (restante)" else "Recibido"
                refreshMixtoAndChange()
            }
        }
        right.addView(methodBtn); right.addView(creditPaymentInp); right.addView(yappySplitInp); right.addView(cashRemainderTv)
        right.addView(giftCardNumInp); right.addView(giftCardAmtInp); right.addView(giftYappyInp); right.addView(giftCashInp)

        val calcWatcher = object : TextWatcher { override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}; override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refreshMixtoAndChange() }; override fun afterTextChanged(s: Editable?) {} }
        listOf(yappySplitInp, creditPaymentInp, giftCardAmtInp, giftYappyInp, giftCashInp, got).forEach { it.addTextChangedListener(calcWatcher) }
        right.addView(got); right.addView(changeTv)

        right.addView(Button(this).apply {
            text = "COBRAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 10f)
            setOnClickListener {
                if (cart.isEmpty()) { msg("Caja vacía"); return@setOnClickListener }
                val m = methods[methodIdx]
                if (m == "CREDITO" && selectedCustomer == null) { msg("Crédito denegado: seleccione un cliente afiliado"); return@setOnClickListener }
                fun finishSale(r: Receipt) {
                    cart.clear(); salesLeftScrollY = 0; salesRightScrollY = 0; selectedCustomer = null; selectedCedula = null
                    emitCustomerDisplayState(clearedAfterSale = true, force = true)
                    renderApp(); showReceiptDialog(r)
                }
                if (m == "TARJETA_REGALO") {
                    if (selectedCustomer == null || selectedCedula.isNullOrBlank()) { msg("Denegado: la venta debe estar con el afiliado dueño de la tarjeta"); return@setOnClickListener }
                    val cardNum = giftCardNumInp.text.toString().trim()
                    val card = db.giftCardByNumber(cardNum)
                    if (card == null) { msg("Tarjeta de regalo no encontrada"); return@setOnClickListener }
                    if (card.cedula != selectedCedula || !card.customerName.equals(selectedCustomer!![0], ignoreCase = true)) { msg("Denegado: la tarjeta no coincide con el afiliado y cédula de la venta"); return@setOnClickListener }
                    val gAmt = giftCardAmtInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                    if (gAmt <= 0.0) { msg("Ingrese el monto a pagar con tarjeta"); return@setOnClickListener }
                    if (card.balance < gAmt - 0.0001) { msg("Sin fondo suficiente en tarjeta (disponible ${money(card.balance)})"); return@setOnClickListener }
                    val gYappy = giftYappyInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                    val gCash = giftCashInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                    val remNeeded = (tot - gAmt - gYappy).coerceAtLeast(0.0)
                    if (gCash < remNeeded - 0.009) { msg("Falta efectivo para cubrir el restante (${money(remNeeded)})"); return@setOnClickListener }
                    val changeDue = (gCash - remNeeded).coerceAtLeast(0.0)
                    try {
                        val baseReceipt = db.saveSale(sellerDisplay(), selectedCedula, selectedCustomer!![0], selectedCustomer!![1], appliedCart, "TARJETA_REGALO", gCash, changeDue, 0.0, cardNum, gAmt)
                        finishSale(baseReceipt.copy(method = "TARJETA DE REGALO $cardNum (${money(gAmt)}) + Yappy ${money(gYappy)} + Efectivo ${money(gCash)}"))
                    } catch (e: Exception) { msg(e.message ?: "Error al cobrar con tarjeta") }
                    return@setOnClickListener
                }
                val initPay = if (m == "CREDITO") (creditPaymentInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0) else 0.0
                if (m == "MIXTO") {
                    val yappyAmt = yappySplitInp.text.toString().replace(',', '.').toDoubleOrNull()
                    if (yappyAmt == null || yappyAmt < 0.0 || yappyAmt > tot + 0.009) { msg("Monto en Yappy inválido"); return@setOnClickListener }
                    val cashNeeded = (tot - yappyAmt).coerceAtLeast(0.0); val cashGot = got.text.toString().replace(',', '.').toDoubleOrNull() ?: -1.0
                    if (cashNeeded > 0.009 && cashGot < cashNeeded - 0.009) { msg("Efectivo insuficiente"); return@setOnClickListener }
                    val effectiveCash = if (cashNeeded <= 0.009) 0.0 else cashGot; val changeDue = (effectiveCash - cashNeeded).coerceAtLeast(0.0)
                    try {
                        val baseReceipt = db.saveSale(sellerDisplay(), selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1), appliedCart, "MIXTO", effectiveCash, changeDue, 0.0)
                        finishSale(baseReceipt.copy(method = "MIXTO (Yappy ${money(yappyAmt)} + Efectivo ${money(cashNeeded)})", received = effectiveCash, change = changeDue))
                    } catch (e: Exception) { msg(e.message ?: "Error al cobrar") }
                    return@setOnClickListener
                }
                val targetCash = if (m == "CREDITO") initPay else tot; val rawGot = got.text.toString().replace(',', '.').toDoubleOrNull()
                val rec = when { m == "EFECTIVO" -> rawGot ?: -1.0; m == "CREDITO" && initPay > 0.0 -> rawGot ?: initPay; else -> targetCash }
                if (m == "EFECTIVO" && rec < tot) { msg("Monto insuficiente"); return@setOnClickListener }
                try {
                    val r = db.saveSale(sellerDisplay(), selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1), appliedCart, m, rec, (rec - targetCash).coerceAtLeast(0.0), initPay)
                    finishSale(r)
                } catch (e: Exception) { msg(e.message ?: "Error al cobrar") }
            }
        })
        split.addView(rightScroll); body.addView(split)

        val savedLeftY = salesLeftScrollY
        val savedRightY = salesRightScrollY
        leftScroll.post { leftScroll.scrollTo(0, savedLeftY) }
        rightScroll.post { rightScroll.scrollTo(0, savedRightY) }
    }

    private fun showInstantProductDialog(prefillName: String = "") {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(8f)) }
        val nameInp = EditText(this).apply { hint = "Nombre del producto"; setText(prefillName); setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val priceInp = EditText(this).apply { hint = "Precio del producto (x c/u)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
        box.addView(nameInp); box.addView(priceInp)
        val dlg = AlertDialog.Builder(this).setTitle("Producto instantáneo").setView(box).setNegativeButton("Cancelar", null).setPositiveButton("Añadir a caja", null).create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pName = nameInp.text?.toString()?.trim().orEmpty()
                val pPrice = priceInp.text?.toString()?.replace(',', '.')?.toDoubleOrNull()
                if (pName.isEmpty()) { nameInp.error = "Ingrese el nombre"; return@setOnClickListener }
                if (pPrice == null || pPrice <= 0.0) { priceInp.error = "Precio inválido"; return@setOnClickListener }
                cart.add(CartLine(id = -System.nanoTime(), name = pName, qty = 1.0, price = pPrice, tax = 0.0, discount = 0.0, discountScope = "GENERAL", description = "Instantáneo (sin inventario)", isInstant = true))
                dlg.dismiss(); renderApp()
            }
        }
        dlg.show()
    }

    private fun renderInvoicesTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Facturas"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f); bottomMargin = dp(8f) } }
        val yInp = EditText(this).apply { hint = "Año (AAAA)"; setText(invoiceFilterYear); inputType = InputType.TYPE_CLASS_NUMBER; background = roundBg(Color.WHITE, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) } }
        val mInp = EditText(this).apply { hint = "Mes (MM)"; setText(invoiceFilterMonth); inputType = InputType.TYPE_CLASS_NUMBER; background = roundBg(Color.WHITE, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) } }
        val dInp = EditText(this).apply { hint = "Día (DD)"; setText(invoiceFilterDay); inputType = InputType.TYPE_CLASS_NUMBER; background = roundBg(Color.WHITE, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) } }
        val btnFilter = Button(this).apply {
            text = "Buscar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f)
            setOnClickListener { invoiceFilterYear = yInp.text.toString().trim().take(4); invoiceFilterMonth = mInp.text.toString().trim().take(2).padStartIfNotEmpty(2); invoiceFilterDay = dInp.text.toString().trim().take(2).padStartIfNotEmpty(2); renderApp() }
        }
        filterRow.addView(yInp); filterRow.addView(mInp); filterRow.addView(dInp); filterRow.addView(btnFilter); body.addView(filterRow)

        val prefix = buildString { if (invoiceFilterYear.isNotBlank()) append(invoiceFilterYear); if (invoiceFilterMonth.isNotBlank()) append(if (isNotEmpty()) "-$invoiceFilterMonth" else invoiceFilterMonth); if (invoiceFilterDay.isNotBlank()) append(if (isNotEmpty()) "-$invoiceFilterDay" else invoiceFilterDay) }
        val sales = db.saleRecords(prefix)
        val listCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        if (sales.isEmpty()) listCard.addView(TextView(this).apply { text = "No hay facturas para la fecha seleccionada"; setTextColor(muted) })
        sales.forEach { s -> val id = s[0].toLong(); val number = s[1]; val selected = id == selectedInvoiceId; listCard.addView(Button(this).apply { text = number; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setTextColor(if (selected) Color.WHITE else ink); background = roundBg(if (selected) redPure else bgGray, 8f); layoutParams = LinearLayout.LayoutParams(-1, dp(42f)).apply { bottomMargin = dp(6f) }; setOnClickListener { selectedInvoiceId = id; renderApp() } }) }
        body.addView(listCard)

        val activeId = selectedInvoiceId
        if (activeId != null) {
            val receipt = db.getReceiptBySaleId(activeId)
            if (receipt != null) {
                val detailCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) } }
                detailCard.addView(buildInvoiceDocumentView(receipt))
                val pdfFile = try { makePdf(receipt) } catch (e: Exception) { msg("Error al generar PDF: ${e.message ?: "no disponible"}"); null }
                val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
                row1.addView(Button(this).apply { text = "1. Imprimir"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }; setOnClickListener { printThermal58mm(receipt) } })
                row1.addView(Button(this).apply {
                    text = "2. Correo"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redPure, 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    setOnClickListener {
                        val targetPdf = pdfFile ?: try { makePdf(receipt) } catch (e: Exception) { msg("Error al generar PDF: ${e.message ?: "no disponible"}"); return@setOnClickListener }
                        if (receipt.email.isNotBlank()) sendReceiptToGmail(targetPdf, receipt.email, receipt) else {
                            val mailInp = EditText(this@MainActivity).apply { hint = "Correo del destinatario"; inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
                            AlertDialog.Builder(this@MainActivity).setTitle("Consumidor final · Correo").setView(mailInp).setPositiveButton("Enviar") { _, _ -> val dest = mailInp.text.toString().trim(); if (dest.contains("@")) sendReceiptToGmail(targetPdf, dest, receipt) else msg("Ingrese un correo válido") }.setNegativeButton("Cancelar", null).show()
                        }
                    }
                })
                detailCard.addView(row1)
                val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
                row2.addView(Button(this).apply { text = "3. Devolución"; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }; setOnClickListener { adminCredentialsGate("Autorizar devolución") { showEditableReturnDialog(receipt.id, "${receipt.number} · ${receipt.date} · ${receipt.customer}", receipt.lines) } } })
                row2.addView(Button(this).apply { text = "4. Eliminar"; isAllCaps = false; setTextColor(redPure); background = roundBg(Color.rgb(254, 242, 242), 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setOnClickListener { adminCredentialsGate("Eliminar factura (Admin)") { db.deleteSale(receipt.id); selectedInvoiceId = null; msg("Factura ${receipt.number} eliminada"); renderApp() } } })
                detailCard.addView(row2); body.addView(detailCard)
            }
        }
    }

    private fun String.padStartIfNotEmpty(len: Int): String = if (isEmpty()) "" else padStart(len, '0')

    private fun showReturnLookupDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(10f), dp(16f), dp(10f)) }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val inp = EditText(this).apply { hint = "Número de recibo (ej. 202612200002)"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        val statusTv = TextView(this).apply { text = ""; textSize = 13f; setTextColor(redPure); setTypeface(null, Typeface.BOLD); visibility = View.GONE; setPadding(0, dp(8f), 0, 0) }
        returnSearchField = inp
        lateinit var dlg: AlertDialog
        val btnScan = Button(this).apply { text = "Escanear"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); setOnClickListener { onReturnBarcodeScanned = { code -> val digits = code.filter { it.isDigit() }; if (digits.length >= 8) { inp.setText(digits); val found = db.findSaleForReturn(digits); if (found == null) { statusTv.text = "Factura no encontrada"; statusTv.visibility = View.VISIBLE; inp.text.clear() } else { statusTv.visibility = View.GONE; dlg.dismiss(); showEditableReturnDialog(found.first, found.second, found.third) } } else { statusTv.text = "Factura no encontrada"; statusTv.visibility = View.VISIBLE; inp.text.clear() } }; startBarcodeScan("RETURN_RECEIPT") } }
        row.addView(inp); row.addView(btnScan); box.addView(row); box.addView(statusTv)
        dlg = AlertDialog.Builder(this).setTitle("Buscar recibo para devolución").setView(box).setCancelable(false).setNegativeButton("Cancelar") { d, _ -> d.dismiss() }.setPositiveButton("Buscar", null).create()
        dlg.setOnShowListener { dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { val raw = inp.text.toString().trim(); if (raw.uppercase(Locale.US).startsWith("PRD-")) { statusTv.text = "Factura no encontrada"; statusTv.visibility = View.VISIBLE; inp.text.clear(); return@setOnClickListener }; val found = db.findSaleForReturn(raw); if (found == null) { statusTv.text = "Factura no encontrada"; statusTv.visibility = View.VISIBLE; inp.text.clear() } else { statusTv.visibility = View.GONE; dlg.dismiss(); showEditableReturnDialog(found.first, found.second, found.third) } } }
        dlg.setOnDismissListener { returnSearchField = null; onReturnBarcodeScanned = null }; dlg.show()
    }

    private fun showEditableReturnDialog(saleId: Long, summary: String, initialLines: List<CartLine>) {
        val lines = initialLines.map { it.copy() }.toMutableList(); val originalPaid = lines.sumOf { it.total }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(10f), dp(16f), dp(10f)) }
        box.addView(TextView(this).apply { text = summary; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(8f)) })
        box.addView(TextView(this).apply { text = "Monto pagado: ${money(originalPaid)}"; textSize = 15f; setTextColor(ink); setPadding(0, 0, 0, dp(8f)) })
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val totalTv = TextView(this).apply { textSize = 15f; setTextColor(ink); setTypeface(null, Typeface.BOLD) }
        val refundTv = TextView(this).apply { textSize = 16f; setTextColor(redPure); setTypeface(null, Typeface.BOLD) }
        fun refreshTotals() { val newTotal = lines.sumOf { it.total }; totalTv.text = "Monto total actualizado: ${money(newTotal)}"; refundTv.text = "Devolver dinero en efectivo: ${money((originalPaid - newTotal).coerceAtLeast(0.0))}" }
        fun rebuildRows() { listBox.removeAllViews(); lines.forEachIndexed { idx, line -> val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6f), 0, dp(6f)) }; row.addView(TextView(this).apply { text = "${line.name} x${line.qty.toInt()} (${money(line.total)})"; textSize = 13f; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }); row.addView(Button(this).apply { text = "-1"; isAllCaps = false; setOnClickListener { if (line.qty - 1.0 <= 0.0) lines.removeAt(idx) else lines[idx] = line.copy(qty = line.qty - 1.0); rebuildRows(); refreshTotals() } }); row.addView(Button(this).apply { text = "Quitar"; isAllCaps = false; setTextColor(redPure); setOnClickListener { lines.removeAt(idx); rebuildRows(); refreshTotals() } }); listBox.addView(row) } }
        rebuildRows(); refreshTotals(); box.addView(listBox); box.addView(totalTv); box.addView(refundTv)
        AlertDialog.Builder(this).setTitle("Editar factura de devolución").setView(box).setNegativeButton("Cancelar", null).setPositiveButton("Confirmar devolución") { _, _ -> val refund = (originalPaid - lines.sumOf { it.total }).coerceAtLeast(0.0); val receipt = db.processReturnReceipt(saleId, sellerDisplay(), lines, refund); renderApp(); showReceiptDialog(receipt) }.show()
    }

    private fun renderReturnsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Devolucionado (Solo administrador)"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(10f)) })
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        val rows = db.returnRecords()
        if (rows.isEmpty()) card.addView(TextView(this).apply { text = "No hay devoluciones registradas"; setTextColor(muted) })
        rows.forEach { r -> card.addView(TextView(this).apply { text = "Factura devuelta: ${r[2]} (Orig: ${r[1]})\nVendedor: ${r[3]} · Cliente: ${r[4]}\nDevuelto efectivo: ${money(r[5].toDouble())} · Nuevo total: ${money(r[6].toDouble())}\nArtículos: ${r[7]} · ${r[8]}"; setTextColor(ink); setPadding(0, dp(8f), 0, dp(8f)) }) }
        body.addView(card)
    }

    private fun generateGiftCardBitmap(card: GiftCardRecord): Bitmap {
        val w = 860; val h = 540
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(242, 16, 48) })
        val logo = receiptBitmap() ?: logoBitmap()
        if (logo != null) {
            val logoBox = RectF(44f, 130f, 254f, 340f)
            c.drawRoundRect(logoBox, 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            val scale = minOf(180f / logo.width.coerceAtLeast(1), 180f / logo.height.coerceAtLeast(1))
            val dw = logo.width * scale; val dh = logo.height * scale
            c.drawBitmap(logo, null, RectF(logoBox.centerX() - dw / 2f, logoBox.centerY() - dh / 2f, logoBox.centerX() + dw / 2f, logoBox.centerY() + dh / 2f), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        val biz = db.setting("business_name", "JMA Montezuma").uppercase(Locale.getDefault())
        c.drawText(biz, 290f, 105f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 36f; typeface = Typeface.DEFAULT_BOLD })
        c.drawText("TARJETA DE REGALO", 290f, 150f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 225, 230); textSize = 24f })
        c.drawText(card.customerName, 290f, 255f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 40f; typeface = Typeface.DEFAULT_BOLD })
        c.drawText("Cédula: ${card.cedula}", 290f, 300f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 235, 238); textSize = 24f })
        c.drawText("Nº ${card.cardNumber}", 290f, 385f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 44f; typeface = Typeface.MONOSPACE })
        c.drawText("Saldo: ${money(card.balance)}", 290f, 455f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 32f; typeface = Typeface.DEFAULT_BOLD })
        return bmp
    }

    private fun saveGiftCardPng(card: GiftCardRecord): File {
        val dir = File(filesDir, "receipts").apply { mkdirs() }
        val f = File(dir, "tarjeta_${card.cardNumber}.png")
        FileOutputStream(f).use { generateGiftCardBitmap(card).compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f
    }

    private fun saveGiftCardPngToGallery(card: GiftCardRecord): Boolean {
        val bmp = generateGiftCardBitmap(card)
        val fileName = "tarjeta_jma_${card.cardNumber}_${System.currentTimeMillis()}.png"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME, fileName); put(MediaStore.Images.Media.MIME_TYPE, "image/png"); put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/JMA_Montezuma"); put(MediaStore.Images.Media.IS_PENDING, 1) }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) } ?: return false
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0); contentResolver.update(uri, values, null, null); true
            } else {
                @Suppress("DEPRECATION") val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "JMA_Montezuma").apply { mkdirs() }
                val outFile = File(dir, fileName); FileOutputStream(outFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
                MediaScannerConnection.scanFile(this, arrayOf(outFile.absolutePath), arrayOf("image/png"), null); true
            }
        } catch (_: Exception) { false }
    }

    private fun shareGiftCardPng(card: GiftCardRecord) {
        try {
            val file = saveGiftCardPng(card); if (!file.exists()) { msg("No se pudo generar el PNG de la tarjeta"); return }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val bodyTxt = card.template.ifBlank { "Hola ${card.customerName}, su tarjeta de regalo ${card.cardNumber} tiene saldo ${money(card.balance)}." }.replace("{cliente}", card.customerName).replace("{tarjeta}", card.cardNumber).replace("{saldo}", money(card.balance))
            val cleanEmail = card.customerEmail.trim()
            val baseIntent = Intent(Intent.ACTION_SEND).apply { type = "image/png"; if (cleanEmail.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(cleanEmail)); putExtra(Intent.EXTRA_SUBJECT, "Tarjeta de regalo ${card.cardNumber} - JMA Montezuma"); putExtra(Intent.EXTRA_TEXT, bodyTxt); putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val gmailIntent = Intent(baseIntent).apply { setPackage("com.google.android.gm") }
            try { if (gmailIntent.resolveActivity(packageManager) != null) { grantUriPermission("com.google.android.gm", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); startActivity(gmailIntent) } else startActivity(Intent.createChooser(baseIntent, "Enviar tarjeta PNG")) }
            catch (_: Exception) { startActivity(Intent.createChooser(Intent(Intent.ACTION_SENDTO).apply { data = Uri.parse("mailto:${Uri.encode(cleanEmail)}"); putExtra(Intent.EXTRA_SUBJECT, "Tarjeta de regalo ${card.cardNumber} - JMA Montezuma"); putExtra(Intent.EXTRA_TEXT, bodyTxt) }, "Enviar tarjeta PNG")) }
        } catch (e: Exception) { msg("Error al enviar tarjeta: ${e.message ?: "no disponible"}") }
    }

    private fun renderCreateGiftCardTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Crear tarjeta de regalo 🎁"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val cardBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val cedInp = EditText(this).apply { hint = "Buscar afiliado por Cédula"; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val statusTv = TextView(this).apply { text = "Verifique un afiliado para habilitar la tarjeta"; textSize = 13f; setTextColor(muted); setPadding(0, dp(6f), 0, dp(6f)) }
        val prefixRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val prefixTv = TextView(this).apply { text = "721"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) } }
        val suffixInp = EditText(this).apply { hint = "5 dígitos"; inputType = InputType.TYPE_CLASS_NUMBER; filters = arrayOf(InputFilter.LengthFilter(5)); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        prefixRow.addView(prefixTv); prefixRow.addView(suffixInp)
        val amountInp = EditText(this).apply { hint = "Monto USD (editable)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val tplInp = EditText(this).apply { hint = "Plantilla correo/SMS (solo tarjeta de regalo)"; setText("Hola {cliente}, su tarjeta {tarjeta} tiene saldo {saldo}."); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val previewIv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(-1, dp(190f)).apply { topMargin = dp(10f) }; visibility = View.GONE }
        var createdCard: GiftCardRecord? = null
        cardBox.addView(cedInp)
        cardBox.addView(Button(this).apply { text = "Verificar afiliado"; isAllCaps = false; setOnClickListener { val c = db.customer(cedInp.text.toString().trim()); statusTv.text = if (c == null) "Cliente no afiliado: no se puede crear tarjeta" else "Afiliado: ${c[0]} · ${c[1]}" } })
        cardBox.addView(statusTv); cardBox.addView(prefixRow); cardBox.addView(amountInp); cardBox.addView(tplInp)
        cardBox.addView(Button(this).apply { text = "Generar tarjeta PNG"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }; setOnClickListener { try { val amt = amountInp.text.toString().replace(',', '.').toDoubleOrNull() ?: -1.0; val rec = db.createGiftCard(cedInp.text.toString().trim(), suffixInp.text.toString().trim(), amt, tplInp.text.toString(), sellerDisplay()); createdCard = rec; previewIv.setImageBitmap(generateGiftCardBitmap(rec)); previewIv.visibility = View.VISIBLE; msg("Tarjeta ${rec.cardNumber} creada") } catch (e: Exception) { msg(e.message ?: "No se pudo crear tarjeta") } } })
        cardBox.addView(previewIv)
        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
        actRow.addView(Button(this).apply { text = "Guardar en dispositivo"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }; setOnClickListener { val rec = createdCard ?: run { msg("Genere la tarjeta primero"); return@setOnClickListener }; val savedGallery = saveGiftCardPngToGallery(rec); val f = saveGiftCardPng(rec); msg(if (savedGallery) "Tarjeta guardada en Galería (Pictures/JMA_Montezuma)" else "Guardada en ${f.absolutePath}") } })
        actRow.addView(Button(this).apply { text = "Enviar al correo"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setOnClickListener { val rec = createdCard ?: run { msg("Genere la tarjeta primero"); return@setOnClickListener }; shareGiftCardPng(rec) } })
        cardBox.addView(actRow); body.addView(cardBox)
    }

    private fun renderGiftCardsManagerTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Tarjeta del clientes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val cedInp = EditText(this).apply { hint = "Buscar por ID Cédula"; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
        fun renderCards(cards: List<GiftCardRecord>) {
            resultsBox.removeAllViews()
            cards.forEach { gc ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) } }
                row.addView(TextView(this).apply { text = "Tarjeta: ${gc.cardNumber} · ${gc.customerName} (${gc.cedula})\nSaldo: ${money(gc.balance)}"; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
                val balInp = EditText(this).apply { hint = "Actualizar fondo USD"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(String.format(Locale.US, "%.2f", gc.balance)) }
                val tplInp = EditText(this).apply { hint = "Plantilla correo"; setText(gc.template) }
                row.addView(balInp); row.addView(tplInp)
                val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                btns.addView(Button(this).apply { text = "Guardar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setOnClickListener { val nb = balInp.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setOnClickListener; db.updateGiftCardBalanceAndTemplate(gc.cardNumber, nb, tplInp.text.toString(), sellerDisplay()); msg("Actualizada automáticamente"); renderCards(db.giftCardsByCedula(gc.cedula)) } })
                btns.addView(Button(this).apply { text = "Correo PNG"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setOnClickListener { shareGiftCardPng(gc) } })
                btns.addView(Button(this).apply { text = "Eliminar"; isAllCaps = false; setTextColor(redPure); layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setOnClickListener { db.deleteGiftCard(gc.cardNumber); renderCards(db.giftCardsByCedula(gc.cedula)) } })
                row.addView(btns)
                db.giftCardMovements(gc.cardNumber).forEach { m -> row.addView(TextView(this).apply { text = "· ${m[0]}: ${money(m[1].toDouble())} · Saldo ${money(m[2].toDouble())} (${m[5]})"; textSize = 11.5f; setTextColor(muted) }) }
                resultsBox.addView(row)
            }
        }
        box.addView(cedInp)
        box.addView(Button(this).apply { text = "Buscar tarjeta"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }; setOnClickListener { renderCards(db.giftCardsByCedula(cedInp.text.toString().trim())) } })
        box.addView(resultsBox); body.addView(box)
    }

    private fun renderGiftCardLookupTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Consultar tarjeta"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val inp = EditText(this).apply { hint = "Número de tarjeta"; inputType = InputType.TYPE_CLASS_NUMBER; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val outTv = TextView(this).apply { text = ""; textSize = 20f; setTextColor(redPure); setTypeface(null, Typeface.BOLD); setPadding(0, dp(12f), 0, 0) }
        box.addView(inp)
        box.addView(Button(this).apply { text = "Consultar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }; setOnClickListener { val gc = db.giftCardByNumber(inp.text.toString().trim()); outTv.text = if (gc == null) "" else "Fondo disponible: ${money(gc.balance)}" } })
        box.addView(outTv); body.addView(box)
    }

    private fun renderProductsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Artículos e inventario"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f); bottomMargin = dp(8f) } }
        btns.addView(Button(this).apply { text = "Escanear"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f); setOnClickListener { startBarcodeScan("PRODUCT") } })
        btns.addView(Button(this).apply { text = "Agregar producto"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8f) }; setOnClickListener { adminCredentialsGate("Agregar producto (Admin)") { showProductDialog(null) } } })
        body.addView(btns)
        val search = EditText(this).apply { hint = "Buscar por nombre, categoría o código de barras"; setTextColor(ink); setHintTextColor(muted); background = roundBg(Color.WHITE, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        body.addView(search)
        val table = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        fun fill(filter: String) {
            table.removeAllViews()
            db.products().filter { filter.isBlank() || it[1].contains(filter, true) || it[4].contains(filter, true) || it[10].contains(filter, true) }.forEach { p ->
                val pb = p[8].toIntOrNull() ?: 0; val pp = p[9].toIntOrNull() ?: 0; val secDisc = p[13].toDoubleOrNull() ?: 0.0; val minAmt = p[16].toDoubleOrNull() ?: 0.0; val minScope = p[17]
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
                row.addView(TextView(this).apply { text = "${p[1]} [${p[10]}]\n${p[4]} · Peso ${p[7]} · ITBMS ${p[5]}% · Desc ${p[6]}% (${p[11]})${if (minAmt > 0.0) " · Mín ${money(minAmt)} ($minScope)" else ""}${if (p[15].isNotBlank()) " · Días: ${p[15]}" else ""}${if (pb > 1 && pp in 1 until pb) " · ${pb}x${pp} (${p[12]})" else ""}${if (secDisc > 0.0) " · 2do -${secDisc.toInt()}% (${p[14]})" else ""}"; textSize = 13f; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
                row.addView(TextView(this).apply { text = "${money(p[2].toDouble())}\nStock ${p[3]}"; textSize = 12f; setTextColor(muted); setPadding(dp(6f), 0, dp(6f), 0) })
                row.addView(Button(this).apply { text = "Enviar BT"; isAllCaps = false; setOnClickListener { sendProductOverBluetooth(p, "SET") } })
                row.addView(Button(this).apply { text = "Editar"; isAllCaps = false; setOnClickListener { adminCredentialsGate("Editar producto (Admin)") { showProductDialog(p) } } })
                row.addView(Button(this).apply { text = "Eliminar"; isAllCaps = false; setTextColor(redPure); setOnClickListener { adminCredentialsGate("Eliminar producto (Admin)") { db.deleteProduct(p[0].toLong()); renderApp() } } })
                table.addView(row)
            }
        }
        fill("")
        search.addTextChangedListener(object : TextWatcher { override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}; override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { fill(s.toString()) }; override fun afterTextChanged(s: Editable?) {} })
        body.addView(table)
    }

    private fun showProductDialog(existing: Array<String>?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val name = EditText(this).apply { hint = "1. Nombre del producto"; setText(existing?.get(1) ?: "") }
        val categories = PRODUCT_CATEGORIES.toTypedArray(); val catSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, categories) }
        catSpinner.setSelection(categories.indexOf(existing?.getOrNull(10) ?: "Alimentos").coerceAtLeast(0))
        val price = EditText(this).apply { hint = "3. Precio"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(2) ?: "") }
        val stock = EditText(this).apply { hint = "4. Existencia (opcional)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(3) ?: "") }
        val weight = EditText(this).apply { hint = "5. Peso neto (texto libre)"; setText(existing?.get(7) ?: "") }
        val barcodeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val barcode = EditText(this).apply { hint = "6. Código de barra (opcional)"; setText(existing?.get(4) ?: ""); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        barcodeRow.addView(barcode); barcodeRow.addView(Button(this).apply { text = "Escanear"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); setOnClickListener { productBarcodeField = barcode; startBarcodeScan("PRODUCT_FORM") } }); productBarcodeField = barcode
        val taxOptions = arrayOf("0", "7", "10", "15"); val taxSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, taxOptions) }
        taxSpinner.setSelection(taxOptions.indexOf(existing?.get(5)?.toDoubleOrNull()?.toInt()?.toString() ?: "0").coerceAtLeast(0))
        val scopes = arrayOf("AFILIADO", "GENERAL"); val scopeLabels = arrayOf("Afiliado", "General")
        val disc = EditText(this).apply { hint = "7. Descuento (0-50%)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(6) ?: "0") }
        val discScopeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, scopes) }
        discScopeSpinner.setSelection(scopes.indexOf(existing?.getOrNull(11) ?: "AFILIADO").coerceAtLeast(0))
        val existingMinAmt = existing?.getOrNull(16)?.toDoubleOrNull() ?: 0.0
        val minDiscCheck = CheckBox(this).apply { text = "Aplicar descuento por compra mínima"; isChecked = existingMinAmt > 0.0 }
        val minDiscBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f); bottomMargin = dp(4f) }; visibility = if (existingMinAmt > 0.0) View.VISIBLE else View.GONE }
        val minDiscAmountInp = EditText(this).apply { hint = "Compra mínima (ej. 30.00)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(if (existingMinAmt > 0.0) String.format(Locale.US, "%.2f", existingMinAmt) else "30.00") }
        val minDiscScopeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, scopeLabels); setSelection(scopes.indexOf(existing?.getOrNull(17) ?: "AFILIADO").coerceAtLeast(0)) }
        minDiscBox.addView(minDiscAmountInp); minDiscBox.addView(minDiscScopeSpinner)
        minDiscCheck.setOnCheckedChangeListener { _, checked -> minDiscBox.visibility = if (checked) View.VISIBLE else View.GONE }
        val savedDays = (existing?.getOrNull(15) ?: "").split(",").map { it.trim().uppercase(Locale.US) }.toSet()
        val daysTitle = TextView(this).apply { text = "Días de descuento (opcional, vacío = todos)"; textSize = 12f; setTextColor(muted); setPadding(0, dp(6f), 0, dp(2f)) }
        val daysRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val daysRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dayChecks = mutableMapOf<String, CheckBox>()
        WEEKDAY_CODES.forEachIndexed { idx, code -> val cb = CheckBox(this).apply { text = WEEKDAY_LABELS[idx]; isChecked = code in savedDays }; dayChecks[code] = cb; if (idx < 4) daysRow1.addView(cb) else daysRow2.addView(cb) }
        val existingBuy = existing?.get(8)?.toIntOrNull() ?: 0; val existingPay = existing?.get(9)?.toIntOrNull() ?: 0; val hasPromo = existingBuy > 1 && existingPay in 1 until existingBuy
        val promoCheck = CheckBox(this).apply { text = "8. Promoción lleva X y paga Y"; isChecked = hasPromo }
        val promoFieldsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f) }; visibility = if (hasPromo) View.VISIBLE else View.GONE }
        val promoBuyInp = EditText(this).apply { hint = "Lleva (ej. 3)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(if (hasPromo) existingBuy.toString() else "3"); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        val promoPayInp = EditText(this).apply { hint = "Paga (ej. 2)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(if (hasPromo) existingPay.toString() else "2"); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        promoFieldsRow.addView(promoBuyInp); promoFieldsRow.addView(promoPayInp); promoCheck.setOnCheckedChangeListener { _, checked -> promoFieldsRow.visibility = if (checked) View.VISIBLE else View.GONE }
        val promoScopeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, scopes) }; promoScopeSpinner.setSelection(scopes.indexOf(existing?.getOrNull(12) ?: "AFILIADO").coerceAtLeast(0))
        val secDiscInp = EditText(this).apply { hint = "9. Lleva 1 y 2do descuento (1-50%)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.getOrNull(13)?.takeIf { it != "0" } ?: "") }
        val secScopeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, scopes) }; secScopeSpinner.setSelection(scopes.indexOf(existing?.getOrNull(14) ?: "AFILIADO").coerceAtLeast(0))
        val sendBtOnSave = CheckBox(this).apply { text = "Enviar por Bluetooth al guardar"; isChecked = false }
        listOf<View>(
            name, catSpinner, price, stock, weight, barcodeRow, taxSpinner, disc, discScopeSpinner,
            minDiscCheck, minDiscBox, daysTitle, daysRow1, daysRow2,
            promoCheck, promoFieldsRow, promoScopeSpinner, secDiscInp, secScopeSpinner, sendBtOnSave
        ).forEach { box.addView(it) }
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Agregar producto" else "Editar producto")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    val cat = categories[catSpinner.selectedItemPosition]; val wVal = weight.text.toString().replace(Regex("[^0-9.]"), "").ifBlank { "0" }.toDouble()
                    val sVal = stock.text.toString().replace(',', '.').ifBlank { "0" }.toDouble(); val taxVal = taxOptions[taxSpinner.selectedItemPosition].toDouble()
                    val discVal = disc.text.toString().replace(',', '.').ifBlank { "0" }.toDouble(); val dScope = scopes[discScopeSpinner.selectedItemPosition]
                    val minAmtVal = if (minDiscCheck.isChecked) (minDiscAmountInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0) else 0.0
                    val minScopeVal = scopes[minDiscScopeSpinner.selectedItemPosition]; val selectedDays = WEEKDAY_CODES.filter { dayChecks[it]?.isChecked == true }.joinToString(",")
                    val pb = if (promoCheck.isChecked) promoBuyInp.text.toString().trim().toIntOrNull() ?: 0 else 0; val pp = if (promoCheck.isChecked) promoPayInp.text.toString().trim().toIntOrNull() ?: 0 else 0
                    val pScope = scopes[promoScopeSpinner.selectedItemPosition]; val secVal = secDiscInp.text.toString().replace(',', '.').ifBlank { "0" }.toDouble(); val secScope = scopes[secScopeSpinner.selectedItemPosition]
                    val pVal = price.text.toString().replace(',', '.').toDouble(); val bVal = barcode.text.toString().trim()
                    if (existing == null) db.addProduct(name.text.toString(), cat, pVal, sVal, wVal, bVal, taxVal, discVal, dScope, selectedDays, minAmtVal, minScopeVal, pb, pp, pScope, secVal, secScope)
                    else db.updateProduct(existing[0].toLong(), name.text.toString(), cat, pVal, sVal, wVal, bVal, taxVal, discVal, dScope, selectedDays, minAmtVal, minScopeVal, pb, pp, pScope, secVal, secScope)
                    if (sendBtOnSave.isChecked) {
                        val payloadRow = arrayOf(
                            existing?.get(0) ?: "0", name.text.toString().trim(), pVal.toString(), sVal.toString(),
                            bVal, taxVal.toString(), discVal.toString(), wVal.toString(), pb.toString(), pp.toString(),
                            cat, dScope, pScope, secVal.toString(), secScope, selectedDays, minAmtVal.toString(), minScopeVal
                        )
                        sendProductOverBluetooth(payloadRow, "SET")
                    }
                    msg("Guardado"); renderApp()
                } catch (e: Exception) { msg(e.message ?: "Revise los datos del producto") }
            }
            .create()
        dlg.setOnDismissListener { productBarcodeField = null }; dlg.show()
    }

    private fun renderCustomersTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
        top.addView(TextView(this).apply { text = "Clientes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply { text = "Sincronizar web"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) }; setOnClickListener { triggerWebSync(true) } })
        top.addView(Button(this).apply { text = "Registrar cliente"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { showCustomerDialog(null) } })
        body.addView(top)
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        db.customers().forEach { c -> val debt = db.customerDebt(c[0]); val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }; row.addView(TextView(this).apply { text = "${c[0]} · ${c[1]}\n${c[2]} · Adeudo ${money(debt)}"; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }); row.addView(Button(this).apply { text = "Perfil"; isAllCaps = false; setOnClickListener { showCustomerProfileDialog(c) } }); row.addView(Button(this).apply { text = "Editar"; isAllCaps = false; setOnClickListener { showCustomerDialog(c) } }); row.addView(Button(this).apply { text = "Borrar"; isAllCaps = false; setTextColor(redPure); setOnClickListener { adminCredentialsGate("Eliminar cliente (Admin)") { db.deleteCustomer(c[0]); renderApp() } } }); card.addView(row) }
        body.addView(card)
    }

    private fun showCustomerProfileDialog(cust: Array<String>) {
        val debt = db.customerDebt(cust[0]); val items = db.pendingCreditItems(cust[0])
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        box.addView(TextView(this).apply { text = "Cédula: ${cust[0]}\nCorreo: ${cust[2]}\nAdeudo actual: ${money(debt)}"; setTextColor(ink); setPadding(0, 0, 0, dp(8f)) })
        items.forEach { it -> box.addView(TextView(this).apply { text = "• ${it[1]} x${it[2]} — Pendiente: ${money((it[3].toDouble() - it[4].toDouble()).coerceAtLeast(0.0))}"; textSize = 12f; setTextColor(muted) }) }
        val amountInput = EditText(this).apply { hint = "Abono / monto a pagar (ej. 5.00)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val cashInput = EditText(this).apply { hint = "Efectivo recibido (ej. 20.00)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val methods = arrayOf("EFECTIVO", "YAPPY"); val methodSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, methods) }
        if (items.isNotEmpty() && debt > 0.0) { box.addView(amountInput); box.addView(cashInput); box.addView(methodSpinner) }
        val builder = AlertDialog.Builder(this).setTitle("Perfil · ${cust[1]}").setView(box).setNegativeButton("Cerrar", null)
        if (items.isNotEmpty() && debt > 0.0) {
            builder.setPositiveButton("Cobrar monto") { _, _ -> val rawAmt = amountInput.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0; val method = methods[methodSpinner.selectedItemPosition]; val rawCash = cashInput.text.toString().replace(',', '.').toDoubleOrNull() ?: rawAmt; try { val r = db.payCreditAmount(cust[0], cust[1], cust[2], sellerDisplay(), rawAmt, rawCash, method); renderApp(); showReceiptDialog(r) } catch (e: Exception) { msg(e.message ?: "Error") } }
            builder.setNeutralButton("Pagar todo") { _, _ -> val method = methods[methodSpinner.selectedItemPosition]; val rawCash = cashInput.text.toString().replace(',', '.').toDoubleOrNull() ?: debt; try { val r = db.payCreditAmount(cust[0], cust[1], cust[2], sellerDisplay(), debt, rawCash, method); renderApp(); showReceiptDialog(r) } catch (e: Exception) { msg(e.message ?: "Error") } }
        }
        builder.show()
    }

    private fun showCustomerDialog(existing: Array<String>?, onSaved: ((String) -> Unit)? = null) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val ced = EditText(this).apply { hint = "Cédula / ID"; setText(existing?.get(0) ?: "") }; val name = EditText(this).apply { hint = "Nombre y apellido"; setText(existing?.get(1) ?: "") }; val mail = EditText(this).apply { hint = "Correo electrónico (obligatorio)"; setText(existing?.get(2) ?: "") }
        listOf(ced, name, mail).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Registrar cliente" else "Actualizar cliente").setView(box).setNegativeButton("Cancelar", null).setPositiveButton("Guardar") { _, _ -> try { val cleanCed = ced.text.toString().trim(); if (existing == null) db.addCustomer(cleanCed, name.text.toString(), mail.text.toString()) else db.updateCustomer(existing[0], cleanCed, name.text.toString(), mail.text.toString()); msg("Cliente guardado"); if (onSaved != null) onSaved(cleanCed) else renderApp() } catch (_: Exception) { msg("Datos inválidos (correo obligatorio)") } }.show()
    }

    private fun renderReportsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Informes y comprobantes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val from = EditText(this).apply { setText(today); background = roundBg(Color.WHITE, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }; val to = EditText(this).apply { setText(today); background = roundBg(Color.WHITE, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val out = TextView(this).apply { setTextColor(ink); setPadding(0, dp(10f), 0, dp(10f)) }
        body.addView(from); body.addView(to); body.addView(Button(this).apply { text = "Generar informe"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { out.text = db.reportForDates(from.text.toString(), to.text.toString()) } }); body.addView(out)
        db.saleRecords().forEach { s -> body.addView(Button(this).apply { text = "${s[1]} · ${s[2]} · ${money(s[4].toDouble())} · ${s[5]} · ${s[6]}"; isAllCaps = false; setOnClickListener { if (s[6] != "OK") return@setOnClickListener; val reason = EditText(this@MainActivity).apply { hint = "Motivo" }; AlertDialog.Builder(this@MainActivity).setTitle("Anular ${s[1]}").setView(reason).setPositiveButton("Anular") { _, _ -> adminCredentialsGate("Anular venta (Admin)") { db.reverseSale(s[0].toLong(), "ANULADA", reason.text.toString(), sellerDisplay()); renderApp() } }.show() } }) }
    }

    private fun renderMoreTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Ajuste y configuración de factura"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        fun cfgField(hint: String, key: String, def: String = "") = EditText(this).apply { this.hint = hint; setText(db.setting(key, def)); setTextColor(ink); setHintTextColor(muted); background = roundBg(Color.WHITE, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val bName = cfgField("Nombre comercial", "business_name", "JMA Montezuma"); val bAddr = cfgField("Dirección", "business_address"); val bPhone = cfgField("Teléfono", "business_phone"); val bMail = cfgField("Correo", "business_email"); val bCurr = cfgField("Moneda", "currency_symbol", "B/."); val bYappy = cfgField("Número Yappy", "yappy_number")
        val minDiscInp = cfgField("Aplicar descuento a partir de compra mínima (ej. 30.00)", "min_discount_amount", "0").apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val smsTpl = cfgField("Plantilla SMS / Correo", "sms_template", "Hola {cliente}, comprobante {numero} por {total}. Saldo: {saldo}.")
        listOf(bName, bAddr, bPhone, bMail, bCurr, bYappy, minDiscInp, smsTpl).forEach { body.addView(it) }
        body.addView(Button(this).apply { text = "Guardar configuración del negocio"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) }; setOnClickListener { adminCredentialsGate("Guardar negocio (Admin)") { db.setSetting("business_name", bName.text.toString()); db.setSetting("business_address", bAddr.text.toString()); db.setSetting("business_phone", bPhone.text.toString()); db.setSetting("business_email", bMail.text.toString()); db.setSetting("currency_symbol", bCurr.text.toString()); db.setSetting("yappy_number", bYappy.text.toString()); db.setSetting("min_discount_amount", minDiscInp.text.toString().replace(',', '.').trim().ifBlank { "0" }); db.setSetting("sms_template", smsTpl.text.toString()); msg("Configuración guardada"); renderApp() } } })

        val recCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        recCard.addView(TextView(this).apply { text = "Formato de factura"; textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val rAux = cfgField("Texto auxiliar / identificación", "receipt_aux_text", "Comprobante interno"); val rWeb = cfgField("Sitio web / QR", "receipt_website"); val rFooter = cfgField("Pie de factura", "receipt_footer", "Gracias por su compra"); val rPrinter = cfgField("MAC impresora BT 58mm", "bt_printer_address")
        val sizes = arrayOf("PEQUEÑO", "MEDIANO", "GRANDE"); val sizeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, sizes); setSelection(sizes.indexOf(db.setting("receipt_logo_size", "MEDIANO")).coerceAtLeast(0)) }
        recCard.addView(rAux); recCard.addView(rWeb); recCard.addView(rFooter); recCard.addView(rPrinter); recCard.addView(sizeSpinner)
        val logoPreview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(180f), dp(90f)).apply { topMargin = dp(8f); bottomMargin = dp(6f) }; uploadedReceiptLogoBitmap()?.let { setImageBitmap(it) } }
        receiptLogoPreviewInSettings = logoPreview; recCard.addView(logoPreview)
        recCard.addView(Button(this).apply { text = "Buscar impresora Bluetooth"; isAllCaps = false; setOnClickListener { showBluetoothPrinterSearchDialog() } })
        val cropRatioSeek = SeekBar(this).apply { max = 65; progress = 30 }
        val cropRatioLabel = TextView(this).apply { text = "Recorte vertical logo: 65%"; textSize = 12f; setTextColor(muted) }
        cropRatioSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { cropRatioLabel.text = "Recorte vertical logo: ${35 + p}%" }; override fun onStartTrackingTouch(s: SeekBar?) {}; override fun onStopTrackingTouch(s: SeekBar?) {} })
        recCard.addView(cropRatioLabel); recCard.addView(cropRatioSeek)
        recCard.addView(Button(this).apply { text = "Subir logo factura"; isAllCaps = false; setOnClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }, reqReceiptLogoCode) } })
        val toggles = listOf("Mostrar logo en factura" to "inv_show_logo", "Mostrar nombre del negocio" to "inv_show_business", "Mostrar dirección y contacto" to "inv_show_contact", "Mostrar vendedor" to "inv_show_seller", "Mostrar cliente y cédula" to "inv_show_customer", "Mostrar código de barras" to "inv_show_barcode", "Mostrar ahorros" to "inv_show_savings", "Mostrar saldo pendiente" to "inv_show_pending")
        val checkBoxes = toggles.map { (lbl, key) -> CheckBox(this).apply { text = lbl; isChecked = invoiceFieldEnabled(key); tag = key } }
        checkBoxes.forEach { recCard.addView(it) }
        recCard.addView(Button(this).apply { text = "Guardar formato de factura"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redPure, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }; setOnClickListener { adminCredentialsGate("Guardar formato (Admin)") { db.setSetting("receipt_aux_text", rAux.text.toString()); db.setSetting("receipt_website", rWeb.text.toString()); db.setSetting("receipt_footer", rFooter.text.toString()); db.setSetting("bt_printer_address", rPrinter.text.toString().trim()); db.setSetting("receipt_logo_size", sizes[sizeSpinner.selectedItemPosition]); val ratio = (35 + cropRatioSeek.progress) / 100f; db.setSetting("receipt_logo_crop_ratio", ratio.toString()); db.setting("receipt_logo_uri", "").takeIf { it.isNotBlank() }?.let { raw -> try { saveCroppedReceiptLogo(Uri.parse(raw), ratio) } catch (_: Exception) { } }; checkBoxes.forEach { cb -> db.setSetting(cb.tag as String, if (cb.isChecked) "1" else "0") }; msg("Formato de factura guardado"); renderApp() } } })
        body.addView(recCard)

        val closeCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        closeCard.addView(TextView(this).apply { text = "Cierre de caja"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val counted = EditText(this).apply { hint = "Efectivo contado"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }; val note = EditText(this).apply { hint = "Observación" }
        closeCard.addView(counted); closeCard.addView(note)
        closeCard.addView(Button(this).apply { text = "Guardar cierre"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(ink, 10f); setOnClickListener { adminCredentialsGate("Guardar cierre (Admin)") { try { msg(db.saveCashClosing(sellerDisplay(), counted.text.toString().replace(',', '.').toDouble(), note.text.toString())); renderApp() } catch (_: Exception) { msg("Monto inválido") } } } })
        body.addView(closeCard)

        val backupCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        backupCard.addView(TextView(this).apply { text = "Respaldo y restauración (JSON)"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        backupCard.addView(Button(this).apply {
            text = "Exportar respaldo JSON"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(ink, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener {
                adminCredentialsGate("Exportar respaldo (Admin)") {
                    try {
                        val dir = File(filesDir, "backups").apply { mkdirs() }
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        val file = File(dir, "jma_backup_$stamp.json")
                        file.writeText(buildBackupJson(), Charsets.UTF_8)
                        val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, "Respaldo JMA Montezuma POS")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "Guardar o compartir respaldo JSON"))
                    } catch (e: Exception) { msg("Error exportando respaldo: ${e.message ?: "error"}") }
                }
            }
        })
        backupCard.addView(Button(this).apply {
            text = "Restaurar respaldo JSON"; isAllCaps = false; setTextColor(redPure); background = roundBg(Color.rgb(254, 242, 242), 10f, redPure); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener {
                adminCredentialsGate("Restaurar respaldo (Admin)") {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                    }
                    startActivityForResult(intent, reqRestoreJsonCode)
                }
            }
        })
        body.addView(backupCard)
    }

    private fun addToCart(id: Long) {
        val line = db.product(id, selectedCustomer != null) ?: return
        val idx = cart.indexOfFirst { !it.isInstant && it.id == id }
        if (idx >= 0) cart[idx] = cart[idx].copy(qty = cart[idx].qty + 1.0) else cart.add(line)
        renderApp()
    }

    private fun buildInvoiceDocumentView(r: Receipt): LinearLayout {
        val doc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cellBg(Color.WHITE, Color.rgb(156, 163, 175)); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        fun addCell(view: View, marginBottom: Float = 0f) { val lp = LinearLayout.LayoutParams(-1, -2); if (marginBottom > 0f) lp.bottomMargin = dp(marginBottom); doc.addView(view, lp) }
        val hdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cellBg(); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        if (invoiceFieldEnabled("inv_show_logo")) receiptBitmap()?.let { bmp -> val (w, h) = receiptLogoSizePx(); hdr.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(w, h).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6f) } }) }
        if (invoiceFieldEnabled("inv_show_business")) hdr.addView(TextView(this).apply { text = db.setting("business_name", "JMA Montezuma").uppercase(Locale.getDefault()); textSize = 18f; gravity = Gravity.CENTER; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        if (invoiceFieldEnabled("inv_show_contact")) { val contact = listOf(db.setting("business_address"), db.setting("business_phone"), db.setting("business_email")).filter { it.isNotBlank() }.joinToString(" · "); if (contact.isNotBlank()) hdr.addView(TextView(this).apply { text = contact; textSize = 12f; gravity = Gravity.CENTER; setTextColor(muted) }) }
        val aux = db.setting("receipt_aux_text", "Comprobante interno").trim(); if (aux.isNotBlank()) hdr.addView(TextView(this).apply { text = aux; textSize = 12f; gravity = Gravity.CENTER; setTextColor(muted) })
        addCell(hdr)
        val meta = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cellBg(); setPadding(dp(10f), dp(8f), dp(10f), dp(8f)) }
        meta.addView(TextView(this).apply { text = "Factura: ${r.number}   |   Fecha: ${r.date}"; textSize = 12f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val sellerLine = if (invoiceFieldEnabled("inv_show_seller")) "Cajero: ${sellerNameOnly(r.seller)}" else ""
        val custLine = if (invoiceFieldEnabled("inv_show_customer")) "Cliente: ${r.customer}${if (r.cedula.isNotBlank()) " · ID ${r.cedula}" else ""}" else ""
        val line2 = listOf(sellerLine, custLine).filter { it.isNotBlank() }.joinToString("   |   ")
        if (line2.isNotBlank()) meta.addView(TextView(this).apply { text = line2; textSize = 12f; setTextColor(ink) })
        addCell(meta)

                val tbl = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cellBg() }
        val th = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = cellBg(Color.rgb(243, 244, 246)) }
        fun thCell(txt: String, w: Float, align: Int = Gravity.START) = TextView(this).apply { text = txt; textSize = 11.5f; gravity = align; setTextColor(ink); setTypeface(null, Typeface.BOLD); background = cellBg(Color.rgb(243, 244, 246)); setPadding(dp(5f), dp(6f), dp(5f), dp(6f)); layoutParams = LinearLayout.LayoutParams(0, -2, w) }
        th.addView(thCell("Cant.", 0.75f, Gravity.CENTER)); th.addView(thCell("Descripción", 2.35f)); th.addView(thCell("P.Unit", 1.0f, Gravity.END)); th.addView(thCell("Imp.", 0.7f, Gravity.CENTER)); th.addView(thCell("Total", 1.1f, Gravity.END))
        tbl.addView(th)
        r.lines.forEach { l ->
            val tr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun tdCell(txt: String, w: Float, align: Int = Gravity.START) = TextView(this).apply { text = txt; textSize = 11.5f; gravity = align; setTextColor(ink); background = cellBg(); setPadding(dp(5f), dp(6f), dp(5f), dp(6f)); layoutParams = LinearLayout.LayoutParams(0, -2, w) }
            val qtyTxt = if (l.qty % 1.0 == 0.0) l.qty.toInt().toString() else String.format(Locale.US, "%.2f", l.qty)
                        val grossLine = (l.price * l.qty).coerceAtLeast(0.01)
            val descText = l.resolvedDescription()
            val discPct = if (l.discount > 0.0) ((l.discount / grossLine) * 100.0) else 0.0
            val taxPart = if (l.tax > 0.0) "+${Math.round(l.tax)}%" else ""
            val discPart = when {
                l.discount <= 0.0 -> ""
                descText.contains("3x2", ignoreCase = true) || descText.contains("3×2", ignoreCase = true) -> "3x2"
                descText.contains("2", ignoreCase = true) && descText.contains("15%", ignoreCase = true) -> "2º-15%"
                discPct >= 1.0 -> "-${Math.round(discPct)}%"
                else -> "-desc"
            }
            val taxTxt = listOf(taxPart, discPart).filter { it.isNotEmpty() }.joinToString("/").ifEmpty { "0%" }

            tr.addView(tdCell(qtyTxt, 0.75f, Gravity.CENTER))
            tr.addView(tdCell("${l.name}\n${l.resolvedDescription()}", 2.35f))
            tr.addView(tdCell(fmtInvoiceMoney(l.price), 1.0f, Gravity.END))
            tr.addView(tdCell(taxTxt, 0.7f, Gravity.CENTER))
            tr.addView(tdCell(fmtInvoiceMoney(l.total), 1.1f, Gravity.END))
            tbl.addView(tr)
        }
        addCell(tbl)

        val sumBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cellBg(); setPadding(dp(10f), dp(8f), dp(10f), dp(8f)) }
        val subtotal = r.lines.sumOf { it.subtotal }; val taxSum = r.lines.sumOf { it.taxAmount }
        sumBox.addView(TextView(this).apply { text = "Subtotal: ${fmtInvoiceMoney(subtotal)}   |   ITBMS: ${fmtInvoiceMoney(taxSum)}"; textSize = 12f; gravity = Gravity.END; setTextColor(ink) })
        sumBox.addView(TextView(this).apply { text = "TOTAL: ${fmtInvoiceMoney(r.total)}"; textSize = 15f; gravity = Gravity.END; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        sumBox.addView(TextView(this).apply { text = "Pago: ${r.method}   |   Recibido: ${fmtInvoiceMoney(r.received)}   |   Cambio: ${fmtInvoiceMoney(r.change)}"; textSize = 12f; gravity = Gravity.END; setTextColor(muted) })
        if (invoiceFieldEnabled("inv_show_savings") && r.savings > 0.0) sumBox.addView(TextView(this).apply { text = "Ahorro aplicado: ${fmtInvoiceMoney(r.savings)}"; textSize = 12f; gravity = Gravity.END; setTextColor(redPure); setTypeface(null, Typeface.BOLD) })
        if (invoiceFieldEnabled("inv_show_pending") && r.pendingBalance > 0.0) sumBox.addView(TextView(this).apply { text = "Saldo pendiente: ${fmtInvoiceMoney(r.pendingBalance)}"; textSize = 12f; gravity = Gravity.END; setTextColor(redPure); setTypeface(null, Typeface.BOLD) })
        addCell(sumBox)


        val ftr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cellBg(); setPadding(dp(10f), dp(8f), dp(10f), dp(10f)) }
        if (invoiceFieldEnabled("inv_show_barcode")) {
            val codeDigits = numericInvoiceBarcode(r.number, r.date)
            generateBarcodeBitmap(codeDigits, 560, 100)?.let { bmp -> ftr.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(-1, dp(56f)).apply { bottomMargin = dp(4f) } }) }
            ftr.addView(TextView(this).apply { text = codeDigits; textSize = 11.5f; gravity = Gravity.CENTER; typeface = Typeface.MONOSPACE; setTextColor(ink) })
        }
        val web = db.setting("receipt_website").trim(); if (web.isNotBlank()) ftr.addView(TextView(this).apply { text = web; textSize = 11.5f; gravity = Gravity.CENTER; setTextColor(muted) })
        val footerTxt = db.setting("receipt_footer", "Gracias por su compra").trim(); if (footerTxt.isNotBlank()) ftr.addView(TextView(this).apply { text = footerTxt; textSize = 12f; gravity = Gravity.CENTER; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        addCell(ftr); return doc
    }

    private fun showReceiptDialog(r: Receipt) {
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val sc = ScrollView(this).apply { setBackgroundColor(Color.WHITE); isFillViewport = false }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14f), dp(14f), dp(14f), dp(14f)) }
        box.addView(buildInvoiceDocumentView(r))
        val pdfFile = try { makePdf(r) } catch (e: Exception) { msg("Error al generar PDF: ${e.message ?: "no disponible"}"); null }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        row1.addView(Button(this).apply { text = "1. Imprimir"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }; setOnClickListener { printThermal58mm(r) } })
        row1.addView(Button(this).apply {
            text = "2. Correo"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redPure, 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                val targetPdf = pdfFile ?: try { makePdf(r) } catch (e: Exception) { msg("Error al generar PDF: ${e.message ?: "no disponible"}"); return@setOnClickListener }
                if (r.email.isNotBlank()) sendReceiptToGmail(targetPdf, r.email, r) else {
                    val mailInp = EditText(this@MainActivity).apply { hint = "Correo del destinatario"; inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
                    AlertDialog.Builder(this@MainActivity).setTitle("Consumidor final · Correo").setView(mailInp).setPositiveButton("Enviar") { _, _ -> val dest = mailInp.text.toString().trim(); if (dest.contains("@")) sendReceiptToGmail(targetPdf, dest, r) else msg("Ingrese un correo válido") }.setNegativeButton("Cancelar", null).show()
                }
            }
        })
        box.addView(row1)
        box.addView(Button(this).apply { text = "Cerrar"; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }; setOnClickListener { dlg.dismiss() } })
        sc.addView(box)
        dlg.setContentView(sc)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val w = (resources.displayMetrics.widthPixels * 0.94f).toInt()
            val maxH = (resources.displayMetrics.heightPixels * 0.86f).toInt()
            setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
            sc.layoutParams = FrameLayout.LayoutParams(w, maxH)
        }
    }

    private fun sendReceiptToGmail(pdfFile: File, toEmail: String, r: Receipt) {
        try {
            if (!pdfFile.exists()) { msg("No se encontró el archivo PDF"); return }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", pdfFile)
            val body = db.setting("sms_template", "Hola {cliente}, comprobante {numero} por {total}. Saldo: {saldo}.").replace("{cliente}", r.customer).replace("{numero}", r.number).replace("{total}", money(r.total)).replace("{saldo}", money(r.pendingBalance))
            val baseIntent = Intent(Intent.ACTION_SEND).apply { type = "application/pdf"; putExtra(Intent.EXTRA_EMAIL, arrayOf(toEmail)); putExtra(Intent.EXTRA_SUBJECT, "Comprobante ${r.number} - JMA Montezuma"); putExtra(Intent.EXTRA_TEXT, body); putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val gmailIntent = Intent(baseIntent).apply { setPackage("com.google.android.gm") }
            try { if (gmailIntent.resolveActivity(packageManager) != null) { grantUriPermission("com.google.android.gm", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); startActivity(gmailIntent) } else startActivity(Intent.createChooser(baseIntent, "Enviar factura por correo")) }
            catch (_: Exception) { startActivity(Intent.createChooser(Intent(Intent.ACTION_SENDTO).apply { data = Uri.parse("mailto:${Uri.encode(toEmail)}"); putExtra(Intent.EXTRA_SUBJECT, "Comprobante ${r.number} - JMA Montezuma"); putExtra(Intent.EXTRA_TEXT, body) }, "Enviar correo")) }
        } catch (e: Exception) { msg("Error al abrir correo: ${e.message ?: "no disponible"}") }
    }

    private fun makePdf(r: Receipt): File {
        val dir = File(filesDir, "receipts").apply { mkdirs() }; val file = File(dir, "factura_${r.number}.pdf")
        val docView = buildInvoiceDocumentView(r); val widthPx = 595; val heightPx = 842
        docView.measure(View.MeasureSpec.makeMeasureSpec(widthPx - 48, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))

        val contentH = docView.measuredHeight.coerceAtLeast(300); val pages = ((contentH - 1) / (heightPx - 48)) + 1
        val pdf = PdfDocument()
        for (pageIdx in 0 until pages) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(widthPx, heightPx, pageIdx + 1).create())
            val c = page.canvas; c.drawColor(Color.WHITE); c.save(); c.translate(24f, 24f - pageIdx * (heightPx - 48f)); docView.layout(0, 0, widthPx - 48, contentH); docView.draw(c); c.restore(); pdf.finishPage(page)
        }
        FileOutputStream(file).use { pdf.writeTo(it) }; pdf.close(); return file
    }

    private fun printThermal58mm(r: Receipt) {
        val mac = db.setting("bt_printer_address", "").trim()
        if (mac.isEmpty()) { msg("Configure la MAC de la impresora BT 58mm en Ajustes o busque por Bluetooth"); return }
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) { msg("Active el Bluetooth para imprimir"); return }
        Thread {
            try {
                val device = adapter.getRemoteDevice(mac); val socket = device.createRfcommSocketToServiceRecord(SPP_UUID); socket.connect()
                val out = socket.outputStream
                fun line(s: String) = out.write((s + "\n").toByteArray(Charsets.ISO_8859_1))
                out.write(byteArrayOf(0x1B, 0x40)); out.write(byteArrayOf(0x1B, 0x61, 0x01))
                val biz = db.setting("business_name", "JMA Montezuma").uppercase(Locale.getDefault())
                out.write(byteArrayOf(0x1B, 0x45, 0x01)); line(biz); out.write(byteArrayOf(0x1B, 0x45, 0x00))
                val contact = listOf(db.setting("business_address"), db.setting("business_phone")).filter { it.isNotBlank() }.joinToString(" - ")
                if (contact.isNotBlank()) line(contact); line("--------------------------------"); out.write(byteArrayOf(0x1B, 0x61, 0x00))
                line("Fact: ${r.number}"); line("Fecha: ${r.date}"); line("Cajero: ${sellerNameOnly(r.seller)}"); line("Cliente: ${r.customer}")
                if (r.cedula.isNotBlank()) line("ID: ${r.cedula}"); line("--------------------------------")
                r.lines.forEach { l -> val q = if (l.qty % 1.0 == 0.0) l.qty.toInt().toString() else String.format(Locale.US, "%.2f", l.qty); line("${q}x ${l.name.take(24)}"); line("  ${fmtInvoiceMoney(l.price)} c/u -> ${fmtInvoiceMoney(l.total)}") }
                line("--------------------------------"); out.write(byteArrayOf(0x1B, 0x45, 0x01)); line("TOTAL: ${fmtInvoiceMoney(r.total)}"); out.write(byteArrayOf(0x1B, 0x45, 0x00))
                line("Pago: ${r.method}"); line("Recibido: ${fmtInvoiceMoney(r.received)}  Cambio: ${fmtInvoiceMoney(r.change)}")
                if (r.savings > 0.0) line("Ahorro: ${fmtInvoiceMoney(r.savings)}"); if (r.pendingBalance > 0.0) line("Saldo: ${fmtInvoiceMoney(r.pendingBalance)}")
                val footer = db.setting("receipt_footer", "Gracias por su compra").trim(); if (footer.isNotBlank()) { out.write(byteArrayOf(0x1B, 0x61, 0x01)); line(footer) }
                line("\n\n"); out.flush(); socket.close(); runOnUiThread { msg("Factura enviada a impresora 58mm") }
            } catch (e: Exception) { runOnUiThread { msg("Error al imprimir 58mm: ${e.message ?: "conexión"}") } }
        }.start()
    }

    private fun playScanBeep() {
        try { ToneGenerator(AudioManager.STREAM_MUSIC, 95).startTone(ToneGenerator.TONE_PROP_BEEP, 130) } catch (_: Exception) { }
    }

        private fun startBarcodeScan(purpose: String = "SALE") {
        scanPurpose = purpose
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), reqCameraCode)
            return
        }
        val dialog = Dialog(this); dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.rgb(20, 22, 26), 18f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) } }
        var scannedCount = 0
        val countTv = TextView(this).apply { text = "Escaneados: 0"; textSize = 13f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f); visibility = if (purpose == "SALE") View.VISIBLE else View.GONE }
        val torchBtn = Button(this).apply { text = "Linterna: OFF"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE); background = roundBg(Color.DKGRAY, 8f); layoutParams = LinearLayout.LayoutParams(-2, dp(36f)) }
        val switchBtn = Button(this).apply { text = "Girar"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE); background = roundBg(Color.DKGRAY, 8f); layoutParams = LinearLayout.LayoutParams(-2, dp(36f)).apply { leftMargin = dp(6f) } }
        val closeBtn = Button(this).apply { text = "Cerrar"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE); background = roundBg(redPure, 8f); layoutParams = LinearLayout.LayoutParams(-2, dp(36f)).apply { leftMargin = dp(6f) }; setOnClickListener { dialog.dismiss() } }
        topBar.addView(countTv); topBar.addView(torchBtn); topBar.addView(switchBtn); topBar.addView(closeBtn); card.addView(topBar)
        val previewFrame = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(320f)); setBackgroundColor(Color.BLACK) }
        val surface = SurfaceView(this).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) }
        previewFrame.addView(surface)
        previewFrame.addView(View(this).apply { background = roundBg(Color.TRANSPARENT, 12f, Color.argb(220, 255, 255, 255)); layoutParams = FrameLayout.LayoutParams(dp(250f), dp(130f), Gravity.CENTER) })
        card.addView(previewFrame); dialog.setContentView(card)
        var camera: android.hardware.Camera? = null; var cameraId = android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK
        var torchOn = false; val closing = AtomicBoolean(false); val decoding = AtomicBoolean(false); var lastCode = ""; var lastCodeTime = 0L

                val localReader = MultiFormatReader().apply {
    setHints(EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(
            DecodeHintType.POSSIBLE_FORMATS,
            listOf(
                BarcodeFormat.EAN_13,
                BarcodeFormat.EAN_8,
                BarcodeFormat.UPC_A,
                BarcodeFormat.UPC_E,
                BarcodeFormat.CODE_128,
                BarcodeFormat.CODE_39,
                BarcodeFormat.ITF,
                BarcodeFormat.QR_CODE
            )
        )
        put(DecodeHintType.TRY_HARDER, true)
    })
}

fun applyTorch(cam: android.hardware.Camera, enabled: Boolean) {
    try {
        val p = cam.parameters
        val modes = p.supportedFlashModes ?: return
        p.flashMode = if (enabled && modes.contains(android.hardware.Camera.Parameters.FLASH_MODE_TORCH)) {
            android.hardware.Camera.Parameters.FLASH_MODE_TORCH
        } else {
            android.hardware.Camera.Parameters.FLASH_MODE_OFF
        }
        cam.parameters = p
    } catch (_: Exception) { }
}

fun tryDecode(src: PlanarYUVLuminanceSource): String? {
    val r1 = try { localReader.decodeWithState(BinaryBitmap(HybridBinarizer(src))) } catch (_: Exception) { null }
    localReader.reset()
    val t1 = r1?.text?.trim().orEmpty()
    if (t1.length >= 6 && t1.all { it.isDigit() || it.isLetterOrDigit() }) return t1

    val r2 = try { localReader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(src))) } catch (_: Exception) { null }
    localReader.reset()
    val t2 = r2?.text?.trim().orEmpty()
    if (t2.length >= 6 && t2.all { it.isDigit() || it.isLetterOrDigit() }) return t2

    return null
}

 fun rotateLuminance90Cw(yuv: ByteArray, w: Int, h: Int): ByteArray {
    val out = ByteArray(w * h)
    var dst = 0
    for (x in 0 until w) {
        var src = (h - 1) * w + x
        repeat(h) {
            out[dst++] = yuv[src]
            src -= w
        }
    }
    return out
}

fun decodeYuvFrame(data: ByteArray, w: Int, h: Int): String? {
    if (w <= 0 || h <= 0 || data.size < (w * h * 3) / 2) return null

    fun accept(raw: String?): String? {
        val compact = raw?.trim()?.filter { it.isLetterOrDigit() }.orEmpty()
        return if (compact.length >= 4) compact else null
    }

    // 1. Vía rápida: franja central en original (cubre códigos horizontales sin rotar)
    val cropW = (w * 0.85).toInt().coerceIn(240, w)
    val cropH = (h * 0.45).toInt().coerceIn(120, h)
    val left = (w - cropW) / 2
    val top = (h - cropH) / 2

    accept(tryDecode(PlanarYUVLuminanceSource(data, w, h, left, top, cropW, cropH, false)))?.let { return it }

    // 2. Rotado 90° solo en franja central (retrato)
    val rotY = rotateLuminance90Cw(data, w, h)
    val rw = h
    val rh = w
    val rCropW = (rw * 0.85).toInt().coerceIn(240, rw)
    val rCropH = (rh * 0.45).toInt().coerceIn(120, rh)
    val rLeft = (rw - rCropW) / 2
    val rTop = (rh - rCropH) / 2

    return accept(tryDecode(PlanarYUVLuminanceSource(rotY, rw, rh, rLeft, rTop, rCropW, rCropH, false)))
}


fun releaseCam() {
    try { camera?.setPreviewCallbackWithBuffer(null) } catch (_: Exception) { }
    try { camera?.setPreviewCallback(null) } catch (_: Exception) { }
    try { camera?.stopPreview() } catch (_: Exception) { }
    try { camera?.release() } catch (_: Exception) { }
    camera = null
}

fun openCam(holder: SurfaceHolder) {
    if (closing.get() || isFinishing || isDestroyed) return
    try {
        releaseCam()
        decoding.set(false)
        @Suppress("DEPRECATION")
        val cam = try {
            android.hardware.Camera.open(cameraId)
        } catch (_: Exception) {
            try { android.hardware.Camera.open() } catch (_: Exception) { null }
        } ?: run {
            runOnUiThread { msg("No se pudo abrir la cámara") }
            return
        }
        camera = cam
        val params = cam.parameters

        try {
            val fm = params.supportedFocusModes
            when {
                fm?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true ->
                    params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                fm?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO) == true ->
                    params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
                fm?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_AUTO) == true ->
                    params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_AUTO
            }
            params.supportedPreviewSizes
                ?.filter { it.width in 640..1280 && it.height >= 480 }
                ?.minByOrNull { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720) }
                ?.let { params.setPreviewSize(it.width, it.height) }
            cam.parameters = params
        } catch (_: Exception) { }

        try { cam.setDisplayOrientation(90) } catch (_: Exception) { }
        if (!holder.surface.isValid) return
        cam.setPreviewDisplay(holder)
        cam.startPreview()

        var candidateCode = ""
        var candidateHits = 0

        cam.setPreviewCallback { data, c ->
            try {
                if (data == null || c == null || closing.get() || !dialog.isShowing) return@setPreviewCallback
                val size = try { c.parameters?.previewSize } catch (_: Exception) { null } ?: return@setPreviewCallback
                val w = size.width
                val h = size.height
                if (w <= 0 || h <= 0 || data.size < (w * h * 3) / 2) return@setPreviewCallback
                if (!decoding.compareAndSet(false, true)) return@setPreviewCallback

                val frameCopy = data.copyOf()

                try {
                    scanExecutor.execute {
                        try {
                            val raw = try { decodeYuvFrame(frameCopy, w, h) } catch (_: Exception) { null }
                            val code = raw?.filter { it.isLetterOrDigit() }?.trim()?.takeIf { it.length >= 8 }
                            if (code == null) {
                                candidateCode = ""
                                candidateHits = 0
                                return@execute
                            }
                            if (code == candidateCode) candidateHits++ else { candidateCode = code; candidateHits = 1 }
                            if (candidateHits < 2) return@execute
                            candidateHits = 0

                            val now = System.currentTimeMillis()
                            if (code != lastCode || now - lastCodeTime > 650L) {
                                lastCode = code
                                lastCodeTime = now
                                runOnUiThread {
                                    if (closing.get() || !dialog.isShowing) return@runOnUiThread
                                    try { playScanBeep() } catch (_: Exception) { }
                                    when (scanPurpose) {
                                        "PRODUCT_FORM", "PRODUCT" -> {
    closing.set(true)
    releaseCam()
    dialog.dismiss()
    productBarcodeField?.setText(code)
    msg("Código: $code")
                                        }
                                        "RETURN_RECEIPT" -> {
                                            closing.set(true)
                                            releaseCam()
                                            dialog.dismiss()
                                            msg(code)
                                        }
                                        else -> {
                                            val foundId = try { db.findProduct(code) } catch (_: Exception) { null }
                                            if (foundId != null) {
                                                try { addToCart(foundId) } catch (_: Exception) { }
                                                scannedCount++
                                                countTv.text = "Escaneados: $scannedCount"
                                            } else {
                                                msg("Código no encontrado: $code")
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            decoding.set(false)
                        }
                    }
                } catch (_: Exception) {
                    decoding.set(false)
                }
            } catch (_: Exception) {
                decoding.set(false)
            }
        }
    } catch (_: Exception) {
        msg("No se pudo abrir la cámara")
        try { dialog.dismiss() } catch (_: Exception) { }
    }
}

torchBtn.setOnClickListener {
    torchOn = !torchOn
    torchBtn.text = if (torchOn) "Linterna: ON" else "Linterna: OFF"
    camera?.let { applyTorch(it, torchOn) }
}

switchBtn.setOnClickListener {
    cameraId = if (cameraId == android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK) {
        android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT
    } else {
        android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK
    }
    if (cameraId == android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT) {
        torchOn = false
        torchBtn.text = "Linterna: OFF"
    }
    openCam(surface.holder)
}

surface.holder.addCallback(object : SurfaceHolder.Callback {
    override fun surfaceCreated(holder: SurfaceHolder) { openCam(holder) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (camera == null && !closing.get()) openCam(holder)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { releaseCam() }
})

        dialog.setOnDismissListener { closing.set(true); releaseCam() }
        dialog.show()
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); val w = (resources.displayMetrics.widthPixels * 0.94f).toInt(); setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT) }
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            reqReceiptLogoCode -> { val uri = data?.data ?: return; try { try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }; val ratio = db.setting("receipt_logo_crop_ratio", "0.65").toFloatOrNull() ?: 0.65f; saveCroppedReceiptLogo(uri, ratio); msg("Logo de factura actualizado"); renderApp() } catch (_: Exception) { msg("No se pudo cargar el logo") } }
            reqAppIconCode -> { val uri = data?.data ?: return; pendingAppIconSourceUri = uri; try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }; showAppIconEditorDialog(uri) }
            reqSlidesMediaCode -> appendSlideMediaUris(data)
            reqRestoreJsonCode -> { val uri = data?.data ?: return; try { val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty(); if (raw.isBlank()) { msg("Archivo de respaldo vacío"); return }; val summary = restoreBackupJson(raw); msg(summary); renderApp() } catch (e: Exception) { msg("Error restaurando respaldo: ${e.message ?: "JSON inválido"}") } }
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqCameraCode && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startBarcodeScan(scanPurpose.ifBlank { "SALE" })
        else if (requestCode == reqCameraCode) msg("Permiso de cámara denegado")
    }
}
