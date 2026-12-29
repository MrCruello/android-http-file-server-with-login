package fileserver.app

import android.content.Context
import androidx.core.content.edit
import fileserver.ClientLimit
import fileserver.User
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class Settings(
    val port: Int = 8080,
    val startAtBoot: Boolean = true,
    val users: List<User> = emptyList(),
    val limit: ClientLimit = ClientLimit.None,
)

/** The saved settings, in storage only this app can read. */
class SettingsStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(read())
    val settings: StateFlow<Settings> = current.asStateFlow()

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val new = change(current.value)
        prefs.edit(commit = true) {
            putInt("port", new.port)
            putBoolean("startAtBoot", new.startAtBoot)
            putString("users", JSONArray(new.users.map(::toJson)).toString())
            putString("limit", toText(new.limit))
        }
        current.value = new
    }

    private fun read(): Settings {
        val defaults = Settings()
        val users = JSONArray(prefs.getString("users", "[]"))
        return Settings(
            port = prefs.getInt("port", defaults.port),
            startAtBoot = prefs.getBoolean("startAtBoot", defaults.startAtBoot),
            users = (0 until users.length()).map { fromJson(users.getJSONObject(it)) },
            limit = toLimit(prefs.getString("limit", null)),
        )
    }

    private fun toText(limit: ClientLimit) = when (limit) {
        ClientLimit.None -> "none"
        ClientLimit.ThisDevice -> "device"
        is ClientLimit.Proxy -> "proxy ${limit.address}"
    }

    private fun toLimit(text: String?): ClientLimit = when {
        text == null || text == "none" -> ClientLimit.None // version 1.0 had no limit
        text.startsWith("proxy ") -> ClientLimit.Proxy(text.removePrefix("proxy "))
        else -> ClientLimit.ThisDevice
    }

    private fun toJson(u: User) = JSONObject().put("name", u.name).put("hash", u.passwordHash).put("root", u.root)

    private fun fromJson(o: JSONObject) = User(o.getString("name"), o.getString("hash"), o.getString("root"))

    companion object {
        val PORTS = 1024..65535 // Android reserves lower ports for the system

        @Volatile
        private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore = instance ?: synchronized(this) {
            instance ?: SettingsStore(context.applicationContext).also { instance = it }
        }

        /** Forgets the loaded settings, as if the app had been restarted. */
        internal fun reloadForTest() {
            instance = null
        }
    }
}
