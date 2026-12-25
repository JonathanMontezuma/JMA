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

    fun saveSale(seller: String, cedula: String?, customer: String?, email: String?, cart: List<CartLine>, method: String, received: Double, change: Double, creditInitialPayment: Double = 0.0, giftCardNumber: String? = null, giftCardAmount: Double = 0.0): Receipt {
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

            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", seller); put("customer", customer); put("cedula", cedula); put("email", email)
                put("total", recordedTotal); put("method", method); put("received", received); put("change", change); put("date", dateStr)
            })

            var remainingInitialPay = clampedInitialPay
            linesApplied.forEach { line ->
                d.insertOrThrow("sale_items", null, ContentValues().apply {
                    put("sale_id", id)
                    if (line.isInstant) putNull("product_id") else put("product_id", line.id)
                    put("name", line.name); put("qty", line.qty)
                    put("price", line.price); put("tax", line.tax); put("discount", line.discount); put("line_total", line.total)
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
                        put("tax", line.tax); put("discount", line.discount); put("total", line.total)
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
        } finally { d.endTransaction() }
    }

    fun getReceiptBySaleId(saleId: Long): Receipt? {
        val saleRow = readableDatabase.rawQuery("SELECT id,number,seller,customer,cedula,email,total,method,received,change,date,status FROM sales WHERE id=? LIMIT 1", arrayOf(saleId.toString())).use { c ->
            if (!c.moveToFirst()) null else Array(12) { i -> c.getString(i) ?: "" }
        } ?: return null
        val lines = readableDatabase.rawQuery("SELECT product_id,name,qty,price,tax,discount,line_total FROM sale_items WHERE sale_id=? ORDER BY id ASC", arrayOf(saleId.toString())).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val isInst = c.isNull(0); val pid = if (isInst) -c.getLong(0) else c.getLong(0)
                    val name = c.getString(1); val qty = c.getDouble(2)
                    val price = c.getDouble(3); val tax = c.getDouble(4); val disc = c.getDouble(5)
                    add(CartLine(pid, name, qty, price, tax, disc, discountScope = "GENERAL", description = if (isInst) "Instantáneo" else if (disc > 0.0) "Desc. ${disc.toInt()}%" else "Estándar", isInstant = isInst))
                }
            }
        }
        val ced = saleRow[4]; val email = saleRow[5]; val customer = saleRow[3].ifBlank { "Consumidor final" }
        val pending = if (ced.isNotBlank()) customerDebt(ced) else 0.0
        return Receipt(saleRow[0].toLong(), saleRow[1], saleRow[2], customer, ced, email, ced.isNotBlank() && !customer.equals("Consumidor final", ignoreCase = true), saleRow[7], saleRow[6].toDoubleOrNull() ?: 0.0, 0.0, saleRow[8].toDoubleOrNull() ?: 0.0, saleRow[9].toDoubleOrNull() ?: 0.0, pending, saleRow[10], lines)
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

    // ... (resto del archivo idéntico hasta startBarcodeScan) ...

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
                put(DecodeHintType.ALSO_INVERTED, true)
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
            if (t1.length >= 4) return t1

            val r2 = try { localReader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(src))) } catch (_: Exception) { null }
            localReader.reset()
            val t2 = r2?.text?.trim().orEmpty()
            if (t2.length >= 4) return t2

            return null
        }

        fun decodeYuvFrame(data: ByteArray, w: Int, h: Int): String? {
            if (w <= 0 || h <= 0 || data.size < (w * h * 3) / 2) return null

            val cropW = (w * 0.85).toInt().coerceIn(240, w)
            val cropH = (h * 0.55).toInt().coerceIn(140, h)
            val left = (w - cropW) / 2
            val top = (h - cropH) / 2

            val centerSrc = PlanarYUVLuminanceSource(data, w, h, left, top, cropW, cropH, false)
            tryDecode(centerSrc)?.let { return it }

            val fullSrc = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
            return tryDecode(fullSrc)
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
                                    val code = raw?.trim()?.takeIf { it.length >= 4 }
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
                                                    onReturnBarcodeScanned?.invoke(code) ?: msg(code)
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
