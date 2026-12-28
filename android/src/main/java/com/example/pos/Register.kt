package com.example.pos

import androidx.compose.runtime.mutableStateListOf
import com.powersync.PowerSyncDatabase
import com.powersync.db.getDouble
import com.powersync.db.getLong
import com.powersync.db.getLongOptional
import com.powersync.db.getString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class Product(val id: String, val sku: String, val name: String, val price: Double)

data class Sale(
    val id: String, val terminalId: String, val soldAt: String, val total: Double, val kind: String,
    val items: Int?, val refunded: Boolean,
)

/** The register's state, read from and written to the local database. */
class Register(
    private val db: PowerSyncDatabase, val uploader: SaleUploader, val terminalId: String,
    private val scope: CoroutineScope,
) {
    val cart = mutableStateListOf<Product>() // one entry per item

    val products = db.watch("SELECT id, sku, name, price FROM products ORDER BY name") {
        Product(it.getString("id"), it.getString("sku"), it.getString("name"), it.getDouble("price"))
    }

    /** The store's most recent sales and refunds, from every terminal. */
    val sales = db.watch(
        """
        SELECT s.id, s.terminal_id, s.sold_at, s.total, s.kind,
               (SELECT SUM(qty) FROM sale_lines l WHERE l.sale_id = s.id) AS items,
               EXISTS (SELECT 1 FROM sales r WHERE r.original_sale_id = s.id) AS refunded
        FROM sales s ORDER BY s.sold_at DESC LIMIT 20
        """,
    ) {
        Sale(
            it.getString("id"), it.getString("terminal_id"), it.getString("sold_at"), it.getDouble("total"),
            it.getString("kind"), it.getLongOptional("items")?.toInt(), it.getLong("refunded") == 1L,
        )
    }

    /** One line of sync state, or null when online with nothing waiting to upload. */
    val status = combine(
        db.currentStatus.asFlow(),
        db.watch("SELECT EXISTS(SELECT 1 FROM ps_crud) AS pending") { it.getLong("pending") == 1L },
    ) { s, rows ->
        val pending = rows.first()
        val offline = !s.connected && s.downloadError != null // not just "not connected yet", right after launch
        when {
            offline -> if (pending) "Offline. Changes pending." else "Offline."
            pending && s.uploadError != null -> "Changes pending." // online, but uploads are failing
            else -> null
        }
    }

    /** Records the sale locally, in one transaction. PowerSync uploads it when it can. */
    fun charge() {
        val items = cart.toList()
        cart.clear()
        scope.launch {
            db.writeTransaction { tx ->
                val saleId = tx.get("SELECT uuid() AS id") { it.getString("id") }
                tx.execute(
                    "INSERT INTO sales (id, terminal_id, sold_at, total, kind) " +
                        "VALUES (?, ?, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'), ?, 'sale')",
                    listOf(saleId, terminalId, total(items)),
                )
                for ((p, qty) in items.groupingBy { it }.eachCount()) {
                    tx.execute(
                        "INSERT INTO sale_lines (id, sale_id, product_id, qty, unit_price) VALUES (uuid(), ?, ?, ?, ?)",
                        listOf(saleId, p.id, qty, p.price),
                    )
                }
            }
        }
    }

    fun refund(sale: Sale) {
        scope.launch {
            db.execute(
                "INSERT INTO sales (id, terminal_id, sold_at, total, kind, original_sale_id) " +
                    "VALUES (uuid(), ?, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'), ?, 'refund', ?)",
                listOf(terminalId, sale.total, sale.id),
            )
        }
    }
}

fun total(cart: List<Product>) = Math.round(cart.sumOf { it.price } * 100) / 100.0
