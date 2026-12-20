package com.jma.montezuma.pos

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.PackageManager
import android.database.sqlite.*
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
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

private data class CartLine(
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

private data class Receipt(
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
        if (old < 3) {
            d.execSQL("CREATE TABLE IF NOT EXISTS stock_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INTEGER NOT NULL, product_name TEXT NOT NULL, delta REAL NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        }
        if (old < 4) {
            d.execSQL("ALTER TABLE users ADD COLUMN active INTEGER NOT NULL DEFAULT 1")
        }
        if (old < 5) {
            d.execSQL("CREATE TABLE IF NOT EXISTS sale_events(id INTEGER PRIMARY KEY AUTOINCREMENT, sale_id INTEGER NOT NULL, action TEXT NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        }
        if (old < 6) {
            d.execSQL("CREATE TABLE IF NOT EXISTS cash_closings(id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, date TEXT NOT NULL, expected REAL NOT NULL, counted REAL NOT NULL, difference REAL NOT NULL, note TEXT NOT NULL)")
        }
        if (old < 7) {
            d.execSQL("CREATE TABLE IF NOT EXISTS credit_items(id INTEGER PRIMARY KEY AUTOINCREMENT, cedula TEXT NOT NULL, customer_name TEXT NOT NULL, product_id INTEGER, product_name TEXT NOT NULL, qty REAL NOT NULL, unit_price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, total REAL NOT NULL, paid REAL NOT NULL DEFAULT 0, date TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDIENTE')")
        }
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
    private fun legacyHash(p: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(p.toByteArray()).joinToString("") { "%02x".format(it) }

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

    fun sellers(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,username,active FROM users WHERE role='SELLER' ORDER BY username", null).use { c ->
        buildList { while (c.moveToNext()) add(arrayOf(c.getLong(0).toString(), c.getString(1), c.getInt(2).toString())) }
    }

    fun setSellerActive(id: Long, active: Boolean) {
        writableDatabase.execSQL("UPDATE users SET active=? WHERE id=? AND role='SELLER'", arrayOf(if (active) 1 else 0, id))
    }

    fun resetSellerPassword(id: Long, password: String) {
        require(password.length >= 4)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.update("users", ContentValues().apply {
            put("salt", salt.joinToString("") { b -> "%02x".format(b) })
            put("password", hash(password, salt))
        }, "id=? AND role='SELLER'", arrayOf(id.toString()))
    }

    fun deleteSeller(id: Long) {
        writableDatabase.delete("users", "id=? AND role='SELLER'", arrayOf(id.toString()))
    }

    fun addProduct(n: String, p: Double, s: Double, w: Double, b: String, t: Double, x: Double) {
        require(n.isNotBlank() && p >= 0 && s >= 0 && w >= 0 && t in 0.0..100.0 && x in 0.0..50.0)
        writableDatabase.insertOrThrow("products", null, ContentValues().apply {
            put("name", n.trim())
            put("price", p)
            put("stock", s)
            put("weight", w)
            if (b.isBlank()) putNull("barcode") else put("barcode", b.trim())
            put("tax", t)
            put("discount", x)
        })
    }

    fun updateProductDiscount(id: Long, discount: Double) {
        require(discount in 0.0..50.0)
        writableDatabase.execSQL("UPDATE products SET discount=? WHERE id=?", arrayOf(discount, id))
    }

    fun adjustStock(id: Long, delta: Double, reason: String, actor: String) {
        require(delta != 0.0 && reason.isNotBlank())
        val d = writableDatabase
        d.beginTransaction()
        try {
            val row = d.rawQuery("SELECT name,stock FROM products WHERE id=? AND active=1", arrayOf(id.toString())).use {
                if (it.moveToFirst()) Pair(it.getString(0), it.getDouble(1)) else null
            } ?: throw IllegalArgumentException("Producto no encontrado")
            require(row.second + delta >= 0) { "El inventario no puede quedar negativo" }
            d.execSQL("UPDATE products SET stock=stock+? WHERE id=?", arrayOf(delta, id))
            d.insertOrThrow("stock_movements", null, ContentValues().apply {
                put("product_id", id)
                put("product_name", row.first)
                put("delta", delta)
                put("reason", reason.trim())
                put("actor", actor)
                put("date", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
            })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun stockHistory(id: Long): List<String> = readableDatabase.rawQuery(
        "SELECT date,delta,reason,actor FROM stock_movements WHERE product_id=? ORDER BY id DESC LIMIT 30",
        arrayOf(id.toString())
    ).use { c ->
        buildList {
            while (c.moveToNext()) add("${c.getString(0)} | ${if (c.getDouble(1) > 0) "+" else ""}${c.getDouble(1)} | ${c.getString(2)} | ${c.getString(3)}")
        }
    }

    fun products(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,name,price,stock,barcode,tax,discount FROM products WHERE active=1 ORDER BY name", null
    ).use { c -> buildList { while (c.moveToNext()) add(Array(7) { i -> c.getString(i) ?: "" }) } }

    fun product(id: Long, applyAffiliateDiscount: Boolean): CartLine? = readableDatabase.rawQuery(
        "SELECT id,name,price,tax,discount FROM products WHERE id=? AND active=1", arrayOf(id.toString())
    ).use {
        if (!it.moveToFirst()) null
        else CartLine(
            it.getLong(0),
            it.getString(1),
            1.0,
            it.getDouble(2),
            it.getDouble(3),
            if (applyAffiliateDiscount) it.getDouble(4) else 0.0
        )
    }

    fun findProduct(q: String): Long? = readableDatabase.rawQuery(
        "SELECT id FROM products WHERE active=1 AND (barcode=? OR name LIKE ?) LIMIT 1",
        arrayOf(q, "%$q%")
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun addCustomer(c: String, n: String, e: String) {
        require(c.isNotBlank() && n.isNotBlank() && e.contains("@"))
        writableDatabase.insertOrThrow("customers", null, ContentValues().apply {
            put("cedula", c.trim())
            put("name", n.trim())
            put("email", e.trim())
        })
    }

    fun customers(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT cedula,name,email FROM customers ORDER BY name", null
    ).use { c -> buildList { while (c.moveToNext()) add(arrayOf(c.getString(0), c.getString(1), c.getString(2))) } }

    fun updateCustomer(oldCedula: String, cedula: String, name: String, email: String) {
        require(cedula.isNotBlank() && name.isNotBlank() && email.contains("@"))
        val d = writableDatabase
        d.beginTransaction()
        try {
            d.update("customers", ContentValues().apply {
                put("cedula", cedula.trim())
                put("name", name.trim())
                put("email", email.trim())
            }, "cedula=?", arrayOf(oldCedula))
            if (oldCedula != cedula.trim()) {
                d.execSQL("UPDATE credit_items SET cedula=?, customer_name=? WHERE cedula=?", arrayOf(cedula.trim(), name.trim(), oldCedula))
            } else {
                d.execSQL("UPDATE credit_items SET customer_name=? WHERE cedula=?", arrayOf(name.trim(), oldCedula))
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun deleteCustomer(cedula: String) {
        writableDatabase.delete("customers", "cedula=?", arrayOf(cedula))
    }

    fun customer(c: String): Array<String>? = readableDatabase.rawQuery(
        "SELECT name,email,cedula FROM customers WHERE cedula=?", arrayOf(c.trim())
    ).use { if (it.moveToFirst()) arrayOf(it.getString(0), it.getString(1), it.getString(2)) else null }

    fun customerDebt(cedula: String): Double = readableDatabase.rawQuery(
        "SELECT COALESCE(SUM(total - paid), 0) FROM credit_items WHERE cedula=? AND status='PENDIENTE'",
        arrayOf(cedula)
    ).use { it.moveToFirst(); it.getDouble(0) }

    fun pendingCreditItems(cedula: String): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,product_name,qty,total,paid,date FROM credit_items WHERE cedula=? AND status='PENDIENTE' ORDER BY id ASC",
        arrayOf(cedula)
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(arrayOf(
                c.getLong(0).toString(),
                c.getString(1),
                c.getDouble(2).toString(),
                c.getDouble(3).toString(),
                c.getDouble(4).toString(),
                c.getString(5)
            ))
        }
    }

    fun payCreditItems(cedula: String, customerName: String, email: String, actor: String, itemIds: List<Long>, method: String): Receipt {
        require(itemIds.isNotEmpty()) { "Seleccione al menos un producto a cancelar" }
        require(method == "EFECTIVO" || method == "YAPPY") { "Solo Efectivo o Yappy" }
        val d = writableDatabase
        d.beginTransaction()
        try {
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val paidLines = mutableListOf<CartLine>()
            var paidTotal = 0.0
            for (itemId in itemIds) {
                val row = d.rawQuery(
                    "SELECT product_id,product_name,qty,unit_price,tax,discount,total,paid FROM credit_items WHERE id=? AND cedula=? AND status='PENDIENTE'",
                    arrayOf(itemId.toString(), cedula)
                ).use {
                    if (!it.moveToFirst()) null
                    else arrayOf(
                        it.getLong(0).toString(), it.getString(1), it.getDouble(2).toString(),
                        it.getDouble(3).toString(), it.getDouble(4).toString(), it.getDouble(5).toString(),
                        it.getDouble(6).toString(), it.getDouble(7).toString()
                    )
                } ?: continue
                val total = row[6].toDouble()
                val alreadyPaid = row[7].toDouble()
                val remaining = (total - alreadyPaid).coerceAtLeast(0.0)
                if (remaining <= 0.0) continue
                d.execSQL("UPDATE credit_items SET paid=?, status='PAGADO' WHERE id=?", arrayOf(total, itemId))
                paidTotal += remaining
                paidLines.add(CartLine(row[0].toLong(), "${row[1]} (Abono)", row[2].toDouble(), remaining, 0.0, 0.0))
            }
            val pendingAfter = customerDebt(cedula)
            val number = "ABN-${SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())}"
            val id = d.insertOrThrow("sales", null, ContentValues().apply {
                put("number", number)
                put("seller", actor)
                put("customer", customerName)
                put("email", email)
                put("total", paidTotal)
                put("method", "ABONO_$method")
                put("received", paidTotal)
                put("change", 0.0)
                put("date", now)
                put("status", "OK")
            })
            d.setTransactionSuccessful()
            return Receipt(id, number, actor, customerName, email, false, "ABONO $method", paidTotal, 0.0, paidTotal, 0.0, pendingAfter, now, paidLines)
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
        change: Double
    ): Receipt {
        val d = writableDatabase
        d.beginTransaction()
        try {
            if (method == "CREDITO") {
                require(!cedula.isNullOrBlank() && !customer.isNullOrBlank()) { "El crédito requiere un cliente afiliado" }
            }
            for (line in cart) {
                val stock = d.rawQuery("SELECT stock FROM products WHERE id=?", arrayOf(line.id.toString())).use {
                    if (it.moveToFirst()) it.getDouble(0) else -1.0
                }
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
                put("number", number)
                put("seller", seller)
                put("customer", customer)
                put("email", email)
                put("total", total)
                put("method", method)
                put("received", received)
                put("change", change)
                put("date", dateStr)
            })
            cart.forEach { line ->
                d.insertOrThrow("sale_items", null, ContentValues().apply {
                    put("sale_id", id)
                    put("product_id", line.id)
                    put("name", line.name)
                    put("qty", line.qty)
                    put("price", line.price)
                    put("tax", line.tax)
                    put("discount", line.discount)
                    put("line_total", line.total)
                })
                d.execSQL("UPDATE products SET stock=stock-? WHERE id=?", arrayOf(line.qty, line.id))
                if (method == "CREDITO" && cedula != null && customer != null) {
                    d.insertOrThrow("credit_items", null, ContentValues().apply {
                        put("cedula", cedula)
                        put("customer_name", customer)
                        put("product_id", line.id)
                        put("product_name", line.name)
                        put("qty", line.qty)
                        put("unit_price", line.price)
                        put("tax", line.tax)
                        put("discount", line.discount)
                        put("total", line.total)
                        put("paid", 0.0)
                        put("date", dateStr)
                        put("status", "PENDIENTE")
                    })
                }
            }
            val pending = if (cedula != null) customerDebt(cedula) else 0.0
            d.setTransactionSuccessful()
            return Receipt(
                id, number, seller, customer ?: "Consumidor final", email ?: "",
                customer != null, method, total, savings, received, change, pending, dateStr, cart.toList()
            )
        } finally { d.endTransaction() }
    }

    fun saleRecords(): List<Array<String>> = readableDatabase.rawQuery(
        "SELECT id,number,date,seller,total,method,status FROM sales ORDER BY id DESC LIMIT 100", null
    ).use { c -> buildList { while (c.moveToNext()) add(Array(7) { i -> c.getString(i) ?: "" }) } }

    fun reverseSale(id: Long, action: String, reason: String, actor: String) {
        require(action == "ANULADA" || action == "DEVUELTA")
        require(reason.isNotBlank()) { "Indique el motivo" }
        val d = writableDatabase
        d.beginTransaction()
        try {
            val status = d.rawQuery("SELECT status FROM sales WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getString(0) else null }
            require(status == "OK") { "Esta venta ya fue anulada o devuelta" }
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
            d.insertOrThrow("sale_events", null, ContentValues().apply {
                put("sale_id", id); put("action", action); put("reason", reason.trim()); put("actor", actor); put("date", date)
            })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    fun setting(k: String, default: String = "") = readableDatabase.rawQuery("SELECT v FROM settings WHERE k=?", arrayOf(k)).use {
        if (it.moveToFirst()) it.getString(0) else default
    }

    fun setSetting(k: String, v: String) {
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun report(): String = readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK'", null).use {
        it.moveToFirst(); "Ventas registradas: ${it.getInt(0)}\nTotal vendido: ${money(it.getDouble(1))}"
    }

    fun reportForDates(from: String, to: String): String {
        require(from.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && to.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        require(from <= to) { "La fecha inicial no puede ser posterior a la final" }
        val start = "$from 00:00:00"; val end = "$to 23:59:59"
        val d = readableDatabase
        val totals = d.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ?", arrayOf(start, end)).use { it.moveToFirst(); Pair(it.getInt(0), it.getDouble(1)) }
        val methods = d.rawQuery("SELECT method,COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ? GROUP BY method ORDER BY method", arrayOf(start, end)).use { c -> buildList { while (c.moveToNext()) add("${c.getString(0)}: ${c.getInt(1)} ventas · ${money(c.getDouble(2))}") } }
        val sellers = d.rawQuery("SELECT seller,COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ? GROUP BY seller ORDER BY seller", arrayOf(start, end)).use { c -> buildList { while (c.moveToNext()) add("${c.getString(0)}: ${c.getInt(1)} ventas · ${money(c.getDouble(2))}") } }
        return "PERÍODO: $from al $to\nVentas válidas: ${totals.first}\nTotal vendido: ${money(totals.second)}\n\nPOR MÉTODO\n${methods.joinToString("\n").ifBlank { "Sin ventas" }}\n\nPOR VENDEDOR\n${sellers.joinToString("\n").ifBlank { "Sin ventas" }}"
    }

    fun cashExpected(): Double {
        val last = readableDatabase.rawQuery("SELECT date FROM cash_closings ORDER BY id DESC LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else "" }
        return readableDatabase.rawQuery("SELECT COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND method IN ('EFECTIVO','ABONO_EFECTIVO') AND date>?", arrayOf(last)).use { it.moveToFirst(); it.getDouble(0) }
    }

    fun saveCashClosing(actor: String, counted: Double, note: String): String {
        require(counted >= 0) { "El efectivo contado no puede ser negativo" }
        val expected = cashExpected(); val diff = counted - expected
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        writableDatabase.insertOrThrow("cash_closings", null, ContentValues().apply {
            put("actor", actor); put("date", date); put("expected", expected); put("counted", counted); put("difference", diff); put("note", note.trim())
        })
        return "Cierre guardado\nFecha: $date\nEfectivo esperado: ${money(expected)}\nEfectivo contado: ${money(counted)}\nDiferencia: ${money(diff)}"
    }

    fun cashClosingHistory(): List<String> = readableDatabase.rawQuery("SELECT date,actor,expected,counted,difference FROM cash_closings ORDER BY id DESC LIMIT 30", null).use { c ->
        buildList { while (c.moveToNext()) add("${c.getString(0)} · ${c.getString(1)}\nEsperado ${money(c.getDouble(2))} · Contado ${money(c.getDouble(3))} · Diferencia ${money(c.getDouble(4))}") }
    }
}

private fun money(v: Double) = "$" + String.format(Locale.US, "%.2f", v)

class MainActivity : Activity() {
    private lateinit var db: PosDb
    private lateinit var root: LinearLayout
    private val blue = Color.rgb(0, 153, 255)
    private val ink = Color.rgb(8, 12, 20)
    private val panel = Color.rgb(20, 28, 42)
    private val reqCameraCode = 1001
    private var username = ""
    private var role = ""
    private val cart = mutableListOf<CartLine>()
    private var selectedCustomer: Array<String>? = null
    private var selectedCedula: String? = null
    private var scanPurpose: String = ""
    private var productBarcodeField: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        db = PosDb(this)
        if (db.countUsers() == 0) firstAdmin() else login()
    }

    private fun screen(title: String) {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(26))
            setBackgroundColor(ink)
        }
        val sc = ScrollView(this).apply {
            setBackgroundColor(ink)
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }
        sc.addView(root)
        setContentView(sc)

        ViewCompat.setOnApplyWindowInsetsListener(sc) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(
                bars.left + dp(6),
                bars.top + dp(10),
                bars.right + dp(6),
                maxOf(nav.bottom, dp(12))
            )
            insets
        }
        ViewCompat.requestApplyInsets(sc)

        if (title.isNotBlank()) {
            root.addView(TextView(this).apply {
                text = title
                textSize = 22f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, dp(14))
            })
        }
    }

    private fun field(h: String, secret: Boolean = false, numericOnly: Boolean = false): EditText {
        val e = EditText(this).apply {
            hint = h
            textSize = 16f
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setBackgroundColor(panel)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        if (secret) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        if (numericOnly) e.inputType = InputType.TYPE_CLASS_NUMBER
        root.addView(e)
        return e
    }

    private fun label(t: String, size: Float = 15f) {
        root.addView(TextView(this).apply {
            text = t
            textSize = size
            setTextColor(Color.rgb(220, 230, 242))
            setPadding(0, dp(6), 0, dp(6))
        })
    }

    private fun button(t: String, action: () -> Unit) {
        root.addView(Button(this).apply {
            text = t
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(blue)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5); bottomMargin = dp(5) }
            setOnClickListener { action() }
        })
    }

    private fun msg(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun attachNumericKeypad(target: EditText, maxLen: Int = 4) {
        target.showSoftInputOnFocus = false
        target.inputType = InputType.TYPE_NULL
        val digits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "Borrar", "0", "⌫")
        for (rowIdx in 0 until 4) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            for (colIdx in 0 until 3) {
                val key = digits[rowIdx * 3 + colIdx]
                val btn = Button(this).apply {
                    text = key
                    isAllCaps = false
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    backgroundTintList = android.content.res.ColorStateList.valueOf(panel)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (colIdx > 0) leftMargin = dp(6)
                    }
                    setOnClickListener {
                        when (key) {
                            "Borrar" -> target.setText("")
                            "⌫" -> {
                                val cur = target.text.toString()
                                if (cur.isNotEmpty()) target.setText(cur.dropLast(1))
                            }
                            else -> {
                                val cur = target.text.toString()
                                if (cur.length < maxLen) target.setText(cur + key)
                            }
                        }
                    }
                }
                row.addView(btn)
            }
            root.addView(row)
        }
    }

    private fun firstAdmin() {
        screen("JMA Montezuma\nConfigurar administrador")
        val u = field("Usuario administrador")
        val p = field("Contraseña (mínimo 6 caracteres)", secret = true)
        button("Crear administrador") {
            try {
                db.createUser(u.text.toString(), p.text.toString(), "ADMIN")
                msg("Administrador creado")
                login()
            } catch (_: Exception) {
                msg("Revise el usuario y la contraseña (mínimo 6 caracteres)")
            }
        }
    }

    private fun login() {
        screen("")
        val logo = ImageView(this).apply {
            try {
                setImageBitmap(assets.open("jma_montezuma_logo.png").use { BitmapFactory.decodeStream(it) })
            } catch (_: Exception) {
                setImageResource(android.R.drawable.ic_menu_myplaces)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(-1, dp(210)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            contentDescription = "JMA Montezuma"
        }
        root.addView(logo)
        label("Acceso seguro al negocio", 16f)
        val u = field("Usuario")
        val p = field("Contraseña", secret = true)
        button("INICIAR SESIÓN") {
            val r = db.role(u.text.toString(), p.text.toString())
            if (r == null) msg("Usuario o contraseña incorrectos")
            else {
                username = u.text.toString().trim()
                role = r
                home()
            }
        }
    }

    private fun adminGate(next: () -> Unit) {
        val p = EditText(this).apply {
            hint = "Contraseña del administrador"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Autorización administrativa")
            .setView(p)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Autorizar") { _, _ ->
                if (db.isAdminPassword(p.text.toString())) next()
                else msg("Contraseña administrativa incorrecta")
            }.show()
    }

    private fun home() {
        screen("JMA MONTEZUMA")
        label("PANEL PRINCIPAL", 13f)
        label("Sesión: $username  ·  ${if (role == "ADMIN") "Administrador" else "Vendedor"}", 14f)
        button("＋  NUEVA VENTA") { saleScreen() }
        button("＋  REGISTRAR CLIENTE") { customerScreen() }
        button("CLIENTES  ·  CRÉDITOS Y PERFIL") { customersListScreen() }
        if (role == "ADMIN") {
            label("GESTIÓN DEL NEGOCIO", 13f)
            button("PRODUCTOS  ·  AGREGAR") { adminGate { addProduct() } }
            button("PRODUCTOS  ·  DESCUENTOS AFILIADO") { adminGate { discountsScreen() } }
            button("INVENTARIO  ·  EXISTENCIAS") { adminGate { inventoryScreen() } }
            button("PERSONAL  ·  GESTIONAR VENDEDORES") { adminGate { sellerScreen() } }
            button("VENTAS Y COMPROBANTES") { adminGate { salesScreen() } }
            button("INFORMES  ·  VENTAS POR PERÍODO") { adminGate { reportsScreen() } }
            button("CAJA  ·  CIERRE Y ARQUEO") { adminGate { cashScreen() } }
            label("CONFIGURACIÓN", 13f)
            button("NEGOCIO, RECIBOS Y PLANTILLA") { adminGate { settingsScreen() } }
            button("IMPRESORA BLUETOOTH 58 MM") { adminGate { bluetoothPrinterScreen() } }
            button("DETALLES DEL DISPOSITIVO") {
                screen("Detalles del dispositivo")
                label("JMA Montezuma · Versión 0.7\nAndroid ${Build.VERSION.RELEASE}\nModelo: ${Build.MODEL}")
                button("Volver") { home() }
            }
        }
        button("CERRAR SESIÓN") {
            cart.clear()
            selectedCustomer = null
            selectedCedula = null
            login()
        }
    }

    private fun sellerScreen() {
        screen("Gestión de vendedores")
        label("Registre vendedores con usuario y PIN de 4 dígitos. El teclado numérico se usa para vendedores.")
        button("＋ Registrar vendedor") {
            screen("Registrar vendedor")
            val nameField = field("Nombre y apellido")
            val u = field("Usuario (4 dígitos)", numericOnly = true)
            attachNumericKeypad(u, 4)
            val p = field("Contraseña / PIN (4 dígitos)", numericOnly = true)
            attachNumericKeypad(p, 4)
            button("Guardar vendedor") {
                try {
                    val userCode = u.text.toString().trim()
                    val pin = p.text.toString().trim()
                    require(userCode.length == 4 && pin.length == 4 && nameField.text.isNotBlank())
                    db.createUser(userCode, pin, "SELLER")
                    db.setSetting("seller_name_$userCode", nameField.text.toString().trim())
                    msg("Vendedor creado")
                    sellerScreen()
                } catch (_: Exception) {
                    msg("Verifique nombre y 4 dígitos en usuario y PIN")
                }
            }
            button("Volver") { sellerScreen() }
        }
        db.sellers().forEach { seller ->
            val sellerName = db.setting("seller_name_${seller[1]}", seller[1])
            button("$sellerName (${seller[1]}) · ${if (seller[2] == "1") "ACTIVO" else "INACTIVO"}") {
                val id = seller[0].toLong()
                val actions = arrayOf(
                    if (seller[2] == "1") "Desactivar acceso" else "Activar acceso",
                    "Cambiar PIN (4 dígitos)",
                    "Eliminar vendedor"
                )
                AlertDialog.Builder(this).setTitle(sellerName).setItems(actions) { _, which ->
                    when (which) {
                        0 -> { db.setSellerActive(id, seller[2] != "1"); msg("Acceso actualizado"); sellerScreen() }
                        1 -> {
                            val p = EditText(this).apply {
                                hint = "Nuevo PIN de 4 dígitos"
                                inputType = InputType.TYPE_CLASS_NUMBER
                            }
                            AlertDialog.Builder(this).setTitle("Restablecer PIN").setView(p)
                                .setNegativeButton("Cancelar", null)
                                .setPositiveButton("Guardar") { _, _ ->
                                    try {
                                        val pin = p.text.toString().trim()
                                        require(pin.length == 4)
                                        db.resetSellerPassword(id, pin)
                                        msg("PIN actualizado")
                                    } catch (_: Exception) { msg("El PIN debe tener 4 dígitos") }
                                }.show()
                        }
                        2 -> adminGate {
                            AlertDialog.Builder(this).setTitle("Eliminar $sellerName?")
                                .setMessage("Se eliminará su acceso del sistema.")
                                .setNegativeButton("Cancelar", null)
                                .setPositiveButton("Eliminar") { _, _ ->
                                    db.deleteSeller(id)
                                    msg("Vendedor eliminado")
                                    sellerScreen()
                                }.show()
                        }
                    }
                }.show()
            }
        }
        button("Volver al inicio") { home() }
    }

    private fun addProduct() {
        if (role != "ADMIN") { msg("Solo administrador"); return }
        screen("Agregar producto")
        val n = field("Nombre del producto")
        val p = field("Precio")
        val s = field("Cantidad existente")
        val w = field("Peso neto (texto libre / opcional)")
        val b = field("Código de barras (opcional)")
        productBarcodeField = b
        button("ESCANEAR CÓDIGO CON LA CÁMARA") { startBarcodeScan("PRODUCT") }
        label("También puede conectar un lector Bluetooth tipo teclado.", 12f)
        val t = field("ITBMS % (opcional, 0 si no aplica)")
        val x = field("Descuento afiliado % (0 a 50, opcional)")
        button("Guardar producto") {
            try {
                val weightVal = w.text.toString().replace(Regex("[^0-9.]"), "").ifBlank { "0" }.toDouble()
                db.addProduct(
                    n.text.toString(),
                    p.text.toString().toDouble(),
                    s.text.toString().toDouble(),
                    weightVal,
                    b.text.toString(),
                    t.text.toString().ifBlank { "0" }.toDouble(),
                    x.text.toString().ifBlank { "0" }.toDouble()
                )
                msg("Producto guardado")
                home()
            } catch (_: Exception) {
                msg("Datos inválidos, código repetido o descuento fuera de 0–50%")
            }
        }
        button("Volver") { home() }
    }

    private fun discountsScreen() {
        if (role != "ADMIN") { msg("Solo administrador"); return }
        screen("Descuentos de afiliado (0–50%)")
        db.products().forEach { p ->
            button("${p[1]} | Desc. actual: ${p[6]}%") {
                val id = p[0].toLong()
                val input = EditText(this).apply {
                    hint = "Nuevo % (0 para quitar)"
                    setText(p[6])
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                }
                AlertDialog.Builder(this).setTitle(p[1]).setView(input)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Guardar") { _, _ ->
                        try {
                            val dVal = input.text.toString().toDouble()
                            db.updateProductDiscount(id, dVal)
                            msg("Descuento actualizado")
                            discountsScreen()
                        } catch (_: Exception) { msg("Ingrese un valor entre 0 y 50") }
                    }.show()
            }
        }
        button("Volver") { home() }
    }

    private fun inventoryScreen() {
        screen("Inventario")
        db.products().forEach { p ->
            button("${p[1]} | ${money(p[2].toDouble())} | Stock ${p[3]} | Código ${p[4]}") {
                val id = p[0].toLong()
                val amount = EditText(this).apply {
                    hint = "Cantidad (+ entrada, - salida)"
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                }
                val reason = EditText(this).apply { hint = "Motivo del ajuste" }
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(amount); addView(reason) }
                AlertDialog.Builder(this).setTitle("Ajustar: ${p[1]}").setView(box)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Guardar") { _, _ ->
                        try {
                            db.adjustStock(id, amount.text.toString().toDouble(), reason.text.toString(), username)
                            msg("Inventario actualizado")
                            inventoryScreen()
                        } catch (e: Exception) { msg(e.message ?: "No se pudo ajustar") }
                    }
                    .setNeutralButton("Historial") { _, _ ->
                        val h = db.stockHistory(id).joinToString("\n").ifBlank { "Sin movimientos" }
                        AlertDialog.Builder(this).setTitle("Historial: ${p[1]}").setMessage(h).setPositiveButton("Cerrar", null).show()
                    }.show()
            }
        }
        button("Volver") { home() }
    }

    private fun customerScreen() {
        screen("Registrar cliente")
        val c = field("Cédula / ID personal")
        val n = field("Nombre y apellido")
        val e = field("Correo electrónico (obligatorio)")
        button("Guardar cliente") {
            try {
                db.addCustomer(c.text.toString(), n.text.toString(), e.text.toString())
                msg("Cliente guardado")
                home()
            } catch (_: Exception) {
                msg("Verifique cédula, nombre y correo válido")
            }
        }
        button("Volver") { home() }
    }

    private fun customersListScreen() {
        screen("Clientes y créditos")
        db.customers().forEach { cust ->
            val ced = cust[0]
            val debt = db.customerDebt(ced)
            button("${cust[1]} · $ced · Adeudo: ${money(debt)}") {
                val actions = arrayOf("Ver perfil / abonar crédito", "Actualizar cliente", "Eliminar cliente")
                AlertDialog.Builder(this).setTitle(cust[1]).setItems(actions) { _, which ->
                    when (which) {
                        0 -> customerProfileScreen(ced)
                        1 -> {
                            screen("Actualizar cliente")
                            val cedF = field("Cédula / ID"); cedF.setText(cust[0])
                            val nameF = field("Nombre y apellido"); nameF.setText(cust[1])
                            val mailF = field("Correo electrónico"); mailF.setText(cust[2])
                            button("Guardar cambios") {
                                try {
                                    db.updateCustomer(ced, cedF.text.toString(), nameF.text.toString(), mailF.text.toString())
                                    msg("Cliente actualizado")
                                    customersListScreen()
                                } catch (_: Exception) { msg("Datos inválidos o cédula duplicada") }
                            }
                            button("Volver") { customersListScreen() }
                        }
                        2 -> adminGate {
                            db.deleteCustomer(ced)
                            msg("Cliente eliminado")
                            customersListScreen()
                        }
                    }
                }.show()
            }
        }
        button("Volver al inicio") { home() }
    }

    private fun customerProfileScreen(cedula: String) {
        val cust = db.customer(cedula) ?: run { msg("Cliente no encontrado"); customersListScreen(); return }
        screen("Perfil: ${cust[0]}")
        label("Cédula: ${cust[2]} · Correo: ${cust[1]}")
        val pending = db.pendingCreditItems(cedula)
        val totalDebt = db.customerDebt(cedula)
        label("Adeudo pendiente: ${money(totalDebt)}", 18f)
        if (pending.isEmpty()) {
            label("Sin adeudo pendiente (saldo 0.00 USD).")
        } else {
            val selectedIds = mutableSetOf<Long>()
            pending.forEach { item ->
                val id = item[0].toLong()
                val rem = item[3].toDouble() - item[4].toDouble()
                val cb = CheckBox(this).apply {
                    text = "${item[1]} (${item[2]}) · Pendiente ${money(rem)}"
                    setTextColor(Color.WHITE)
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) selectedIds.add(id) else selectedIds.remove(id)
                    }
                }
                root.addView(cb)
            }
            button("Cancelar seleccionados en EFECTIVO") {
                if (selectedIds.isEmpty()) msg("Seleccione al menos un producto")
                else {
                    val r = db.payCreditItems(cedula, cust[0], cust[1], username, selectedIds.toList(), "EFECTIVO")
                    receiptScreen(r)
                }
            }
            button("Cancelar seleccionados por YAPPY") {
                if (selectedIds.isEmpty()) msg("Seleccione al menos un producto")
                else {
                    val r = db.payCreditItems(cedula, cust[0], cust[1], username, selectedIds.toList(), "YAPPY")
                    receiptScreen(r)
                }
            }
        }
        button("Volver") { customersListScreen() }
    }

    private fun saleScreen() {
        screen("Nueva venta")
        val c = field("Cédula completa del afiliado (opcional)")
        button("Buscar afiliado") {
            val found = db.customer(c.text.toString())
            if (found == null) {
                selectedCustomer = null; selectedCedula = null
                cart.clear()
                msg("Consumidor final (sin descuento ni crédito)")
            } else {
                selectedCustomer = found; selectedCedula = found[2]
                cart.clear()
                msg("Afiliado seleccionado: ${found[0]}")
            }
            saleScreen()
        }
        label(if (selectedCustomer == null) "Cliente: Consumidor final (sin descuento)" else "Afiliado: ${selectedCustomer!![0]} (${selectedCedula})")
        val search = field("Buscar producto por nombre o código de barras")
        search.imeOptions = EditorInfo.IME_ACTION_DONE
        fun lookupAndAdd(): Boolean {
            val code = search.text.toString().trim()
            if (code.isBlank()) return false
            val id = db.findProduct(code)
            if (id == null) msg("Producto no encontrado") else addToCart(id)
            return true
        }
        search.setOnEditorActionListener { _, actionId, _ -> if (actionId == EditorInfo.IME_ACTION_DONE) lookupAndAdd() else false }
        button("ESCANEAR PRODUCTO CON LA CÁMARA") { startBarcodeScan("SALE") }
        button("Buscar y agregar") { lookupAndAdd() }
        label("Productos disponibles", 17f)
        db.products().forEach { p -> button("${p[1]} | ${money(p[2].toDouble())} | Stock ${p[3]}") { addToCart(p[0].toLong()) } }
        label("Carrito", 18f)
        cart.forEachIndexed { i, line -> button("Quitar ${line.name} (${line.qty}) - ${money(line.total)}") { cart.removeAt(i); saleScreen() } }
        val total = cart.sumOf { it.total }
        label("Total: ${money(total)}", 23f)
        button("1. Cobrar en efectivo") { if (cart.isEmpty()) msg("Carrito vacío") else cashScreen(total) }
        button("2. Cobrar por Yappy") { if (cart.isEmpty()) msg("Carrito vacío") else yappyScreen(total) }
        button("3. Crédito de la tienda") {
            if (cart.isEmpty()) msg("Carrito vacío")
            else if (selectedCustomer == null || selectedCedula == null) msg("Crédito denegado: seleccione un cliente afiliado")
            else finishSale("CREDITO", 0.0, 0.0)
        }
        button("Cancelar venta") { cart.clear(); selectedCustomer = null; selectedCedula = null; home() }
    }

    private fun addToCart(id: Long) {
        val isAffiliate = selectedCustomer != null
        val p = db.product(id, isAffiliate) ?: run { msg("Producto no disponible"); return }
        val i = cart.indexOfFirst { it.id == id }
        if (i >= 0) {
            val old = cart[i]
            cart[i] = old.copy(qty = old.qty + 1.0)
        } else cart.add(p)
        saleScreen()
    }

    private fun cashScreen(total: Double) {
        screen("Cobro en efectivo")
        label("Total a cobrar: ${money(total)}", 22f)
        val got = field("Dinero recibido")
        val status = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE) }
        root.addView(status)
        got.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val v = s.toString().toDoubleOrNull()
                status.text = when {
                    v == null -> "Ingrese el importe"
                    v < total -> "Falta ${money(total - v)}"
                    else -> "Cambio: ${money(v - total)}"
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        button("COBRAR") {
            val v = got.text.toString().toDoubleOrNull()
            if (v == null || v < total) msg("El importe recibido debe cubrir el total")
            else finishSale("EFECTIVO", v, v - total)
        }
        button("Volver") { saleScreen() }
    }

    private fun yappyScreen(total: Double) {
        screen("Pago con Yappy")
        label("Total: ${money(total)}", 22f)
        val phone = db.setting("yappy_number", "")
        label(if (phone.isBlank()) "Número Yappy: No configurado" else "Número Yappy: $phone")
        button("Confirmar pago recibido") { finishSale("YAPPY", total, 0.0) }
        button("Volver") { saleScreen() }
    }

    private fun finishSale(method: String, received: Double, change: Double) {
        try {
            val receipt = db.saveSale(
                username, selectedCedula, selectedCustomer?.get(0), selectedCustomer?.get(1),
                cart.toList(), method, received, change
            )
            cart.clear()
            receiptScreen(receipt)
        } catch (e: Exception) { msg(e.message ?: "No se pudo registrar la venta") }
    }

    private fun receiptScreen(r: Receipt) {
        screen("Comprobante interno")
        label(db.setting("business_name", "JMA MONTEZUMA").ifBlank { "JMA MONTEZUMA" }, 21f)
        label("Comprobante: ${r.number} · Fecha: ${r.date} · Vendedor: ${r.seller}")
        label("Cliente: ${r.customer} · Método: ${r.method}")
        r.lines.forEach { line ->
            val taxTxt = if (line.tax > 0.0) " | ITBMS ${line.tax}% (${money(line.taxAmount)})" else ""
            val discTxt = if (r.isAffiliate && line.discount > 0.0) " | Desc. ${line.discount}% (-${money(line.discountAmount)})" else ""
            label("${line.name} x ${line.qty} | ${money(line.total)}$taxTxt$discTxt")
        }
        if (r.isAffiliate && r.savings > 0.0) label("Ahorro afiliado: ${money(r.savings)}", 17f)
        label("Total: ${money(r.total)}", 22f)
        if (r.method == "EFECTIVO") { label("Recibido: ${money(r.received)}"); label("Cambio: ${money(r.change)}") }
        if (r.method == "CREDITO" || r.method.startsWith("ABONO")) label("Saldo pendiente: ${money(r.pendingBalance)}", 17f)
        val file = makePdf(r)
        button("Guardar / compartir PDF") { sharePdf(file, r.email, r, openGmail = false) }
        if (r.email.isNotBlank()) button("Enviar PDF por Gmail") { sharePdf(file, r.email, r, openGmail = true) }
        button("Imprimir por Bluetooth (opcional)") { printReceiptBluetooth(r) }
        button("Volver al inicio") { selectedCustomer = null; selectedCedula = null; home() }
    }

    private fun makePdf(r: Receipt): File {
        val dir = File(filesDir, "receipts").apply { mkdirs() }
        val f = File(dir, "${r.number}.pdf")
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(420, 740, 1).create())
        val paint = Paint().apply { color = Color.BLACK; textSize = 13f; isAntiAlias = true }
        var y = 38
        fun line(s: String, size: Float = 13f) { paint.textSize = size; page.canvas.drawText(s, 20f, y.toFloat(), paint); y += 22 }
        line(db.setting("business_name", "JMA MONTEZUMA").ifBlank { "JMA MONTEZUMA" }, 18f)
        line("Comprobante: ${r.number} | Fecha: ${r.date}")
        line("Cliente: ${r.customer} | Método: ${r.method}")
        line("------------------------------------------------")
        r.lines.forEach { l ->
            line("${l.name} x${l.qty} -> ${money(l.total)}")
            if (l.tax > 0.0) line("  ITBMS ${l.tax}%: ${money(l.taxAmount)}", 11f)
            if (r.isAffiliate && l.discount > 0.0) line("  Desc. afiliado ${l.discount}%: -${money(l.discountAmount)}", 11f)
        }
        line("------------------------------------------------")
        if (r.isAffiliate && r.savings > 0.0) line("Ahorrado por afiliado: ${money(r.savings)}", 14f)
        line("TOTAL: ${money(r.total)}", 17f)
        if (r.method == "CREDITO" || r.method.startsWith("ABONO")) line("Saldo pendiente: ${money(r.pendingBalance)}", 14f)
        line(db.setting("receipt_footer", "Gracias por su compra"))
        pdf.finishPage(page)
        FileOutputStream(f).use { pdf.writeTo(it) }
        pdf.close()
        return f
    }

    private fun sharePdf(file: File, email: String, r: Receipt, openGmail: Boolean) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val template = db.setting("sms_email_template", "Hola {cliente}, adjuntamos su comprobante {numero} por {total}.")
            .replace("{cliente}", r.customer)
            .replace("{numero}", r.number)
            .replace("{total}", money(r.total))
            .replace("{saldo}", money(r.pendingBalance))
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Comprobante ${r.number} · JMA Montezuma")
            putExtra(Intent.EXTRA_TEXT, template)
            if (email.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (openGmail && email.isNotBlank()) intent.setPackage("com.google.android.gm")
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            intent.setPackage(null)
            startActivity(Intent.createChooser(intent, "Compartir comprobante"))
        }
    }

    private fun bluetoothPrinterScreen() {
        screen("Impresora Bluetooth 58 mm")
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            label("Este dispositivo no reporta Bluetooth.")
        } else {
            label("Estado Bluetooth: ${if (adapter.isEnabled) "Activado" else "Apagado"}")
            button("Activar / Ajustes Bluetooth") {
                try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
                catch (_: Exception) { msg("Abra Ajustes de Bluetooth") }
            }
            try {
                val bonded = adapter.bondedDevices?.toList().orEmpty()
                if (bonded.isEmpty()) label("No hay impresoras emparejadas.")
                bonded.forEach { dev ->
                    button("${dev.name ?: "Dispositivo"} (${dev.address})") {
                        db.setSetting("bt_printer_address", dev.address)
                        msg("Impresora guardada: ${dev.name ?: dev.address}")
                    }
                }
            } catch (_: SecurityException) {
                label("Conceda permiso de dispositivos cercanos/Bluetooth en Ajustes.")
            }
        }
        button("Volver") { home() }
    }

    private fun printReceiptBluetooth(r: Receipt) {
        val addr = db.setting("bt_printer_address", "")
        if (addr.isBlank()) {
            msg("No hay impresora Bluetooth configurada (opcional)")
            return
        }
        msg("Listo para enviar comprobante ${r.number} a $addr")
    }

    private fun startBarcodeScan(purpose: String) {
        scanPurpose = purpose
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), reqCameraCode)
            return
        }
        launchZxScanner()
    }

    private fun launchZxScanner() {
        try {
            val integrator = com.google.zxing.integration.android.IntentIntegrator(this)
            integrator.setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.ALL_CODE_TYPES)
            integrator.setPrompt("JMA Montezuma · Enfoque el código de barras")
            integrator.setBeepEnabled(true)
            integrator.setOrientationLocked(false)
            integrator.initiateScan()
        } catch (e: Exception) {
            msg("No se pudo abrir la cámara: ${e.message ?: "revise los permisos"}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqCameraCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchZxScanner()
            } else {
                msg("Permiso de cámara denegado. Actívelo en Ajustes de la app.")
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result = com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            val code = result.contents
            if (code.isNullOrBlank()) {
                msg("Escaneo cancelado")
            } else if (scanPurpose == "PRODUCT") {
                productBarcodeField?.setText(code)
                msg("Código leído: $code")
            } else if (scanPurpose == "SALE") {
                val id = db.findProduct(code)
                if (id == null) msg("No existe un producto con el código $code") else addToCart(id)
            }
            scanPurpose = ""
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun salesScreen() {
        screen("Ventas y comprobantes")
        db.saleRecords().forEach { sale ->
            button("${sale[1]} | ${sale[2]} | ${sale[3]} | ${money(sale[4].toDouble())} | ${sale[5]} | ${sale[6]}") {
                if (sale[6] != "OK") { msg("Estado: ${sale[6]}"); return@button }
                val actions = arrayOf("Anular venta completa", "Registrar devolución completa")
                AlertDialog.Builder(this).setTitle("Venta ${sale[1]}").setItems(actions) { _, which ->
                    val action = if (which == 0) "ANULADA" else "DEVUELTA"
                    val reason = EditText(this).apply { hint = "Motivo obligatorio" }
                    AlertDialog.Builder(this).setTitle(action).setView(reason)
                        .setNegativeButton("Cancelar", null)
                        .setPositiveButton("Continuar") { _, _ ->
                            adminGate {
                                try {
                                    db.reverseSale(sale[0].toLong(), action, reason.text.toString(), username)
                                    msg("Operación registrada")
                                    salesScreen()
                                } catch (e: Exception) { msg(e.message ?: "Error al revertir") }
                            }
                        }.show()
                }.show()
            }
        }
        button("Volver") { home() }
    }

    private fun reportsScreen() {
        screen("Informes de ventas")
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val from = field("Desde (AAAA-MM-DD)"); from.setText(today)
        val to = field("Hasta (AAAA-MM-DD)"); to.setText(today)
        val output = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE); setPadding(0, dp(12), 0, dp(12)) }
        root.addView(output)
        button("GENERAR INFORME") {
            try { output.text = db.reportForDates(from.text.toString().trim(), to.text.toString().trim()) }
            catch (e: Exception) { msg(e.message ?: "Revise las fechas") }
        }
        button("Resumen general") { output.text = db.report() }
        button("Volver al inicio") { home() }
    }

    private fun cashScreen() {
        screen("Caja · cierre y arqueo")
        val expected = db.cashExpected()
        label("Efectivo esperado desde el último cierre: ${money(expected)}", 20f)
        val counted = field("Efectivo contado")
        val note = field("Observaciones (opcional)")
        button("GUARDAR CIERRE DE CAJA") {
            try {
                val res = db.saveCashClosing(username, counted.text.toString().toDouble(), note.text.toString())
                AlertDialog.Builder(this).setTitle("Cierre de caja").setMessage(res).setPositiveButton("Aceptar") { _, _ -> cashScreen() }.show()
            } catch (e: Exception) { msg(e.message ?: "No se pudo guardar") }
        }
        button("Historial de cierres") {
            val h = db.cashClosingHistory().joinToString("\n\n").ifBlank { "Sin cierres" }
            AlertDialog.Builder(this).setTitle("Historial").setMessage(h).setPositiveButton("Cerrar", null).show()
        }
        button("Volver al inicio") { home() }
    }

    private fun settingsScreen() {
        screen("Configuración del negocio y recibos")
        val business = field("Nombre comercial"); business.setText(db.setting("business_name"))
        val owner = field("Propietario"); owner.setText(db.setting("business_owner"))
        val address = field("Dirección"); address.setText(db.setting("business_address"))
        val phone = field("Teléfono"); phone.setText(db.setting("business_phone"))
        val email = field("Correo del negocio"); email.setText(db.setting("business_email"))
        val y = field("Número Yappy (opcional)"); y.setText(db.setting("yappy_number"))
        val footer = field("Mensaje al pie del recibo"); footer.setText(db.setting("receipt_footer", "Gracias por su compra"))
        val currency = field("Símbolo de moneda"); currency.setText(db.setting("currency_symbol", "$"))
        val template = field("Plantilla SMS / cuerpo de correo")
        template.setText(db.setting("sms_email_template", "Hola {cliente}, adjuntamos su comprobante {numero} por {total}."))
        button("GUARDAR CONFIGURACIÓN") {
            db.setSetting("business_name", business.text.toString())
            db.setSetting("business_owner", owner.text.toString())
            db.setSetting("business_address", address.text.toString())
            db.setSetting("business_phone", phone.text.toString())
            db.setSetting("business_email", email.text.toString())
            db.setSetting("yappy_number", y.text.toString())
            db.setSetting("receipt_footer", footer.text.toString())
            db.setSetting("currency_symbol", currency.text.toString().ifBlank { "$" })
            db.setSetting("sms_email_template", template.text.toString())
            msg("Configuración guardada")
        }
        button("Volver al inicio") { home() }
    }
}
