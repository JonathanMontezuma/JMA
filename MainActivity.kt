package com.jma.montezuma.pos

import android.Manifest
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.database.sqlite.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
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
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class CartLine(
    val id: Long,
    val name: String,
    val qty: Double,
    val price: Double,
    val tax: Double,
    val discount: Double,
    val promoBuy: Int = 0,
    val promoPay: Int = 0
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
    val gross get() = paidQty * price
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

class PosDb(a: Activity) : SQLiteOpenHelper(a, "jma_montezuma.db", null, 8) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, salt TEXT NOT NULL, password TEXT NOT NULL, role TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)")
        d.execSQL("CREATE TABLE products(id INTEGER PRIMARY KEY, name TEXT NOT NULL, price REAL NOT NULL, stock REAL NOT NULL, weight REAL DEFAULT 0, barcode TEXT UNIQUE, tax REAL DEFAULT 0, discount REAL DEFAULT 0, promo_buy INTEGER NOT NULL DEFAULT 0, promo_pay INTEGER NOT NULL DEFAULT 0, active INTEGER DEFAULT 1)")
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
        if (old < 8) {
            d.execSQL("ALTER TABLE products ADD COLUMN promo_buy INTEGER NOT NULL DEFAULT 0")
            d.execSQL("ALTER TABLE products ADD COLUMN promo_pay INTEGER NOT NULL DEFAULT 0")
        }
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

    fun updateUserCredentials(id: Long, newUsername: String, newPin: String) {
        val cleanUser = newUsername.trim()
        val cleanPin = newPin.trim()
        require(cleanUser.matches(Regex("\\d{4}"))) { "El usuario debe tener 4 dígitos" }
        require(cleanPin.matches(Regex("\\d{4}"))) { "La contraseña debe tener 4 dígitos" }

        val d = writableDatabase
        d.beginTransaction()
        try {
            val oldUser = d.rawQuery("SELECT username FROM users WHERE id=?", arrayOf(id.toString())).use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: throw IllegalArgumentException("Usuario no encontrado")

            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            d.update("users", ContentValues().apply {
                put("username", cleanUser)
                put("salt", salt.joinToString("") { b -> "%02x".format(b) })
                put("password", hash(cleanPin, salt))
            }, "id=?", arrayOf(id.toString()))

            if (oldUser != cleanUser) {
                val oldName = setting("seller_name_$oldUser", "")
                if (oldName.isNotBlank()) {
                    setSetting("seller_name_$cleanUser", oldName)
                    d.delete("settings", "k=?", arrayOf("seller_name_$oldUser"))
                }
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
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

    private fun validateTaxAndPromo(tax: Double, discount: Double, promoBuy: Int, promoPay: Int) {
        require(tax in listOf(0.0, 7.0, 10.0, 15.0)) { "ITBMS solo permitido: 0, 7, 10 o 15%" }
        require(discount in 0.0..50.0) { "Descuento afiliado: 0 a 50%" }
        if (promoBuy != 0 || promoPay != 0) {
            require(promoBuy > 1 && promoPay in 1 until promoBuy) { "Promoción inválida (ej. 3x2: lleva 3, paga 2)" }
        }
    }

    fun addProduct(n: String, p: Double, s: Double, w: Double, b: String, t: Double, x: Double, promoBuy: Int = 0, promoPay: Int = 0) {
        require(n.isNotBlank() && p >= 0 && s >= 0 && w >= 0)
        validateTaxAndPromo(t, x, promoBuy, promoPay)
        writableDatabase.insertOrThrow("products", null, ContentValues().apply {
            put("name", n.trim()); put("price", p); put("stock", s); put("weight", w)
            if (b.isBlank()) putNull("barcode") else put("barcode", b.trim())
            put("tax", t); put("discount", x); put("promo_buy", promoBuy); put("promo_pay", promoPay)
        })
    }

    fun updateProduct(id: Long, name: String, price: Double, stock: Double, weight: Double, barcode: String, tax: Double, discount: Double, promoBuy: Int = 0, promoPay: Int = 0) {
        require(name.isNotBlank() && price >= 0 && stock >= 0 && weight >= 0)
        validateTaxAndPromo(tax, discount, promoBuy, promoPay)
        writableDatabase.update("products", ContentValues().apply {
            put("name", name.trim()); put("price", price); put("stock", stock); put("weight", weight)
            if (barcode.isBlank()) putNull("barcode") else put("barcode", barcode.trim())
            put("tax", tax); put("discount", discount); put("promo_buy", promoBuy); put("promo_pay", promoPay)
        }, "id=?", arrayOf(id.toString()))
    }

    fun deleteProduct(id: Long) { writableDatabase.execSQL("UPDATE products SET active=0 WHERE id=?", arrayOf(id)) }

    fun products(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,name,price,stock,barcode,tax,discount,weight,promo_buy,promo_pay FROM products WHERE active=1 ORDER BY name", null
    ).use { c -> buildList { while (c.moveToNext()) add(Array(10) { i -> c.getString(i) ?: "" }) } }

    fun product(id: Long, applyAffiliateDiscount: Boolean): CartLine? = readableDatabase.rawQuery(
        "SELECT id,name,price,tax,discount,promo_buy,promo_pay FROM products WHERE id=? AND active=1", arrayOf(id.toString())
    ).use {
        if (!it.moveToFirst()) null
        else {
            val pb = it.getInt(5)
            val pp = it.getInt(6)
            val hasPromo = applyAffiliateDiscount && pb > 1 && pp in 1 until pb
            CartLine(
                id = it.getLong(0),
                name = it.getString(1),
                qty = 1.0,
                price = it.getDouble(2),
                tax = it.getDouble(3),
                discount = if (applyAffiliateDiscount) it.getDouble(4) else 0.0,
                promoBuy = if (hasPromo) pb else 0,
                promoPay = if (hasPromo) pp else 0
            )
        }
    }

    fun findProduct(q: String): Long? {
        val clean = q.trim()
        if (clean.isEmpty()) return null
        readableDatabase.rawQuery(
            "SELECT id FROM products WHERE active=1 AND barcode=? LIMIT 1",
            arrayOf(clean)
        ).use { if (it.moveToFirst()) return it.getLong(0) }

        val trimmedZeros = clean.trimStart('0')
        if (trimmedZeros.isNotEmpty() && trimmedZeros != clean) {
            readableDatabase.rawQuery(
                "SELECT id FROM products WHERE active=1 AND (barcode=? OR LTRIM(barcode, '0')=?) LIMIT 1",
                arrayOf(trimmedZeros, trimmedZeros)
            ).use { if (it.moveToFirst()) return it.getLong(0) }
        }

        return readableDatabase.rawQuery(
            "SELECT id FROM products WHERE active=1 AND name LIKE ? LIMIT 1",
            arrayOf("%$clean%")
        ).use { if (it.moveToFirst()) it.getLong(0) else null }
    }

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

    fun payCreditAmount(
        cedula: String,
        customerName: String,
        email: String,
        actor: String,
        amountToPay: Double,
        cashReceived: Double,
        method: String
    ): Receipt {
        val d = writableDatabase; d.beginTransaction()
        try {
            val totalDebt = customerDebt(cedula)
            require(totalDebt > 0.0) { "El cliente no tiene adeudo pendiente" }
            require(amountToPay > 0.0) { "Ingrese un monto mayor a 0" }
            require(amountToPay <= totalDebt + 0.009) { "El monto supera el adeudo (${money(totalDebt)})" }

            val isCash = method.uppercase(Locale.US) == "EFECTIVO"
            val effectiveReceived = if (isCash) {
                require(cashReceived >= amountToPay - 0.009) { "Efectivo insuficiente (${money(amountToPay)})" }
                cashReceived
            } else {
                amountToPay
            }
            val changeDue = if (isCash) (effectiveReceived - amountToPay).coerceAtLeast(0.0) else 0.0

            val payAll = kotlin.math.abs(amountToPay - totalDebt) <= 0.01 || amountToPay >= totalDebt
            var remainingToApply = if (payAll) totalDebt else amountToPay
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val lines = mutableListOf<CartLine>()

            d.rawQuery(
                "SELECT id,product_id,product_name,qty,total,paid FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC",
                arrayOf(cedula)
            ).use { c ->
                while (c.moveToNext() && remainingToApply > 0.0001) {
                    val itemId = c.getLong(0)
                    val prodId = if (c.isNull(1)) 0L else c.getLong(1)
                    val prodName = c.getString(2)
                    val qty = c.getDouble(3)
                    val itemTotal = c.getDouble(4)
                    val itemPaid = c.getDouble(5)
                    val itemPending = (itemTotal - itemPaid).coerceAtLeast(0.0)
                    if (itemPending <= 0.0) continue

                    val applied = minOf(itemPending, remainingToApply)
                    val newPaid = itemPaid + applied
                    val newStatus = if (itemTotal - newPaid <= 0.01) "PAGADO" else "PENDIENTE"
                    d.execSQL("UPDATE credit_items SET paid=?, status=? WHERE id=?", arrayOf(if (newStatus == "PAGADO") itemTotal else newPaid, newStatus, itemId))
                    val tag = if (payAll) "Cancelación deuda" else "Abono parcial"
                    lines.add(CartLine(prodId, "$prodName ($tag)", qty, applied, 0.0, 0.0))
                    remainingToApply -= applied
                }
            }

            val appliedTotal = lines.sumOf { it.total }
            val pendingAfter = customerDebt(cedula)
            val prefix = if (payAll) "CAN" else "ABN"
            val number = "$prefix-${SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())}"
            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", actor); put("customer", customerName); put("email", email)
                put("total", appliedTotal); put("method", if (payAll) "CANCELACION_$method" else "ABONO_$method")
                put("received", effectiveReceived); put("change", changeDue); put("date", now); put("status", "OK")
            })
            d.setTransactionSuccessful()
            return Receipt(
                id = id,
                number = number,
                seller = actor,
                customer = customerName,
                email = email,
                isAffiliate = email.isNotBlank(),
                method = if (payAll) "CANCELACIÓN $method" else "ABONO $method",
                total = appliedTotal,
                savings = 0.0,
                received = effectiveReceived,
                change = changeDue,
                pendingBalance = pendingAfter,
                date = now,
                lines = lines
            )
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
        creditInitialPayment: Double = 0.0
    ): Receipt {
        val d = writableDatabase; d.beginTransaction()
        try {
            if (method == "CREDITO") require(!cedula.isNullOrBlank() && !customer.isNullOrBlank())
            for (line in cart) {
                val stock = d.rawQuery("SELECT stock FROM products WHERE id=?", arrayOf(line.id.toString())).use { if (it.moveToFirst()) it.getDouble(0) else -1.0 }
                require(stock >= line.qty) { "Existencia insuficiente: ${line.name}" }
            }
            val isAffiliate = customer != null
            val linesApplied = cart.map { line ->
                val disc = if (isAffiliate) line.discount else 0.0
                val pBuy = if (isAffiliate) line.promoBuy else 0
                val pPay = if (isAffiliate) line.promoPay else 0
                line.copy(discount = disc, promoBuy = pBuy, promoPay = pPay)
            }
            val total = linesApplied.sumOf { it.total }
            val savings = if (isAffiliate) linesApplied.sumOf { line ->
                val fullGross = line.qty * line.price
                val promoDisc = (fullGross - line.gross).coerceAtLeast(0.0)
                promoDisc + line.discountAmount
            } else 0.0

            val ts = System.currentTimeMillis()
            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))
            val dayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
            val countToday = d.rawQuery("SELECT COUNT(*) FROM sales WHERE date LIKE ?", arrayOf("$dayStr%")).use { it.moveToFirst(); it.getInt(0) } + 1
            val number = "JMA-${SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))}-${countToday.toString().padStart(4, '0')}"

            val clampedInitialPay = if (method == "CREDITO") creditInitialPayment.coerceIn(0.0, total) else 0.0
            val recordedTotal = if (method == "CREDITO") clampedInitialPay else total
            val recordedReceived = if (method == "CREDITO") received else received
            val recordedChange = if (method == "CREDITO") change else change

            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number); put("seller", seller); put("customer", customer); put("email", email)
                put("total", recordedTotal); put("method", method); put("received", recordedReceived); put("change", recordedChange); put("date", dateStr)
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
                    val statusItem = if (line.total - paidForItem <= 0.01) "PAGADO" else "PENDIENTE"
                    d.insertOrThrow("credit_items", null, ContentValues().apply {
                        put("cedula", cedula); put("customer_name", customer); put("product_id", line.id); put("product_name", line.name)
                        put("qty", line.qty); put("unit_price", line.price); put("tax", line.tax); put("discount", line.discount)
                        put("total", line.total); put("paid", paidForItem); put("date", dateStr); put("status", statusItem)
                    })
                }
            }
            val pending = if (cedula != null) customerDebt(cedula) else 0.0
            d.setTransactionSuccessful()
            return Receipt(
                id = id,
                number = number,
                seller = seller,
                customer = customer ?: "Consumidor final",
                email = email ?: "",
                isAffiliate = isAffiliate,
                method = if (method == "CREDITO" && clampedInitialPay > 0.0) "CREDITO (ABONO ${money(clampedInitialPay)})" else method,
                total = total,
                savings = savings,
                received = recordedReceived,
                change = recordedChange,
                pendingBalance = pending,
                date = dateStr,
                lines = linesApplied
            )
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
    private var username = ""
    private var role = ""
    private var activeTab = "Inicio"
    private val cart = mutableListOf<CartLine>()
    private var selectedCustomer: Array<String>? = null
    private var selectedCedula: String? = null
    private var scanPurpose = ""
    private var productBarcodeField: EditText? = null
    private var lastScannedCode = ""
    private var lastScanTimeMs = 0L
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val barcodeReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(
                    BarcodeFormat.EAN_13,
                    BarcodeFormat.EAN_8,
                    BarcodeFormat.UPC_A,
                    BarcodeFormat.UPC_E,
                    BarcodeFormat.CODE_128,
                    BarcodeFormat.CODE_39,
                    BarcodeFormat.ITF
                ),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        db = PosDb(this)
        if (db.countUsers() == 0) firstAdmin() else login()
    }

    override fun onDestroy() {
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun firstAdmin() = authShell("Configurar administrador", true)
    private fun login() = authShell("Iniciar sesión", false)

    private fun roundBg(color: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1.5f), stroke)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Int) = dp(v.toFloat())
    private fun msg(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun logoBitmap(): Bitmap? {
        for (name in listOf("jma_montezuma_logo.png", "icon.png", "logo.png")) {
            try { assets.open(name).use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        }
        for (resName in listOf("jma_montezuma_logo", "ic_launcher")) {
            val id = resources.getIdentifier(resName, "drawable", packageName).takeIf { it != 0 }
                ?: resources.getIdentifier(resName, "mipmap", packageName).takeIf { it != 0 }
            if (id != null) BitmapFactory.decodeResource(resources, id)?.let { return it }
        }
        return null
    }

    private fun receiptBitmap(): Bitmap? {
        val localPath = db.setting("receipt_logo_path", "")
        if (localPath.isNotBlank()) {
            val f = File(localPath)
            if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { return it }
        }
        val rawUri = db.setting("receipt_logo_uri", "")
        if (rawUri.isNotBlank()) {
            try { contentResolver.openInputStream(Uri.parse(rawUri))?.use { return BitmapFactory.decodeStream(it) } } catch (_: Exception) { }
        }
        return logoBitmap()
    }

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

        val iv = ImageView(this).apply {
            val bmp = logoBitmap()
            if (bmp != null) setImageBitmap(bmp) else setImageResource(android.R.drawable.ic_menu_gallery)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(130f), dp(130f)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }
        col.addView(iv)
        col.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); setPadding(0, dp(6f), 0, dp(12f)) })

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 24f); setPadding(dp(18f), dp(20f), dp(18f), dp(20f)) }
        card.addView(TextView(this).apply { text = title; textSize = 22f; gravity = Gravity.CENTER; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(14f)) })

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        var activeField = "USER"; var userPin = ""; var passPin = ""

        fun makePinBox(hintText: String, onSelect: () -> Unit): TextView = TextView(this).apply {
            hint = hintText; textSize = 16f; setTextColor(ink); setHintTextColor(muted)
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); isClickable = true; isFocusable = false
            setOnClickListener { onSelect(); imm?.hideSoftInputFromWindow(windowToken, 0) }
        }

        lateinit var uBox: TextView; lateinit var pBox: TextView
        fun refreshBoxes() {
            uBox.text = userPin; pBox.text = "*".repeat(passPin.length)
            uBox.background = roundBg(bgGray, 10f, if (activeField == "USER") redPure else Color.TRANSPARENT)
            pBox.background = roundBg(bgGray, 10f, if (activeField == "PASS") redPure else Color.TRANSPARENT)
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
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            for (c in 0 until 3) {
                val k = keys[r * 3 + c]
                row.addView(Button(this).apply {
                    text = k; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 10f)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { if (c > 0) leftMargin = dp(8f) }
                    setOnClickListener {
                        if (activeField == "PASS") {
                            when (k) { "BORRAR" -> passPin = ""; "⌫" -> if (passPin.isNotEmpty()) passPin = passPin.dropLast(1); else -> if (passPin.length < 4) passPin += k }
                        } else {
                            when (k) { "BORRAR" -> userPin = ""; "⌫" -> if (userPin.isNotEmpty()) userPin = userPin.dropLast(1); else -> if (userPin.length < 4) userPin += k }
                        }
                        refreshBoxes()
                    }
                })
            }
            card.addView(row)
        }

        card.addView(Button(this).apply {
            text = "CONTINUAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            background = roundBg(redBright, 12f); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) }
            setOnClickListener {
                if (userPin.length != 4 || passPin.length != 4) { msg("Ingrese 4 dígitos en usuario y 4 dígitos en contraseña"); return@setOnClickListener }
                try {
                    if (isFirst) { db.createUser(userPin, passPin, "ADMIN"); msg("Administrador creado"); login() }
                    else {
                        val r = db.role(userPin, passPin)
                        if (r == null) msg("Credenciales incorrectas")
                        else { username = userPin; role = r; activeTab = "Inicio"; renderApp() }
                    }
                } catch (_: Exception) { msg("Revise usuario y contraseña de 4 dígitos") }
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
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(redPure); setPadding(dp(14f), dp(14f), dp(14f), dp(12f)); gravity = Gravity.CENTER_VERTICAL }
        val leftHdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) } }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        logoBitmap()?.let { bmp ->
            titleRow.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(8f) } })
        }
        titleRow.addView(TextView(this).apply { text = "JMA MONTEZUMA"; textSize = 17f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        leftHdr.addView(titleRow)
        leftHdr.addView(TextView(this).apply { text = db.setting("business_name", "JMA Montezuma"); textSize = 12f; setTextColor(Color.rgb(255, 228, 232)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        header.addView(leftHdr)

        val rightHdr = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        rightHdr.addView(TextView(this).apply { text = "${sellerDisplay()} · $role"; textSize = 11f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        rightHdr.addView(Button(this).apply {
            text = "Cerrar sesión"; isAllCaps = false; textSize = 12f; setTextColor(Color.WHITE)
            background = roundBg(Color.TRANSPARENT, 8f, Color.rgb(255, 200, 208))
            layoutParams = LinearLayout.LayoutParams(-2, dp(34f)).apply { topMargin = dp(4f) }
            setOnClickListener { cart.clear(); selectedCustomer = null; selectedCedula = null; login() }
        })
        header.addView(rightHdr); shell.addView(header)

        val tabs = listOf("Inicio", "Ventas", "Artículos", "Clientes", "Informes", "Más")
        val tabSc = HorizontalScrollView(this).apply { setBackgroundColor(Color.WHITE); isHorizontalScrollBarEnabled = false }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8f), 0, dp(8f), 0) }
        tabs.forEach { t ->
            val selected = t == activeTab
            val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12f), dp(12f), dp(12f), 0) }
            wrap.addView(TextView(this).apply { text = t; textSize = 14f; setTextColor(if (selected) redPure else muted); setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL) })
            wrap.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(3f)).apply { topMargin = dp(8f) }; setBackgroundColor(if (selected) redPure else Color.TRANSPARENT) })
            wrap.setOnClickListener { activeTab = t; renderApp() }
            tabRow.addView(wrap)
        }
        tabSc.addView(tabRow); shell.addView(tabSc)

        val bodySc = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f); isFillViewport = true }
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
        bindSafeInsets(shell, header, footer, baseTopPad = 12)
    }

    private fun statCard(parent: LinearLayout, label: String, value: String) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f, Color.rgb(230, 232, 236))
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) }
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
        row.addView(Button(this).apply { text = "Nueva venta"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { activeTab = "Ventas"; renderApp() } })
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
                val pb = p[8].toIntOrNull() ?: 0; val pp = p[9].toIntOrNull() ?: 0
                val promoTxt = if (pb > 1 && pp in 1 until pb) " · Promo afiliado ${pb}x${pp}" else ""
                val item = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10f), 0, dp(10f)) }
                item.addView(TextView(this).apply { text = p[1]; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
                item.addView(TextView(this).apply { text = "${money(p[2].toDouble())} · Stock ${p[3]}$promoTxt"; textSize = 12f; setTextColor(muted) })
                item.addView(Button(this).apply {
                    text = "Agregar"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 8f)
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
        left.addView(listBox); split.addView(left)

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)); layoutParams = LinearLayout.LayoutParams(0, -2, 0.56f) }
        right.addView(TextView(this).apply { text = "Caja"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })

        val custInput = EditText(this).apply { hint = "Cédula afiliado (opcional)"; setText(selectedCedula ?: ""); setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)) }
        right.addView(custInput)
        right.addView(TextView(this).apply { text = selectedCustomer?.let { "Afiliado: ${it[0]} (${it[2]})" } ?: "Consumidor final"; textSize = 12f; setTextColor(muted); setPadding(0, dp(4f), 0, dp(4f)) })
        right.addView(Button(this).apply {
            text = "Buscar y seleccionar afiliado"; isAllCaps = false; setTextColor(ink); background = roundBg(bgGray, 8f)
            setOnClickListener {
                val ced = custInput.text.toString().trim()
                if (ced.isEmpty()) { selectedCustomer = null; selectedCedula = null; cart.clear(); msg("Consumidor Final"); renderApp(); return@setOnClickListener }
                val found = db.customer(ced)
                if (found == null) msg("No se encontró afiliado con esa cédula")
                else AlertDialog.Builder(this@MainActivity).setTitle("Seleccionar afiliado").setMessage("Cédula: ${found[2]}\nNombre: ${found[0]}")
                    .setPositiveButton("Seleccionar") { _, _ -> selectedCustomer = found; selectedCedula = found[2]; cart.clear(); msg("Afiliado seleccionado: ${found[0]}"); renderApp() }
                    .setNegativeButton("Consumidor final") { _, _ -> selectedCustomer = null; selectedCedula = null; cart.clear(); renderApp() }.show()
            }
        })

        if (cart.isEmpty()) right.addView(TextView(this).apply { text = "Caja vacía"; setTextColor(muted); setPadding(0, dp(10f), 0, dp(10f)) })

        val isAffiliate = selectedCustomer != null
        cart.forEachIndexed { idx, line ->
            val effectiveLine = line.copy(
                discount = if (isAffiliate) line.discount else 0.0,
                promoBuy = if (isAffiliate) line.promoBuy else 0,
                promoPay = if (isAffiliate) line.promoPay else 0
            )
            val itemRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
            val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) } }
            infoCol.addView(TextView(this).apply { text = line.name; textSize = 13f; setTextColor(ink); setTypeface(null, Typeface.BOLD); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            val qtyStr = if (line.qty % 1.0 == 0.0) line.qty.toInt().toString() else String.format(Locale.US, "%.2f", line.qty)
            val promoNote = if (isAffiliate && line.promoBuy > 1 && line.promoPay in 1 until line.promoBuy && line.paidQty < line.qty) " (Promo ${line.promoBuy}x${line.promoPay})" else ""
            infoCol.addView(TextView(this).apply { text = "${money(line.price)} × $qtyStr$promoNote = ${money(effectiveLine.total)}"; textSize = 12f; setTextColor(muted) })
            itemRow.addView(infoCol)

            fun miniBtn(label: String, bg: Int, fg: Int, marginEnd: Float, onClick: () -> Unit) = Button(this).apply {
                text = label; isAllCaps = false; textSize = 14f; setTextColor(fg); background = roundBg(bg, 10f)
                setPadding(0, 0, 0, 0); minimumWidth = 0; minWidth = 0
                layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply { if (marginEnd > 0f) rightMargin = dp(marginEnd) }
                setOnClickListener { onClick() }
            }
            itemRow.addView(miniBtn("-", bgGray, ink, 4f) {
                val cur = cart[idx]; val nextQty = cur.qty - 1.0
                if (nextQty <= 0.0) cart.removeAt(idx) else cart[idx] = cur.copy(qty = nextQty); renderApp()
            })
            itemRow.addView(miniBtn("+", bgGray, ink, 4f) {
                val cur = cart[idx]; cart[idx] = cur.copy(qty = cur.qty + 1.0); renderApp()
            })
            itemRow.addView(miniBtn("×", Color.rgb(254, 242, 242), redPure, 0f) {
                cart.removeAt(idx); renderApp()
            })
            right.addView(itemRow)
        }

        val appliedCart = cart.map { line ->
            line.copy(
                discount = if (isAffiliate) line.discount else 0.0,
                promoBuy = if (isAffiliate) line.promoBuy else 0,
                promoPay = if (isAffiliate) line.promoPay else 0
            )
        }
        val sub = appliedCart.sumOf { it.subtotal }; val tax = appliedCart.sumOf { it.taxAmount }; val tot = appliedCart.sumOf { it.total }
        right.addView(TextView(this).apply { text = "Subtotal: ${money(sub)}\nITBMS: ${money(tax)}"; setTextColor(ink); setPadding(0, dp(8f), 0, dp(4f)) })
        right.addView(TextView(this).apply { text = "Total: ${money(tot)}"; textSize = 18f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })

        val methods = arrayOf("EFECTIVO", "YAPPY", "CREDITO"); var methodIdx = 0
        val creditPaymentInp = EditText(this).apply {
            hint = "Abono inicial en crédito (opcional)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f)
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }
            visibility = View.GONE
        }
        val methodBtn = Button(this).apply {
            text = "Método: ${methods[0]}"; isAllCaps = false
            setOnClickListener {
                methodIdx = (methodIdx + 1) % methods.size
                text = "Método: ${methods[methodIdx]}"
                creditPaymentInp.visibility = if (methods[methodIdx] == "CREDITO") View.VISIBLE else View.GONE
            }
        }
        right.addView(methodBtn)
        right.addView(creditPaymentInp)

        val got = EditText(this).apply { hint = "Recibido"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 8f); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val changeTv = TextView(this).apply { text = "Cambio: ${money(0.0)}"; setTextColor(muted); setPadding(0, dp(6f), 0, dp(8f)) }
        got.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val v = s.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                val target = if (methods[methodIdx] == "CREDITO") (creditPaymentInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0) else tot
                changeTv.text = "Cambio: ${money((v - target).coerceAtLeast(0.0))}"
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        right.addView(got); right.addView(changeTv)

        right.addView(Button(this).apply {
            text = "COBRAR"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 10f)
            setOnClickListener {
                if (cart.isEmpty()) { msg("Caja vacía"); return@setOnClickListener }
                val m = methods[methodIdx]
                if (m == "CREDITO" && selectedCustomer == null) { msg("Crédito denegado: seleccione un cliente afiliado"); return@setOnClickListener }
                val initPay = if (m == "CREDITO") (creditPaymentInp.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0) else 0.0
                if (m == "CREDITO" && (initPay < 0.0 || initPay > tot + 0.009)) { msg("Abono de crédito inválido"); return@setOnClickListener }
                val targetCash = if (m == "CREDITO") initPay else tot
                val rawGot = got.text.toString().replace(',', '.').toDoubleOrNull()
                val rec = when {
                    m == "EFECTIVO" -> rawGot ?: -1.0
                    m == "CREDITO" && initPay > 0.0 -> rawGot ?: initPay
                    else -> targetCash
                }
                if (m == "EFECTIVO" && rec < tot) { msg("Monto insuficiente"); return@setOnClickListener }
                if (m == "CREDITO" && initPay > 0.0 && rec < initPay) { msg("Efectivo menor al abono"); return@setOnClickListener }
                try {
                    val r = db.saveSale(
                        seller = sellerDisplay(),
                        cedula = selectedCedula,
                        customer = selectedCustomer?.get(0),
                        email = selectedCustomer?.get(1),
                        cart = appliedCart,
                        method = m,
                        received = rec,
                        change = (rec - targetCash).coerceAtLeast(0.0),
                        creditInitialPayment = initPay
                    )
                    cart.clear(); renderApp(); showReceiptDialog(r)
                } catch (e: Exception) { msg(e.message ?: "Error al cobrar") }
            }
        })
        split.addView(right); body.addView(split)
    }

    private fun renderProductsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Artículos e inventario"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f); bottomMargin = dp(8f) } }
        btns.addView(Button(this).apply { text = "Escanear"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 10f); setOnClickListener { startBarcodeScan("PRODUCT") } })
        btns.addView(Button(this).apply { text = "Agregar producto"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8f) }; setOnClickListener { adminGate { showProductDialog(null) } } })
        body.addView(btns)

        val search = EditText(this).apply { hint = "Buscar por nombre o código de barras"; setTextColor(ink); setHintTextColor(muted); background = roundBg(Color.WHITE, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) }
        body.addView(search)

        val table = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        fun fill(filter: String) {
            table.removeAllViews()
            db.products().filter { filter.isBlank() || it[1].contains(filter, true) || it[4].contains(filter, true) }.forEach { p ->
                val pb = p[8].toIntOrNull() ?: 0; val pp = p[9].toIntOrNull() ?: 0
                val promoTxt = if (pb > 1 && pp in 1 until pb) " · Promo ${pb}x${pp}" else ""
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
                row.addView(TextView(this).apply { text = "${p[1]}\n${p[4]} · Peso ${p[7]} · ITBMS ${p[5]}% · Desc ${p[6]}%$promoTxt"; textSize = 13f; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
                row.addView(TextView(this).apply { text = "${money(p[2].toDouble())}\nStock ${p[3]}"; textSize = 12f; setTextColor(muted); setPadding(dp(6f), 0, dp(6f), 0) })
                row.addView(Button(this).apply { text = "Editar"; isAllCaps = false; setOnClickListener { adminGate { showProductDialog(p) } } })
                row.addView(Button(this).apply { text = "Eliminar"; isAllCaps = false; setTextColor(redPure); setOnClickListener { adminGate { db.deleteProduct(p[0].toLong()); renderApp() } } })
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
        val stock = EditText(this).apply { hint = "Cantidad existente"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(3) ?: "") }
        val weight = EditText(this).apply { hint = "Peso neto (texto libre)"; setText(existing?.get(7) ?: "") }

        val barcodeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f); bottomMargin = dp(4f) }
        }
        val barcode = EditText(this).apply {
            hint = "Código de barras (opcional)"
            setText(existing?.get(4) ?: "")
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8f) }
        }
        val btnScanBarcode = Button(this).apply {
            text = "Escanear"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg(redBright, 8f)
            layoutParams = LinearLayout.LayoutParams(-2, dp(42f))
            setOnClickListener {
                productBarcodeField = barcode
                startBarcodeScan("PRODUCT_FORM")
            }
        }
        barcodeRow.addView(barcode)
        barcodeRow.addView(btnScanBarcode)
        productBarcodeField = barcode

        val taxOptions = arrayOf("0", "7", "10", "15")
        val taxSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, taxOptions) }
        val currentTax = existing?.get(5)?.toDoubleOrNull()?.toInt()?.toString() ?: "0"
        taxSpinner.setSelection(taxOptions.indexOf(currentTax).coerceAtLeast(0))

        val disc = EditText(this).apply { hint = "Descuento afiliado (0-50%)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(existing?.get(6) ?: "0") }
        val clearDiscBtn = Button(this).apply { text = "Quitar descuento afiliado"; isAllCaps = false; setOnClickListener { disc.setText("0") } }

        val promoLabel = TextView(this).apply { text = "Promoción afiliado (opcional, ej. 3x2)"; textSize = 13f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(8f), 0, dp(2f)) }
        val promoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val promoBuyInp = EditText(this).apply {
            hint = "Lleva (ej. 3)"; inputType = InputType.TYPE_CLASS_NUMBER
            setText(existing?.getOrNull(8)?.takeIf { it != "0" } ?: "")
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }
        }
        val promoPayInp = EditText(this).apply {
            hint = "Paga (ej. 2)"; inputType = InputType.TYPE_CLASS_NUMBER
            setText(existing?.getOrNull(9)?.takeIf { it != "0" } ?: "")
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        promoRow.addView(promoBuyInp); promoRow.addView(promoPayInp)
        val clearPromoBtn = Button(this).apply { text = "Quitar promoción"; isAllCaps = false; setOnClickListener { promoBuyInp.setText(""); promoPayInp.setText("") } }

        listOf<View>(name, price, stock, weight, barcodeRow, taxSpinner, disc, clearDiscBtn, promoLabel, promoRow, clearPromoBtn).forEach { box.addView(it) }

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Agregar producto" else "Editar producto")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    val wVal = weight.text.toString().replace(Regex("[^0-9.]"), "").ifBlank { "0" }.toDouble()
                    val taxVal = taxOptions[taxSpinner.selectedItemPosition].toDouble()
                    val discVal = disc.text.toString().replace(',', '.').ifBlank { "0" }.toDouble()
                    val pBuy = promoBuyInp.text.toString().trim().toIntOrNull() ?: 0
                    val pPay = promoPayInp.text.toString().trim().toIntOrNull() ?: 0
                    if (existing == null) db.addProduct(name.text.toString(), price.text.toString().toDouble(), stock.text.toString().toDouble(), wVal, barcode.text.toString(), taxVal, discVal, pBuy, pPay)
                    else db.updateProduct(existing[0].toLong(), name.text.toString(), price.text.toString().toDouble(), stock.text.toString().toDouble(), wVal, barcode.text.toString(), taxVal, discVal, pBuy, pPay)
                    msg("Guardado"); renderApp()
                } catch (e: Exception) { msg(e.message ?: "Revise los datos del producto") }
            }
            .create()
        dlg.setOnDismissListener { productBarcodeField = null }
        dlg.show()
    }

    private fun renderCustomersTab(body: LinearLayout) {
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10f) } }
        top.addView(TextView(this).apply { text = "Clientes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        top.addView(Button(this).apply { text = "Registrar cliente"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { showCustomerDialog(null) } })
        body.addView(top)

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(12f), dp(12f), dp(12f), dp(12f)) }
        db.customers().forEach { c ->
            val debt = db.customerDebt(c[0])
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, dp(8f)) }
            row.addView(TextView(this).apply { text = "${c[0]} · ${c[1]}\n${c[2]} · Adeudo ${money(debt)}"; setTextColor(ink); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            row.addView(Button(this).apply { text = "Perfil"; isAllCaps = false; setOnClickListener { showCustomerProfileDialog(c) } })
            row.addView(Button(this).apply { text = "Editar"; isAllCaps = false; setOnClickListener { showCustomerDialog(c) } })
            row.addView(Button(this).apply { text = "Borrar"; isAllCaps = false; setTextColor(redPure); setOnClickListener { adminGate { db.deleteCustomer(c[0]); renderApp() } } })
            card.addView(row)
        }
        body.addView(card)
    }

    private fun showCustomerProfileDialog(cust: Array<String>) {
        val debt = db.customerDebt(cust[0])
        val items = db.pendingCreditItems(cust[0])
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        box.addView(TextView(this).apply { text = "Cédula: ${cust[0]}\nCorreo: ${cust[2]}\nAdeudo actual: ${money(debt)}"; setTextColor(ink); setPadding(0, 0, 0, dp(8f)) })
        items.forEach { it ->
            val rem = (it[3].toDouble() - it[4].toDouble()).coerceAtLeast(0.0)
            box.addView(TextView(this).apply { text = "• ${it[1]} x${it[2]} — Pendiente: ${money(rem)}"; textSize = 12f; setTextColor(muted) })
        }

        val amountInput = EditText(this).apply { hint = "Abono / monto a pagar (ej. 5.00)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) } }
        val cashInput = EditText(this).apply { hint = "Efectivo recibido (ej. 20.00)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
        val methods = arrayOf("EFECTIVO", "YAPPY")
        val methodSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, methods) }
        if (items.isNotEmpty() && debt > 0.0) { box.addView(amountInput); box.addView(cashInput); box.addView(methodSpinner) }

        val builder = AlertDialog.Builder(this).setTitle("Perfil · ${cust[1]}").setView(box).setNegativeButton("Cerrar", null)
        if (items.isNotEmpty() && debt > 0.0) {
            builder.setPositiveButton("Cobrar monto") { _, _ ->
                val rawAmt = amountInput.text.toString().replace(',', '.').toDoubleOrNull()
                if (rawAmt == null || rawAmt <= 0.0) { msg("Ingrese un monto válido mayor a 0"); return@setPositiveButton }
                val method = methods[methodSpinner.selectedItemPosition]
                val rawCash = cashInput.text.toString().replace(',', '.').toDoubleOrNull() ?: rawAmt
                try {
                    val receipt = db.payCreditAmount(cust[0], cust[1], cust[2], sellerDisplay(), rawAmt, rawCash, method)
                    renderApp(); showReceiptDialog(receipt)
                } catch (e: Exception) { msg(e.message ?: "No se pudo procesar el abono") }
            }
            builder.setNeutralButton("Pagar todo") { _, _ ->
                val method = methods[methodSpinner.selectedItemPosition]
                val rawCash = cashInput.text.toString().replace(',', '.').toDoubleOrNull() ?: debt
                try {
                    val receipt = db.payCreditAmount(cust[0], cust[1], cust[2], sellerDisplay(), debt, rawCash, method)
                    renderApp(); showReceiptDialog(receipt)
                } catch (e: Exception) { msg(e.message ?: "No se pudo cancelar la deuda") }
            }
        }
        builder.show()
    }

    private fun showCustomerDialog(existing: Array<String>?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
        val ced = EditText(this).apply { hint = "Cédula / ID"; setText(existing?.get(0) ?: "") }
        val name = EditText(this).apply { hint = "Nombre y apellido"; setText(existing?.get(1) ?: "") }
        val mail = EditText(this).apply { hint = "Correo electrónico (obligatorio)"; setText(existing?.get(2) ?: "") }
        listOf(ced, name, mail).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Registrar cliente" else "Actualizar cliente").setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                try {
                    if (existing == null) db.addCustomer(ced.text.toString(), name.text.toString(), mail.text.toString())
                    else db.updateCustomer(existing[0], ced.text.toString(), name.text.toString(), mail.text.toString())
                    msg("Cliente guardado"); renderApp()
                } catch (_: Exception) { msg("Datos inválidos (correo obligatorio)") }
            }.show()
    }

    private fun renderReportsTab(body: LinearLayout) {
        body.addView(TextView(this).apply { text = "Informes y comprobantes"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val from = EditText(this).apply { setText(today); background = roundBg(Color.WHITE, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val to = EditText(this).apply { setText(today); background = roundBg(Color.WHITE, 10f); setPadding(dp(10f), dp(10f), dp(10f), dp(10f)) }
        val out = TextView(this).apply { setTextColor(ink); setPadding(0, dp(10f), 0, dp(10f)) }
        body.addView(from); body.addView(to)
        body.addView(Button(this).apply { text = "Generar informe"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f); setOnClickListener { out.text = db.reportForDates(from.text.toString(), to.text.toString()) } })
        body.addView(out)
        db.saleRecords().forEach { s ->
            body.addView(Button(this).apply {
                text = "${s[1]} · ${s[2]} · ${money(s[4].toDouble())} · ${s[5]} · ${s[6]}"; isAllCaps = false
                setOnClickListener {
                    if (s[6] != "OK") return@setOnClickListener
                    val reason = EditText(this@MainActivity).apply { hint = "Motivo" }
                    AlertDialog.Builder(this@MainActivity).setTitle("Anular ${s[1]}").setView(reason).setPositiveButton("Anular") { _, _ ->
                        adminGate { db.reverseSale(s[0].toLong(), "ANULADA", reason.text.toString(), sellerDisplay()); renderApp() }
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
        val bCurr = cfgField("Moneda", "currency_symbol", "B/.")
        val bYappy = cfgField("Número Yappy", "yappy_number")
        val smsTpl = cfgField("Plantilla SMS / Correo", "sms_template", "Hola {cliente}, comprobante {numero} por {total}. Saldo: {saldo}.")
        listOf(bName, bAddr, bPhone, bMail, bCurr, bYappy, smsTpl).forEach { body.addView(it) }

        body.addView(Button(this).apply {
            text = "Guardar configuración del negocio"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) }
            setOnClickListener {
                adminGate {
                    db.setSetting("business_name", bName.text.toString()); db.setSetting("business_address", bAddr.text.toString())
                    db.setSetting("business_phone", bPhone.text.toString()); db.setSetting("business_email", bMail.text.toString())
                    db.setSetting("currency_symbol", bCurr.text.toString()); db.setSetting("yappy_number", bYappy.text.toString())
                    db.setSetting("sms_template", smsTpl.text.toString()); msg("Configuración guardada"); renderApp()
                }
            }
        })

        val recCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        recCard.addView(TextView(this).apply { text = "Configuración de recibo"; textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val rAux = cfgField("Texto auxiliar / identificación", "receipt_aux_text", "Comprobante interno")
        val rWeb = cfgField("Sitio web", "business_website", "")
        val rTitle2 = cfgField("Título del recibo", "receipt_title", "FACTURA")
        val rNote = cfgField("Nota de agradecimiento", "receipt_footer", "Estimado clientes agradecemos sus visitas, te esperamos ¡feliz Navidad y próspero año nuevo!")
        listOf(rAux, rWeb, rTitle2, rNote).forEach { recCard.addView(it) }

        val logoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
        logoRow.addView(Button(this).apply {
            text = "Seleccionar logotipo"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }
            setOnClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }, reqReceiptLogoCode) }
        })
        logoRow.addView(Button(this).apply {
            text = "Quitar logo"; isAllCaps = false; setTextColor(redPure)
            setOnClickListener {
                adminGate {
                    val p = db.setting("receipt_logo_path", "")
                    if (p.isNotBlank()) File(p).delete()
                    db.setSetting("receipt_logo_path", ""); db.setSetting("receipt_logo_uri", "")
                    msg("Logo personalizado eliminado"); renderApp()
                }
            }
        })
        recCard.addView(logoRow)

        fun rCheck(label: String, key: String, defOn: Boolean = true) = CheckBox(this).apply {
            text = label; isChecked = db.setting(key, if (defOn) "1" else "0") == "1"; setTextColor(ink)
        }
        val chkPhone = rCheck("Mostrar teléfono del negocio", "receipt_show_phone", true)
        val chkAddr = rCheck("Mostrar dirección del negocio", "receipt_show_address", true)
        val chkCashier = rCheck("Mostrar nombre del cajero", "receipt_show_cashier", true)
        val chkUnit = rCheck("Mostrar precio unitario", "receipt_show_unit_price", true)
        val chkCount = rCheck("Mostrar recuento total de artículos", "receipt_show_item_count", true)
        val chkSavings = rCheck("Mostrar ahorro del cliente", "receipt_show_savings", true)
        listOf(chkPhone, chkAddr, chkCashier, chkUnit, chkCount, chkSavings).forEach { recCard.addView(it) }

        recCard.addView(Button(this).apply {
            text = "Guardar configuración de recibo"; isAllCaps = false; setTextColor(Color.WHITE); background = roundBg(redBright, 10f)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) }
            setOnClickListener {
                adminGate {
                    db.setSetting("receipt_aux_text", rAux.text.toString()); db.setSetting("business_website", rWeb.text.toString())
                    db.setSetting("receipt_title", rTitle2.text.toString()); db.setSetting("receipt_footer", rNote.text.toString())
                    fun f(cb: CheckBox) = if (cb.isChecked) "1" else "0"
                    db.setSetting("receipt_show_phone", f(chkPhone)); db.setSetting("receipt_show_address", f(chkAddr))
                    db.setSetting("receipt_show_cashier", f(chkCashier)); db.setSetting("receipt_show_unit_price", f(chkUnit))
                    db.setSetting("receipt_show_item_count", f(chkCount)); db.setSetting("receipt_show_savings", f(chkSavings))
                    msg("Configuración de recibo guardada"); renderApp()
                }
            }
        })
        body.addView(recCard)

        val sellersCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        sellersCard.addView(TextView(this).apply { text = "Personal y vendedores (Solo administrador)"; textSize = 19f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        if (role != "ADMIN") {
            sellersCard.addView(TextView(this).apply { text = "Inicie sesión como administrador para administrar vendedores."; textSize = 13f; setTextColor(muted); setPadding(0, dp(6f), 0, dp(4f)) })
        } else {
            val sellerName = EditText(this).apply { hint = "Nombre del vendedor (opcional)"; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
            val sellerUser = EditText(this).apply { hint = "Usuario (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
            val sellerPin = EditText(this).apply { hint = "Contraseña / PIN (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD; setTextColor(ink); setHintTextColor(muted); background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
            sellersCard.addView(sellerName); sellersCard.addView(sellerUser); sellersCard.addView(sellerPin)

            sellersCard.addView(Button(this).apply {
                text = "Agregar vendedor"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); background = roundBg(redBright, 10f)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) }
                setOnClickListener {
                    adminGate {
                        try {
                            val u = sellerUser.text.toString().trim(); val p = sellerPin.text.toString().trim(); val n = sellerName.text.toString().trim()
                            db.createUser(u, p, "SELLER")
                            if (n.isNotBlank()) db.setSetting("seller_name_$u", n)
                            msg("Vendedor agregado"); renderApp()
                        } catch (_: Exception) { msg("Revise usuario y PIN de 4 dígitos (o duplicado)") }
                    }
                }
            })

            db.sellers().forEach { s ->
                val id = s[0].toLong(); val u = s[1]; val active = s[3] == "1"
                val customName = db.setting("seller_name_$u", "")
                val display = if (customName.isNotBlank()) "$customName ($u)" else "Usuario: $u"
                val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(bgGray, 10f); setPadding(dp(12f), dp(10f), dp(12f), dp(10f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) } }
                row.addView(TextView(this).apply { text = "$display · Estado: ${if (active) "Activo" else "Inactivo"}"; setTextColor(if (active) ink else muted); setTypeface(null, Typeface.BOLD) })
                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) } }
                actions.addView(Button(this).apply {
                    text = "Usuario/PIN"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f).apply { rightMargin = dp(4f) }
                    setOnClickListener {
                        adminGate {
                            val box = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(8f)) }
                            val uInp = EditText(this@MainActivity).apply { hint = "Nuevo usuario (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(u) }
                            val pInp = EditText(this@MainActivity).apply { hint = "Nueva contraseña (4 dígitos)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
                            box.addView(uInp); box.addView(pInp)
                            AlertDialog.Builder(this@MainActivity).setTitle("Cambiar usuario y contraseña").setView(box).setNegativeButton("Cancelar", null)
                                .setPositiveButton("Guardar") { _, _ ->
                                    try { db.updateUserCredentials(id, uInp.text.toString(), pInp.text.toString()); msg("Credenciales actualizadas"); renderApp() }
                                    catch (e: Exception) { msg(e.message ?: "No se pudo actualizar") }
                                }.show()
                        }
                    }
                })
                actions.addView(Button(this).apply {
                    text = if (active) "Desactivar" else "Activar"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f).apply { rightMargin = dp(4f) }
                    setOnClickListener { adminGate { db.setUserActive(id, !active); msg(if (!active) "Vendedor activado" else "Vendedor desactivado"); renderApp() } }
                })
                actions.addView(Button(this).apply {
                    text = "Eliminar"; isAllCaps = false; setTextColor(redPure); layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f)
                    setOnClickListener {
                        adminGate {
                            AlertDialog.Builder(this@MainActivity).setTitle("Eliminar vendedor").setMessage("¿Eliminar a $display?").setNegativeButton("Cancelar", null)
                                .setPositiveButton("Eliminar") { _, _ -> db.deleteUser(id); msg("Vendedor eliminado"); renderApp() }.show()
                        }
                    }
                })
                row.addView(actions); sellersCard.addView(row)
            }
        }
        body.addView(sellersCard)

        val invCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 14f); setPadding(dp(14f), dp(14f), dp(14f), dp(14f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        invCard.addView(TextView(this).apply { text = "Caja e impresora"; textSize = 19f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        invCard.addView(Button(this).apply {
            text = "Cierre y arqueo de caja"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8f) }
            setOnClickListener {
                val c = EditText(this@MainActivity).apply { hint = "Efectivo contado"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
                AlertDialog.Builder(this@MainActivity).setTitle("Esperado: ${money(db.cashExpected())}").setView(c)
                    .setPositiveButton("Guardar") { _, _ -> msg(db.saveCashClosing(sellerDisplay(), c.text.toString().toDoubleOrNull() ?: 0.0, "")) }.show()
            }
        })
        invCard.addView(Button(this).apply {
            text = "Impresora Bluetooth 58 mm"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6f) }
            setOnClickListener {
                val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
                val list = try { ad?.bondedDevices?.map { "${it.name ?: "BT"} (${it.address})" }?.toTypedArray() ?: emptyArray() } catch (_: SecurityException) { emptyArray() }
                AlertDialog.Builder(this@MainActivity).setTitle("Impresoras").setItems(list) { _, i ->
                    val addr = list[i].substringAfter("(").substringBefore(")")
                    db.setSetting("bt_printer_address", addr); msg("Guardada: $addr")
                }.setNegativeButton("Cerrar", null).show()
            }
        })
        invCard.addView(Button(this).apply {
            text = "Exportar datos"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6f) }
            setOnClickListener {
                val dir = File(filesDir, "backups").apply { mkdirs() }
                val f = File(dir, "montezuma_backup_${System.currentTimeMillis()}.json")
                val biz = db.setting("business_name", "JMA Montezuma").replace("\"", "\\\"")
                f.writeText("{\"business\":\"$biz\",\"products\":${db.products().size},\"customers\":${db.customers().size}}")
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.provider", f)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "application/json"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "Exportar respaldo JSON"))
            }
        })
        invCard.addView(Button(this).apply {
            text = "Restaurar respaldo JSON"; isAllCaps = false; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6f) }
            setOnClickListener { adminGate { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/json" }, reqRestoreJsonCode) } }
        })
        body.addView(invCard)
    }

    private fun addToCart(id: Long) {
        val line = db.product(id, selectedCustomer != null) ?: return
        val i = cart.indexOfFirst { it.id == id }
        if (i >= 0) cart[i] = cart[i].copy(qty = cart[i].qty + 1.0) else cart.add(line)
        renderApp()
    }

    private fun showReceiptDialog(r: Receipt) {
        val file = makePdf(r)
        val hasAffiliate = r.isAffiliate && r.email.isNotBlank()
        val sellerClean = sellerNameOnly(r.seller)

        val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(145, 0, 0, 0)) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 22f)
            setPadding(dp(20f), dp(18f), dp(20f), dp(22f))
            layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = dp(16f); rightMargin = dp(16f) }
        }
        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, -2); isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col); card.addView(scroll)

        val topBar = FrameLayout(this)
        topBar.addView(Button(this).apply {
            text = "×"; textSize = 18f; setTextColor(ink); background = roundBg(bgGray, 10f)
            setPadding(0, 0, 0, 0); minimumWidth = 0; minWidth = 0
            layoutParams = FrameLayout.LayoutParams(dp(40f), dp(40f), Gravity.END)
            setOnClickListener { dialog.dismiss() }
        })
        col.addView(topBar)

        (receiptBitmap() ?: logoBitmap())?.let { bmp ->
            col.addView(ImageView(this).apply {
                setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(140f), dp(72f)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4f); bottomMargin = dp(10f) }
            })
        }

        val bizName = db.setting("business_name", "JMA Montezuma").ifBlank { "JMA Montezuma" }
        val bizAddr = db.setting("business_address", "")
        val bizPhone = db.setting("business_phone", "")
        val auxText = db.setting("receipt_aux_text", "Comprobante interno")
        val docTitle = db.setting("receipt_title", "FACTURA").ifBlank { "FACTURA" }.uppercase(Locale.getDefault())

        fun centerText(txt: String, size: Float, color: Int, bold: Boolean = false, bot: Float = 2f) {
            if (txt.isBlank()) return
            col.addView(TextView(this).apply {
                text = txt; textSize = size; gravity = Gravity.CENTER; setTextColor(color)
                if (bold) setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(bot))
            })
        }

        centerText(bizName, 24f, ink, bold = true, bot = 6f)
        if (db.setting("receipt_show_address", "1") == "1") centerText(bizAddr, 14f, ink)
        if (db.setting("receipt_show_phone", "1") == "1" && bizPhone.isNotBlank()) centerText(bizPhone, 14f, ink)
        centerText(auxText, 14f, ink, bot = 12f)
        centerText(docTitle, 18f, ink, bold = true, bot = 10f)

        col.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(1f)).apply { bottomMargin = dp(12f) }; setBackgroundColor(Color.rgb(215, 219, 224)) })

        val infoLines = buildList {
            if (db.setting("receipt_show_cashier", "1") == "1") add("Vendedor: $sellerClean")
            add(if (hasAffiliate) "Clientes (Afiliado): ${r.customer}" else "Cliente: ${r.customer}")
        }.joinToString("\n")
        col.addView(TextView(this).apply { text = infoLines; textSize = 15f; setTextColor(ink); setPadding(0, 0, 0, dp(10f)) })

        val tblHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.rgb(246, 247, 249)); setPadding(dp(6f), dp(8f), dp(6f), dp(8f)) }
        fun cell(txt: String, weight: Float, align: Int, bold: Boolean = false) = TextView(this).apply {
            text = txt; textSize = 13f; gravity = align; setTextColor(ink); if (bold) setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, weight)
        }
        tblHeader.addView(cell("Cant.", 0.17f, Gravity.START, true))
        tblHeader.addView(cell("Producto", 0.35f, Gravity.START, true))
        tblHeader.addView(cell("Precio unit.", 0.25f, Gravity.END, true))
        tblHeader.addView(cell("Total", 0.23f, Gravity.END, true))
        col.addView(tblHeader)

        var totalQty = 0.0; var subtotalSum = 0.0; var taxSum = 0.0
        r.lines.forEach { line ->
            totalQty += line.qty; subtotalSum += line.subtotal; taxSum += line.taxAmount
            val qtyStr = if (line.qty % 1.0 == 0.0) line.qty.toInt().toString() else String.format(Locale.US, "%.2f", line.qty)
            val unitVal = if (r.isAffiliate) line.price * (1.0 - line.discount / 100.0) else line.price
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6f), dp(8f), dp(6f), dp(8f)) }
            row.addView(cell(qtyStr, 0.17f, Gravity.START))
            row.addView(cell(line.name, 0.35f, Gravity.START))
            row.addView(cell(if (db.setting("receipt_show_unit_price", "1") == "1") money(unitVal) else "-", 0.25f, Gravity.END))
            row.addView(cell(money(line.total), 0.23f, Gravity.END))
            col.addView(row)
            col.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(1f)); setBackgroundColor(Color.rgb(235, 238, 242)) })
        }

        if (db.setting("receipt_show_item_count", "1") == "1") {
            val qtyTotalStr = if (totalQty % 1.0 == 0.0) totalQty.toInt().toString() else String.format(Locale.US, "%.2f", totalQty)
            col.addView(TextView(this).apply { text = "Total de artículos: $qtyTotalStr"; textSize = 15f; setTextColor(ink); setPadding(0, dp(12f), 0, dp(10f)) })
        }

        val totalsText = buildList {
            add("Subtotal: ${money(subtotalSum)}")
            add("ITBMS: ${money(taxSum)}")
            if (r.isAffiliate && db.setting("receipt_show_savings", "1") == "1" && r.savings > 0.0) add("Ahorro: ${money(r.savings)}")
        }.joinToString("\n")
        col.addView(TextView(this).apply { text = totalsText; textSize = 15f; setTextColor(ink) })
        col.addView(TextView(this).apply { text = "Total: ${money(r.total)}"; textSize = 16f; setTextColor(ink); setTypeface(null, Typeface.BOLD); setPadding(0, dp(2f), 0, dp(12f)) })

        val methodLabel = r.method.lowercase(Locale.getDefault()).replaceFirstChar { it.uppercase() }
        val payText = buildList {
            add("Método: $methodLabel")
            if (r.method.contains("EFECTIVO")) { add("Recibido: ${money(r.received)}"); add("Cambio: ${money(r.change)}") }
            if (r.pendingBalance > 0.0 || r.method.contains("CANCELACIÓN") || r.method.contains("ABONO")) {
                add("Saldo pendiente: ${money(r.pendingBalance)}")
            }
        }.joinToString("\n")
        col.addView(TextView(this).apply { text = payText; textSize = 15f; setTextColor(ink); setPadding(0, 0, 0, dp(14f)) })

        centerText(db.setting("receipt_footer", "Estimado clientes agradecemos sus visitas, te esperamos ¡feliz Navidad y próspero año nuevo!"), 14f, ink, bot = 16f)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f) }
        }
        actionsRow.addView(Button(this).apply {
            text = "Imprimir"; isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            background = roundBg(redPure, 12f)
            layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f).apply { if (hasAffiliate) rightMargin = dp(8f) }
            setOnClickListener { printPdf(file, r.number) }
        })
        if (hasAffiliate) {
            actionsRow.addView(Button(this).apply {
                text = "Enviar comprobante"; isAllCaps = false; textSize = 15f; setTextColor(redPure); setTypeface(null, Typeface.BOLD)
                background = roundBg(Color.WHITE, 12f, redPure)
                layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f)
                setOnClickListener { sendReceiptToGmail(file, r.email, r) }
            })
        }
        col.addView(actionsRow)

        root.addView(card); dialog.setContentView(root); dialog.show()
    }

    private fun makePdf(r: Receipt): File {
        val f = File(File(filesDir, "receipts").apply { mkdirs() }, "${r.number}.pdf")
        val pageWidth = 540; val pageHeight = 1120; val marginX = 28f; val contentW = pageWidth - marginX * 2f; val centerX = pageWidth / 2f
        val pdf = PdfDocument()
        var pageNum = 1; var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
        var canvas = page.canvas; var y = 44f

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 22f; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textAlign = Paint.Align.CENTER }
        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 18f; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textAlign = Paint.Align.CENTER }
        val subCenter = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = 13f; textAlign = Paint.Align.CENTER }
        val headerBarPaint = Paint().apply { color = Color.rgb(236, 238, 241) }
        val linePaint = Paint().apply { color = Color.rgb(205, 210, 217); strokeWidth = 1.2f }
        val boldLeft = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 13.5f; typeface = Typeface.DEFAULT_BOLD }
        val boldRight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 13.5f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.RIGHT }
        val regLeft = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 13f }
        val regMuted = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = 12f }

        fun ensureSpace(needed: Float) {
            if (y + needed > pageHeight - 40f) {
                pdf.finishPage(page); pageNum += 1
                page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
                canvas = page.canvas; y = 44f
            }
        }
        fun wrapLines(text: String, maxWidth: Float, paint: Paint): List<String> {
            if (text.isBlank()) return emptyList()
            val words = text.split(Regex("\\s+")); val out = mutableListOf<String>(); var cur = ""
            for (w in words) {
                val cand = if (cur.isEmpty()) w else "$cur $w"
                if (paint.measureText(cand) <= maxWidth) cur = cand else { if (cur.isNotEmpty()) out.add(cur); cur = w }
            }
            if (cur.isNotEmpty()) out.add(cur); return out
        }

        val docTitle = db.setting("receipt_title", "FACTURA").ifBlank { "FACTURA" }.uppercase(Locale.getDefault())
        val sellerClean = sellerNameOnly(r.seller)
        val hasAffiliate = r.isAffiliate && r.email.isNotBlank()

        receiptBitmap()?.let { bmp ->
            val ratio = minOf(155f / bmp.width.coerceAtLeast(1), 86f / bmp.height.coerceAtLeast(1))
            val drawW = bmp.width * ratio; val drawH = bmp.height * ratio
            canvas.drawBitmap(bmp, null, RectF(centerX - drawW / 2f, y, centerX + drawW / 2f, y + drawH), Paint(Paint.FILTER_BITMAP_FLAG))
            y += drawH + 16f
        }

        canvas.drawText(docTitle, centerX, y, titlePaint); y += 25f
        canvas.drawText("Factura # ${r.number} · Fecha: ${r.date}", centerX, y, subCenter); y += 20f
        canvas.drawText(db.setting("business_name", "JMA Montezuma").ifBlank { "JMA Montezuma" }, centerX, y, brandPaint); y += 22f

        val meta = listOf(
            db.setting("business_address", ""),
            db.setting("business_phone", "").let { if (it.isNotBlank()) "Tel: $it" else "" },
            db.setting("business_email", "")
        ).filter { it.isNotBlank() }.joinToString(" · ")
        if (meta.isNotBlank()) wrapLines(meta, contentW, subCenter).forEach { canvas.drawText(it, centerX, y, subCenter); y += 18f }

        canvas.drawLine(marginX, y, pageWidth - marginX, y, linePaint); y += 22f

        canvas.drawText("Vendedor: $sellerClean", marginX + 4f, y, regLeft); y += 20f
        val customerLine = if (hasAffiliate) "Clientes (Afiliado): ${r.customer}" else "Cliente: ${r.customer}"
        canvas.drawText(customerLine, marginX + 4f, y, boldLeft); y += 24f

        val colRightX = pageWidth - marginX - 6f
        canvas.drawRect(marginX, y - 16f, pageWidth - marginX, y + 12f, headerBarPaint)
        val cQtyEnd = marginX + contentW * 0.14f; val cNameEnd = marginX + contentW * 0.54f; val cUnitEnd = marginX + contentW * 0.77f
        listOf(marginX, cQtyEnd, cNameEnd, cUnitEnd, pageWidth - marginX).forEach { x -> canvas.drawLine(x, y - 16f, x, y + 12f, linePaint) }
        canvas.drawText("Cant.", marginX + 6f, y + 4f, boldLeft); canvas.drawText("Producto", cQtyEnd + 6f, y + 4f, boldLeft)
        canvas.drawText("P. Unit.", cNameEnd + 6f, y + 4f, boldLeft); canvas.drawText("Total", colRightX, y + 4f, boldRight); y += 28f

        for (line in r.lines) {
            val nameLines = wrapLines(line.name, (cNameEnd - cQtyEnd) - 12f, regLeft).ifEmpty { listOf(line.name) }
            val rowH = maxOf(nameLines.size * 17f, 22f) + 10f; ensureSpace(rowH)
            val topY = y - 16f; val botY = topY + rowH
            listOf(marginX, cQtyEnd, cNameEnd, cUnitEnd, pageWidth - marginX).forEach { x -> canvas.drawLine(x, topY, x, botY, linePaint) }
            canvas.drawLine(marginX, botY, pageWidth - marginX, botY, linePaint)
            val qtyStr = if (line.qty % 1.0 == 0.0) line.qty.toInt().toString() else String.format(Locale.US, "%.2f", line.qty)
            val unitApplied = if (r.isAffiliate) line.price * (1.0 - line.discount / 100.0) else line.price
            canvas.drawText(qtyStr, marginX + 6f, y, regLeft)
            nameLines.forEachIndexed { idx, part -> canvas.drawText(part, cQtyEnd + 6f, y + idx * 17f, if (idx == 0) regLeft else regMuted) }
            canvas.drawText(fmtInvoiceMoney(unitApplied), cNameEnd + 6f, y, regLeft)
            canvas.drawText(fmtInvoiceMoney(line.total), colRightX, y, boldRight); y += rowH
        }

        y += 12f
        canvas.drawText("Total general", marginX + 4f, y, boldLeft); canvas.drawText(money(r.total), colRightX, y, boldRight); y += 26f
        if (r.method.contains("EFECTIVO")) {
            canvas.drawText("Efectivo recibido", centerX - 20f, y, boldRight); canvas.drawText(money(r.received), colRightX, y, boldRight); y += 22f
            canvas.drawText("Monto del cambio", centerX - 20f, y, boldRight); canvas.drawText(money(r.change), colRightX, y, boldRight); y += 24f
        }
        if (r.pendingBalance > 0.0 || r.method.contains("CANCELACIÓN") || r.method.contains("ABONO")) {
            canvas.drawText("Saldo pendiente", marginX + 4f, y, boldLeft); canvas.drawText(money(r.pendingBalance), colRightX, y, boldRight); y += 24f
        }
        wrapLines(db.setting("receipt_footer", "Estimado clientes agradecemos sus visitas, te esperamos ¡feliz Navidad y próspero año nuevo!"), contentW, subCenter).forEach { canvas.drawText(it, centerX, y, subCenter); y += 20f }

        pdf.finishPage(page); FileOutputStream(f).use { pdf.writeTo(it) }; pdf.close(); return f
    }

    private fun printPdf(file: File, docName: String) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(intent) } catch (_: Exception) { startActivity(Intent.createChooser(intent, "Abrir o imprimir $docName")) }
    }

    private fun sendReceiptToGmail(file: File, email: String, r: Receipt) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val tpl = db.setting("sms_template", "Hola {cliente}, comprobante {numero} por {total}. Saldo: {saldo}.")
            .replace("{cliente}", r.customer).replace("{numero}", r.number)
            .replace("{total}", fmtInvoiceMoney(r.total)).replace("{saldo}", fmtInvoiceMoney(r.pendingBalance))
        val gmailIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            setPackage("com.google.android.gm")
            putExtra(Intent.EXTRA_EMAIL, arrayOf(email.trim()))
            putExtra(Intent.EXTRA_SUBJECT, "Factura ${r.number} - JMA Montezuma")
            putExtra(Intent.EXTRA_TEXT, tpl)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(gmailIntent)
        } catch (_: ActivityNotFoundException) {
            val fallback = Intent(Intent.ACTION_SEND).apply {
                type = "message/rfc822"
                putExtra(Intent.EXTRA_EMAIL, arrayOf(email.trim()))
                putExtra(Intent.EXTRA_SUBJECT, "Factura ${r.number} - JMA Montezuma")
                putExtra(Intent.EXTRA_TEXT, tpl)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(fallback, "Enviar comprobante"))
        }
    }

    private fun adminGate(next: () -> Unit) {
        if (role == "ADMIN") { next(); return }
        val p = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        AlertDialog.Builder(this).setTitle("PIN ADMIN").setView(p).setPositiveButton("OK") { _, _ ->
            if (db.isAdminPassword(p.text.toString())) next() else msg("Denegado")
        }.show()
    }

    private fun startBarcodeScan(purpose: String) {
        scanPurpose = purpose
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), reqCameraCode); return
        }
        openVerticalScannerDialog()
    }

    private fun openVerticalScannerDialog() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(145, 0, 0, 0)) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(Color.WHITE, 22f)
            setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
            layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = dp(16f); rightMargin = dp(16f) }
        }
        val hdr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(TextView(this).apply { text = "Escáner continuo"; textSize = 20f; setTextColor(ink); setTypeface(null, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        val closeBtn = Button(this).apply { text = "✕"; textSize = 14f; setTextColor(ink); background = roundBg(bgGray, 10f); layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f)) }
        hdr.addView(closeBtn); card.addView(hdr)

        val darkBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(Color.rgb(12, 13, 16), 16f); setPadding(dp(14f), dp(14f), dp(14f), dp(16f)); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) } }
        var torchOn = false; var useFront = false; var camera: android.hardware.Camera? = null
        val isDecoding = AtomicBoolean(false)
        val dialogOpen = AtomicBoolean(true)
        var scanCount = 0
        var lastAcceptedAtMs = 0L
        val consecutiveCooldownMs = 350L

        val statusTv = TextView(this).apply {
            text = when (scanPurpose) {
                "SALE" -> "Caja: ${cart.size} líneas · Listo para pasar productos"
                "PRODUCT_FORM" -> "Apunta al código para registrarlo automáticamente"
                else -> "Apunta al código de barras"
            }
            textSize = 13f; setTextColor(Color.rgb(180, 255, 200)); setPadding(0, 0, 0, dp(8f))
        }
        darkBox.addView(statusTv)

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCam = Button(this).apply { text = "Cámara"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 12f); layoutParams = LinearLayout.LayoutParams(-2, dp(42f)).apply { rightMargin = dp(8f) } }
        val btnTorch = Button(this).apply { text = "Linterna"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 12f); layoutParams = LinearLayout.LayoutParams(-2, dp(42f)).apply { rightMargin = dp(8f) } }
        val btnSwitch = Button(this).apply { text = "Cambiar cámara"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 12f); layoutParams = LinearLayout.LayoutParams(-2, dp(42f)) }
        row1.addView(btnCam); row1.addView(btnTorch); row1.addView(btnSwitch); darkBox.addView(row1)

        val btnSearch = Button(this).apply { text = "Buscar manual"; isAllCaps = false; setTextColor(ink); background = roundBg(Color.WHITE, 12f); layoutParams = LinearLayout.LayoutParams(-2, dp(42f)).apply { topMargin = dp(8f) } }
        darkBox.addView(btnSearch)

        val previewFrame = FrameLayout(this).apply { setBackgroundColor(Color.rgb(138, 138, 138)); layoutParams = LinearLayout.LayoutParams(-1, dp(290f)).apply { topMargin = dp(14f) } }
        val surfaceView = SurfaceView(this).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) }
        previewFrame.addView(surfaceView)

        val guide = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, dp(116), Gravity.CENTER).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
            }
            background = roundBg(Color.TRANSPARENT, 0f, Color.WHITE)
        }
        guide.addView(View(this).apply {
            setBackgroundColor(redBright)
            layoutParams = FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP)
        })
        guide.addView(View(this).apply {
            setBackgroundColor(redBright)
            layoutParams = FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM)
        })
        previewFrame.addView(guide); darkBox.addView(previewFrame)

        darkBox.addView(TextView(this).apply {
            text = if (scanPurpose == "PRODUCT_FORM") "Se cerrará al detectar el código y lo llenará en el formulario."
            else "Lectura continua activa. No se bloquea al escanear."
            textSize = 13f; setTextColor(Color.WHITE); setPadding(0, dp(12f), 0, dp(10f))
        })

        val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCloseScan = Button(this).apply {
            text = "Cerrar escáner"; isAllCaps = false; setTextColor(ink); setTypeface(null, Typeface.BOLD)
            background = roundBg(Color.WHITE, 12f); layoutParams = LinearLayout.LayoutParams(0, dp(46f), 1f).apply { rightMargin = dp(8f) }
        }
        val btnCharge = Button(this).apply {
            text = "Ir a cobrar"; isAllCaps = false; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            background = roundBg(redBright, 12f); layoutParams = LinearLayout.LayoutParams(0, dp(46f), 1f)
            visibility = if (scanPurpose == "SALE") View.VISIBLE else View.GONE
        }
        bottomRow.addView(btnCloseScan); bottomRow.addView(btnCharge); darkBox.addView(bottomRow)

        card.addView(darkBox); root.addView(card); dialog.setContentView(root)

        fun setTorch(enable: Boolean) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && camera == null) {
                    val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val camId = cm.cameraIdList.firstOrNull { id -> cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                    if (camId != null) { cm.setTorchMode(camId, enable); torchOn = enable; return }
                }
                camera?.parameters?.let { p -> p.flashMode = if (enable) android.hardware.Camera.Parameters.FLASH_MODE_TORCH else android.hardware.Camera.Parameters.FLASH_MODE_OFF; camera?.parameters = p; torchOn = enable }
            } catch (_: Exception) { msg("Linterna no disponible") }
        }

        fun releaseCamera() {
            dialogOpen.set(false)
            try {
                setTorch(false)
                camera?.setPreviewCallbackWithBuffer(null)
                camera?.setPreviewCallback(null)
                camera?.stopPreview()
                camera?.release()
                camera = null
            } catch (_: Exception) { }
        }

        fun rotateYuv90CW(src: ByteArray, w: Int, h: Int): ByteArray {
            val dst = ByteArray(w * h)
            for (x in 0 until w) {
                for (y in 0 until h) {
                    dst[x * h + (h - 1 - y)] = src[y * w + x]
                }
            }
            return dst
        }

        fun tryDecodeLuminance(lum: ByteArray, w: Int, h: Int): String? {
            val rects = listOf(
                intArrayOf((w * 0.05f).toInt(), (h * 0.15f).toInt(), (w * 0.90f).toInt(), (h * 0.70f).toInt()),
                intArrayOf(0, 0, w, h)
            )
            for (r in rects) {
                val left = r[0].coerceIn(0, (w - 1).coerceAtLeast(0))
                val top = r[1].coerceIn(0, (h - 1).coerceAtLeast(0))
                val rw = r[2].coerceAtMost(w - left)
                val rh = r[3].coerceAtMost(h - top)
                if (rw < 32 || rh < 24) continue

                val source = PlanarYUVLuminanceSource(lum, w, h, left, top, rw, rh, false)
                for (bin in listOf(HybridBinarizer(source), GlobalHistogramBinarizer(source))) {
                    synchronized(barcodeReader) {
                        try {
                            val txt = barcodeReader.decodeWithState(BinaryBitmap(bin))?.text?.trim()
                            if (!txt.isNullOrBlank()) return txt
                        } catch (_: Exception) {
                        } finally {
                            barcodeReader.reset()
                        }
                    }
                }
            }
            return null
        }

        fun decodeYuvFast(data: ByteArray, w: Int, h: Int): String? {
            if (data.size < w * h) return null
            tryDecodeLuminance(data, w, h)?.let { return it }
            val rot90 = rotateYuv90CW(data, w, h)
            return tryDecodeLuminance(rot90, h, w)
        }

        fun startCameraPreview(holder: SurfaceHolder) {
            releaseCamera()
            dialogOpen.set(true)
            isDecoding.set(false)
            try {
                val camId = if (useFront) android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT else android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK
                val c = android.hardware.Camera.open(camId)
                c.setDisplayOrientation(90)
                val params = c.parameters
                params.previewFormat = ImageFormat.NV21
                params.flashMode = android.hardware.Camera.Parameters.FLASH_MODE_OFF
                val focusModes = params.supportedFocusModes
                when {
                    focusModes?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO) == true ->
                        params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
                    focusModes?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true ->
                        params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                    focusModes?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_AUTO) == true ->
                        params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_AUTO
                }
                val bestSize = params.supportedPreviewSizes?.minByOrNull { sz ->
                    kotlin.math.abs(sz.width * sz.height - 640 * 480)
                }
                if (bestSize != null) {
                    params.setPreviewSize(bestSize.width, bestSize.height)
                }
                c.parameters = params
                val previewSize = c.parameters.previewSize
                val frameBytes = ((previewSize.width * previewSize.height) * ImageFormat.getBitsPerPixel(params.previewFormat)) / 8 + 4096
                c.addCallbackBuffer(ByteArray(frameBytes))
                c.addCallbackBuffer(ByteArray(frameBytes))
                c.setPreviewDisplay(holder)
                c.setPreviewCallbackWithBuffer { data, cam ->
                    if (!dialogOpen.get() || data == null) return@setPreviewCallbackWithBuffer
                    if (!isDecoding.compareAndSet(false, true)) {
                        cam.addCallbackBuffer(data)
                        return@setPreviewCallbackWithBuffer
                    }
                    val size = cam.parameters.previewSize
                    if (size == null) {
                        isDecoding.set(false)
                        cam.addCallbackBuffer(data)
                        return@setPreviewCallbackWithBuffer
                    }
                    val w = size.width
                    val h = size.height

                    scanExecutor.execute {
                        try {
                            val text = decodeYuvFast(data, w, h).orEmpty()
                            if (text.isNotBlank() && dialogOpen.get()) {
                                val tNow = System.currentTimeMillis()
                                if (tNow - lastAcceptedAtMs >= consecutiveCooldownMs) {
                                    lastAcceptedAtMs = tNow
                                    lastScannedCode = text
                                    lastScanTimeMs = tNow
                                    runOnUiThread {
                                        if (!dialogOpen.get()) return@runOnUiThread
                                        val isForm = scanPurpose == "PRODUCT_FORM"
                                        val added = handleScannedCodeContinuous(text)
                                        if (added) {
                                            if (isForm) {
                                                releaseCamera()
                                                dialog.dismiss()
                                                return@runOnUiThread
                                            }
                                            scanCount += 1
                                            val totalAmt = cart.sumOf { it.total }
                                            statusTv.text = "Leídos: $scanCount · Último: $text · Caja: ${money(totalAmt)}"
                                        }
                                    }
                                }
                            }
                        } finally {
                            isDecoding.set(false)
                            if (dialogOpen.get()) {
                                try { cam.addCallbackBuffer(data) } catch (_: Exception) { }
                            }
                        }
                    }
                }
                c.startPreview(); camera = c; torchOn = false
            } catch (_: Exception) { msg("No se pudo iniciar la cámara del escáner") }
        }

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { startCameraPreview(holder) }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { releaseCamera() }
        })
        btnCam.setOnClickListener { startCameraPreview(surfaceView.holder) }
        btnTorch.setOnClickListener { setTorch(!torchOn) }
        btnSwitch.setOnClickListener { useFront = !useFront; startCameraPreview(surfaceView.holder) }
        btnSearch.setOnClickListener {
            val inp = EditText(this).apply { hint = "Código o nombre" }
            AlertDialog.Builder(this).setTitle("Buscar producto").setView(inp).setPositiveButton("OK") { _, _ ->
                val code = inp.text.toString().trim()
                if (code.isNotBlank()) {
                    val isForm = scanPurpose == "PRODUCT_FORM"
                    if (handleScannedCodeContinuous(code)) {
                        if (isForm) {
                            releaseCamera()
                            dialog.dismiss()
                            return@setPositiveButton
                        }
                        scanCount += 1
                        statusTv.text = "Leídos: $scanCount · Último: $code · Caja: ${money(cart.sumOf { it.total })}"
                    }
                }
            }.show()
        }
        val dismissOnly = { releaseCamera(); scanPurpose = ""; renderApp(); dialog.dismiss() }
        closeBtn.setOnClickListener { dismissOnly() }
        btnCloseScan.setOnClickListener { dismissOnly() }
        btnCharge.setOnClickListener {
            releaseCamera()
            scanPurpose = ""
            activeTab = "Ventas"
            renderApp()
            dialog.dismiss()
        }
        dialog.setOnDismissListener { releaseCamera() }
        dialog.show()
    }

    private fun handleScannedCodeContinuous(code: String): Boolean {
        val clean = code.trim()
        if (clean.isEmpty()) return false
        return when (scanPurpose) {
            "PRODUCT_FORM" -> {
                playScanBeep()
                productBarcodeField?.setText(clean)
                msg("Código registrado: $clean")
                scanPurpose = ""
                true
            }
            "PRODUCT" -> {
                playScanBeep()
                productBarcodeField?.setText(clean)
                msg("Código: $clean")
                true
            }
            "SALE" -> {
                val foundId = db.findProduct(clean)
                if (foundId != null) {
                    playScanBeep()
                    val line = db.product(foundId, selectedCustomer != null) ?: return false
                    val i = cart.indexOfFirst { it.id == foundId }
                    if (i >= 0) cart[i] = cart[i].copy(qty = cart[i].qty + 1.0) else cart.add(line)
                    true
                } else {
                    msg("No encontrado: $clean")
                    false
                }
            }
            else -> false
        }
    }

    private fun playScanBeep() {
        try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85).startTone(ToneGenerator.TONE_PROP_BEEP, 140) } catch (_: Exception) { }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqCameraCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) openVerticalScannerDialog()
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                AlertDialog.Builder(this).setTitle("Permiso de cámara requerido").setMessage("Habilita el permiso de Cámara en Ajustes para usar el escáner.")
                    .setPositiveButton("Abrir Ajustes") { _, _ -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
                    .setNegativeButton("Cancelar", null).show()
            } else msg("Permiso de cámara denegado")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == reqReceiptLogoCode && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
            try {
                val localLogo = File(filesDir, "receipt_logo.png")
                contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(localLogo).use { output -> input.copyTo(output) } }
                db.setSetting("receipt_logo_path", localLogo.absolutePath)
                db.setSetting("receipt_logo_uri", uri.toString())
                msg("Logotipo de recibo guardado")
            } catch (_: Exception) { msg("No se pudo copiar el logotipo") }
            renderApp(); return
        }
        if (requestCode == reqRestoreJsonCode && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            try {
                val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (content.contains("business")) msg("Respaldo leído (${content.length} caracteres)") else msg("Archivo JSON no reconocido")
            } catch (_: Exception) { msg("No se pudo leer el respaldo") }
            return
        }
        val res = com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (res != null) { val code = res.contents.orEmpty(); if (code.isNotBlank()) handleScannedCodeContinuous(code); scanPurpose = ""; return }
        super.onActivityResult(requestCode, resultCode, data)
    }
}
