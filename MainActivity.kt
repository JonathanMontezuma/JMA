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
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.Editable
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
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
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

private fun currentSystemDayCode(): String = when (Calendar.getInstance().get(Calendar.DAY_OF_WEEK)) {
    Calendar.MONDAY -> "MON"
    Calendar.TUESDAY -> "TUE"
    Calendar.WEDNESDAY -> "WED"
    Calendar.THURSDAY -> "THU"
    Calendar.FRIDAY -> "FRI"
    Calendar.SATURDAY -> "SAT"
    else -> "SUN"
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
    val promoBuy: Int = 0,
    val promoPay: Int = 0,
    val promoScope: String = "AFILIADO",
    val secondDiscountPct: Double = 0.0,
    val secondScope: String = "AFILIADO",
    val description: String = ""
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
    val id: Long,
    val cardNumber: String,
    val cedula: String,
    val customerName: String,
    val email: String,
    val balance: Double,
    val emailTemplate: String,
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

class PosDb(a: Activity) : SQLiteOpenHelper(a, "jma_montezuma.db", null, 11) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, salt TEXT NOT NULL, password TEXT NOT NULL, role TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)")
        d.execSQL("CREATE TABLE products(id INTEGER PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL DEFAULT 'Alimentos', price REAL NOT NULL, stock REAL DEFAULT 0, weight REAL DEFAULT 0, barcode TEXT UNIQUE, tax REAL DEFAULT 0, discount REAL DEFAULT 0, discount_scope TEXT NOT NULL DEFAULT 'AFILIADO', discount_days TEXT NOT NULL DEFAULT '', promo_buy INTEGER NOT NULL DEFAULT 0, promo_pay INTEGER NOT NULL DEFAULT 0, promo_scope TEXT NOT NULL DEFAULT 'AFILIADO', second_discount REAL NOT NULL DEFAULT 0, second_scope TEXT NOT NULL DEFAULT 'AFILIADO', active INTEGER DEFAULT 1)")
        d.execSQL("CREATE TABLE customers(id INTEGER PRIMARY KEY, cedula TEXT UNIQUE NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sales(id INTEGER PRIMARY KEY AUTOINCREMENT, number TEXT UNIQUE NOT NULL, seller TEXT NOT NULL, customer TEXT, cedula TEXT, email TEXT, total REAL NOT NULL, method TEXT NOT NULL, received REAL NOT NULL, change REAL NOT NULL, date TEXT NOT NULL, status TEXT DEFAULT 'OK')")
        d.execSQL("CREATE TABLE sale_items(id INTEGER PRIMARY KEY, sale_id INTEGER NOT NULL, product_id INTEGER, name TEXT NOT NULL, qty REAL NOT NULL, price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, line_total REAL NOT NULL)")
        d.execSQL("CREATE TABLE settings(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        d.execSQL("CREATE TABLE stock_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INTEGER NOT NULL, product_name TEXT NOT NULL, delta REAL NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sale_events(id INTEGER PRIMARY KEY AUTOINCREMENT, sale_id INTEGER NOT NULL, action TEXT NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE cash_closings(id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, date TEXT NOT NULL, expected REAL NOT NULL, counted REAL NOT NULL, difference REAL NOT NULL, note TEXT NOT NULL)")
        d.execSQL("CREATE TABLE credit_items(id INTEGER PRIMARY KEY AUTOINCREMENT, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, product_id INTEGER, product_name TEXT NOT NULL, qty REAL NOT NULL, unit_price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, total REAL NOT NULL, paid REAL NOT NULL DEFAULT 0, date TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDIENTE')")
        d.execSQL("CREATE TABLE return_records(id INTEGER PRIMARY KEY AUTOINCREMENT, original_number TEXT NOT NULL, return_number TEXT NOT NULL, seller TEXT NOT NULL, customer TEXT NOT NULL, refunded_cash REAL NOT NULL, new_total REAL NOT NULL, items_summary TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE gift_cards(id INTEGER PRIMARY KEY AUTOINCREMENT, card_number TEXT UNIQUE NOT NULL, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, email TEXT NOT NULL DEFAULT '', balance REAL NOT NULL DEFAULT 0, email_template TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)")
        d.execSQL("CREATE TABLE gift_card_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, card_number TEXT NOT NULL, cedula TEXT NOT NULL, delta REAL NOT NULL, balance_after REAL NOT NULL, kind TEXT NOT NULL, note TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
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
        if (old < 11) {
            d.execSQL("CREATE TABLE IF NOT EXISTS gift_cards(id INTEGER PRIMARY KEY AUTOINCREMENT, card_number TEXT UNIQUE NOT NULL, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, email TEXT NOT NULL DEFAULT '', balance REAL NOT NULL DEFAULT 0, email_template TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)")
            d.execSQL("CREATE TABLE IF NOT EXISTS gift_card_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, card_number TEXT NOT NULL, cedula TEXT NOT NULL, delta REAL NOT NULL, balance_after REAL NOT NULL, kind TEXT NOT NULL, note TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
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
                if (newRole != null) {
                    val r = newRole.trim().uppercase(Locale.US); require(r == "ADMIN" || r == "SELLER"); put("role", r)
                }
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

    fun setUserActive(id: Long, active: Boolean) = writableDatabase.update("users", ContentValues().apply { put("active", if (active) 1 else 0) }, "id=?", arrayOf(id.toString())).let { }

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

    private fun validateProductRules(category: String, tax: Double, discount: Double, promoBuy: Int, promoPay: Int, secondDiscount: Double) {
        require(category in PRODUCT_CATEGORIES) { "Seleccione una categoría válida" }
        require(tax in listOf(0.0, 7.0, 10.0, 15.0)) { "ITBMS solo permitido: 0, 7, 10 o 15%" }
        require(discount in 0.0..50.0) { "Descuento: 0 a 50%" }
        if (promoBuy != 0 || promoPay != 0) require(promoBuy > 1 && promoPay in 1 until promoBuy) { "Promoción inválida (ej. Lleva 3, Paga 2)" }
        require(secondDiscount in 0.0..50.0) { "Descuento del 2do producto: 1 a 50%" }
    }

    fun addProduct(n: String, category: String, p: Double, s: Double, w: Double, b: String, t: Double, x: Double, discountScope: String, discountDays: String = "", promoBuy: Int = 0, promoPay: Int = 0, promoScope: String = "AFILIADO", secondDiscount: Double = 0.0, secondScope: String = "AFILIADO") {
        require(n.isNotBlank() && p >= 0 && s >= 0 && w >= 0)
        validateProductRules(category, t, x, promoBuy, promoPay, secondDiscount)
        writableDatabase.insertOrThrow("products", null, ContentValues().apply {
            put("name", n.trim()); put("category", category); put("price", p); put("stock", s); put("weight", w)
            if (b.isBlank()) putNull("barcode") else put("barcode", b.trim())
            put("tax", t); put("discount", x); put("discount_scope", discountScope); put("discount_days", discountDays.trim())
            put("promo_buy", promoBuy); put("promo_pay", promoPay); put("promo_scope", promoScope)
            put("second_discount", secondDiscount); put("second_scope", secondScope)
        })
    }

    fun updateProduct(id: Long, name: String, category: String, price: Double, stock: Double, weight: Double, barcode: String, tax: Double, discount: Double, discountScope: String, discountDays: String = "", promoBuy: Int = 0, promoPay: Int = 0, promoScope: String = "AFILIADO", secondDiscount: Double = 0.0, secondScope: String = "AFILIADO") {
        require(name.isNotBlank() && price >= 0 && stock >= 0 && weight >= 0)
        validateProductRules(category, tax, discount, promoBuy, promoPay, secondDiscount)
        writableDatabase.update("products", ContentValues().apply {
            put("name", name.trim()); put("category", category); put("price", price); put("stock", stock); put("weight", weight)
            if (barcode.isBlank()) putNull("barcode") else put("barcode", barcode.trim())
            put("tax", tax); put("discount", discount); put("discount_scope", discountScope); put("discount_days", discountDays.trim())
            put("promo_buy", promoBuy); put("promo_pay", promoPay); put("promo_scope", promoScope)
            put("second_discount", secondDiscount); put("second_scope", secondScope)
        }, "id=?", arrayOf(id.toString()))
    }

    fun deleteProduct(id: Long) = writableDatabase.execSQL("UPDATE products SET active=0 WHERE id=?", arrayOf(id))

    fun products(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,name,price,stock,barcode,tax,discount,weight,promo_buy,promo_pay,category,discount_scope,promo_scope,second_discount,second_scope,discount_days FROM products WHERE active=1 ORDER BY name", null
    ).use { c -> buildList { while (c.moveToNext()) add(Array(16) { i -> c.getString(i) ?: "" }) } }

    fun product(id: Long, isAffiliate: Boolean): CartLine? = readableDatabase.rawQuery(
        "SELECT id,name,price,tax,discount,promo_buy,promo_pay,discount_scope,promo_scope,second_discount,second_scope,category,weight,discount_days FROM products WHERE id=? AND active=1", arrayOf(id.toString())
    ).use {
        if (!it.moveToFirst()) null
        else {
            val baseDisc = it.getDouble(4); val discScope = it.getString(7) ?: "AFILIADO"; val discDays = it.getString(13) ?: ""
            val pb = it.getInt(5); val pp = it.getInt(6); val promoScope = it.getString(8) ?: "AFILIADO"
            val secDisc = it.getDouble(9); val secScope = it.getString(10) ?: "AFILIADO"
            val cat = it.getString(11) ?: ""; val weight = it.getDouble(12)
            val allowDisc = isDiscountDayActive(discDays) && (discScope == "GENERAL" || isAffiliate)
            val allowPromo = promoScope == "GENERAL" || isAffiliate
            val allowSec = secScope == "GENERAL" || isAffiliate
            val descParts = mutableListOf<String>().apply {
                if (cat.isNotBlank()) add(cat)
                if (weight > 0.0) add("${weight} kg")
                if (allowPromo && pb > 1 && pp in 1 until pb) add("${pb}x${pp}")
                if (allowDisc && baseDisc > 0.0) add("Desc. ${baseDisc.toInt()}%")
            }
            CartLine(
                id = it.getLong(0), name = it.getString(1), qty = 1.0, price = it.getDouble(2),
                tax = it.getDouble(3), discount = baseDisc, discountScope = discScope, discountDays = discDays,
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
        if (d.update("customers", values, "cedula=?", arrayOf(cleanCed)) == 0) {
            d.insertWithOnConflict("customers", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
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
            d.execSQL("UPDATE gift_cards SET cedula=?, customer_name=?, email=? WHERE cedula=?", arrayOf(cedula.trim(), name.trim(), email.trim(), oldCedula))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun deleteCustomer(cedula: String) = writableDatabase.delete("customers", "cedula=?", arrayOf(cedula)).let { }

    fun customer(c: String): Array<String>? = readableDatabase.rawQuery("SELECT name,email,cedula FROM customers WHERE cedula=?", arrayOf(c.trim())).use {
        if (it.moveToFirst()) arrayOf(it.getString(0), it.getString(1), it.getString(2)) else null
    }

    // --- Tarjetas de regalo ---
    fun createGiftCard(cedula: String, cardNumber: String, balance: Double, emailTemplate: String, actor: String): GiftCardRecord {
        val cleanCed = cedula.trim()
        val cust = customer(cleanCed) ?: throw IllegalArgumentException("El cliente no está afiliado; no se puede crear tarjeta")
        val cleanNum = cardNumber.trim()
        require(cleanNum.matches(Regex("721\\d{5}"))) { "El número de tarjeta debe tener 8 dígitos y empezar con 721" }
        require(balance >= 0.0) { "Monto inválido" }
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val d = writableDatabase; d.beginTransaction()
        try {
            val id = d.insertOrThrow("gift_cards", null, ContentValues().apply {
                put("card_number", cleanNum); put("cedula", cust[2]); put("customer_name", cust[0])
                put("email", cust[1]); put("balance", balance); put("email_template", emailTemplate.trim()); put("created_at", now)
            })
            d.insertOrThrow("gift_card_movements", null, ContentValues().apply {
                put("card_number", cleanNum); put("cedula", cust[2]); put("delta", balance)
                put("balance_after", balance); put("kind", "EMISION"); put("note", "Creación de tarjeta"); put("actor", actor); put("date", now)
            })
            d.setTransactionSuccessful()
            return GiftCardRecord(id, cleanNum, cust[2], cust[0], cust[1], balance, emailTemplate.trim(), now)
        } finally { d.endTransaction() }
    }

    fun giftCardsByCedula(cedula: String): List<GiftCardRecord> = readableDatabase.rawQuery(
        "SELECT id,card_number,cedula,customer_name,email,balance,email_template,created_at FROM gift_cards WHERE cedula=? ORDER BY id DESC",
        arrayOf(cedula.trim())
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(GiftCardRecord(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getDouble(5), c.getString(6), c.getString(7)))
        }
    }

    fun giftCardByNumber(cardNumber: String): GiftCardRecord? = readableDatabase.rawQuery(
        "SELECT id,card_number,cedula,customer_name,email,balance,email_template,created_at FROM gift_cards WHERE card_number=? LIMIT 1",
        arrayOf(cardNumber.trim())
    ).use { c ->
        if (!c.moveToFirst()) null
        else GiftCardRecord(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getDouble(5), c.getString(6), c.getString(7))
    }

    fun giftCardMovements(cardNumber: String): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT kind,delta,balance_after,note,actor,date FROM gift_card_movements WHERE card_number=? ORDER BY id DESC LIMIT 30",
        arrayOf(cardNumber.trim())
    ).use { c -> buildList { while (c.moveToNext()) add(Array(6) { i -> c.getString(i) ?: "" }) } }

    fun updateGiftCardBalanceAndTemplate(cardNumber: String, newBalance: Double, emailTemplate: String, actor: String): GiftCardRecord {
        require(newBalance >= 0.0) { "Saldo inválido" }
        val d = writableDatabase; d.beginTransaction()
        try {
            val current = giftCardByNumber(cardNumber) ?: throw IllegalArgumentException("Tarjeta no encontrada")
            val delta = newBalance - current.balance
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            d.update("gift_cards", ContentValues().apply {
                put("balance", newBalance); put("email_template", emailTemplate.trim())
            }, "card_number=?", arrayOf(cardNumber))
            if (kotlin.math.abs(delta) > 0.0001) {
                d.insertOrThrow("gift_card_movements", null, ContentValues().apply {
                    put("card_number", cardNumber); put("cedula", current.cedula); put("delta", delta)
                    put("balance_after", newBalance); put("kind", if (delta >= 0) "RECARGA" else "AJUSTE")
                    put("note", "Actualización de fondo"); put("actor", actor); put("date", now)
                })
            }
            d.setTransactionSuccessful()
            return giftCardByNumber(cardNumber)!!
        } finally { d.endTransaction() }
    }

    fun deleteGiftCard(cardNumber: String) {
        val d = writableDatabase; d.beginTransaction()
        try {
            d.delete("gift_card_movements", "card_number=?", arrayOf(cardNumber))
            d.delete("gift_cards", "card_number=?", arrayOf(cardNumber))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun consumeGiftCard(cardNumber: String, amount: Double, actor: String, note: String) {
        require(amount > 0.0)
        val d = writableDatabase; d.beginTransaction()
        try {
            val card = giftCardByNumber(cardNumber) ?: throw IllegalArgumentException("Tarjeta no encontrada")
            require(card.balance >= amount - 0.009) { "Saldo insuficiente en tarjeta" }
            val nextBal = (card.balance - amount).coerceAtLeast(0.0)
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            d.update("gift_cards", ContentValues().apply { put("balance", nextBal) }, "card_number=?", arrayOf(cardNumber))
            d.insertOrThrow("gift_card_movements", null, ContentValues().apply {
                put("card_number", cardNumber); put("cedula", card.cedula); put("delta", -amount)
                put("balance_after", nextBal); put("kind", "COBRO"); put("note", note); put("actor", actor); put("date", now)
            })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun customerDebt(cedula: String): Double = readableDatabase.rawQuery("SELECT COALESCE(SUM(total - paid), 0) FROM credit_items WHERE cedula=? AND status='PENDIENTE'", arrayOf(cedula)).use { it.moveToFirst(); it.getDouble(0) }

    fun pendingCreditItems(cedula: String): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,product_name,qty,total,paid,date FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC", arrayOf(cedula)
    ).use { c -> buildList { while (c.moveToNext()) add(arrayOf(c.getLong(0).toString(), c.getString(1), c.getDouble(2).toString(), c.getDouble(3).toString(), c.getDouble(4).toString(), c.getString(5))) } }

    fun payCreditAmount(cedula: String, customerName: String, email: String, actor: String, amountToPay: Double, cashReceived: Double, method: String): Receipt {
        val d = writableDatabase; d.beginTransaction()
        try {
            val totalDebt = customerDebt(cedula)
            require(totalDebt > 0.0) { "El cliente no tiene adeudo pendiente" }
            require(amountToPay > 0.0 && amountToPay <= totalDebt + 0.009)
            val isCash = method.uppercase(Locale.US) == "EFECTIVO"
            val effectiveReceived = if (isCash) { require(cashReceived >= amountToPay - 0.009); cashReceived } else amountToPay
            val changeDue = if (isCash) (effectiveReceived - amountToPay).coerceAtLeast(0.0) else 0.0
            val payAll = kotlin.math.abs(amountToPay - totalDebt) <= 0.01 || amountToPay >= totalDebt
            var remainingToApply = if (payAll) totalDebt else amountToPay
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val lines = mutableListOf<CartLine>()
            d.rawQuery("SELECT id,product_id,product_name,qty,total,paid FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC", arrayOf(cedula)).use { c ->
                while (c.moveToNext() && remainingToApply > 0.0001) {
                    val itemId = c.getLong(0); val prodId = if (c.isNull(1)) 0L else c.getLong(1)
                    val prodName = c.getString(2); val qty = c.getDouble(3); val itemTotal = c.getDouble(4); val itemPaid = c.getDouble(5)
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
            val appliedTotal = lines.sumOf { it.total }
            val pendingAfter = customerDebt(cedula)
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
                val stock = d.rawQuery("SELECT stock FROM products WHERE id=?", arrayOf(line.id.toString())).use { if (it.moveToFirst()) it.getDouble(0) else -1.0 }
                require(stock >= line.qty) { "Existencia insuficiente: ${line.name}" }
            }
            val isAffiliate = customer != null
            val linesApplied = cart.map { line ->
                val dayOk = isDiscountDayActive(line.discountDays)
                val discOk = dayOk && (line.discountScope == "GENERAL" || isAffiliate)
                line.copy(
                    discount = if (discOk) line.discount else 0.0,
                    promoBuy = if (line.promoScope == "GENERAL" || isAffiliate) line.promoBuy else 0,
                    promoPay = if (line.promoScope == "GENERAL" || isAffiliate) line.promoPay else 0,
                    secondDiscountPct = if (line.secondScope == "GENERAL" || isAffiliate) line.secondDiscountPct else 0.0
                )
            }
            val total = linesApplied.sumOf { it.total }
            val savings = linesApplied.sumOf { ((it.qty * it.price) - it.gross).coerceAtLeast(0.0) + it.discountAmount }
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
                    put("sale_id", id); put("product_id", line.id); put("name", line.name); put("qty", line.qty)
                    put("price", line.price); put("tax", line.tax); put("discount", line.discount); put("line_total", line.total)
                })
                d.execSQL("UPDATE products SET stock=stock-? WHERE id=?", arrayOf(line.qty, line.id))
                if (method == "CREDITO" && cedula != null && customer != null) {
                    val paidForItem = minOf(line.total, remainingInitialPay)
                    remainingInitialPay = (remainingInitialPay - paidForItem).coerceAtLeast(0.0)
                    d.insertOrThrow("credit_items", null, ContentValues().apply {
                        put("cedula", cedula); put("customer_name", customer); put("product_id", line.id); put("product_name", line.name)
                        put("qty", line.qty); put("unit_price", line.price); put("tax", line.tax); put("discount", line.discount)
                        put("total", line.total); put("paid", paidForItem); put("date", dateStr)
                        put("status", if (line.total - paidForItem <= 0.01) "PAGADO" else "PENDIENTE")
                    })
                }
            }

            if (!giftCardNumber.isNullOrBlank() && giftCardAmount > 0.0) {
                consumeGiftCard(giftCardNumber, giftCardAmount, seller, "Factura $number")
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
                    val pid = if (c.isNull(0)) 0L else c.getLong(0); val disc = c.getDouble(5)
                    add(CartLine(pid, c.getString(1), c.getDouble(2), c.getDouble(3), c.getDouble(4), disc, discountScope = "GENERAL", description = if (disc > 0.0) "Desc. ${disc.toInt()}%" else "Estándar"))
                }
            }
        }
        val ced = saleRow[4]; val email = saleRow[5]; val customer = saleRow[3].ifBlank { "Consumidor final" }
        val pending = if (ced.isNotBlank()) customerDebt(ced) else 0.0
        return Receipt(saleRow[0].toLong(), saleRow[1], saleRow[2], customer, ced, email, ced.isNotBlank() && !customer.equals("Consumidor final", true), saleRow[7], saleRow[6].toDoubleOrNull() ?: 0.0, 0.0, saleRow[8].toDoubleOrNull() ?: 0.0, saleRow[9].toDoubleOrNull() ?: 0.0, pending, saleRow[10], lines)
    }

    fun deleteSale(id: Long) {
        val d = writableDatabase; d.beginTransaction()
        try { d.delete("sale_items", "sale_id=?", arrayOf(id.toString())); d.delete("sale_events", "sale_id=?", arrayOf(id.toString())); d.delete("sales", "id=?", arrayOf(id.toString())); d.setTransactionSuccessful() } finally { d.endTransaction() }
    }

    fun findSaleForReturn(query: String): Triple<Long, String, List<CartLine>>? {
        val clean = query.trim().substringBefore("|").trim(); if (clean.isEmpty()) return null
        val saleRow = readableDatabase.rawQuery("SELECT id,number,seller,customer,cedula,email,total,method,date,status FROM sales WHERE number=? LIMIT 1", arrayOf(clean)).use { c ->
            if (!c.moveToFirst()) null else arrayOf(c.getLong(0).toString(), c.getString(1), c.getString(2), c.getString(3) ?: "Consumidor final", c.getString(4) ?: "", c.getString(5) ?: "", c.getDouble(6).toString(), c.getString(7), c.getString(8), c.getString(9))
        } ?: readableDatabase.rawQuery("SELECT id,number,seller,customer,cedula,email,total,method,date,status FROM sales WHERE status='OK' ORDER BY id DESC LIMIT 100", null).use { c ->
            var match: Array<String>? = null
            while (c.moveToNext()) {
                val num = c.getString(1) ?: ""; val dt = c.getString(8) ?: ""
                if (numericInvoiceBarcode(num, dt) == clean.filter { it.isDigit() }) {
                    match = arrayOf(c.getLong(0).toString(), num, c.getString(2), c.getString(3) ?: "Consumidor final", c.getString(4) ?: "", c.getString(5) ?: "", c.getDouble(6).toString(), c.getString(7), dt, c.getString(9)); break
                }
            }
            match
        } ?: return null
        if (saleRow[9] != "OK") return null
        val saleId = saleRow[0].toLong()
        val items = readableDatabase.rawQuery("SELECT product_id,name,qty,price,tax,discount FROM sale_items WHERE sale_id=?", arrayOf(saleId.toString())).use { c ->
            buildList { while (c.moveToNext()) add(CartLine(if (c.isNull(0)) 0L else c.getLong(0), c.getString(1), c.getDouble(2), c.getDouble(3), c.getDouble(4), c.getDouble(5), description = "Artículo facturado")) }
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
            val origItems = d.rawQuery("SELECT product_id,name,qty FROM sale_items WHERE sale_id=?", arrayOf(originalSaleId.toString())).use { c ->
                buildList { while (c.moveToNext()) add(Triple(if (c.isNull(0)) 0L else c.getLong(0), c.getString(1), c.getDouble(2))) }
            }
            val returnedSummary = mutableListOf<String>()
            origItems.forEach { (pid, name, origQty) ->
                val keptQty = remainingLines.filter { it.id == pid && it.name == name }.sumOf { it.qty }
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
                d.insertOrThrow("sale_items", null, ContentValues().apply { put("sale_id", newId); put("product_id", line.id); put("name", line.name); put("qty", line.qty); put("price", line.price); put("tax", line.tax); put("discount", line.discount); put("line_total", line.total) })
            }
            d.execSQL("UPDATE sales SET status='DEVUELTA' WHERE id=?", arrayOf(originalSaleId))
            d.insertOrThrow("return_records", null, ContentValues().apply {
                put("original_number", orig[0]); put("return_number", retNumber); put("seller", actor); put("customer", orig[1])
                put("refunded_cash", refundedCash); put("new_total", newTotal); put("items_summary", if (returnedSummary.isEmpty()) "Devolución total" else returnedSummary.joinToString(", ")); put("date", now)
            })
            d.setTransactionSuccessful()
            return Receipt(newId, retNumber, actor, orig[1], orig[2], orig[3], orig[3].isNotBlank(), "DEVOLUCIÓN EN EFECTIVO", newTotal, 0.0, refundedCash, 0.0, 0.0, now, remainingLines)
        } finally { d.endTransaction() }
    }

    fun returnRecords(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,original_number,return_number,seller,customer,refunded_cash,new_total,items_summary,date FROM return_records ORDER BY id DESC LIMIT 100", null).use { c ->
        buildList { while (c.moveToNext()) add(Array(9) { i -> c.getString(i) ?: "" }) }
    }

    fun todayStats(): Pair<Int, Double> {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date LIKE ?", arrayOf("$today%")).use { it.moveToFirst(); Pair(it.getInt(0), it.getDouble(1)) }
    }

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
    private val redRadiant = Color.rgb(255, 18, 48)
    private val bgGray = Color.rgb(244, 245, 247)
    private val ink = Color.rgb(24, 27, 32)
    private val muted = Color.rgb(107, 114, 128)
    private val reqCameraCode = 1001
    private val reqReceiptLogoCode = 2002
    private val reqRestoreJsonCode = 2003
    private val reqAppIconCode = 2004
    private var username = ""
    private var role = ""
    private var activeTab = "Ventas"
    private var selectedSalesCategory: String? = null
    private var selectedInvoiceId: Long? = null
    private var invoiceFilterYear = ""
    private var invoiceFilterMonth = ""
    private var invoiceFilterDay = ""
    private var scannerMode = "CAMERA"
    private var btConnectedDeviceName = ""
    private var btServerRunning = false
    private var btServerSocket: BluetoothServerSocket? = null
    private var btClientSocket: BluetoothSocket? = null
    private val btStopFlag = AtomicBoolean(false)
    private val btExecutor = Executors.newSingleThreadExecutor()
    private val cart = mutableListOf<CartLine>()
    private var selectedCustomer: Array<String>? = null
    private var selectedCedula: String? = null
    private var pendingCustomerSelectionAfterAffiliate = false
    private var scanPurpose = ""
    private var productBarcodeField: EditText? = null
    private var returnSearchField: EditText? = null
    private var onReturnBarcodeScanned: ((String) -> Unit)? = null
    private var pendingAppIconSourceUri: Uri? = null
    private var lastGiftCardBitmap: Bitmap? = null
    private var lastGiftCardRecord: GiftCardRecord? = null
    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val isSyncing = AtomicBoolean(false)
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val hidBuffer = StringBuilder()
    private val barcodeReader = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(
                BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A,
                BarcodeFormat.UPC_E, BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.ITF
            ),
            DecodeHintType.TRY_HARDER to true
        ))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        actionBar?.hide()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) window.statusBarColor = redPure
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        db = PosDb(this)
        if (db.countUsers() == 0) firstAdmin() else login()
    }

    override fun onDestroy() {
        stopBluetoothScanner()
        btExecutor.shutdownNow(); scanExecutor.shutdownNow(); syncExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (scannerMode == "BT_HID" && username.isNotBlank() && event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                val raw = hidBuffer.toString().trim(); hidBuffer.clear()
                if (raw.isNotEmpty()) { consumeExternalScanCode(raw); return true }
            } else {
                val ch = event.unicodeChar.toChar()
                if (ch.code >= 32 && ch != '\u007F') hidBuffer.append(ch)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun consumeExternalScanCode(rawCode: String) {
        val clean = rawCode.trim(); if (clean.isEmpty()) return
        runOnUiThread {
            when (scanPurpose) {
                "PRODUCT_FORM", "PRODUCT" -> { playScanBeep(); productBarcodeField?.setText(clean); msg("Código escaneado: $clean") }
                "RETURN_RECEIPT" -> { playScanBeep(); onReturnBarcodeScanned?.invoke(clean) }
                else -> {
                    val foundId = db.findProduct(clean)
                    if (foundId != null) { playScanBeep(); addToCart(foundId); msg("Agregado por BT: $clean") }
                    else msg("Código no encontrado: $clean")
                }
            }
        }
    }

    private fun stopBluetoothScanner() {
        btStopFlag.set(true); btServerRunning = false; btConnectedDeviceName = ""
        try { btClientSocket?.close() } catch (_: Exception) { }
        try { btServerSocket?.close() } catch (_: Exception) { }
        btClientSocket = null; btServerSocket = null
    }

    private fun startBluetoothPhoneServer() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) { msg("Active el Bluetooth en este dispositivo"); return }
        stopBluetoothScanner(); btStopFlag.set(false); btServerRunning = true; scannerMode = "BT_PHONE"; renderApp()
        btExecutor.execute {
            try {
                val server = adapter.listenUsingRfcommWithServiceIPv4OrInsecure(adapter)
                btServerSocket = server
                while (!btStopFlag.get()) {
                    val socket = try { server.accept() } catch (_: Exception) { null } ?: break
                    btClientSocket = socket
                    val devName = try { socket.remoteDevice?.name ?: "2do Celular" } catch (_: SecurityException) { "2do Celular" }
                    runOnUiThread { btConnectedDeviceName = devName; renderApp(); msg("Conectado con $devName") }
                    BufferedReader(InputStreamReader(socket.inputStream)).use { reader ->
                        while (!btStopFlag.get()) { val line = reader.readLine() ?: break; if (line.isNotBlank()) consumeExternalScanCode(line) }
                    }
                    try { socket.close() } catch (_: Exception) { }
                }
            } catch (_: SecurityException) { runOnUiThread { msg("Permiso Bluetooth denegado") } }
            catch (_: Exception) { }
            finally { btServerRunning = false; runOnUiThread { if (username.isNotBlank()) renderApp() } }
        }
    }

    private fun connectBluetoothPhoneClient(device: BluetoothDevice) {
        stopBluetoothScanner(); btStopFlag.set(false); scannerMode = "BT_PHONE"; renderApp()
        btExecutor.execute {
            try {
                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID); socket.connect(); btClientSocket = socket
                val devName = try { device.name ?: device.address } catch (_: SecurityException) { device.address }
                runOnUiThread { btConnectedDeviceName = devName; renderApp(); msg("Emparejado con $devName") }
                BufferedReader(InputStreamReader(socket.inputStream)).use { reader ->
                    while (!btStopFlag.get()) { val line = reader.readLine() ?: break; if (line.isNotBlank()) consumeExternalScanCode(line) }
                }
            } catch (_: Exception) { runOnUiThread { msg("No se pudo conectar con el 2.º celular") } }
            finally { btConnectedDeviceName = ""; runOnUiThread { if (username.isNotBlank()) renderApp() } }
        }
    }

    private fun BluetoothAdapter.listenUsingRfcommWithServiceIPv4OrInsecure(adapter: BluetoothAdapter): BluetoothServerSocket =
        try { adapter.listenUsingRfcommWithServiceRecord("JMA_POS_SCANNER", SPP_UUID) }
        catch (_: Exception) { adapter.listenUsingInsecureRfcommWithServiceRecord("JMA_POS_SCANNER", SPP_UUID) }

    private fun showBluetoothPairingDialog() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { msg("Bluetooth no disponible"); return }
        val bonded = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: SecurityException) { emptyList() }
        val labels = bonded.map { d -> val n = try { d.name ?: "Dispositivo BT" } catch (_: SecurityException) { "Dispositivo BT" }; "$n (${d.address})" }.toTypedArray()
        val options = arrayOf("Escáner inalámbrico (HID / teclado BT)", "Recibir códigos de 2.º celular (Servidor BT)", "Conectar a 2.º celular emparejado", "Usar cámara del dispositivo", "Desconectar Bluetooth")
        AlertDialog.Builder(this).setTitle("Configurar escáner Bluetooth").setItems(options) { _, which ->
            when (which) {
                0 -> { stopBluetoothScanner(); scannerMode = "BT_HID"; renderApp() }
                1 -> startBluetoothPhoneServer()
                2 -> {
                    if (bonded.isEmpty()) msg("Empareje el 2.º celular en Ajustes de Bluetooth primero")
                    else AlertDialog.Builder(this).setTitle("Seleccionar 2.º celular").setItems(labels) { _, idx -> connectBluetoothPhoneClient(bonded[idx]) }.setNegativeButton("Cancelar", null).show()
                }
                3 -> { stopBluetoothScanner(); scannerMode = "CAMERA"; renderApp(); startBarcodeScan("SALE") }
                4 -> { stopBluetoothScanner(); scannerMode = "CAMERA"; renderApp() }
            }
        }.setNegativeButton("Cerrar", null).show()
    }

    private fun showBluetoothPrinterSearchDialog(onSelected: (() -> Unit)? = null) {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { msg("Bluetooth no disponible"); return }
        val bonded = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: SecurityException) { emptyList() }
        val items = mutableListOf<Pair<String, String>>()
        bonded.forEach { d ->
            val n = try { d.name ?: "Impresora BT" } catch (_: SecurityException) { "Impresora BT" }
            items.add("$n [Emparejada]" to d.address)
        }
        val foundMap = linkedMapOf<String, String>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == BluetoothDevice.ACTION_FOUND) {
                    val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    dev?.let {
                        val addr = it.address ?: return
                        val n = try { it.name ?: "Dispositivo BT" } catch (_: SecurityException) { "Dispositivo BT" }
                        foundMap[addr] = n
                    }
                }
            }
        }
        try { registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_FOUND)); adapter.startDiscovery() } catch (_: Exception) { }

        val labels = items.map { "${it.first} (${it.second})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Impresora Bluetooth 58 mm")
            .setItems(labels) { _, idx ->
                try { adapter.cancelDiscovery() } catch (_: Exception) { }
                try { unregisterReceiver(receiver) } catch (_: Exception) { }
                val addr = items[idx].second
                db.setSetting("bt_printer_address", addr)
                msg("Impresora guardada: $addr")
                onSelected?.invoke()
                renderApp()
            }
            .setNeutralButton("Actualizar búsqueda") { _, _ ->
                try { adapter.cancelDiscovery() } catch (_: Exception) { }
                try { unregisterReceiver(receiver) } catch (_: Exception) { }
                foundMap.forEach { (addr, n) -> if (items.none { it.second == addr }) items.add("$n [Detectada]" to addr) }
                msg("Búsqueda actualizada (${items.size} dispositivos)")
                showBluetoothPrinterSearchDialog(onSelected)
            }
            .setNegativeButton("Cerrar") { _, _ ->
                try { adapter.cancelDiscovery() } catch (_: Exception) { }
                try { unregisterReceiver(receiver) } catch (_: Exception) { }
            }.show()
    }

    private fun printThermalReceiptDirect(r: Receipt, notifyOnFail: Boolean = true) {
        val addr = db.setting("bt_printer_address", "").trim()
        if (addr.isEmpty()) {
            if (notifyOnFail) showPrintFailedDialog("impresión fallida")
            return
        }
        syncExecutor.execute {
            var ok = false
            try {
                val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
                val device = adapter?.getRemoteDevice(addr)
                if (device != null) {
                    val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                    socket.connect()
                    val sb = StringBuilder().apply {
                        append(db.setting("business_name", "JMA Montezuma")).append("\n")
                        append("Factura: ").append(r.number).append("\n")
                        append("Fecha: ").append(r.date).append("\n")
                        append("Cliente: ").append(r.customer).append("\n")
                        append("--------------------------------\n")
                        r.lines.forEach { l -> append("${l.name} x${l.qty.toInt()}  ${money(l.total)}\n") }
                        append("--------------------------------\n")
                        append("TOTAL: ").append(money(r.total)).append("\n")
                        append("Metodo: ").append(r.method).append("\n\n\n")
                    }
                    socket.outputStream.use { out ->
                        out.write(byteArrayOf(0x1B, 0x40)) // ESC @ init
                        out.write(sb.toString().toByteArray(Charsets.UTF_8))
                        out.write(byteArrayOf(0x1D, 0x56, 0x41, 0x00)) // cut
                        out.flush()
                    }
                    socket.close()
                    ok = true
                }
            } catch (_: Exception) { ok = false }

            runOnUiThread {
                if (ok) msg("Factura impresa en 58 mm")
                else if (notifyOnFail) showPrintFailedDialog("impresión fallida")
            }
        }
    }

    private fun showPrintFailedDialog(messageText: String) {
        msg(messageText)
        AlertDialog.Builder(this)
            .setTitle("impresión fallida")
            .setMessage("No se pudo conectar con la impresora Bluetooth 58 mm.")
            .setPositiveButton("Ir a ajuste y configuración de factura") { _, _ ->
                activeTab = "Más"
                renderApp()
                showBluetoothPrinterSearchDialog()
            }
            .setNegativeButton("Cerrar", null).show()
    }

    private fun triggerWebSync(showToastWhenEmpty: Boolean = false) {
        if (!isSyncing.compareAndSet(false, true)) return
        syncExecutor.execute {
            try {
                val synced = syncAfiliadosFromSupabase()
                runOnUiThread {
                    if (synced > 0) { msg("Sincronizados $synced afiliados desde la web"); if (username.isNotBlank()) renderApp() }
                    else if (showToastWhenEmpty) msg("No hay afiliados nuevos por sincronizar")
                }
            } catch (e: Exception) {
                runOnUiThread { if (showToastWhenEmpty) msg("Error al sincronizar: ${e.message ?: "red"}") }
            } finally { isSyncing.set(false) }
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
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            JSONArray(body)
        } finally { getConn.disconnect() }

        var count = 0
        for (i in 0 until rows.length()) {
            val obj = rows.getJSONObject(i)
            val id = obj.optString("id", "").trim(); val cedula = obj.optString("cedula", "").trim()
            val nombre = obj.optString("nombre", "").trim(); val email = obj.optString("email", "").trim()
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
            setRequestProperty("Content-Type", "application/json"); setRequestProperty("Prefer", "return=minimal")
            setRequestProperty("X-HTTP-Method-Override", "PATCH")
        }
        return try { conn.outputStream.use { it.write("""{"synced_to_pos":true}""".toByteArray(Charsets.UTF_8)) }; conn.responseCode in 200..299 } finally { conn.disconnect() }
    }

    private fun firstAdmin() = authShell("Configurar administrador", true)
    private fun login() = authShell("Iniciar sesión", false)

    private fun roundBg(color: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat(); if (stroke != null) setStroke(dp(1.5f), stroke)
    }

    private fun cellBg(bgColor: Int = Color.WHITE, borderColor: Int = Color.rgb(209, 213, 219)) = GradientDrawable().apply {
        setColor(bgColor); setStroke(dp(1f), borderColor)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Int) = dp(v.toFloat())
    private fun msg(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun customAppIconBitmap(): Bitmap? = db.setting("app_icon_path", "").takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.absolutePath) }

    private fun logoBitmap(): Bitmap? {
        customAppIconBitmap()?.let { return it }
        for (name in listOf("jma_montezuma_logo.png", "icon.png", "logo.png")) try { assets.open(name).use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        for (resName in listOf("jma_montezuma_logo", "ic_launcher")) {
            val id = resources.getIdentifier(resName, "drawable", packageName).takeIf { it != 0 } ?: resources.getIdentifier(resName, "mipmap", packageName).takeIf { it != 0 }
            if (id != null) BitmapFactory.decodeResource(resources, id)?.let { return it }
        }
        return null
    }

    private fun uploadedReceiptLogoBitmap(): Bitmap? {
        val localPath = db.setting("receipt_logo_path", "")
        if (localPath.isNotBlank()) { val f = File(localPath); if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { return it } }
        val rawUri = db.setting("receipt_logo_uri", "")
        if (rawUri.isNotBlank()) try { contentResolver.openInputStream(Uri.parse(rawUri))?.use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        return null
    }

    private fun receiptBitmap(): Bitmap? = uploadedReceiptLogoBitmap() ?: logoBitmap()

    private fun receiptLogoSizePx(): Pair<Int, Int> = when (db.setting("receipt_logo_size", "MEDIANO")) {
        "PEQUEÑO" -> dp(100f) to dp(48f); "GRANDE" -> dp(210f) to dp(105f); else -> dp(150f) to dp(74f)
    }

    private fun cropRoundedSquareIcon(source: Bitmap, zoomPercent: Int, cornerPercent: Int, outSize: Int = 512, backgroundColor: Int = Color.WHITE): Bitmap {
        val zoom = zoomPercent.coerceIn(50, 150) / 100f
        val baseSide = minOf(source.width, source.height).toFloat()
        val cropSide = (baseSide / zoom).coerceAtMost(minOf(source.width, source.height).toFloat())
        val left = ((source.width - cropSide) / 2f).coerceAtLeast(0f); val top = ((source.height - cropSide) / 2f).coerceAtLeast(0f)
        val square = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        Canvas(square).apply { drawColor(backgroundColor); drawBitmap(source, Rect(left.toInt(), top.toInt(), (left + cropSide).toInt(), (top + cropSide).toInt()), RectF(0f, 0f, outSize.toFloat(), outSize.toFloat()), paint) }
        val result = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        Canvas(result).apply {
            val radius = outSize * (cornerPercent.coerceIn(0, 50) / 100f)
            clipPath(Path().apply { addRoundRect(RectF(0f, 0f, outSize.toFloat(), outSize.toFloat()), radius, radius, Path.Direction.CW) })
            drawBitmap(square, 0f, 0f, paint)
        }
        square.recycle(); return result
    }

    private fun saveAndPinAppIcon(sourceUri: Uri, zoomPercent: Int, cornerPercent: Int) {
        val rawBmp = contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) } ?: throw IllegalArgumentException("No se pudo leer la imagen")
        val rounded = cropRoundedSquareIcon(rawBmp, zoomPercent, cornerPercent, 512, Color.WHITE)
        val file = File(filesDir, "app_icon_rounded.png")
        FileOutputStream(file).use { rounded.compress(Bitmap.CompressFormat.PNG, 100, it) }
        db.setSetting("app_icon_path", file.absolutePath); db.setSetting("app_icon_zoom", zoomPercent.toString()); db.setSetting("app_icon_radius", cornerPercent.toString())
        val launchIntent = Intent(this, MainActivity::class.java).apply { action = Intent.ACTION_MAIN; addCategory(Intent.CATEGORY_LAUNCHER) }
        val info = ShortcutInfoCompat.Builder(this, "jma_montezuma_pos_icon")
            .setShortLabel(db.setting("business_name", "JMA Montezuma").ifBlank { "JMA Montezuma" })
            .setIcon(IconCompat.createWithBitmap(rounded)).setIntent(launchIntent).build()
        if (ShortcutManagerCompat.isRequestPinShortcutSupported(this)) ShortcutManagerCompat.requestPinShortcut(this, info, null)
        msg("Icono redondeado guardado")
    }

    private fun showAppIconEditorDialog(sourceUri: Uri) {
        val rawBmp = contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) } ?: return
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(12f)) }
        val preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(150f), dp(150f)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(10f) } }
        val savedZoom = db.setting("app_icon_zoom", "100").toIntOrNull()?.coerceIn(50, 150) ?: 100
        val savedRad = db.setting("app_icon_radius", "32").toIntOrNull()?.coerceIn(0, 50) ?: 32
        val zoomLabel = TextView(this).apply { text = "Tamaño / recorte: $savedZoom%"; setTextColor(ink) }
        val zoomSeek = SeekBar(this).apply { max = 100; progress = savedZoom - 50 }
        val radLabel = TextView(this).apply { text = "Esquinas redondeadas: $savedRad%"; setTextColor(ink) }
        val radSeek = SeekBar(this).apply { max = 50; progress = savedRad }
        fun refresh() { val z = 50 + zoomSeek.progress; val r = radSeek.progress; zoomLabel.text = "Tamaño / recorte: $z%"; radLabel.text = "Esquinas redondeadas: $r%"; preview.setImageBitmap(cropRoundedSquareIcon(rawBmp, z, r, 320, Color.WHITE)) }
        refresh()
        val l = object : SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { refresh() }; override fun onStartTrackingTouch(s: SeekBar?) {}; override fun onStopTrackingTouch(s: SeekBar?) {} }
        zoomSeek.setOnSeekBarChangeListener(l); radSeek.setOnSeekBarChangeListener(l)
        box.addView(preview); box.addView(zoomLabel); box.addView(zoomSeek); box.addView(radLabel); box.addView(radSeek)
        AlertDialog.Builder(this).setTitle("Ajustar App icono").setView(box).setNegativeButton("Cancelar", null)
            .setPositiveButton("Aplicar") { _, _ -> try { saveAndPinAppIcon(sourceUri, 50 + zoomSeek.progress, radSeek.progress); renderApp() } catch (e: Exception) { msg(e.message ?: "Error") } }.show()
    }

    private fun generateGiftCardBitmap(card: GiftCardRecord): Bitmap {
        val w = 960; val h = 600
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), redRadiant, Color.rgb(165, 6, 28), Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 42f, 42f, bgPaint)

        receiptBitmap()?.let { logo ->
            val maxSide = 210f
            val scale = minOf(maxSide / logo.width.coerceAtLeast(1), maxSide / logo.height.coerceAtLeast(1))
            val dw = logo.width * scale; val dh = logo.height * scale
            val box = RectF(48f, (h - dh) / 2f, 48f + dw, (h + dh) / 2f)
            canvas.drawRoundRect(RectF(box.left - 14f, box.top - 14f, box.right + 14f, box.bottom + 14f), 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            canvas.drawBitmap(logo, null, box, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }

        val tx = 300f
        canvas.drawText("TARJETA DE REGALO", tx, 130f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 36f; typeface = Typeface.DEFAULT_BOLD })
        canvas.drawText(db.setting("business_name", "JMA Montezuma"), tx, 180f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 225, 230); textSize = 24f })
        canvas.drawText("Afiliado:", tx, 275f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 210, 216); textSize = 22f })
        canvas.drawText(card.customerName, tx, 315f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f; typeface = Typeface.DEFAULT_BOLD })
        canvas.drawText("N.° Tarjeta:", tx, 415f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 210, 216); textSize = 22f })
        canvas.drawText(card.cardNumber, tx, 460f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 42f; typeface = Typeface.MONOSPACE })
        canvas.drawText("Fondo: ${money(card.balance)}", tx, 535f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 28f; typeface = Typeface.DEFAULT_BOLD })
        return bmp
    }

    private fun saveGiftCardPngToDevice(card: GiftCardRecord, bmp: Bitmap): Uri {
        val fileName = "tarjeta_regalo_${card.cardNumber}.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/JMA_Montezuma")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("No se pudo crear archivo")
            contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return uri
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "JMA_Montezuma").apply { mkdirs() }
            val f = File(dir, fileName)
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return FileProvider.getUriForFile(this, "$packageName.provider", f)
        }
    }

    private fun sendGiftCardPngByEmail(card: GiftCardRecord, bmp: Bitmap) {
        val dir = File(filesDir, "gift_cards").apply { mkdirs() }
        val f = File(dir, "tarjeta_${card.cardNumber}.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", f)
        val tpl = card.emailTemplate.ifBlank { "Hola {cliente}, su tarjeta de regalo #{tarjeta} tiene disponible {saldo}." }
            .replace("{cliente}", card.customerName).replace("{tarjeta}", card.cardNumber).replace("{saldo}", money(card.balance))
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            if (card.email.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(card.email.trim()))
            putExtra(Intent.EXTRA_SUBJECT, "Tarjeta de regalo ${card.cardNumber} - JMA Montezuma")
            putExtra(Intent.EXTRA_TEXT, tpl); putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(Intent.createChooser(intent, "Enviar tarjeta PNG")) } catch (_: Exception) { msg("No se pudo abrir correo") }
    }

    private fun generateBarcodeBitmap(content: String, widthPx: Int = 520, heightPx: Int = 110): Bitmap? = try {
        val matrix = MultiFormatWriter().encode(content, BarcodeFormat.CODE_128, widthPx, heightPx)
        Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until widthPx) for (y in 0 until heightPx) setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }
    } catch (_: Exception) { null }

    private fun fmtInvoiceMoney(v: Double): String {
        val cur = db.setting("currency_symbol", "B/.").trim()
        val formatted = String.format(Locale.US, "%.2f", v).replace('.', ',')
        return if (cur.equals("USD", true) || cur == "$") "$$formatted" else "$cur$formatted"
    }

    private fun sellerNameOnly(rawSeller: String): String {
        val cleaned = rawSeller.substringBefore("(").trim()
        return if (cleaned.matches(Regex("\\d+"))) "Administrador" else cleaned.ifBlank { "Administrador" }
    }

    private fun bindSafeInsets(container: LinearLayout, headerOrTop: View, bottomBar: View? = null, baseTopPad: Int = 0) {
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            headerOrTop.setPadding(headerOrTop.paddingLeft, sb.top + dp(baseTopPad.toFloat()), headerOrTop.paddingRight, headerOrTop.paddingBottom)
            if (bottomBar != null) bottomBar.setPadding(sb.left, dp(6f), sb.right, maxOf(nb.bottom, dp(10f)))
            else container.setPadding(sb.left, 0, sb.right, nb.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun authShell(title: String, isFirst: Boolean) {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(redPure); layoutParams = ViewGroup.LayoutParams(-1, -1) }
        val sc = ScrollView(this).apply { layoutParams = ViewGroup.LayoutParams(-1, -1); isFillViewport = true }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(16f), dp(16f), dp(28f)) }
        sc.addView(col); outer.addView(sc); setContentView(outer)
        bindSafeInsets(outer, col, baseTopPad = 14)

        uploadedReceiptLogoBitmap()?.let { uploadedLogo ->
            val (w, h) = receiptLogoSizePx()
            col.addView(ImageView(this).apply { setImageBitmap(uploadedLogo); scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; layoutParams = LinearLayout.LayoutParams(w, h).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(4f) } })
        }
        col.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); setPadding(0, dp(6f), 0, dp(12f)) })

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 24f); setPadding(dp(18f), dp(20f), dp(18f), dp(20f)) }
        card.addView(TextView(this).apply { text = title; textSize = 22f; gravity = Gravity.CENTER; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(14f)) })

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        var activeField = "USER"; var userPin = ""; var passPin = ""
        lateinit var uBox: TextView; lateinit var pBox: TextView
        fun refreshBoxes() {
            uBox.text = userPin; pBox.text = "*".repeat(passPin.length)
            uBox.background = roundBg(bgGray, 10f, if (activeField == "USER") redPure else Color.TRANSPARENT)
            pBox.background = roundBg(bgGray, 10f, if (activeField == "PASS") redPure else Color.TRANSPARENT)
        }
        fun makePinBox(hintText: String, onSelect: () -> Unit) = TextView(this).apply {
            hint = hintText; textSize = 16f; setTextColor(ink); setHintTextColor(muted); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); isClickable = true; isFocusable = false
            setOnClickListener { onSelect(); imm?.hideSoftInputFromWindow(windowToken, 0) }
        }
        uBox = makePinBox("Usuario (4 dígitos)") { activeField = "USER"; refreshBoxes() }
        pBox = makePinBox("Contraseña (4 dígitos)") { activeField = "PASS"; refreshBoxes() }
        refreshBoxes()
        card.addView(uBox); card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(8f)) }); card.addView(pBox)

        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "BORRAR", "0", "⌫")
        for (r in 0 until 4) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            for (c in 0 until 3) {
                val k = keys[r * 3 + c]
                row.addView(Button(this).apply {
                    text = k; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { if (c > 0) leftMargin = dp(8f) }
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
            text = "CONTINUAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 12f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) }
            setOnClickListener {
                if (userPin.length != 4 || passPin.length != 4) { msg("Ingrese 4 dígitos en usuario y 4 dígitos en contraseña"); return@setOnClickListener }
                try {
                    if (isFirst) { db.createUser(userPin, passPin, "ADMIN"); msg("Administrador creado"); login() }
                    else {
                        val r = db.role(userPin, passPin)
                        if (r == null) msg("Credenciales incorrectas o usuario inactivo")
                        else { username = userPin; role = r; activeTab = "Ventas"; selectedSalesCategory = null; renderApp(); triggerWebSync(false) }
                    }
                } catch (_: Exception) { msg("Revise usuario y contraseña de 4 dígitos") }
            }
        })
        col.addView(card)
    }

    private fun sellerDisplay(): String = db.setting("seller_name_$username", "").let { if (it.isNotBlank()) "$it ($username)" else username }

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
        AlertDialog.Builder(this).setTitle(title).setView(box).setNegativeButton("Cancelar", null)
            .setPositiveButton("Verificar") { _, _ -> if (db.verifyAdminCredentials(uPin, pPin)) next() else msg("Credenciales de administrador inválidas") }.show()
    }

    private fun renderApp() {
        actionBar?.hide()
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bgGray); layoutParams = ViewGroup.LayoutParams(-1, -1) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(redPure); setPadding(dp(12f), dp(14f), dp(12f), dp(12f)); gravity = Gravity.CENTER_VERTICAL }

        header.addView(Button(this).apply {
            text = "☰"; textSize = 17f; setTextColor(Color.WHITE); background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 200, 208))
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(36f)).apply { rightMargin = dp(8f) }; setOnClickListener { openLeftMenuDialog() }
        })

        val midHdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        logoBitmap()?.let { bmp -> titleRow.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(8f) } }) }
        val bizName = db.setting("business_name", "JMA Montezuma").trim().ifBlank { "JMA Montezuma" }
        titleRow.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 16f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        midHdr.addView(titleRow)
        val sellerLabel = sellerNameOnly(sellerDisplay()).let { if (it.equals("Administrador", true) && role == "ADMIN") "Administrador ($username)" else sellerDisplay() }
        midHdr.addView(TextView(this).apply { text = if (!bizName.equals("JMA Montezuma", true)) "$bizName · $sellerLabel" else "Usuario: $sellerLabel"; textSize = 11f; setTextColor(Color.rgb(255, 232, 236)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        header.addView(midHdr)

        header.addView(Button(this).apply {
            text = "Cerrar sesión"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE); background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 200, 208))
            layoutParams = LinearLayout.LayoutParams(-2, dp(36f))
            setOnClickListener { stopBluetoothScanner(); cart.clear(); selectedCustomer = null; selectedCedula = null; selectedSalesCategory = null; selectedInvoiceId = null; username = ""; role = ""; login() }
        })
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

        val bodySc = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f); isFillViewport = true }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14f), dp(14f), dp(14f), dp(24f)) }
        bodySc.addView(body); shell.addView(bodySc)

        val footer = TextView(this).apply { text = "JMA Montezuma · Sistema local"; textSize = 11f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(0, dp(6f), 0, dp(10f)) }
        shell.addView(footer)

        when (activeTab) {
            "Inicio" -> renderHomeTab(body)
            "Personal" -> renderStaffTab(body)
            "Ventas" -> renderSalesTab(body)
            "Artículos" -> renderProductsTab(body)
            "Clientes" -> renderCustomersTab(body)
            "Informes" -> renderReportsTab(body)
            "Factura" -> renderInvoicesTab(body)
            "Devolucionado" -> renderReturnsTab(body)
            "CrearTarjeta" -> renderCreateGiftCardTab(body)
            "TarjetaClientes" -> renderGiftCardsManagerTab(body)
            "ConsultarTarjeta" -> renderGiftCardLookupTab(body)
            else -> renderMoreTab(body)
        }
        setContentView(shell)
        bindSafeInsets(shell, header, footer, baseTopPad = 12)
    }

    private fun openLeftMenuDialog() {
        val dlg = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(120, 0, 0, 0)); setOnClickListener { dlg.dismiss() } }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); setPadding(dp(18f), dp(28f), dp(18f), dp(24f))
            layoutParams = FrameLayout.LayoutParams(dp(300f), -1, Gravity.START); setOnClickListener {}
        }
        panel.addView(TextView(this).apply { text = "Menú"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(14f)) })

        fun menuBtn(label: String, onClick: () -> Unit) {
            panel.addView(Button(this).apply {
                text = label; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setTextColor(ink)
                background = roundBg(bgGray, 10f); setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) }
                setOnClickListener { dlg.dismiss(); onClick() }
            })
        }
        menuBtn("Inicio") { activeTab = "Inicio"; renderApp() }
        menuBtn("Personal y vendedores") { adminCredentialsGate("Acceso personal (Admin)") { activeTab = "Personal"; renderApp() } }
        menuBtn("Devolucionado") { adminCredentialsGate("Acceso devoluciones (Admin)") { activeTab = "Devolucionado"; renderApp() } }
        menuBtn("Factura") { activeTab = "Factura"; renderApp() }
        menuBtn("Ajuste y configuración de factura") { activeTab = "Más"; renderApp() }
        if (role == "ADMIN") {
            menuBtn("Crear tarjeta de regalo 🎁") { activeTab = "CrearTarjeta"; renderApp() }
            menuBtn("Tarjeta del clientes 💳") { activeTab = "TarjetaClientes"; renderApp() }
            menuBtn("App icono (Solo admin)") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }, reqAppIconCode) }
        }
        menuBtn("Consultar tarjeta") { activeTab = "ConsultarTarjeta"; renderApp() }
        menuBtn("Sincronizar afiliados web") { triggerWebSync(true) }
        root.addView(panel); dlg.setContentView(root); dlg.show()
    }

    private fun statCard(parent: LinearLayout, label: String, value: String) {
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f, Color.rgb(230, 232, 236)); setPadding(dp(16f), dp(14f), dp(16f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
        c.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(muted) })
        c.addView(TextView(this).apply { text = value; textSize = 24f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(4f), 0, 0) })
        parent.addView(c)
    }

    private fun renderHomeTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Inicio"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(10f)) })
        val (tx, sum) = db.todayStats()
        statCard(body, "Venta de hoy", money(sum)); statCard(body, "Transacciones", tx.toString())
        statCard(body, "Productos activos", db.activeProductsCount().toString()); statCard(body, "Clientes registrados", db.customersCount().toString())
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
            setOnClickListener {
                adminCredentialsGate("Registrar personal (Admin)") {
                    try {
                        val u = sellerUser.text.toString().trim(); val p = sellerPin.text.toString().trim(); val n = sellerName.text.toString().trim()
                        db.createUser(u, p, roleCodes[roleSpinner.selectedItemPosition])
                        if (n.isNotBlank()) db.setSetting("seller_name_$u", n)
                        msg("Personal registrado"); renderApp()
                    } catch (_: Exception) { msg("Revise usuario y PIN de 4 dígitos") }
                }
            }
        })
        db.staffUsers().forEach { s ->
            val id = s[0].toLong(); val u = s[1]; val rCode = s[2]; val active = s[3] == "1"
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            row.addView(TextView(this).apply { text = "${db.setting("seller_name_$u", "").ifBlank { u }} · Usuario: $u · $rCode · ${if (active) "Activo" else "Inactivo"}"; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(Button(this).apply { text = if (active) "Desactivar" else "Activar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f); setOnClickListener { adminCredentialsGate("Cambiar estado (Admin)") { db.setUserActive(id, !active); renderApp() } } })
            actions.addView(Button(this).apply { text = "Eliminar"; isAllCaps = false; setTextColor(redPure); layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f); setOnClickListener { adminCredentialsGate("Eliminar usuario (Admin)") { try { db.deleteUser(id); renderApp() } catch (e: Exception) { msg(e.message ?: "Error") } } } })
            row.addView(actions); sellersCard.addView(row)
        }
        body.addView(sellersCard)
    }

    private fun renderCreateGiftCardTab(body: LinearLayout) {
        if (role != "ADMIN") { msg("Solo administrador"); activeTab = "Ventas"; renderApp(); return }
        body.addView(TextView(this).apply { text = "Crear tarjeta de regalo 🎁"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val cardBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }

        val cedInp = EditText(this).apply { hint = "Buscar afiliado por Cédula"; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val statusTv = TextView(this).apply { text = "Verifique un afiliado por cédula para habilitar la tarjeta"; textSize = 12.5f; setTextColor(muted); setPadding(0, dp(6f), 0, dp(6f)) }
        var verifiedCust: Array<String>? = null

        val suffixInp = EditText(this).apply { hint = "Últimos 5 dígitos (721 + 5 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER; maxLength = 5; isEnabled = false; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val amountInp = EditText(this).apply { hint = "Monto estimado USD (editable)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; isEnabled = false; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val tplInp = EditText(this).apply { hint = "Plantilla correo/SMS para envío de tarjeta"; setText("Hola {cliente}, su tarjeta de regalo #{tarjeta} tiene disponible {saldo}."); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }

        val previewIv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; layoutParams = LinearLayout.LayoutParams(-1, dp(210f)).apply { topMargin = dp(10f) }; visibility = View.GONE }
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }; visibility = View.GONE }

        cardBox.addView(cedInp)
        cardBox.addView(Button(this).apply {
            text = "Buscar afiliado"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(ink, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }
            setOnClickListener {
                val found = db.customer(cedInp.text.toString().trim())
                if (found == null) { verifiedCust = null; suffixInp.isEnabled = false; amountInp.isEnabled = false; statusTv.text = "Cliente no afiliado: no se puede crear tarjeta"; statusTv.setTextColor(redPure) }
                else { verifiedCust = found; suffixInp.isEnabled = true; amountInp.isEnabled = true; statusTv.text = "Afiliado: ${found[0]} (${found[2]}) · Prefijo estricto: 721"; statusTv.setTextColor(Color.rgb(22, 101, 52)) }
            }
        })
        cardBox.addView(statusTv); cardBox.addView(suffixInp); cardBox.addView(amountInp); cardBox.addView(tplInp)

        cardBox.addView(Button(this).apply {
            text = "Generar tarjeta PNG"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redRadiant, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) }
            setOnClickListener {
                val cust = verifiedCust ?: run { msg("Debe buscar y confirmar un afiliado"); return@setOnClickListener }
                val suffix = suffixInp.text.toString().trim()
                if (!suffix.matches(Regex("\\d{5}"))) { msg("Ingrese exactamente 5 dígitos para 721*****"); return@setOnClickListener }
                val fullNum = "721$suffix"
                if (!fullNum.startsWith("721")) { msg("no se admitirá para crear la tarjeta de regalo"); return@setOnClickListener }
                val bal = amountInp.text.toString().replace(',', '.').toDoubleOrNull() ?: -1.0
                if (bal < 0.0) { msg("Ingrese un monto USD válido"); return@setOnClickListener }
                try {
                    val rec = db.createGiftCard(cust[2], fullNum, bal, tplInp.text.toString(), sellerDisplay())
                    val bmp = generateGiftCardBitmap(rec)
                    lastGiftCardRecord = rec; lastGiftCardBitmap = bmp
                    previewIv.setImageBitmap(bmp); previewIv.visibility = View.VISIBLE; actionRow.visibility = View.VISIBLE
                    msg("Tarjeta $fullNum creada y guardada en Tarjeta del clientes")
                } catch (e: Exception) { msg(e.message ?: "No se pudo crear la tarjeta") }
            }
        })

        actionRow.addView(Button(this).apply {
            text = "Guardar en el dispositivo"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(ink, 10f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }
            setOnClickListener {
                val rec = lastGiftCardRecord ?: return@setOnClickListener; val bmp = lastGiftCardBitmap ?: return@setOnClickListener
                try { saveGiftCardPngToDevice(rec, bmp); msg("PNG guardado en Imágenes/JMA_Montezuma") } catch (e: Exception) { msg(e.message ?: "Error al guardar") }
            }
        })
        actionRow.addView(Button(this).apply {
            text = "Enviar al correo"; isAllCaps = false; setTextColor(redPure); background = roundBg(Color.WHITE, 10f, redPure); layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                val rec = lastGiftCardRecord ?: return@setOnClickListener; val bmp = lastGiftCardBitmap ?: return@setOnClickListener
                sendGiftCardPngByEmail(rec, bmp)
            }
        })
        cardBox.addView(previewIv); cardBox.addView(actionRow); body.addView(cardBox)
    }

    private fun renderGiftCardsManagerTab(body: LinearLayout) {
        if (role != "ADMIN") { msg("Solo administrador"); activeTab = "Ventas"; renderApp(); return }
        body.addView(TextView(this).apply { text = "Tarjeta del clientes 💳"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val cedInp = EditText(this).apply { hint = "Buscar por ID Cédula"; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
        card.addView(cedInp)
        card.addView(Button(this).apply {
            text = "Buscar tarjetas"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }
            setOnClickListener {
                resultsBox.removeAllViews()
                val cards = db.giftCardsByCedula(cedInp.text.toString().trim())
                if (cards.isEmpty()) { resultsBox.addView(TextView(this@MainActivity).apply { text = "Sin tarjetas registradas para esa cédula"; setTextColor(muted) }); return@setOnClickListener }
                cards.forEach { gc ->
                    val box = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
                    box.addView(TextView(this@MainActivity).apply { text = "Tarjeta: ${gc.cardNumber} (no editable) · ${gc.customerName}\nFondo actual: ${money(gc.balance)}"; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
                    val balInp = EditText(this@MainActivity).apply { hint = "Nuevo fondo USD"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(String.format(Locale.US, "%.2f", gc.balance)) }
                    val tplInp = EditText(this@MainActivity).apply { hint = "Plantilla correo"; setText(gc.emailTemplate) }
                    box.addView(balInp); box.addView(tplInp)
                    val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                    row.addView(Button(this@MainActivity).apply {
                        text = "Guardar y notificar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) }
                        setOnClickListener {
                            val newBal = balInp.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setOnClickListener
                            val updated = db.updateGiftCardBalanceAndTemplate(gc.cardNumber, newBal, tplInp.text.toString(), sellerDisplay())
                            sendGiftCardPngByEmail(updated, generateGiftCardBitmap(updated))
                            renderApp()
                        }
                    })
                    row.addView(Button(this@MainActivity).apply {
                        text = "Eliminar"; isAllCaps = false; setTextColor(redPure)
                        setOnClickListener { db.deleteGiftCard(gc.cardNumber); msg("Tarjeta eliminada"); renderApp() }
                    })
                    box.addView(row)
                    db.giftCardMovements(gc.cardNumber).take(5).forEach { m ->
                        box.addView(TextView(this@MainActivity).apply { text = "• ${m[0]}: ${money(m[1].toDouble())} -> Saldo ${money(m[2].toDouble())} (${m[5]})"; textSize = 11.5f; setTextColor(muted) })
                    }
                    resultsBox.addView(box)
                }
            }
        })
        card.addView(resultsBox); body.addView(card)
    }

    private fun renderGiftCardLookupTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Consultar tarjeta"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val numInp = EditText(this).apply { hint = "Número de tarjeta (8 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        val outTv = TextView(this).apply { text = ""; textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(12f), 0, 0) }
        card.addView(numInp)
        card.addView(Button(this).apply {
            text = "Consultar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener {
                val found = db.giftCardByNumber(numInp.text.toString().trim())
                outTv.text = if (found == null) "" else "Fondo disponible: ${money(found.balance)}"
            }
        })
        card.addView(outTv); body.addView(card)
    }

    private fun renderSalesTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) } }
        top.addView(TextView(this).apply { text = "Nueva venta"; textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply {
            text = if (scannerMode == "CAMERA") "Escanear" else if (scannerMode == "BT_HID") "BT Escáner" else "BT 2.º Cel"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) }
            setOnClickListener { if (scannerMode == "CAMERA") startBarcodeScan("SALE") else msg("Modo $scannerMode activo") }
        })
        top.addView(Button(this).apply { text = "BT"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(ink, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) }; setOnClickListener { showBluetoothPairingDialog() } })
        top.addView(Button(this).apply { text = "Devolución"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 10f); setOnClickListener { adminCredentialsGate("Autorizar devolución") { showReturnLookupDialog() } } })
        body.addView(top)

        val split = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(0, -2, 0.44f).apply { rightMargin = dp(8f) } }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var fillCategories: () -> Unit
        lateinit var fillProductsInCategory: (String) -> Unit
        fillProductsInCategory = { cat ->
            listBox.removeAllViews()
            listBox.addView(Button(this).apply { text = "← Categorías"; isAllCaps = false; setTextColor(redPure); background = roundBg(Color.rgb(254, 242, 242), 8f); setOnClickListener { selectedSalesCategory = null; fillCategories() } })
            db.products().filter { it[10].equals(cat, true) }.forEach { p ->
                val item = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
                item.addView(TextView(this).apply { text = p[1]; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
                item.addView(TextView(this).apply { text = "${money(p[2].toDouble())} · Stock ${p[3]}"; textSize = 12f; setTextColor(muted) })
                item.addView(Button(this).apply { text = "Agregar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); setOnClickListener { addToCart(p[0].toLong()) } })
                listBox.addView(item)
            }
        }
        fillCategories = {
            listBox.removeAllViews()
            val allProds = db.products()
            PRODUCT_CATEGORIES.forEach { cat ->
                val count = allProds.count { it[10].equals(cat, true) }
                listBox.addView(Button(this).apply {
                    text = "$cat ($count)"; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setTextColor(ink); background = roundBg(bgGray, 10f)
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6f) }; setOnClickListener { selectedSalesCategory = cat; fillProductsInCategory(cat) }
                })
            }
        }
        if (selectedSalesCategory == null) fillCategories() else fillProductsInCategory(selectedSalesCategory!!)
        left.addView(listBox); split.addView(left)

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); layoutParams = LinearLayout.LayoutParams(0, -2, 0.56f) }
        right.addView(TextView(this).apply { text = "Caja"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val custInput = EditText(this).apply { hint = "Cédula afiliado (opcional)"; setText(selectedCedula ?: ""); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)) }
        right.addView(custInput)
        right.addView(TextView(this).apply { text = selectedCustomer?.let { "Afiliado: ${it[0]} (${it[2]})" } ?: "Consumidor final"; textSize = 12f; setTextColor(muted) })

        val custActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        custActions.addView(Button(this).apply {
            text = "Buscar ID"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4f) }
            setOnClickListener {
                val ced = custInput.text.toString().trim()
                if (ced.isEmpty()) { selectedCustomer = null; selectedCedula = null; renderApp(); return@setOnClickListener }
                val found = db.customer(ced)
                if (found == null) msg("No se encontró afiliado")
                else { selectedCustomer = found; selectedCedula = found[2]; renderApp() }
            }
        })
        custActions.addView(Button(this).apply {
            text = "Afiliar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f); layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                pendingCustomerSelectionAfterAffiliate = true
                showCustomerDialog(null) { savedCed -> db.customer(savedCed)?.let { selectedCustomer = it; selectedCedula = it[2] }; renderApp() }
            }
        })
        right.addView(custActions)

        val isAffiliate = selectedCustomer != null
        val rawSubtotal = cart.sumOf { it.subtotal }
        val minSpend = db.setting("min_discount_amount", "0").replace(',', '.').toDoubleOrNull() ?: 0.0
        val minSpendPct = db.setting("min_discount_pct", "0").replace(',', '.').toDoubleOrNull() ?: 0.0
        val minSpendScope = db.setting("min_discount_scope", "GENERAL")
        val autoMinDiscountPct = if (minSpend > 0.0 && minSpendPct > 0.0 && rawSubtotal >= minSpend && (minSpendScope == "GENERAL" || isAffiliate)) minSpendPct else 0.0

        val appliedCart = cart.map { line ->
            val dayOk = isDiscountDayActive(line.discountDays)
            val discOk = dayOk && (line.discountScope == "GENERAL" || isAffiliate)
            val effectiveDisc = maxOf(if (discOk) line.discount else 0.0, autoMinDiscountPct)
            line.copy(
                discount = effectiveDisc,
                promoBuy = if (line.promoScope == "GENERAL" || isAffiliate) line.promoBuy else 0,
                promoPay = if (line.promoScope == "GENERAL" || isAffiliate) line.promoPay else 0,
                secondDiscountPct = if (line.secondScope == "GENERAL" || isAffiliate) line.secondDiscountPct else 0.0
            )
        }
        cart.forEachIndexed { idx, line ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6f), 0, dp(6f)) }
            row.addView(TextView(this).apply { text = "${line.name} x${line.qty.toInt()} = ${money(appliedCart[idx].total)}"; textSize = 12.5f; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            row.addView(Button(this).apply { text = "×"; isAllCaps = false; setTextColor(redPure); setOnClickListener { cart.removeAt(idx); renderApp() } })
            right.addView(row)
        }

        val sub = appliedCart.sumOf { it.subtotal }; val tax = appliedCart.sumOf { it.taxAmount }; val tot = appliedCart.sumOf { it.total }
        val autoNote = if (autoMinDiscountPct > 0.0) "\nDesc. compra mínima aplicado: ${autoMinDiscountPct.toInt()}%" else ""
        right.addView(TextView(this).apply { text = "Subtotal: ${money(sub)}\nITBMS: ${money(tax)}\nTotal: ${money(tot)}$autoNote"; textSize = 14f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })

        val methods = arrayOf("EFECTIVO", "YAPPY", "CREDITO", "MIXTO", "TARJETA_REGALO")
        var methodIdx = 0
        val giftCardInp = EditText(this).apply { hint = "Número de tarjeta (721*****)"; inputType = InputType.TYPE_CLASS_NUMBER; visibility = View.GONE }
        val giftAmtInp = EditText(this).apply { hint = "Monto a pagar con tarjeta"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; visibility = View.GONE }
        val yappyInp = EditText(this).apply { hint = "Yappy (opcional / restante)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; visibility = View.GONE }
        val cashInp = EditText(this).apply { hint = "Efectivo recibido (opcional / restante)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val creditInp = EditText(this).apply { hint = "Abono inicial crédito"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; visibility = View.GONE }

        val methodBtn = Button(this).apply {
            text = "Método: ${methods[0]}"; isAllCaps = false
            setOnClickListener {
                methodIdx = (methodIdx + 1) % methods.size
                val m = methods[methodIdx]
                text = "Método: $m"
                giftCardInp.visibility = if (m == "TARJETA_REGALO") View.VISIBLE else View.GONE
                giftAmtInp.visibility = if (m == "TARJETA_REGALO") View.VISIBLE else View.GONE
                yappyInp.visibility = if (m == "MIXTO" || m == "TARJETA_REGALO") View.VISIBLE else View.GONE
                creditInp.visibility = if (m == "CREDITO") View.VISIBLE else View.GONE
            }
        }
        right.addView(methodBtn); right.addView(giftCardInp); right.addView(giftAmtInp); right.addView(yappyInp); right.addView(creditInp); right.addView(cashInp)

        right.addView(Button(this).apply {
            text = "COBRAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 10f)
            setOnClickListener {
                if (cart.isEmpty()) { msg("Caja vacía"); return@setOnClickListener }
                val m = methods[methodIdx]
                try {
                    val receipt = when (m) {
                        "TARJETA_REGALO" -> {
                            val cust = selectedCustomer ?: throw IllegalArgumentException("Cobro denegado: seleccione el afiliado dueño de la tarjeta")
                            val cardNum = giftCardInp.text.toString().trim()
                            val gc = db.giftCardByNumber(cardNum) ?: throw IllegalArgumentException("Tarjeta no encontrada")
                            if (!gc.cedula.equals(cust[2], true) || !gc.customerName.equals(cust[0], true)) {
                                throw IllegalArgumentException("Cobro denegado: la tarjeta no pertenece al afiliado seleccionado")
                            }
                            val cardAmt = giftAmtInp.text.toString().replace(',', '.').toDoubleOrNull() ?: throw IllegalArgumentException("Ingrese monto de tarjeta")
                            if (cardAmt <= 0.0 || gc.balance < cardAmt - 0.009) throw IllegalArgumentException("Fondo insuficiente en tarjeta")
                            val yappyAmt = yappyInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                            val cashGot = cashInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                            val rest = (tot - cardAmt - yappyAmt).coerceAtLeast(0.0)
                            if (rest > 0.009 && cashGot < rest - 0.009) throw IllegalArgumentException("Efectivo insuficiente para el restante")
                            val changeDue = if (rest > 0.009) (cashGot - rest).coerceAtLeast(0.0) else 0.0
                            db.saveSale(sellerDisplay(), cust[2], cust[0], cust[1], appliedCart, "TARJETA_REGALO ($cardNum)", cashGot, changeDue, 0.0, cardNum, cardAmt)
                        }
                        "CREDITO" -> {
                            val cust = selectedCustomer ?: throw IllegalArgumentException("Crédito denegado: seleccione afiliado")
                            val initPay = creditInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                            val rec = cashInp.text.toString().replace(',', '.').toDoubleOrNull() ?: initPay
                            db.saveSale(sellerDisplay(), cust[2], cust[0], cust[1], appliedCart, "CREDITO", rec, (rec - initPay).coerceAtLeast(0.0), initPay)
                        }
                        "MIXTO" -> {
                            val yappyAmt = yappyInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                            val rest = (tot - yappyAmt).coerceAtLeast(0.0)
                            val cashGot = cashInp.text.toString().replace(',', '.').toDoubleOrNull() ?: -1.0
                            if (rest > 0.009 && cashGot < rest - 0.009) throw IllegalArgumentException("Efectivo insuficiente")
                            db.saveSale(sellerDisplay(), selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1), appliedCart, "MIXTO", cashGot.coerceAtLeast(0.0), (cashGot - rest).coerceAtLeast(0.0))
                        }
                        "YAPPY" -> db.saveSale(sellerDisplay(), selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1), appliedCart, "YAPPY", tot, 0.0)
                        else -> {
                            val rec = cashInp.text.toString().replace(',', '.').toDoubleOrNull() ?: -1.0
                            if (rec < tot) throw IllegalArgumentException("Monto insuficiente")
                            db.saveSale(sellerDisplay(), selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1), appliedCart, "EFECTIVO", rec, (rec - tot).coerceAtLeast(0.0))
                        }
                    }
                    cart.clear(); selectedCustomer = null; selectedCedula = null; renderApp()
                    printThermalReceiptDirect(receipt, notifyOnFail = true)
                    showReceiptDialog(receipt)
                } catch (e: Exception) { msg(e.message ?: "Error al cobrar") }
            }
        })
        split.addView(right); body.addView(split)
    }

    private fun renderInvoicesTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Facturas"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        db.saleRecords().forEach { s ->
            val id = s[0].toLong()
            body.addView(Button(this).apply {
                text = "${s[1]} · ${money(s[4].toDouble())}"; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnClickListener { selectedInvoiceId = id; db.getReceiptBySaleId(id)?.let { showReceiptDialog(it) } }
            })
        }
    }

    private fun renderReturnsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Devolucionado"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        db.returnRecords().forEach { r -> body.addView(TextView(this).apply { text = "${r[2]} (Orig ${r[1]}) · Devuelto ${money(r[5].toDouble())}"; setTextColor(ink); setPadding(0, dp(6f), 0, dp(6f)) }) }
    }

    private fun renderProductsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Artículos e inventario"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        body.addView(Button(this).apply { text = "Agregar producto"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { adminCredentialsGate("Agregar producto (Admin)") { showProductDialog(null) } } })
        db.products().forEach { p ->
            body.addView(Button(this).apply { text = "${p[1]} · ${money(p[2].toDouble())} · Stock ${p[3]}"; isAllCaps = false; gravity = Gravity.START; setOnClickListener { adminCredentialsGate("Editar producto (Admin)") { showProductDialog(p) } } })
        }
    }

    private fun showProductDialog(existing: Array<String>?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val name = EditText(this).apply { hint = "Nombre"; setText(existing?.get(1) ?: "") }
        val categories = PRODUCT_CATEGORIES.toTypedArray()
        val catSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, categories) }
        catSpinner.setSelection(categories.indexOf(existing?.getOrNull(10) ?: "Alimentos").coerceAtLeast(0))
        val price = EditText(this).apply { hint = "Precio"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(2) ?: "") }
        val stock = EditText(this).apply { hint = "Existencia"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(3) ?: "") }
        val barcode = EditText(this).apply { hint = "Código de barra"; setText(existing?.get(4) ?: "") }
        val taxOptions = arrayOf("0", "7", "10", "15")
        val taxSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, taxOptions) }
        val disc = EditText(this).apply { hint = "Descuento (0-50%)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(6) ?: "0") }
        val scopes = arrayOf("AFILIADO", "GENERAL")
        val discScopeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, scopes) }
        listOf<View>(name, catSpinner, price, stock, barcode, taxSpinner, disc, discScopeSpinner).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Agregar producto" else "Editar producto").setView(box).setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    val cat = categories[catSpinner.selectedItemPosition]
                    val pVal = price.text.toString().toDouble(); val sVal = stock.text.toString().ifBlank { "0" }.toDouble()
                    val tVal = taxOptions[taxSpinner.selectedItemPosition].toDouble(); val dVal = disc.text.toString().ifBlank { "0" }.toDouble()
                    val sc = scopes[discScopeSpinner.selectedItemPosition]
                    if (existing == null) db.addProduct(name.text.toString(), cat, pVal, sVal, 0.0, barcode.text.toString(), tVal, dVal, sc)
                    else db.updateProduct(existing[0].toLong(), name.text.toString(), cat, pVal, sVal, 0.0, barcode.text.toString(), tVal, dVal, sc)
                    renderApp()
                } catch (e: Exception) { msg(e.message ?: "Error") }
            }.show()
    }

    private fun renderCustomersTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply { text = "Clientes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply { text = "Sincronizar web"; isAllCaps = false; setOnClickListener { triggerWebSync(true) } })
        top.addView(Button(this).apply { text = "Registrar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { showCustomerDialog(null) } })
        body.addView(top)
        db.customers().forEach { c -> body.addView(TextView(this).apply { text = "${c[0]} · ${c[1]} · ${c[2]}"; setTextColor(ink); setPadding(0, dp(8f), 0, dp(8f)) }) }
    }

    private fun showCustomerDialog(existing: Array<String>?, onSaved: ((String) -> Unit)? = null) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val ced = EditText(this).apply { hint = "Cédula / ID"; setText(existing?.get(0) ?: "") }
        val name = EditText(this).apply { hint = "Nombre y apellido"; setText(existing?.get(1) ?: "") }
        val mail = EditText(this).apply { hint = "Correo electrónico"; setText(existing?.get(2) ?: "") }
        box.addView(ced); box.addView(name); box.addView(mail)
        AlertDialog.Builder(this).setTitle("Cliente").setView(box).setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    val cleanCed = ced.text.toString().trim()
                    if (existing == null) db.addCustomer(cleanCed, name.text.toString(), mail.text.toString())
                    else db.updateCustomer(existing[0], cleanCed, name.text.toString(), mail.text.toString())
                    if (onSaved != null) onSaved(cleanCed) else renderApp()
                } catch (_: Exception) { msg("Datos inválidos") }
            }.show()
    }

    private fun renderReportsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Informes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val out = TextView(this).apply { text = db.reportForDates(today, today); setTextColor(ink); setPadding(0, dp(10f), 0, dp(10f)) }
        body.addView(out)
    }

    private fun renderMoreTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Ajuste y configuración de factura"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        fun cfgField(hint: String, key: String, def: String = "") = EditText(this).apply {
            this.hint = hint; setText(db.setting(key, def)); background = roundBg(Color.WHITE, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }
        }
        val bName = cfgField("Nombre comercial", "business_name", "JMA Montezuma")
        val minAmt = cfgField("Aplicar descuento a partir por la compra mínima de (USD)", "min_discount_amount", "30.00")
        val minPct = cfgField("Porcentaje descuento compra mínima (%)", "min_discount_pct", "0")
        val scopes = arrayOf("GENERAL", "AFILIADO")
        val scopeSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, scopes) }
        scopeSpinner.setSelection(scopes.indexOf(db.setting("min_discount_scope", "GENERAL")).coerceAtLeast(0))
        body.addView(bName); body.addView(minAmt); body.addView(minPct); body.addView(scopeSpinner)

        body.addView(Button(this).apply {
            text = "Guardar configuración"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener {
                adminCredentialsGate("Guardar configuración (Admin)") {
                    db.setSetting("business_name", bName.text.toString()); db.setSetting("min_discount_amount", minAmt.text.toString())
                    db.setSetting("min_discount_pct", minPct.text.toString()); db.setSetting("min_discount_scope", scopes[scopeSpinner.selectedItemPosition])
                    msg("Guardado"); renderApp()
                }
            }
        })

        body.addView(Button(this).apply {
            text = "Cierre y arqueo de caja"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener {
                adminCredentialsGate("Cierre y arqueo de caja (Admin)") {
                    val c = EditText(this@MainActivity).apply { hint = "Efectivo contado"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
                    AlertDialog.Builder(this@MainActivity).setTitle("Esperado: ${money(db.cashExpected())}").setView(c)
                        .setPositiveButton("Guardar") { _, _ -> msg(db.saveCashClosing(sellerDisplay(), c.text.toString().toDoubleOrNull() ?: 0.0, "")) }.show()
                }
            }
        })

        body.addView(Button(this).apply {
            text = "Impresora Bluetooth 58mm"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener { showBluetoothPrinterSearchDialog() }
        })
    }

    private fun addToCart(id: Long) {
        val line = db.product(id, selectedCustomer != null) ?: return
        val i = cart.indexOfFirst { it.id == id }
        if (i >= 0) cart[i] = cart[i].copy(qty = cart[i].qty + 1.0) else cart.add(line)
        renderApp()
    }

    private fun showReceiptDialog(r: Receipt) {
        val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(145, 0, 0, 0)) }
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 22f); setPadding(dp(16f), dp(16f), dp(16f), dp(20f)); layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = dp(12f); rightMargin = dp(12f) } }
        card.addView(TextView(this).apply { text = "${db.setting("receipt_title", "FACTURA")} ${r.number}\nCliente: ${r.customer}\nMétodo: ${r.method}\nTotal: ${money(r.total)}"; textSize = 15f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) } }
        actions.addView(Button(this).apply { text = "Imprimir (58mm)"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redPure, 12f); layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { rightMargin = dp(8f) }; setOnClickListener { printThermalReceiptDirect(r, true) } })
        actions.addView(Button(this).apply { text = "Cerrar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f); setOnClickListener { dialog.dismiss() } })
        card.addView(actions); root.addView(card); dialog.setContentView(root); dialog.show()
    }

    private fun showReturnLookupDialog() {
        val inp = EditText(this).apply { hint = "Número de recibo" }
        AlertDialog.Builder(this).setTitle("Devolución").setView(inp).setNegativeButton("Cancelar", null)
            .setPositiveButton("Buscar") { _, _ ->
                val found = db.findSaleForReturn(inp.text.toString())
                if (found == null) msg("Factura no encontrada")
                else {
                    val rec = db.processReturnReceipt(found.first, sellerDisplay(), emptyList(), found.third.sumOf { it.total })
                    renderApp(); showReceiptDialog(rec)
                }
            }.show()
    }

    private fun startBarcodeScan(purpose: String) {
        scanPurpose = purpose
        if (scannerMode != "CAMERA") { msg("Escáner Bluetooth activo"); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(Manifest.permission.CAMERA), reqCameraCode); return }
        openVerticalScannerDialog()
    }

    private fun openVerticalScannerDialog() {
        val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(145, 0, 0, 0)) }
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 22f); setPadding(dp(18f), dp(18f), dp(18f), dp(18f)); layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = dp(16f); rightMargin = dp(16f) } }
        val surfaceView = SurfaceView(this).apply { layoutParams = FrameLayout.LayoutParams(-1, dp(260f)) }
        card.addView(surfaceView)
        card.addView(Button(this).apply { text = "Cerrar escáner"; isAllCaps = false; setOnClickListener { dialog.dismiss() } })
        root.addView(card); dialog.setContentView(root)
        var camera: android.hardware.Camera? = null
        val isDecoding = AtomicBoolean(false); val dialogOpen = AtomicBoolean(true)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                try {
                    val c = android.hardware.Camera.open(android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK)
                    c.setDisplayOrientation(90); c.setPreviewDisplay(holder)
                    c.setPreviewCallback { data, cam ->
                        if (!dialogOpen.get() || data == null || !isDecoding.compareAndSet(false, true)) return@setPreviewCallback
                        val sz = cam.parameters.previewSize
                        scanExecutor.execute {
                            try {
                                val src = PlanarYUVLuminanceSource(data, sz.width, sz.height, 0, 0, sz.width, sz.height, false)
                                val txt = synchronized(barcodeReader) { try { barcodeReader.decodeWithState(BinaryBitmap(HybridBinarizer(src)))?.text } catch (_: Exception) { null } finally { barcodeReader.reset() } }
                                if (!txt.isNullOrBlank()) runOnUiThread {
                                    val found = db.findProduct(txt)
                                    if (found != null) { playScanBeep(); addToCart(found); dialogOpen.set(false); dialog.dismiss() }
                                }
                            } finally { isDecoding.set(false) }
                        }
                    }
                    c.startPreview(); camera = c
                } catch (_: Exception) { }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { dialogOpen.set(false); try { camera?.stopPreview(); camera?.release(); camera = null } catch (_: Exception) { } }
        })
        dialog.show()
    }

    private fun playScanBeep() = try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85).startTone(ToneGenerator.TONE_PROP_BEEP, 140) } catch (_: Exception) { }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == reqAppIconCode && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!; pendingAppIconSourceUri = uri; showAppIconEditorDialog(uri); return
        }
        if (requestCode == reqReceiptLogoCode && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            try {
                val localLogo = File(filesDir, "receipt_logo.png")
                contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(localLogo).use { output -> input.copyTo(output) } }
                db.setSetting("receipt_logo_path", localLogo.absolutePath); db.setSetting("receipt_logo_uri", uri.toString()); msg("Logotipo guardado")
            } catch (_: Exception) { msg("No se pudo copiar el logotipo") }
            renderApp(); return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }
}
