package com.jma.montezuma.pos

import android.app.*
import android.os.Bundle
import android.content.*
import android.database.sqlite.*
import android.content.ContentValues
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.text.SimpleDateFormat
import java.util.*

private data class CartLine(val id: Long, val name: String, val qty: Double, val price: Double, val tax: Double, val discount: Double) {
    val subtotal get() = qty * price * (1.0 - discount / 100.0)
    val taxAmount get() = subtotal * tax / 100.0
    val total get() = subtotal + taxAmount
}
private data class Receipt(val id: Long, val number: String, val seller: String, val customer: String, val email: String,
                           val method: String, val total: Double, val received: Double, val change: Double, val date: String,
                           val lines: List<CartLine>)

class PosDb(a: Activity) : SQLiteOpenHelper(a, "jma_montezuma.db", null, 6) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, salt TEXT NOT NULL, password TEXT NOT NULL, role TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)")
        d.execSQL("CREATE TABLE products(id INTEGER PRIMARY KEY, name TEXT NOT NULL, price REAL NOT NULL, stock REAL NOT NULL, weight REAL DEFAULT 0, barcode TEXT UNIQUE, tax REAL DEFAULT 0, discount REAL DEFAULT 0, active INTEGER DEFAULT 1)")
        d.execSQL("CREATE TABLE customers(id INTEGER PRIMARY KEY, cedula TEXT UNIQUE NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sales(id INTEGER PRIMARY KEY AUTOINCREMENT, number TEXT UNIQUE NOT NULL, seller TEXT NOT NULL, customer TEXT, email TEXT, total REAL NOT NULL, method TEXT NOT NULL, received REAL NOT NULL, change REAL NOT NULL, date TEXT NOT NULL, status TEXT DEFAULT 'OK')")
        d.execSQL("CREATE TABLE sale_items(id INTEGER PRIMARY KEY, sale_id INTEGER NOT NULL, product_id INTEGER, name TEXT NOT NULL, qty REAL NOT NULL, price REAL NOT NULL, tax REAL NOT NULL, discount REAL NOT NULL, line_total REAL NOT NULL)")
        d.execSQL("CREATE TABLE settings(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        d.execSQL("CREATE TABLE stock_movements(id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INTEGER NOT NULL, product_name TEXT NOT NULL, delta REAL NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
        d.execSQL("CREATE TABLE sale_events(id INTEGER PRIMARY KEY AUTOINCREMENT, sale_id INTEGER NOT NULL, action TEXT NOT NULL, reason TEXT NOT NULL, actor TEXT NOT NULL, date TEXT NOT NULL)")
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
    }
    private fun hash(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
    }
    fun countUsers() = readableDatabase.rawQuery("SELECT COUNT(*) FROM users", null).use { it.moveToFirst(); it.getInt(0) }
    fun createUser(u: String, p: String, role: String) {
        require(u.isNotBlank() && p.length >= 6)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.insertOrThrow("users", null, ContentValues().apply {
            put("username", u.trim()); put("salt", salt.joinToString("") { "%02x".format(it) }); put("password", hash(p, salt)); put("role", role)
        })
    }
    private fun fromHex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun legacyHash(p: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(p.toByteArray()).joinToString("") { "%02x".format(it) }
    fun role(u: String, p: String): String? {
        val row = readableDatabase.rawQuery("SELECT id,salt,password,role,active FROM users WHERE username=?", arrayOf(u)).use {
            if (!it.moveToFirst()) null else arrayOf(it.getLong(0).toString(), it.getString(1), it.getString(2), it.getString(3), it.getInt(4).toString())
        } ?: return null
        if (row[4] != "1") return null
        val valid = if (row[1] == null) legacyHash(p) == row[2]
                    else hash(p, fromHex(row[1]!!)) == row[2]
        if (!valid) return null
        if (row[1] == null) {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            writableDatabase.update("users", ContentValues().apply {
                put("salt", salt.joinToString("") { b -> "%02x".format(b) }); put("password", hash(p, salt))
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
    fun setSellerActive(id: Long, active: Boolean) { writableDatabase.execSQL("UPDATE users SET active=? WHERE id=? AND role='SELLER'", arrayOf(if(active) 1 else 0, id)) }
    fun resetSellerPassword(id: Long, password: String) {
        require(password.length >= 6)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writableDatabase.update("users", ContentValues().apply { put("salt", salt.joinToString("") { b -> "%02x".format(b) }); put("password", hash(password, salt)) }, "id=? AND role='SELLER'", arrayOf(id.toString()))
    }
    fun deleteSeller(id: Long) { writableDatabase.delete("users", "id=? AND role='SELLER'", arrayOf(id.toString())) }
    fun addProduct(n:String,p:Double,s:Double,w:Double,b:String,t:Double,x:Double) {
        require(n.isNotBlank() && p >= 0 && s >= 0 && w >= 0 && t in 0.0..100.0 && x in 0.0..50.0)
        writableDatabase.insertOrThrow("products", null, ContentValues().apply {
            put("name",n.trim()); put("price",p); put("stock",s); put("weight",w); if (b.isBlank()) putNull("barcode") else put("barcode",b.trim()); put("tax",t); put("discount",x)
        })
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
                put("product_id", id); put("product_name", row.first); put("delta", delta)
                put("reason", reason.trim()); put("actor", actor)
                put("date", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
            })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }
    fun stockHistory(id: Long): List<String> = readableDatabase.rawQuery(
        "SELECT date,delta,reason,actor FROM stock_movements WHERE product_id=? ORDER BY id DESC LIMIT 30",
        arrayOf(id.toString())
    ).use { c -> buildList {
        while (c.moveToNext()) add("${c.getString(0)} | ${if (c.getDouble(1) > 0) "+" else ""}${c.getDouble(1)} | ${c.getString(2)} | ${c.getString(3)}")
    } }
    fun products(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,name,price,stock,barcode,tax,discount FROM products WHERE active=1 ORDER BY name",null).use { c ->
        buildList { while(c.moveToNext()) add(Array(7){i->c.getString(i) ?: ""}) }
    }
    fun product(id:Long): CartLine? = readableDatabase.rawQuery("SELECT id,name,price,tax,discount FROM products WHERE id=? AND active=1", arrayOf(id.toString())).use {
        if(!it.moveToFirst()) null else CartLine(it.getLong(0),it.getString(1),1.0,it.getDouble(2),it.getDouble(3),it.getDouble(4))
    }
    fun findProduct(q:String): Long? = readableDatabase.rawQuery("SELECT id FROM products WHERE active=1 AND (barcode=? OR name LIKE ?) LIMIT 1", arrayOf(q,"%$q%")).use { if(it.moveToFirst()) it.getLong(0) else null }
    fun addCustomer(c:String,n:String,e:String) {
        require(c.isNotBlank() && n.isNotBlank() && e.contains("@"))
        writableDatabase.insertOrThrow("customers",null,ContentValues().apply{put("cedula",c.trim());put("name",n.trim());put("email",e.trim())})
    }
    fun customer(c:String): Array<String>? = readableDatabase.rawQuery("SELECT name,email FROM customers WHERE cedula=?",arrayOf(c.trim())).use { if(it.moveToFirst()) arrayOf(it.getString(0),it.getString(1)) else null }
    fun saveSale(seller:String, customer:String?, email:String?, cart:List<CartLine>, method:String, received:Double, change:Double): Receipt {
        val d=writableDatabase; d.beginTransaction()
        try {
            for(line in cart) {
                val stock = d.rawQuery("SELECT stock FROM products WHERE id=?",arrayOf(line.id.toString())).use { if(it.moveToFirst()) it.getDouble(0) else -1.0 }
                require(stock >= line.qty) { "Existencia insuficiente: ${line.name}" }
            }
            val total=cart.sumOf{it.total}
            val date=System.currentTimeMillis()
            val number="JMA-${SimpleDateFormat("yyyyMMdd",Locale.US).format(Date(date))}-${(d.rawQuery("SELECT COUNT(*) FROM sales WHERE date LIKE ?", arrayOf(SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date(date))+"%")).use{it.moveToFirst();it.getInt(0)}+1).toString().padStart(4,'0')}"
            val id=d.insertOrThrow("sales",null,ContentValues().apply{
                put("number",number);put("seller",seller);put("customer",customer);put("email",email);put("total",total);put("method",method);put("received",received);put("change",change)
                put("date",SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault()).format(Date(date)))
            })
            cart.forEach { line ->
                d.insertOrThrow("sale_items",null,ContentValues().apply{put("sale_id",id);put("product_id",line.id);put("name",line.name);put("qty",line.qty);put("price",line.price);put("tax",line.tax);put("discount",line.discount);put("line_total",line.total)})
                d.execSQL("UPDATE products SET stock=stock-? WHERE id=?",arrayOf(line.qty,line.id))
            }
            d.setTransactionSuccessful()
            return Receipt(id,number,seller,customer ?: "Consumidor final",email ?: "",method,total,received,change,SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault()).format(Date(date)),cart.toList())
        } finally { d.endTransaction() }
    }
    fun receiptRows(): List<String> = readableDatabase.rawQuery("SELECT number,date,seller,total,method,status FROM sales ORDER BY id DESC LIMIT 100",null).use { c ->
        buildList { while(c.moveToNext()) add("${c.getString(0)} | ${c.getString(1)} | ${c.getString(2)} | ${money(c.getDouble(3))} | ${c.getString(4)} | ${c.getString(5)}") }
    }
    fun saleRecords(): List<Array<String>> = readableDatabase.rawQuery("SELECT id,number,date,seller,total,method,status FROM sales ORDER BY id DESC LIMIT 100",null).use { c ->
        buildList { while(c.moveToNext()) add(Array(7){i->c.getString(i) ?: ""}) }
    }
    fun reverseSale(id:Long, action:String, reason:String, actor:String) {
        require(action=="ANULADA" || action=="DEVUELTA")
        require(reason.isNotBlank()) { "Indique el motivo" }
        val d=writableDatabase; d.beginTransaction()
        try {
            val status=d.rawQuery("SELECT status FROM sales WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) it.getString(0) else null }
            require(status=="OK") { "Esta venta ya fue anulada o devuelta" }
            val items=d.rawQuery("SELECT product_id,name,qty FROM sale_items WHERE sale_id=?",arrayOf(id.toString())).use { c ->
                buildList { while(c.moveToNext()) add(Triple(if(c.isNull(0)) -1L else c.getLong(0),c.getString(1),c.getDouble(2))) }
            }
            val date=SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault()).format(Date())
            items.forEach { item ->
                if(item.first>0) {
                    d.execSQL("UPDATE products SET stock=stock+? WHERE id=?",arrayOf(item.third,item.first))
                    d.insert("stock_movements",null,ContentValues().apply { put("product_id",item.first);put("product_name",item.second);put("delta",item.third);put("reason", "$action: $reason");put("actor",actor);put("date",date) })
                }
            }
            d.execSQL("UPDATE sales SET status=? WHERE id=?",arrayOf(action,id))
            d.insertOrThrow("sale_events",null,ContentValues().apply { put("sale_id",id);put("action",action);put("reason",reason.trim());put("actor",actor);put("date",date) })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }
    fun setting(k:String, default:String="") = readableDatabase.rawQuery("SELECT v FROM settings WHERE k=?",arrayOf(k)).use{if(it.moveToFirst())it.getString(0) else default}
    fun setSetting(k:String,v:String){writableDatabase.insertWithOnConflict("settings",null,ContentValues().apply{put("k",k);put("v",v)},SQLiteDatabase.CONFLICT_REPLACE)}
    fun report(): String = readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK'",null).use{it.moveToFirst();"Ventas registradas: ${it.getInt(0)}\nTotal vendido: ${money(it.getDouble(1))}"}
    fun reportForDates(from:String, to:String): String {
        require(from.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && to.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        require(from <= to) { "La fecha inicial no puede ser posterior a la final" }
        val start="$from 00:00:00"; val end="$to 23:59:59"
        val d=readableDatabase
        val totals=d.rawQuery("SELECT COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ?",arrayOf(start,end)).use{it.moveToFirst();Pair(it.getInt(0),it.getDouble(1))}
        val methods=d.rawQuery("SELECT method,COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ? GROUP BY method ORDER BY method",arrayOf(start,end)).use{c->buildList{while(c.moveToNext())add("${c.getString(0)}: ${c.getInt(1)} ventas · ${money(c.getDouble(2))}")}}
        val sellers=d.rawQuery("SELECT seller,COUNT(*),COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND date BETWEEN ? AND ? GROUP BY seller ORDER BY seller",arrayOf(start,end)).use{c->buildList{while(c.moveToNext())add("${c.getString(0)}: ${c.getInt(1)} ventas · ${money(c.getDouble(2))}")}}
        return "PERÍODO: $from al $to\nVentas válidas: ${totals.first}\nTotal vendido: ${money(totals.second)}\n\nPOR MÉTODO\n${methods.joinToString("\n").ifBlank{"Sin ventas"}}\n\nPOR VENDEDOR\n${sellers.joinToString("\n").ifBlank{"Sin ventas"}}"
    }
    fun cashExpected(): Double {
        val last=readableDatabase.rawQuery("SELECT date FROM cash_closings ORDER BY id DESC LIMIT 1",null).use{if(it.moveToFirst())it.getString(0) else ""}
        return readableDatabase.rawQuery("SELECT COALESCE(SUM(total),0) FROM sales WHERE status='OK' AND method='EFECTIVO' AND date>?",arrayOf(last)).use{it.moveToFirst();it.getDouble(0)}
    }
    fun saveCashClosing(actor:String, counted:Double, note:String): String {
        require(counted>=0) { "El efectivo contado no puede ser negativo" }
        val expected=cashExpected(); val diff=counted-expected
        val date=SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault()).format(Date())
        writableDatabase.insertOrThrow("cash_closings",null,ContentValues().apply{put("actor",actor);put("date",date);put("expected",expected);put("counted",counted);put("difference",diff);put("note",note.trim())})
        return "Cierre guardado\nFecha: $date\nEfectivo esperado: ${money(expected)}\nEfectivo contado: ${money(counted)}\nDiferencia: ${money(diff)}"
    }
    fun cashClosingHistory(): List<String> = readableDatabase.rawQuery("SELECT date,actor,expected,counted,difference FROM cash_closings ORDER BY id DESC LIMIT 30",null).use{c->buildList{while(c.moveToNext())add("${c.getString(0)} · ${c.getString(1)}\nEsperado ${money(c.getDouble(2))} · Contado ${money(c.getDouble(3))} · Diferencia ${money(c.getDouble(4))}")}}
}
private fun money(v:Double) = "$" + String.format(Locale.US,"%.2f",v)

class MainActivity : Activity() {
    private lateinit var db:PosDb
    private lateinit var root:LinearLayout
    private val blue = Color.rgb(0, 153, 255)
    private val ink = Color.rgb(8, 12, 20)
    private val panel = Color.rgb(20, 28, 42)
    private var username=""
    private var role=""
    private val cart= mutableListOf<CartLine>()
    private var selectedCustomer: Array<String>?=null
    private var selectedCedula:String?=null
    private var scanPurpose:String=""
    private var productBarcodeField:EditText?=null

    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);db=PosDb(this);if(db.countUsers()==0)firstAdmin() else login()}
    private fun screen(title:String){
        root=LinearLayout(this).apply{orientation=1;setPadding(22,18,22,26);setBackgroundColor(ink)}
        val sc=ScrollView(this);sc.addView(root);setContentView(sc)
        root.addView(TextView(this).apply{text=title;textSize=23f;setTextColor(Color.WHITE);setTypeface(null,1);setPadding(0,10,0,18)})
    }
    private fun field(h:String,secret:Boolean=false):EditText {
        val e=EditText(this).apply{hint=h;textSize=16f;setSingleLine(true);setTextColor(Color.WHITE);setHintTextColor(Color.LTGRAY);setPadding(14,10,14,10);setBackgroundColor(panel)}
        if(secret)e.inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        root.addView(e);return e
    }
    private fun label(t:String,size:Float=15f){root.addView(TextView(this).apply{text=t;textSize=size;setTextColor(Color.rgb(220,230,242));setPadding(0,8,0,8)})}
    private fun button(t:String,action:()->Unit){root.addView(Button(this).apply{text=t;isAllCaps=false;textSize=15f;setTextColor(Color.WHITE);backgroundTintList=android.content.res.ColorStateList.valueOf(blue);setPadding(12,8,12,8);layoutParams=LinearLayout.LayoutParams(-1,-2).apply{topMargin=6;bottomMargin=6};setOnClickListener{action()}})}
    private fun msg(t:String){Toast.makeText(this,t,Toast.LENGTH_LONG).show()}
    private fun firstAdmin(){
        screen("JMA\nMontezuma\nConfigurar administrador")
        val u=field("Usuario administrador");val p=field("Contraseña (mínimo 6 caracteres)",true)
        button("Crear administrador"){try{db.createUser(u.text.toString(),p.text.toString(),"ADMIN");msg("Administrador creado");login()}catch(e:Exception){msg("Revise el usuario y la contraseña (mínimo 6 caracteres)")}}
    }
    private fun login(){
        screen(" ")
        val logo = ImageView(this).apply {
            setImageBitmap(assets.open("jma_montezuma_logo.png").use { android.graphics.BitmapFactory.decodeStream(it) })
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(-1, dp(250)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
            contentDescription = "JMA Montezuma"
        }
        root.addView(logo)
        label("Acceso seguro al negocio",16f)
        val u=field("Usuario");val p=field("Contraseña",true)
        button("INICIAR SESIÓN"){val r=db.role(u.text.toString(),p.text.toString());if(r==null)msg("Usuario o contraseña incorrectos")else{username=u.text.toString();role=r;home()}}
    }
    private fun dp(value:Int):Int = (value * resources.displayMetrics.density).toInt()
    private fun adminGate(next:()->Unit){
        val p=EditText(this).apply{hint="Contraseña del administrador";inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD}
        AlertDialog.Builder(this).setTitle("Autorización administrativa").setView(p).setNegativeButton("Cancelar",null).setPositiveButton("Autorizar"){_,_->if(db.isAdminPassword(p.text.toString()))next()else msg("Contraseña administrativa incorrecta")}.show()
    }
    private fun home(){
        screen("JMA  MONTEZUMA")
        label("PANEL PRINCIPAL",13f)
        label("Sesión: $username  ·  ${if(role=="ADMIN")"Administrador" else "Vendedor"}",14f)
        button("＋  NUEVA VENTA"){saleScreen()}
        button("＋  REGISTRAR CLIENTE"){customerScreen()}
        if(role=="ADMIN"){
            label("GESTIÓN DEL NEGOCIO",13f)
            button("PRODUCTOS  ·  AGREGAR"){adminGate{addProduct()}}
            button("INVENTARIO  ·  EXISTENCIAS"){adminGate{inventoryScreen()}}
            button("PERSONAL  ·  GESTIONAR VENDEDORES"){adminGate{sellerScreen()}}
            button("VENTAS Y COMPROBANTES"){adminGate{salesScreen()}}
            button("INFORMES  ·  VENTAS POR PERÍODO"){adminGate{reportsScreen()}}
            button("CAJA  ·  CIERRE Y ARQUEO"){adminGate{cashScreen()}}
            label("CONFIGURACIÓN",13f)
            button("NEGOCIO, RECIBOS Y YAPPY"){adminGate{settingsScreen()}}
            button("IMPRESORA BLUETOOTH 58 MM"){adminGate{screen("Impresora");label("Configuración preparada para una impresora térmica Bluetooth de 58 mm. La conexión e impresión se implementarán al disponer del equipo.");button("Volver"){home()}}}
            button("DETALLES DEL DISPOSITIVO"){screen("Detalles del dispositivo");label("JMA Montezuma · Versión 0.6\nAndroid ${android.os.Build.VERSION.RELEASE}\nModelo: ${android.os.Build.MODEL}");button("Volver"){home()}}
        }
        button("CERRAR SESIÓN"){cart.clear();selectedCustomer=null;selectedCedula=null;login()}
    }
    private fun sellerScreen(){
        screen("Gestión de vendedores")
        label("Registre vendedores y administre su acceso. Al eliminar una cuenta se conserva el nombre en el historial de ventas.")
        button("＋ Registrar vendedor") {
            screen("Registrar vendedor"); val u=field("Usuario del vendedor"); val p=field("Contraseña (mínimo 6 caracteres)",true)
            button("Guardar vendedor"){try{db.createUser(u.text.toString(),p.text.toString(),"SELLER");msg("Vendedor creado");sellerScreen()}catch(e:Exception){msg("No se pudo crear. Verifique datos o usuario duplicado.")}}
            button("Volver"){sellerScreen()}
        }
        db.sellers().forEach { seller ->
            button("${seller[1]} · ${if(seller[2]=="1")"ACTIVO" else "INACTIVO"}") {
                val id=seller[0].toLong()
                val actions=arrayOf(if(seller[2]=="1")"Desactivar acceso" else "Activar acceso", "Cambiar contraseña", "Eliminar vendedor")
                AlertDialog.Builder(this).setTitle(seller[1]).setItems(actions){_,which->when(which){
                    0->{db.setSellerActive(id,seller[2]!="1");msg("Acceso actualizado");sellerScreen()}
                    1->{val p=EditText(this).apply{hint="Nueva contraseña (mínimo 6 caracteres)";inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD};AlertDialog.Builder(this).setTitle("Restablecer contraseña").setView(p).setNegativeButton("Cancelar",null).setPositiveButton("Guardar"){_,_->try{db.resetSellerPassword(id,p.text.toString());msg("Contraseña actualizada")}catch(e:Exception){msg("La contraseña debe tener al menos 6 caracteres")}}.show()}
                    2->{adminGate{AlertDialog.Builder(this).setTitle("Eliminar ${seller[1]}?").setMessage("Se eliminará su acceso. Las ventas históricas conservarán el nombre del vendedor.").setNegativeButton("Cancelar",null).setPositiveButton("Eliminar"){_,_->db.deleteSeller(id);msg("Vendedor eliminado");sellerScreen()}.show()}}
                }}.show()
            }
        }
        button("Volver al inicio"){home()}
    }
    private fun addProduct(){
        screen("Agregar producto")
        val n=field("Nombre del producto");val p=field("Precio");val s=field("Existencia inicial");val w=field("Peso neto kg (opcional)");val b=field("Código de barras (opcional)");productBarcodeField=b
        button("ESCANEAR CÓDIGO CON LA CÁMARA"){startBarcodeScan("PRODUCT")}
        label("También puede conectar un lector Bluetooth: funciona como teclado y escribe el código en este campo.",12f)
        val t=field("ITBMS % (0 si no aplica)");val x=field("Descuento % (0 a 50)")
        button("Guardar producto"){try{db.addProduct(n.text.toString(),p.text.toString().toDouble(),s.text.toString().toDouble(),w.text.toString().ifBlank{"0"}.toDouble(),b.text.toString(),t.text.toString().ifBlank{"0"}.toDouble(),x.text.toString().ifBlank{"0"}.toDouble());msg("Producto guardado");home()}catch(e:Exception){msg("Datos inválidos, código repetido o descuento fuera de 0–50%.")}}
        button("Volver"){home()}
    }
    private fun inventoryScreen(){
        screen("Inventario")
        label("Seleccione un producto para ajustar existencias. Cada movimiento queda registrado.")
        db.products().forEach { p ->
            button("${p[1]} | ${money(p[2].toDouble())} | Stock ${p[3]} | Código ${p[4]}") {
                val id = p[0].toLong()
                val amount = EditText(this).apply { hint = "Cantidad (+ entrada, - salida)"; inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED }
                val reason = EditText(this).apply { hint = "Motivo del ajuste" }
                val panel = LinearLayout(this).apply { orientation = 1; addView(amount); addView(reason) }
                AlertDialog.Builder(this).setTitle("Ajustar: ${p[1]}").setView(panel)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Guardar") { _, _ ->
                        try {
                            val delta = amount.text.toString().toDouble()
                            db.adjustStock(id, delta, reason.text.toString(), username)
                            msg("Inventario actualizado y movimiento registrado")
                            inventoryScreen()
                        } catch (e: Exception) { msg(e.message ?: "No se pudo ajustar el inventario") }
                    }.setNeutralButton("Historial") { _, _ ->
                        val history = db.stockHistory(id).joinToString("\n").ifBlank { "Sin movimientos manuales registrados" }
                        AlertDialog.Builder(this).setTitle("Historial: ${p[1]}").setMessage(history).setPositiveButton("Cerrar", null).show()
                    }.show()
            }
        }
        button("Volver"){home()}
    }
    private fun customerScreen(){
        screen("Registrar cliente");val c=field("Cédula / ID personal");val n=field("Nombre y apellido");val e=field("Correo electrónico")
        button("Guardar cliente"){try{db.addCustomer(c.text.toString(),n.text.toString(),e.text.toString());msg("Cliente guardado");home()}catch(x:Exception){msg("Verifique cédula, nombre y correo; la cédula no debe repetirse.")}}
        button("Volver"){home()}
    }
    private fun saleScreen(){
        screen("Nueva venta")
        val c=field("Cédula del cliente (opcional)")
        button("Buscar cliente"){val found=db.customer(c.text.toString());if(found==null){selectedCustomer=null;selectedCedula=null;msg("Cliente no encontrado")}else{selectedCustomer=found;selectedCedula=c.text.toString();msg("Cliente: ${found[0]}")}}
        label(if(selectedCustomer==null)"Cliente: Consumidor final" else "Cliente: ${selectedCustomer!![0]}")
        val search=field("Buscar producto por nombre o código de barras")
        search.imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        fun lookupAndAdd():Boolean { val code=search.text.toString().trim(); if(code.isBlank())return false; val id=db.findProduct(code); if(id==null)msg("Producto no encontrado")else addToCart(id); return true }
        search.setOnEditorActionListener { _, actionId, _ ->
            if(actionId==android.view.inputmethod.EditorInfo.IME_ACTION_DONE) lookupAndAdd() else false
        }
        search.setOnKeyListener { _, keyCode, event ->
            if(keyCode==android.view.KeyEvent.KEYCODE_ENTER && event.action==android.view.KeyEvent.ACTION_UP) lookupAndAdd() else false
        }
        button("ESCANEAR PRODUCTO CON LA CÁMARA"){startBarcodeScan("SALE")}
        label("Lector Bluetooth: conecte el lector, escanee para escribir el código aquí y pulse Buscar y agregar.",12f)
        button("Buscar y agregar"){val id=db.findProduct(search.text.toString());if(id==null)msg("Producto no encontrado")else addToCart(id)}
        label("Productos disponibles",17f)
        db.products().forEach{p->button("${p[1]} | ${money(p[2].toDouble())} | Stock ${p[3]}"){addToCart(p[0].toLong())}}
        label("Carrito",18f)
        cart.forEachIndexed{i,line->button("Quitar ${line.name} (${line.qty}) - ${money(line.total)}"){cart.removeAt(i);saleScreen()}}
        val total=cart.sumOf{it.total}
        label("Total: ${money(total)}",23f)
        button("Cobrar en efectivo"){if(cart.isEmpty())msg("Carrito vacío")else cashScreen(total)}
        button("Cobrar por Yappy"){if(cart.isEmpty())msg("Carrito vacío")else yappyScreen(total)}
        button("Cancelar venta"){cart.clear();selectedCustomer=null;selectedCedula=null;home()}
    }
    private fun addToCart(id:Long){
        val p=db.product(id)?:run{msg("Producto no disponible");return}
        val i=cart.indexOfFirst{it.id==id}
        if(i>=0){val old=cart[i];cart[i]=old.copy(qty=old.qty+1)}else cart.add(p)
        saleScreen()
    }
    private fun cashScreen(total:Double){
        screen("Cobro en efectivo");label("Total a cobrar: ${money(total)}",22f)
        val got=field("Dinero recibido")
        val status=TextView(this).apply{textSize=18f};root.addView(status)
        got.addTextChangedListener(object:TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){val v=s.toString().toDoubleOrNull();status.text=when{v==null->"Ingrese el importe";v<total->"Falta ${money(total-v)}";else->"Cambio: ${money(v-total)}"}}
            override fun afterTextChanged(s:Editable?){}
        })
        button("COBRAR"){val v=got.text.toString().toDoubleOrNull();if(v==null||v<total)msg("El importe recibido debe cubrir el total")else finishSale("EFECTIVO",v,v-total)}
        button("Volver"){saleScreen()}
    }
    private fun yappyScreen(total:Double){
        screen("Pago con Yappy");label("Total: ${money(total)}",22f)
        val phone=db.setting("yappy_number","")
        label(if(phone.isBlank())"Número Yappy del negocio: No configurado" else "Número Yappy del negocio: $phone")
        label("Indique este número al cliente y confirme manualmente que recibió el pago.")
        button("Confirmar pago recibido"){finishSale("YAPPY",total,0.0)}
        button("Volver"){saleScreen()}
    }
    private fun finishSale(method:String,received:Double,change:Double){
        try{
            val receipt=db.saveSale(username,selectedCustomer?.get(0),selectedCustomer?.get(1),cart.toList(),method,received,change)
            cart.clear()
            receiptScreen(receipt)
        }catch(e:Exception){msg(e.message ?: "No se pudo registrar la venta")}
    }
    private fun receiptScreen(r:Receipt){
        screen("Comprobante interno")
        label(db.setting("business_name","JMA MONTEZUMA").ifBlank { "JMA MONTEZUMA" },21f);label("Comprobante: ${r.number}");label("Fecha: ${r.date}");label("Vendedor: ${r.seller}")
        label("Cliente: ${r.customer}");label("Método: ${r.method}")
        r.lines.forEach { line -> label("${line.name} x ${line.qty} | ${money(line.total)}") }
        label("Total: ${money(r.total)}",22f)
        if(r.method=="EFECTIVO"){label("Recibido: ${money(r.received)}");label("Cambio: ${money(r.change)}")}
        val file=makePdf(r)
        button("Guardar / compartir PDF"){sharePdf(file,r.email)}
        if(r.email.isNotBlank())button("Preparar correo en Gmail"){sharePdf(file,r.email)}
        label("El comprobante es interno y no es una factura fiscal electrónica.")
        button("Volver al inicio"){selectedCustomer=null;selectedCedula=null;home()}
    }
    private fun makePdf(r:Receipt):File{
        val dir=File(filesDir,"receipts").apply{mkdirs()}
        val f=File(dir,"${r.number}.pdf")
        val pdf=PdfDocument();val page=pdf.startPage(PdfDocument.PageInfo.Builder(420,650,1).create())
        val paint=Paint().apply{color=Color.BLACK;textSize=14f;isAntiAlias=true}
        var y=40
        fun line(s:String,size:Float=14f){paint.textSize=size;page.canvas.drawText(s,24f,y.toFloat(),paint);y+=25}
        line(db.setting("business_name","JMA MONTEZUMA").ifBlank { "JMA MONTEZUMA" },20f);line(db.setting("business_address"));line(db.setting("business_phone"));line("COMPROBANTE INTERNO");line("Número: ${r.number}");line("Fecha: ${r.date}");line("Vendedor: ${r.seller}");line("Cliente: ${r.customer}");line("Método: ${r.method}");line("--------------------------------")
        val total=r.total;line("TOTAL: ${money(total)}",18f);line(db.setting("receipt_footer","Gracias por su compra"))
        if(r.method=="EFECTIVO"){line("Recibido: ${money(r.received)}");line("Cambio: ${money(r.change)}")}
        line("");line("Documento interno; no fiscal.")
        pdf.finishPage(page);FileOutputStream(f).use{pdf.writeTo(it)};pdf.close();return f
    }
    private fun sharePdf(file:File,email:String){
        val uri:Uri=FileProvider.getUriForFile(this,"$packageName.provider",file)
        val intent=Intent(Intent.ACTION_SEND).apply{type="application/pdf";putExtra(Intent.EXTRA_STREAM,uri);putExtra(Intent.EXTRA_SUBJECT,"Comprobante JMA Montezuma");if(email.isNotBlank())putExtra(Intent.EXTRA_EMAIL,arrayOf(email));addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)}
        if (email.isNotBlank()) intent.setPackage("com.google.android.gm")
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            intent.setPackage(null)
            startActivity(Intent.createChooser(intent,"Compartir comprobante"))
        }
    }
    private fun startBarcodeScan(purpose:String){
        scanPurpose=purpose
        try {
            val integrator=com.google.zxing.integration.android.IntentIntegrator(this)
            integrator.setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.ALL_CODE_TYPES)
            integrator.setPrompt("JMA Montezuma · Enfoque el código de barras")
            integrator.setBeepEnabled(false)
            integrator.setOrientationLocked(false)
            integrator.initiateScan()
        } catch(e:Exception){ msg("No se pudo abrir la cámara: ${e.message ?: "revise los permisos"}") }
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        val result=com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(requestCode,resultCode,data)
        if(result!=null){
            val code=result.contents
            if(code.isNullOrBlank()){msg("Escaneo cancelado")}else if(scanPurpose=="PRODUCT"){
                productBarcodeField?.setText(code)
                msg("Código leído: $code")
            }else if(scanPurpose=="SALE"){
                val id=db.findProduct(code)
                if(id==null)msg("No existe un producto con el código $code") else addToCart(id)
            }
            scanPurpose=""
            return
        }
        super.onActivityResult(requestCode,resultCode,data)
    }
    private fun salesScreen(){
        screen("Ventas y comprobantes")
        label("Seleccione una venta para consultar acciones. Las anulaciones y devoluciones requieren autorización y motivo.")
        db.saleRecords().forEach { sale ->
            button("${sale[1]} | ${sale[2]} | ${sale[3]} | ${money(sale[4].toDouble())} | ${sale[5]} | ${sale[6]}") {
                if(sale[6]!="OK"){msg("Esta venta ya tiene estado ${sale[6]}");return@button}
                val actions=arrayOf("Anular venta completa", "Registrar devolución completa")
                AlertDialog.Builder(this).setTitle("Venta ${sale[1]}").setItems(actions){_,which->
                    val action=if(which==0)"ANULADA" else "DEVUELTA"
                    val reason=EditText(this).apply{hint="Motivo obligatorio"}
                    AlertDialog.Builder(this).setTitle(if(which==0)"Anular venta" else "Devolver venta").setMessage("Se revertirá el inventario de todos los artículos.").setView(reason).setNegativeButton("Cancelar",null).setPositiveButton("Continuar"){_,_->
                        adminGate { try { db.reverseSale(sale[0].toLong(),action,reason.text.toString(),username);msg("Venta actualizada; inventario y auditoría registrados");salesScreen() } catch(e:Exception){msg(e.message ?: "No se pudo procesar la operación")} }
                    }.show()
                }.show()
            }
        }
        button("Volver"){home()}
    }
    private fun reportsScreen(){
        screen("Informes de ventas")
        label("Formato de fecha: AAAA-MM-DD. Se incluyen únicamente ventas válidas.")
        val today=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
        val from=field("Desde (AAAA-MM-DD)");from.setText(today)
        val to=field("Hasta (AAAA-MM-DD)");to.setText(today)
        val output=TextView(this).apply{textSize=15f;setTextColor(Color.WHITE);setPadding(0,14,0,14)};root.addView(output)
        button("GENERAR INFORME"){try{output.text=db.reportForDates(from.text.toString().trim(),to.text.toString().trim())}catch(e:Exception){msg(e.message ?: "Revise las fechas")}}
        button("Resumen general"){output.text=db.report()}
        button("Volver al inicio"){home()}
    }
    private fun cashScreen(){
        screen("Caja · cierre y arqueo")
        val expected=db.cashExpected()
        label("Efectivo esperado desde el último cierre: ${money(expected)}",20f)
        label("Cuente el efectivo físico e ingrese el total. Yappy no se incluye en el efectivo esperado.")
        val counted=field("Efectivo contado")
        val note=field("Observaciones (opcional)")
        button("GUARDAR CIERRE DE CAJA"){try{val value=counted.text.toString().toDouble();val result=db.saveCashClosing(username,value,note.text.toString());AlertDialog.Builder(this).setTitle("Cierre de caja").setMessage(result).setPositiveButton("Aceptar"){_,_->cashScreen()}.show()}catch(e:Exception){msg(e.message ?: "No se pudo guardar el cierre")}}
        button("Historial de cierres"){val h=db.cashClosingHistory().joinToString("\n\n").ifBlank{"Todavía no hay cierres registrados"};AlertDialog.Builder(this).setTitle("Historial de caja").setMessage(h).setPositiveButton("Cerrar",null).show()}
        button("Volver al inicio"){home()}
    }
    private fun settingsScreen(){
        screen("Configuración del negocio y recibos")
        label("Datos del negocio")
        val business=field("Nombre comercial"); business.setText(db.setting("business_name"))
        val owner=field("Propietario"); owner.setText(db.setting("business_owner"))
        val address=field("Dirección"); address.setText(db.setting("business_address"))
        val phone=field("Teléfono"); phone.setText(db.setting("business_phone"))
        val email=field("Correo del negocio"); email.setText(db.setting("business_email"))
        val y=field("Número Yappy (opcional)");y.setText(db.setting("yappy_number"))
        label("Recibo interno")
        val footer=field("Mensaje al pie del recibo"); footer.setText(db.setting("receipt_footer","Gracias por su compra"))
        val currency=field("Símbolo de moneda"); currency.setText(db.setting("currency_symbol","$"))
        button("GUARDAR CONFIGURACIÓN"){
            db.setSetting("business_name",business.text.toString());db.setSetting("business_owner",owner.text.toString());db.setSetting("business_address",address.text.toString());db.setSetting("business_phone",phone.text.toString());db.setSetting("business_email",email.text.toString());db.setSetting("yappy_number",y.text.toString());db.setSetting("receipt_footer",footer.text.toString());db.setSetting("currency_symbol",currency.text.toString().ifBlank{"$"})
            msg("Configuración guardada")
        }
        label("La impresora térmica Bluetooth de 58 mm queda pendiente de integración y pruebas con el equipo.")
        button("Volver al inicio"){home()}
    }

}
