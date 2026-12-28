package com.example.pos

import com.powersync.PowerSyncDatabase
import com.powersync.connectors.Authenticator
import com.powersync.connectors.MutationUploader
import com.powersync.db.crud.CrudEntry
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow

/** Gives PowerSync the API's own token. The PowerSync Service checks it against the API's JWKS. */
class ApiAuthenticator(private val api: Api) : Authenticator {
    // Cached in Api: calls the API on first use and after invalidateCredentials().
    override suspend fun resolveCredentials() = api.token()

    // The SDK calls this when the PowerSync Service rejects the token, e.g. after it expires.
    override fun invalidateCredentials() = api.clearToken()
}

/** Uploads each local transaction (a sale or refund, plus its lines) through the existing POST /api/sales. */
class SaleUploader(private val api: Api) : MutationUploader {
    /**
     * The latest write the API refused for good, until the cashier dismisses it.
     * Production: this is lost if the app restarts first. Keep it in a local-only table.
     */
    val rejection = MutableStateFlow<String?>(null)

    /**
     * Uploads the oldest local transaction. The SDK calls this whenever there are local writes,
     * and again (after a delay) if it throws.
     */
    override suspend fun uploadMutations(onDatabase: PowerSyncDatabase) {
        val tx = onDatabase.getNextCrudTransaction() ?: return
        val sale = tx.crud.first { it.table == "sales" } // the app only ever inserts
        val lines = tx.crud.filter { it.table == "sale_lines" }
        try {
            api.postSale(
                SaleRequest(
                    id = sale.id, kind = sale["kind"]!!, soldAt = sale["sold_at"], total = sale["total"]!!,
                    originalSaleId = sale["original_sale_id"],
                    lines = lines.map { SaleLine(it.id, it["product_id"]!!, it["qty"]!!.toInt(), it["unit_price"]!!) },
                ),
            )
        } catch (e: ClientRequestException) {
            if (e.response.status == HttpStatusCode.Unauthorized) throw e // already retried with a new token; try later
            // Any other 4xx: the API will never accept this one. Drop it so later sales aren't stuck behind it.
            // The local rows go away at the next sync, and the server's state shows instead.
            rejection.value = "${sale["kind"]!!.replaceFirstChar { it.uppercase() }} not saved. ${e.response.body<ApiError>().error}"
        }
        // No network, a timeout or a 5xx throws above, so this isn't reached: the SDK retries the whole transaction.
        tx.complete(null)
    }
}

private operator fun CrudEntry.get(column: String) = opData?.get(column)
