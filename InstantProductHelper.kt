package com.jma.montezuma.pos

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import com.journeyapps.barcodescanner.ScanOptions
import java.util.UUID

data class CartItemUi(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val unitPrice: Double,
    val quantity: Int = 1,
    val isInstant: Boolean = false,
    val inventoryId: Long? = null
)

object ScannerConfig {
    fun buildOptions(useFrontCamera: Boolean = false): ScanOptions {
        return ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.ALL_CODE_TYPES)
            setPrompt(
                if (useFrontCamera) "Aleja un poco el código (cámara frontal con enfoque fijo)"
                else "Centra el código de barras"
            )
            setCameraId(if (useFrontCamera) 1 else 0)
            setBeepEnabled(true)
            setBarcodeImageEnabled(false)
            setOrientationLocked(true)
        }
    }
}

object BarcodeLookupHelper {
    fun <T> findByBarcode(
        items: List<T>,
        rawBarcode: String,
        barcodeSelector: (T) -> String?
    ): T? {
        val clean = rawBarcode.trim()
        if (clean.isEmpty()) return null
        return items.firstOrNull { barcodeSelector(it)?.trim() == clean }
    }
}

class CartSessionManager(initialItems: List<CartItemUi> = emptyList()) {
    private val items = initialItems.toMutableList()

    fun snapshot(): List<CartItemUi> = items.toList()

    fun addInstantProduct(name: String, unitPrice: Double): List<CartItemUi> {
        val cleanName = name.trim()
        if (cleanName.isEmpty() || unitPrice <= 0.0) return snapshot()
        items.add(
            CartItemUi(
                name = cleanName,
                unitPrice = unitPrice,
                quantity = 1,
                isInstant = true,
                inventoryId = null
            )
        )
        return snapshot()
    }

    fun increment(id: String): List<CartItemUi> {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) items[idx] = items[idx].copy(quantity = items[idx].quantity + 1)
        return snapshot()
    }

    fun decrement(id: String): List<CartItemUi> {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            val current = items[idx]
            if (current.quantity <= 1) items.removeAt(idx)
            else items[idx] = current.copy(quantity = current.quantity - 1)
        }
        return snapshot()
    }

    fun remove(id: String): List<CartItemUi> {
        items.removeAll { it.id == id }
        return snapshot()
    }

    fun subtotal(): Double = items.sumOf { it.unitPrice * it.quantity }
}

fun showInstantProductDialog(
    context: Context,
    onAddToCart: (name: String, unitPrice: Double) -> Unit
) {
    val view = LayoutInflater.from(context).inflate(R.layout.dialog_instant_product, null)
    val etName = view.findViewById<EditText>(R.id.etInstantName)
    val etPrice = view.findViewById<EditText>(R.id.etInstantPrice)
    val btnAdd = view.findViewById<Button>(R.id.btnAddInstantToCart)

    val dialog = AlertDialog.Builder(context)
        .setView(view)
        .create()

    btnAdd.setOnClickListener {
        val name = etName.text.toString().trim()
        val price = etPrice.text.toString().replace(",", ".").toDoubleOrNull()
        if (name.isEmpty()) {
            etName.error = "Ingresa el nombre"
            return@setOnClickListener
        }
        if (price == null || price <= 0.0) {
            etPrice.error = "Precio inválido"
            return@setOnClickListener
        }
        onAddToCart(name, price)
        dialog.dismiss()
    }

    dialog.show()
}
