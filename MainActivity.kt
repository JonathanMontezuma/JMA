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

    fun updateSellerCredentials(id: Long, newUsername: String, newPin: String) {
        val cleanUser = newUsername.trim()
        val cleanPin = newPin.trim()
        require(cleanUser.matches(Regex("\\d{4}")) && cleanPin.matches(Regex("\\d{4}")))
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.update("users", ContentValues().apply {
            put("username", cleanUser)
            put("salt", salt.joinToString("") { "%02x".format(it) })
            put("password", hash(cleanPin, salt))
        }, "id=? AND role='SELLER'", arrayOf(id.toString()))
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
        val today = SimpleDateFormat("yyyy-MM-dd
