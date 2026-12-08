package ua.magerko.olxradar.ai

import android.content.Context
import android.content.SharedPreferences
import ua.magerko.olxradar.BuildConfig
import ua.magerko.olxradar.service.MonitorService

class AiPreferences(context: Context) {

    companion object {
        const val KEY_AI_ENABLED = "ai_enabled"
        const val KEY_AI_PROVIDER = "ai_provider"
        const val KEY_AI_BASE_URL = "ai_base_url"
        const val KEY_AI_API_KEY = "ai_api_key"
        const val KEY_AI_MODEL = "ai_model"
        const val KEY_AI_VERIFIED_MODEL = "ai_verified_model"
        const val KEY_AI_CONFIDENCE_THRESHOLD = "ai_confidence_threshold"
        const val KEY_AI_MAX_PHOTOS = "ai_max_photos"
        const val KEY_AI_CHECK_SUSPICIOUS = "ai_check_suspicious"
        const val KEY_AI_STRICT_MODE = "ai_strict_mode"
        const val KEY_AI_MANUAL_REVIEW_MODE = "ai_manual_review_mode"
        const val KEY_AI_MAX_CONCURRENT = "ai_max_concurrent"
        const val KEY_AI_TIMEOUT_SEC = "ai_timeout_sec"
        const val KEY_AI_NOTIFY_REJECTED = "ai_notify_rejected"

        const val KEY_BACKUP_AI_ENABLED = "backup_ai_enabled"
        const val KEY_BACKUP_PROVIDER = "backup_ai_provider"
        const val KEY_BACKUP_BASE_URL = "backup_ai_base_url"
        const val KEY_BACKUP_API_KEY = "backup_ai_api_key"
        const val KEY_BACKUP_MODEL = "backup_ai_model"
        const val KEY_BACKUP_VERIFIED_MODEL = "backup_ai_verified_model"

        const val DEFAULT_PROVIDER = "groq"
        const val DEFAULT_CONFIDENCE_THRESHOLD = 75
        const val DEFAULT_MAX_PHOTOS = 1
        const val DEFAULT_CHECK_SUSPICIOUS = true
        const val DEFAULT_STRICT_MODE = false
        const val DEFAULT_MANUAL_REVIEW_MODE = true
        const val DEFAULT_MAX_CONCURRENT = 1
        const val DEFAULT_TIMEOUT_SEC = 25
        const val DEFAULT_NOTIFY_REJECTED = false

        const val DEFAULT_BACKUP_AI_ENABLED = false
        const val DEFAULT_BACKUP_PROVIDER = "openrouter"
        const val DEFAULT_BACKUP_MODEL = "qwen/qwen-2.5-vl-72b-instruct:free"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(MonitorService.PREFS_NAME, Context.MODE_PRIVATE)

    init {
        val stored = prefs.getString(KEY_AI_MODEL, null)
        if (stored == "qwen/qwen3.8-27b-vision" || stored?.contains("llama-3.2", ignoreCase = true) == true) {
            prefs.edit().putString(KEY_AI_MODEL, BuildConfig.DEFAULT_GROQ_MODEL).apply()
        }
    }

    var isAiEnabled: Boolean
        get() {
            return if (!prefs.contains(KEY_AI_ENABLED)) {
                // If not set yet, enable if an API key is available
                apiKey.isNotBlank()
            } else {
                prefs.getBoolean(KEY_AI_ENABLED, true)
            }
        }
        set(value) = prefs.edit().putBoolean(KEY_AI_ENABLED, value).apply()

    var provider: String
        get() = prefs.getString(KEY_AI_PROVIDER, DEFAULT_PROVIDER) ?: DEFAULT_PROVIDER
        set(value) = prefs.edit().putString(KEY_AI_PROVIDER, value).apply()

    var baseUrl: String
        get() {
            val stored = prefs.getString(KEY_AI_BASE_URL, null)
            if (!stored.isNullOrBlank()) return stored
            return AiProvider.fromId(provider).defaultBaseUrl
        }
        set(value) = prefs.edit().putString(KEY_AI_BASE_URL, value.trim()).apply()

    var verifiedModel: String?
        get() = prefs.getString(KEY_AI_VERIFIED_MODEL, null)
        set(value) = prefs.edit().putString(KEY_AI_VERIFIED_MODEL, value).apply()

    fun isCurrentModelVerified(): Boolean {
        val verified = verifiedModel
        if (verified.isNullOrBlank()) {
            return provider == AiProvider.GROQ.id && modelId == BuildConfig.DEFAULT_GROQ_MODEL
        }
        return verified == modelId
    }

    fun applyProviderConfig(
        newProvider: String,
        newBaseUrl: String,
        newApiKey: String,
        newModelId: String,
        isVerified: Boolean = true
    ) {
        val editor = prefs.edit()
            .putString(KEY_AI_PROVIDER, newProvider)
            .putString(KEY_AI_BASE_URL, newBaseUrl.trim())
            .putString(KEY_AI_MODEL, newModelId.trim())
        if (newApiKey.isNotBlank()) {
            editor.putString(KEY_AI_API_KEY, newApiKey.trim())
        }
        if (isVerified) {
            editor.putString(KEY_AI_VERIFIED_MODEL, newModelId.trim())
        }
        editor.apply()
    }

    var apiKey: String
        get() {
            val stored = prefs.getString(KEY_AI_API_KEY, null)
            return if (!stored.isNullOrBlank()) {
                stored
            } else {
                BuildConfig.DEFAULT_GROQ_API_KEY
            }
        }
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                prefs.edit().remove(KEY_AI_API_KEY).apply()
            } else {
                prefs.edit().putString(KEY_AI_API_KEY, trimmed).apply()
            }
        }

    fun resetApiKey() {
        prefs.edit().remove(KEY_AI_API_KEY).apply()
    }

    fun isDefaultApiKey(): Boolean = prefs.getString(KEY_AI_API_KEY, null).isNullOrBlank()

    var modelId: String
        get() {
            val stored = prefs.getString(KEY_AI_MODEL, null)
            return when {
                stored.isNullOrBlank() -> BuildConfig.DEFAULT_GROQ_MODEL
                stored == "qwen/qwen3.8-27b-vision" -> BuildConfig.DEFAULT_GROQ_MODEL
                stored.contains("llama-3.2", ignoreCase = true) -> BuildConfig.DEFAULT_GROQ_MODEL
                else -> stored
            }
        }
        set(value) = prefs.edit().putString(KEY_AI_MODEL, value.trim()).apply()

    var confidenceThreshold: Int
        get() = prefs.getInt(KEY_AI_CONFIDENCE_THRESHOLD, DEFAULT_CONFIDENCE_THRESHOLD).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_AI_CONFIDENCE_THRESHOLD, value.coerceIn(0, 100)).apply()

    var maxPhotos: Int
        get() = prefs.getInt(KEY_AI_MAX_PHOTOS, DEFAULT_MAX_PHOTOS).coerceIn(1, 5)
        set(value) = prefs.edit().putInt(KEY_AI_MAX_PHOTOS, value.coerceIn(1, 5)).apply()

    var isCheckSuspicious: Boolean
        get() = prefs.getBoolean(KEY_AI_CHECK_SUSPICIOUS, DEFAULT_CHECK_SUSPICIOUS)
        set(value) = prefs.edit().putBoolean(KEY_AI_CHECK_SUSPICIOUS, value).apply()

    var isStrictMode: Boolean
        get() = prefs.getBoolean(KEY_AI_STRICT_MODE, DEFAULT_STRICT_MODE)
        set(value) = prefs.edit().putBoolean(KEY_AI_STRICT_MODE, value).apply()

    var isManualReviewMode: Boolean
        get() = prefs.getBoolean(KEY_AI_MANUAL_REVIEW_MODE, DEFAULT_MANUAL_REVIEW_MODE)
        set(value) = prefs.edit().putBoolean(KEY_AI_MANUAL_REVIEW_MODE, value).apply()

    var maxConcurrentRequests: Int
        get() = prefs.getInt(KEY_AI_MAX_CONCURRENT, DEFAULT_MAX_CONCURRENT).coerceIn(1, 10)
        set(value) = prefs.edit().putInt(KEY_AI_MAX_CONCURRENT, value.coerceIn(1, 10)).apply()

    var timeoutSeconds: Int
        get() = prefs.getInt(KEY_AI_TIMEOUT_SEC, DEFAULT_TIMEOUT_SEC).coerceIn(5, 60)
        set(value) = prefs.edit().putInt(KEY_AI_TIMEOUT_SEC, value.coerceIn(5, 60)).apply()

    var isNotifyRejected: Boolean
        get() = prefs.getBoolean(KEY_AI_NOTIFY_REJECTED, DEFAULT_NOTIFY_REJECTED)
        set(value) = prefs.edit().putBoolean(KEY_AI_NOTIFY_REJECTED, value).apply()

    fun getMaskedApiKey(): String {
        val key = apiKey
        if (key.isBlank()) return ""
        if (key.length <= 8) return "••••••••"
        return "${key.take(4)}...${key.takeLast(4)}"
    }

    var isBackupAiEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_AI_ENABLED, DEFAULT_BACKUP_AI_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_BACKUP_AI_ENABLED, value).apply()

    var backupProvider: String
        get() = prefs.getString(KEY_BACKUP_PROVIDER, DEFAULT_BACKUP_PROVIDER) ?: DEFAULT_BACKUP_PROVIDER
        set(value) = prefs.edit().putString(KEY_BACKUP_PROVIDER, value).apply()

    var backupBaseUrl: String
        get() {
            val stored = prefs.getString(KEY_BACKUP_BASE_URL, null)
            if (!stored.isNullOrBlank()) return stored
            return AiProvider.fromId(backupProvider).defaultBaseUrl
        }
        set(value) = prefs.edit().putString(KEY_BACKUP_BASE_URL, value.trim()).apply()

    var backupApiKey: String
        get() = prefs.getString(KEY_BACKUP_API_KEY, "") ?: ""
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                prefs.edit().remove(KEY_BACKUP_API_KEY).apply()
            } else {
                prefs.edit().putString(KEY_BACKUP_API_KEY, trimmed).apply()
            }
        }

    var backupModelId: String
        get() {
            val stored = prefs.getString(KEY_BACKUP_MODEL, null)
            if (!stored.isNullOrBlank()) return stored
            return AiProvider.fromId(backupProvider).defaultModel
        }
        set(value) = prefs.edit().putString(KEY_BACKUP_MODEL, value.trim()).apply()

    var backupVerifiedModel: String?
        get() = prefs.getString(KEY_BACKUP_VERIFIED_MODEL, null)
        set(value) = prefs.edit().putString(KEY_BACKUP_VERIFIED_MODEL, value).apply()

    fun isBackupModelVerified(): Boolean {
        val verified = backupVerifiedModel
        if (verified.isNullOrBlank()) return false
        return verified == backupModelId
    }

    fun isBackupConfigured(): Boolean {
        if (!isBackupAiEnabled) return false
        val url = backupBaseUrl
        val isLocal = url.contains("localhost") || url.contains("127.0.0.1") || url.contains("192.168.") || url.contains("10.")
        val hasKey = backupApiKey.isNotBlank() || isLocal
        return hasKey && backupModelId.isNotBlank()
    }

    fun applyBackupProviderConfig(
        newProvider: String,
        newBaseUrl: String,
        newApiKey: String,
        newModelId: String,
        isVerified: Boolean = true
    ) {
        val editor = prefs.edit()
            .putString(KEY_BACKUP_PROVIDER, newProvider)
            .putString(KEY_BACKUP_BASE_URL, newBaseUrl.trim())
            .putString(KEY_BACKUP_MODEL, newModelId.trim())
        if (newApiKey.isNotBlank()) {
            editor.putString(KEY_BACKUP_API_KEY, newApiKey.trim())
        }
        if (isVerified) {
            editor.putString(KEY_BACKUP_VERIFIED_MODEL, newModelId.trim())
        }
        editor.apply()
    }

    fun getMaskedBackupApiKey(): String {
        val key = backupApiKey
        if (key.isBlank()) return ""
        if (key.length <= 8) return "••••••••"
        return "${key.take(4)}...${key.takeLast(4)}"
    }
}
