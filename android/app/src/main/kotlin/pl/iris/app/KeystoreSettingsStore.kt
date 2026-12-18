package pl.iris.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import pl.iris.core.DEFAULT_CLAUDE_MODEL
import pl.iris.core.EngineKind
import pl.iris.core.ProviderSettings
import pl.iris.core.Settings
import pl.iris.core.SettingsStore

/**
 * Ustawienia w SharedPreferences (pamięć prywatna aplikacji). Klucze API (Claude, dostawcy zgodni z OpenAI, Brave Search)
 * są zaszyfrowane AES-GCM kluczem z Android Keystore i nie opuszczają telefonu poza żądaniami do swojej usługi
 * (spec, sekcja 14).
 */
class KeystoreSettingsStore(context: Context) : SettingsStore {
    private val prefs = context.applicationContext.getSharedPreferences("iris_settings", Context.MODE_PRIVATE)

    override fun load(): Settings = Settings(
        engine = prefs.getString(KEY_ENGINE, null)?.let { name -> EngineKind.entries.firstOrNull { it.name == name } } ?: EngineKind.CLAUDE,
        localModel = prefs.getString(KEY_LOCAL_MODEL, null).orEmpty(),
        apiKey = prefs.getString(KEY_API, null)?.let(::decrypt).orEmpty(),
        workspaceId = prefs.getString(KEY_WORKSPACE, null).orEmpty(),
        model = prefs.getString(KEY_MODEL, null) ?: DEFAULT_CLAUDE_MODEL,
        useMemory = prefs.getBoolean(KEY_MEMORY, false),
        learn = prefs.getBoolean(KEY_LEARN, false),
        preferOffline = prefs.getBoolean(KEY_OFFLINE, false),
        checkUpdates = prefs.getBoolean(KEY_CHECK_UPDATES, true),
        wakeWord = prefs.getBoolean(KEY_WAKE, false),
        wakeBackground = prefs.getBoolean(KEY_WAKE_BG, false),
        providers = PROVIDERS.associateWith { kind ->
            val p = prefix(kind)
            ProviderSettings(
                apiKey = prefs.getString("${p}key_enc", null)?.let(::decrypt).orEmpty(),
                model = prefs.getString("${p}model", null).orEmpty(),
                thinkingModel = prefs.getString("${p}thinking_model", null).orEmpty(),
                baseUrl = prefs.getString("${p}base_url", null).orEmpty(),
            )
        },
        thinkingAlways = prefs.getBoolean(KEY_THINKING_ALWAYS, false),
        braveKey = prefs.getString(KEY_BRAVE, null)?.let(::decrypt).orEmpty(),
    )

    override fun save(settings: Settings) {
        prefs.edit().apply {
            val key = settings.apiKey.trim()
            if (key.isEmpty()) remove(KEY_API) else putString(KEY_API, encrypt(key))
            putString(KEY_ENGINE, settings.engine.name)
            putString(KEY_LOCAL_MODEL, settings.localModel)
            putString(KEY_WORKSPACE, settings.workspaceId.trim())
            putString(KEY_MODEL, settings.model)
            putBoolean(KEY_MEMORY, settings.useMemory)
            putBoolean(KEY_LEARN, settings.learn)
            putBoolean(KEY_OFFLINE, settings.preferOffline)
            putBoolean(KEY_CHECK_UPDATES, settings.checkUpdates)
            putBoolean(KEY_WAKE, settings.wakeWord)
            putBoolean(KEY_WAKE_BG, settings.wakeBackground)
            for (kind in PROVIDERS) {
                val p = prefix(kind)
                val provider = settings.provider(kind)
                putSecret("${p}key_enc", provider.apiKey)
                putString("${p}model", provider.model.trim())
                putString("${p}thinking_model", provider.thinkingModel.trim())
                putString("${p}base_url", provider.baseUrl.trim())
            }
            putBoolean(KEY_THINKING_ALWAYS, settings.thinkingAlways)
            putSecret(KEY_BRAVE, settings.braveKey)
        }.apply()
    }

    private fun android.content.SharedPreferences.Editor.putSecret(name: String, value: String) {
        val v = value.trim()
        if (v.isEmpty()) remove(name) else putString(name, encrypt(v))
    }

    private fun prefix(kind: EngineKind) = kind.name.lowercase() + "_"

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    /** Null, gdy nie da się odszyfrować (np. po przywróceniu danych bez klucza z Keystore): traktujemy to jak brak klucza. */
    private fun decrypt(token: String): String? = try {
        val bytes = Base64.decode(token, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
        String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "iris_api_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val KEY_API = "api_key_enc"
        const val KEY_ENGINE = "engine"
        const val KEY_LOCAL_MODEL = "local_model"
        const val KEY_WORKSPACE = "workspace_id"
        const val KEY_MODEL = "model"
        const val KEY_MEMORY = "use_memory"
        const val KEY_LEARN = "learn"
        const val KEY_OFFLINE = "prefer_offline"
        const val KEY_CHECK_UPDATES = "check_updates"
        const val KEY_WAKE = "wake_word"
        const val KEY_WAKE_BG = "wake_background"
        const val KEY_THINKING_ALWAYS = "thinking_always"
        const val KEY_BRAVE = "brave_key_enc"
        val PROVIDERS = listOf(EngineKind.DEEPSEEK, EngineKind.KIMI, EngineKind.OPENAI)
    }
}
