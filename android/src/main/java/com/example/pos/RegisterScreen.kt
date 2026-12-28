package com.example.pos

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun RegisterScreen(r: Register) {
    val products by r.products.collectAsState(emptyList())
    val sales by r.sales.collectAsState(emptyList())
    val status by r.status.collectAsState(null)
    val rejection by r.uploader.rejection.collectAsState()
    LazyColumn(
        Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)
            .semantics { testTagsAsResourceId = true }, // lets uiautomator see the test tags
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Register", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                Text(r.terminalId, style = MaterialTheme.typography.bodySmall)
            }
            status?.let { Text(it, Modifier.testTag("sync_status"), color = MaterialTheme.colorScheme.secondary) }
        }
        rejection?.let { message ->
            item {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).testTag("banner"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(message, Modifier.weight(1f).padding(12.dp))
                    TextButton(onClick = { r.uploader.rejection.value = null }) { Text("Dismiss") }
                }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (p in products) {
                    FilledTonalButton(onClick = { r.cart.add(p) }, Modifier.testTag("product-${p.sku}")) {
                        Text("${p.name} ${money(p.price)}")
                    }
                }
            }
        }
        item {
            val lines = r.cart.groupingBy { it }.eachCount().entries.joinToString { (p, qty) -> "$qty × ${p.name}" }
            Text(lines.ifEmpty { "Cart is empty" }, Modifier.testTag("cart"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = r::charge, enabled = r.cart.isNotEmpty(), modifier = Modifier.testTag("charge")) {
                    Text("Charge ${money(total(r.cart))}")
                }
                OutlinedButton(onClick = r.cart::clear, Modifier.testTag("clear")) { Text("Clear") }
            }
        }
        item { Text("Recent sales", style = MaterialTheme.typography.titleMedium) }
        items(sales, key = { it.id }) { s ->
            val tag = s.id.take(8)
            ListItem(
                headlineContent = { Text(if (s.kind == "refund") "Refund" else "${items(s.items)} · ${money(s.total)}") },
                supportingContent = { Text("${time(s.soldAt)} · ${s.terminalId}") },
                trailingContent = {
                    when {
                        s.kind == "refund" -> Text("−${money(s.total)}")
                        s.refunded -> Text("Refunded")
                        else -> TextButton(onClick = { r.refund(s) }, Modifier.testTag("refund-$tag")) { Text("Refund") }
                    }
                },
                modifier = Modifier.testTag("sale-$tag"),
            )
        }
    }
}

fun items(n: Int?) = if (n == 1) "1 item" else "$n items"

fun money(amount: Double) = "$%.2f".format(amount)

fun time(iso: String): String =
    Instant.parse(iso).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
