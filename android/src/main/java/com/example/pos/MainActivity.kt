package com.example.pos

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import java.util.UUID

class PosApp : Application() {
    lateinit var register: Register

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("pos", MODE_PRIVATE)
        val terminalId = prefs.getString("terminal_id", null)
            ?: "terminal-${UUID.randomUUID().toString().take(4)}".also { prefs.edit().putString("terminal_id", it).apply() }
        val api = Api(terminalId)
        // The local database. Every read and write goes here; PowerSync keeps it in sync with MySQL.
        val db = PowerSyncDatabase(factory = DatabaseDriverFactory(this), schema = AppSchema, dbFilename = "pos.db")
        val uploader = SaleUploader(api)
        val scope = MainScope()
        // Works offline too: it keeps retrying.
        scope.launch { db.connect(endpoint = POWERSYNC_URL, authenticator = ApiAuthenticator(api), uploader = uploader) }
        register = Register(db, uploader, terminalId, scope)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val register = (application as PosApp).register
        setContent { MaterialTheme { RegisterScreen(register) } }
    }
}
