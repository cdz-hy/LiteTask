package com.litetask.app.util

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.litetask.app.data.model.EncryptedSettingsEnvelope
import com.litetask.app.data.model.SettingsBackupInspectResult
import com.litetask.app.data.model.SettingsBackupPayload
import com.litetask.app.data.model.SettingsBackupSummary
import com.litetask.app.data.model.SettingsCredentialsBackup
import com.litetask.app.data.model.SettingsImportStats
import com.litetask.app.data.model.SettingsPreferencesBackup
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 配置与密钥快捷导出/导入编解码器与键值对映射工具（纯 JVM，支持明文 JSON 与 AES-256-GCM 口令加密）。
 */
object SettingsBackupCodec {

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val AES_KEY_BITS = 256
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 1_000_000

    private val KNOWN_AI_PROVIDERS = setOf("deepseek", "xiaomi", "custom_openai")
    private val KNOWN_SPEECH_PROVIDERS = setOf("xunfei-rtasr", "mimo-asr")
    private val VALID_FAB_ACTIONS = setOf("voice", "text", "manual")
    private val VALID_HOME_VIEWS = setOf("timeline", "gantt", "deadline")
    private val VALID_GANTT_MODES = setOf("TODAY", "THREE_DAY", "SEVEN_DAY", "ONE_MONTH")

    private val compactGson: Gson = GsonBuilder()
        .disableHtmlEscaping()
        .create()

    private val prettyGson: Gson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    private val secureRandom = SecureRandom()

    fun formatAiProviderName(providerId: String, isChinese: Boolean = AppLocaleManager.isChinese()): String =
        when (providerId.lowercase()) {
            "deepseek" -> "DeepSeek"
            "xiaomi" -> if (isChinese) "小米 MIMO" else "Xiaomi MiMo"
            "custom_openai" -> if (isChinese) "OpenAI 兼容接口" else "OpenAI-Compatible"
            else -> providerId
        }

    fun formatSpeechProviderName(providerId: String, isChinese: Boolean = AppLocaleManager.isChinese()): String =
        when (providerId.lowercase()) {
            "xunfei-rtasr" -> if (isChinese) "讯飞语音" else "iFlytek ASR"
            "mimo-asr" -> "MiMo ASR"
            else -> providerId
        }

    fun encode(
        payload: SettingsBackupPayload,
        passphrase: String? = null,
        prettyPrint: Boolean = true
    ): String {
        val gson = if (prettyPrint) prettyGson else compactGson
        val normalized = payload.copy(
            format = SettingsBackupPayload.FORMAT_PLAIN,
            version = SettingsBackupPayload.CURRENT_VERSION
        )
        val trimmedPassphrase = passphrase?.trim().orEmpty()
        if (trimmedPassphrase.isEmpty()) {
            return gson.toJson(normalized)
        }

        val plainBytes = compactGson.toJson(normalized).toByteArray(StandardCharsets.UTF_8)
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val iterations = EncryptedSettingsEnvelope.DEFAULT_ITERATIONS
        val secretKey = deriveAesKey(trimmedPassphrase, salt, iterations)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val cipherBytes = cipher.doFinal(plainBytes)

        val encoder = Base64.getEncoder()
        val envelope = EncryptedSettingsEnvelope(
            format = EncryptedSettingsEnvelope.FORMAT_ENCRYPTED,
            version = SettingsBackupPayload.CURRENT_VERSION,
            exportedAt = normalized.exportedAt,
            kdf = EncryptedSettingsEnvelope.KDF_PBKDF2_SHA256,
            iterations = iterations,
            salt = encoder.encodeToString(salt),
            iv = encoder.encodeToString(iv),
            ciphertext = encoder.encodeToString(cipherBytes)
        )
        return gson.toJson(envelope)
    }

    fun inspect(rawText: String, isChinese: Boolean = AppLocaleManager.isChinese()): SettingsBackupInspectResult {
        val cleaned = rawText.trim().removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) {
            return SettingsBackupInspectResult.Invalid(
                if (isChinese) "配置内容为空" else "Settings content is empty"
            )
        }

        val root = try {
            val element = JsonParser.parseString(cleaned)
            if (!element.isJsonObject) {
                return SettingsBackupInspectResult.Invalid(
                    if (isChinese) "配置格式无效，应为 JSON 对象" else "Invalid format: expected a JSON object"
                )
            }
            element.asJsonObject
        } catch (_: Exception) {
            return SettingsBackupInspectResult.Invalid(
                if (isChinese) "JSON 解析失败，请确认粘贴或选择了完整的配置文件" else "Failed to parse JSON. Please make sure the complete config was pasted or selected."
            )
        }

        val format = root.get("format")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (format.isBlank()) {
            if (root.has("tasks") || root.has("categories")) {
                return SettingsBackupInspectResult.Invalid(
                    if (isChinese) {
                        "这是完整任务数据备份，请前往「数据管理 -> 从备份文件恢复」导入"
                    } else {
                        "This is a full task backup. Please import it via Data Management -> Restore from Backup."
                    }
                )
            }
            return SettingsBackupInspectResult.Invalid(
                if (isChinese) "无法识别的配置文件格式（缺少 format 标识）" else "Unrecognized config format (missing 'format' field)"
            )
        }

        val version = root.get("version")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: 0
        if (version !in 1..SettingsBackupPayload.CURRENT_VERSION) {
            return SettingsBackupInspectResult.Invalid(
                if (isChinese) "配置文件版本 (v$version) 不受当前版本支持" else "Unsupported settings backup version (v$version)"
            )
        }

        return when (format) {
            SettingsBackupPayload.FORMAT_PLAIN -> {
                val payload = runCatching {
                    compactGson.fromJson(root, SettingsBackupPayload::class.java)
                }.getOrNull() ?: return SettingsBackupInspectResult.Invalid(
                    if (isChinese) "配置文件字段结构损坏" else "Corrupted settings backup structure"
                )

                if (payload.credentials == null && payload.preferences == null) {
                    return SettingsBackupInspectResult.Invalid(
                        if (isChinese) "配置文件中不包含可恢复的密钥或设置项" else "No recoverable credentials or preferences found"
                    )
                }
                SettingsBackupInspectResult.Plain(
                    payload = payload,
                    summary = summarize(payload)
                )
            }

            EncryptedSettingsEnvelope.FORMAT_ENCRYPTED -> {
                val envelope = runCatching {
                    compactGson.fromJson(root, EncryptedSettingsEnvelope::class.java)
                }.getOrNull() ?: return SettingsBackupInspectResult.Invalid(
                    if (isChinese) "加密配置包结构损坏" else "Corrupted encrypted settings envelope"
                )

                if (envelope.salt.isBlank() || envelope.iv.isBlank() || envelope.ciphertext.isBlank()) {
                    return SettingsBackupInspectResult.Invalid(
                        if (isChinese) "加密配置包缺少必要字段" else "Encrypted settings envelope is missing required fields"
                    )
                }
                SettingsBackupInspectResult.Encrypted(envelope)
            }

            else -> SettingsBackupInspectResult.Invalid(
                if (isChinese) "不支持的配置格式：$format" else "Unsupported config format: $format"
            )
        }
    }

    fun decrypt(
        envelope: EncryptedSettingsEnvelope,
        passphrase: String,
        isChinese: Boolean = AppLocaleManager.isChinese()
    ): Result<SettingsBackupPayload> {
        val trimmedPassphrase = passphrase.trim()
        if (trimmedPassphrase.isEmpty()) {
            return Result.failure(
                IllegalArgumentException(if (isChinese) "请输入解密口令" else "Please enter the decryption passphrase")
            )
        }
        if (envelope.iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            return Result.failure(
                IllegalArgumentException(if (isChinese) "加密参数异常" else "Invalid encryption parameters")
            )
        }

        return try {
            val decoder = Base64.getDecoder()
            val salt = decoder.decode(envelope.salt)
            val iv = decoder.decode(envelope.iv)
            val cipherBytes = decoder.decode(envelope.ciphertext)

            val secretKey = deriveAesKey(trimmedPassphrase, salt, envelope.iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plainJson = String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)

            when (val inner = inspect(plainJson, isChinese = isChinese)) {
                is SettingsBackupInspectResult.Plain -> Result.success(inner.payload)
                is SettingsBackupInspectResult.Invalid -> Result.failure(IllegalStateException(inner.reason))
                is SettingsBackupInspectResult.Encrypted -> Result.failure(
                    IllegalStateException(if (isChinese) "不支持嵌套加密配置" else "Nested encrypted configs are not supported")
                )
            }
        } catch (_: AEADBadTagException) {
            Result.failure(
                IllegalArgumentException(if (isChinese) "口令错误或配置内容已被篡改" else "Incorrect passphrase or corrupted config")
            )
        } catch (e: Exception) {
            Result.failure(
                IllegalArgumentException(
                    if (isChinese) {
                        "解密失败：${e.message ?: "请检查口令或配置完整性"}"
                    } else {
                        "Decryption failed: ${e.message ?: "check passphrase or file integrity"}"
                    }
                )
            )
        }
    }

    fun summarize(payload: SettingsBackupPayload): SettingsBackupSummary {
        val creds = payload.credentials
        val aiProviders = linkedSetOf<String>()
        creds?.aiApiKeys?.forEach { (provider, key) ->
            if (key.isNotBlank()) aiProviders.add(provider)
        }
        val hasCustomEndpoint = !creds?.customBaseUrl.isNullOrBlank()
        if (hasCustomEndpoint) {
            aiProviders.add("custom_openai")
        }

        val speechProviders = creds?.speechCredentials
            ?.filterValues { fieldMap -> fieldMap.values.any { it.isNotBlank() } }
            ?.keys
            ?.toList()
            ?: emptyList()

        val hasAmapKey = !creds?.amapKey.isNullOrBlank()
        val hasCredentials = creds != null && (
            aiProviders.isNotEmpty() ||
                speechProviders.isNotEmpty() ||
                hasAmapKey ||
                !creds.aiProvider.isNullOrBlank() ||
                !creds.aiModel.isNullOrBlank() ||
                creds.aiCustomModels.isNotEmpty() ||
                creds.aiMultimodalFlags.isNotEmpty() ||
                !creds.speechProvider.isNullOrBlank()
            )

        val prefCount = countPreferenceItems(payload.preferences)

        return SettingsBackupSummary(
            exportedAt = payload.exportedAt,
            hasCredentials = hasCredentials,
            hasPreferences = prefCount > 0,
            configuredAiProviders = aiProviders.toList(),
            configuredSpeechProviders = speechProviders,
            hasAmapKey = hasAmapKey,
            hasCustomEndpoint = hasCustomEndpoint,
            preferenceItemCount = prefCount
        )
    }

    fun buildPayloadFromPrefsMap(
        allPrefs: Map<String, Any?>,
        includeCredentials: Boolean = true,
        includePreferences: Boolean = true,
        exportedAt: Long = System.currentTimeMillis()
    ): SettingsBackupPayload {
        val credentials = if (includeCredentials) {
            val activeAiProvider = (allPrefs["ai_provider"] as? String)?.trim()?.takeIf { it.isNotBlank() }
            val aiApiKeys = linkedMapOf<String, String>()
            allPrefs.forEach { (key, value) ->
                if (key.startsWith("api_key_") && key != "api_key_migrated_v1" && value is String) {
                    val providerId = key.removePrefix("api_key_")
                    val trimmed = value.trim()
                    if (providerId.isNotBlank() && trimmed.isNotBlank()) {
                        aiApiKeys[providerId] = trimmed
                    }
                }
            }
            val legacyApiKey = (allPrefs["api_key"] as? String)?.trim().orEmpty()
            if (legacyApiKey.isNotBlank()) {
                val targetProvider = activeAiProvider ?: "deepseek"
                if (aiApiKeys[targetProvider].isNullOrBlank()) {
                    aiApiKeys[targetProvider] = legacyApiKey
                }
            }

            val aiCustomModels = linkedMapOf<String, String>()
            allPrefs.forEach { (key, value) ->
                if (key.startsWith("custom_model_") && value is String) {
                    val providerId = key.removePrefix("custom_model_")
                    val trimmed = value.trim()
                    if (providerId.isNotBlank() && trimmed.isNotBlank()) {
                        aiCustomModels[providerId] = trimmed
                    }
                }
            }

            val aiMultimodalFlags = linkedMapOf<String, Boolean>()
            allPrefs.forEach { (key, value) ->
                if (key.startsWith("multimodal_") && value is Boolean) {
                    val suffix = key.removePrefix("multimodal_")
                    if (suffix.isNotBlank()) {
                        aiMultimodalFlags[suffix] = value
                    }
                }
            }

            val speechCreds = linkedMapOf<String, MutableMap<String, String>>()
            allPrefs.forEach { (key, value) ->
                if (key.startsWith("speech_cred_") && value is String) {
                    val trimmed = value.trim()
                    if (trimmed.isNotBlank()) {
                        parseSpeechCredKey(key)?.let { (providerId, fieldId) ->
                            speechCreds.getOrPut(providerId) { linkedMapOf() }[fieldId] = trimmed
                        }
                    }
                }
            }

            SettingsCredentialsBackup(
                aiProvider = activeAiProvider,
                aiModel = (allPrefs["ai_model"] as? String)?.trim()?.takeIf { it.isNotBlank() },
                customBaseUrl = (allPrefs["custom_base_url"] as? String)?.trim()?.takeIf { it.isNotBlank() },
                aiApiKeys = aiApiKeys,
                aiCustomModels = aiCustomModels,
                aiMultimodalFlags = aiMultimodalFlags,
                speechProvider = (allPrefs["speech_provider"] as? String)?.trim()?.takeIf { it.isNotBlank() },
                speechCredentials = speechCreds,
                amapKey = (allPrefs["amap_key"] as? String)?.trim()?.takeIf { it.isNotBlank() }
            )
        } else {
            null
        }

        val preferences = if (includePreferences) {
            SettingsPreferencesBackup(
                defaultFabAction = allPrefs["default_fab_action"] as? String,
                defaultHomeView = allPrefs["default_home_view"] as? String,
                showTimelineSearchBar = allPrefs["show_timeline_search_bar"] as? Boolean,
                mergeTimelineExpiredTasks = allPrefs["merge_timeline_expired_tasks"] as? Boolean,
                ganttDefaultMode = allPrefs["gantt_default_mode"] as? String,
                deadlineUrgentHours = (allPrefs["deadline_urgent_hours"] as? Number)?.toInt(),
                deadlineSoonHours = (allPrefs["deadline_soon_hours"] as? Number)?.toInt(),
                reminderSoundEnabled = allPrefs["reminder_sound_enabled"] as? Boolean,
                reminderVibrationEnabled = allPrefs["reminder_vibration_enabled"] as? Boolean,
                enableAiDestination = allPrefs["enable_ai_destination"] as? Boolean,
                locationFootprintEnabled = allPrefs["location_footprint_enabled"] as? Boolean,
                enableAiAgent = allPrefs["enable_ai_agent"] as? Boolean,
                enableAiAutoSubTasks = allPrefs["enable_ai_auto_subtasks"] as? Boolean,
                enableAiAutoReminders = allPrefs["enable_ai_auto_reminders"] as? Boolean,
                enableAutoProfileAnalysis = allPrefs["enable_auto_profile_analysis"] as? Boolean,
                calendarAutoPush = allPrefs["calendar_auto_push"] as? Boolean,
                calendarPushIncludeDone = allPrefs["calendar_push_include_done"] as? Boolean,
                calendarPullDaysAhead = (allPrefs["calendar_pull_days_ahead"] as? Number)?.toInt(),
                calendarSyncReminders = allPrefs["calendar_sync_reminders"] as? Boolean,
                icsExportIncludeDone = allPrefs["ics_export_include_done"] as? Boolean,
                scheduleAdviceUseCalendar = allPrefs["schedule_advice_use_calendar"] as? Boolean,
                appLanguage = (allPrefs[AppLocaleManager.KEY_APP_LANGUAGE] as? String)
                    ?.let { AppLocaleManager.normalizePreference(it) }
                    ?.takeIf { allPrefs[AppLocaleManager.KEY_APP_LANGUAGE] != null },
                autoCheckUpdateEnabled = allPrefs["auto_check_update_enabled"] as? Boolean,
                dailyAdviceAutoEnabled = allPrefs["daily_advice_auto_enabled"] as? Boolean,
                dailyAdviceNotifyEnabled = allPrefs["daily_advice_notify_enabled"] as? Boolean,
                dailyAdviceScheduleHour = (allPrefs["daily_advice_schedule_hour"] as? Number)?.toInt(),
                dailyAdviceScheduleMinute = (allPrefs["daily_advice_schedule_minute"] as? Number)?.toInt()
            ).takeIf { countPreferenceItems(it) > 0 }
        } else {
            null
        }

        return SettingsBackupPayload(
            format = SettingsBackupPayload.FORMAT_PLAIN,
            version = SettingsBackupPayload.CURRENT_VERSION,
            exportedAt = exportedAt,
            credentials = credentials,
            preferences = preferences
        )
    }

    fun computeRestorePlan(
        existingPrefs: Map<String, Any?>,
        payload: SettingsBackupPayload,
        restoreCredentials: Boolean = true,
        restorePreferences: Boolean = true,
        preserveExistingNonEmptyKeys: Boolean = true
    ): Pair<Map<String, Any?>, SettingsImportStats> {
        val updates = linkedMapOf<String, Any?>()
        var restoredCredentialCount = 0
        var restoredPreferenceCount = 0
        var preservedLocalKeyCount = 0
        val touchedSecretKeys = mutableSetOf<String>()

        fun applySecretField(prefKey: String, incomingRaw: String?) {
            touchedSecretKeys.add(prefKey)
            val incoming = incomingRaw?.trim().orEmpty()
            val existing = (existingPrefs[prefKey] as? String)?.trim().orEmpty()
            if (incoming.isNotEmpty()) {
                updates[prefKey] = incoming
                restoredCredentialCount++
            } else if (existing.isNotEmpty()) {
                if (preserveExistingNonEmptyKeys) {
                    preservedLocalKeyCount++
                } else {
                    updates[prefKey] = ""
                }
            }
        }

        if (restoreCredentials && payload.credentials != null) {
            val creds = payload.credentials

            val effectiveAiProvider = creds.aiProvider?.trim()
                ?.takeIf { it in KNOWN_AI_PROVIDERS }
                ?.also {
                    updates["ai_provider"] = it
                    restoredCredentialCount++
                }
                ?: (existingPrefs["ai_provider"] as? String)?.takeIf { it in KNOWN_AI_PROVIDERS }
                ?: "deepseek"

            creds.aiModel?.trim()?.takeIf { it.isNotEmpty() }?.let {
                updates["ai_model"] = it
                restoredCredentialCount++
            }

            if (creds.customBaseUrl != null) {
                applySecretField("custom_base_url", creds.customBaseUrl)
            }

            val allAiProviders = linkedSetOf<String>().apply {
                addAll(creds.aiApiKeys.keys)
                if (!preserveExistingNonEmptyKeys) {
                    addAll(KNOWN_AI_PROVIDERS)
                }
            }
            allAiProviders.forEach { providerId ->
                if (providerId.isNotBlank() && providerId != "migrated_v1") {
                    applySecretField("api_key_$providerId", creds.aiApiKeys[providerId])
                }
            }

            // 同步旧版 api_key 字段以兼容直接读取逻辑
            val activeKeyAfterUpdate = (updates["api_key_$effectiveAiProvider"] as? String)
                ?: (existingPrefs["api_key_$effectiveAiProvider"] as? String)
            if (!activeKeyAfterUpdate.isNullOrBlank()) {
                updates["api_key"] = activeKeyAfterUpdate
            } else if (!preserveExistingNonEmptyKeys) {
                updates["api_key"] = ""
            }

            creds.aiCustomModels.forEach { (providerId, modelId) ->
                val cleanedModel = modelId.trim()
                if (providerId.isNotBlank() && cleanedModel.isNotEmpty()) {
                    updates["custom_model_$providerId"] = cleanedModel
                    restoredCredentialCount++
                }
            }

            creds.aiMultimodalFlags.forEach { (suffix, enabled) ->
                if (suffix.isNotBlank()) {
                    updates["multimodal_$suffix"] = enabled
                    restoredCredentialCount++
                }
            }

            creds.speechProvider?.trim()?.takeIf { it in KNOWN_SPEECH_PROVIDERS }?.let {
                updates["speech_provider"] = it
                restoredCredentialCount++
            }

            creds.speechCredentials.forEach { (providerId, fields) ->
                if (providerId.isNotBlank()) {
                    fields.forEach { (fieldId, value) ->
                        if (fieldId.isNotBlank()) {
                            applySecretField("speech_cred_${providerId}_$fieldId", value)
                        }
                    }
                }
            }

            if (creds.amapKey != null || !preserveExistingNonEmptyKeys) {
                applySecretField("amap_key", creds.amapKey)
            }

            // 统计本地已有但本次备份未覆盖的密钥，帮助用户感知未丢失本地密钥
            existingPrefs.forEach { (key, value) ->
                val isSecretKey = (key.startsWith("api_key_") && key != "api_key_migrated_v1") ||
                    key.startsWith("speech_cred_") ||
                    key == "amap_key"
                if (isSecretKey && key !in touchedSecretKeys && (value as? String)?.isNotBlank() == true) {
                    if (preserveExistingNonEmptyKeys) {
                        preservedLocalKeyCount++
                    } else {
                        updates[key] = ""
                    }
                }
            }
        }

        if (restorePreferences && payload.preferences != null) {
            val prefs = payload.preferences

            fun putPref(key: String, value: Any?) {
                if (value != null) {
                    updates[key] = value
                    restoredPreferenceCount++
                }
            }

            prefs.defaultFabAction?.trim()?.takeIf { it in VALID_FAB_ACTIONS }?.let {
                putPref("default_fab_action", it)
            }
            prefs.defaultHomeView?.trim()?.takeIf { it in VALID_HOME_VIEWS }?.let {
                putPref("default_home_view", it)
            }
            putPref("show_timeline_search_bar", prefs.showTimelineSearchBar)
            putPref("merge_timeline_expired_tasks", prefs.mergeTimelineExpiredTasks)
            prefs.ganttDefaultMode?.trim()?.takeIf { it in VALID_GANTT_MODES }?.let {
                putPref("gantt_default_mode", it)
            }

            // 校验 urgent < soon 范围合法性，避免配置错位
            val existingUrgent = (existingPrefs["deadline_urgent_hours"] as? Number)?.toInt() ?: 24
            val existingSoon = (existingPrefs["deadline_soon_hours"] as? Number)?.toInt() ?: 48
            val candidateUrgent = prefs.deadlineUrgentHours
            val candidateSoon = prefs.deadlineSoonHours
            if (candidateUrgent != null || candidateSoon != null) {
                val targetUrgent = candidateUrgent ?: existingUrgent
                val targetSoon = candidateSoon ?: existingSoon
                if (targetUrgent in 1..167 && targetSoon in 2..168 && targetUrgent < targetSoon) {
                    if (candidateUrgent != null) putPref("deadline_urgent_hours", targetUrgent)
                    if (candidateSoon != null) putPref("deadline_soon_hours", targetSoon)
                }
            }

            putPref("reminder_sound_enabled", prefs.reminderSoundEnabled)
            putPref("reminder_vibration_enabled", prefs.reminderVibrationEnabled)
            putPref("enable_ai_destination", prefs.enableAiDestination)
            putPref("location_footprint_enabled", prefs.locationFootprintEnabled)
            putPref("enable_ai_agent", prefs.enableAiAgent)
            putPref("enable_ai_auto_subtasks", prefs.enableAiAutoSubTasks)
            putPref("enable_ai_auto_reminders", prefs.enableAiAutoReminders)
            putPref("enable_auto_profile_analysis", prefs.enableAutoProfileAnalysis)
            putPref("calendar_auto_push", prefs.calendarAutoPush)
            putPref("calendar_push_include_done", prefs.calendarPushIncludeDone)
            prefs.calendarPullDaysAhead?.let { days ->
                putPref("calendar_pull_days_ahead", days.coerceIn(1, 365))
            }
            putPref("calendar_sync_reminders", prefs.calendarSyncReminders)
            putPref("ics_export_include_done", prefs.icsExportIncludeDone)
            putPref("schedule_advice_use_calendar", prefs.scheduleAdviceUseCalendar)
            prefs.appLanguage?.trim()?.lowercase()?.takeIf { it in AppLocaleManager.VALID_MODES }?.let {
                putPref(AppLocaleManager.KEY_APP_LANGUAGE, it)
            }
            putPref("auto_check_update_enabled", prefs.autoCheckUpdateEnabled)
            putPref("daily_advice_auto_enabled", prefs.dailyAdviceAutoEnabled)
            putPref("daily_advice_notify_enabled", prefs.dailyAdviceNotifyEnabled)
            prefs.dailyAdviceScheduleHour?.let { hour ->
                putPref("daily_advice_schedule_hour", hour.coerceIn(0, 23))
            }
            prefs.dailyAdviceScheduleMinute?.let { minute ->
                putPref("daily_advice_schedule_minute", minute.coerceIn(0, 59))
            }
        }

        return updates to SettingsImportStats(
            restoredCredentialCount = restoredCredentialCount,
            restoredPreferenceCount = restoredPreferenceCount,
            preservedLocalKeyCount = preservedLocalKeyCount
        )
    }

    private fun parseSpeechCredKey(prefKey: String): Pair<String, String>? {
        val rest = prefKey.removePrefix("speech_cred_")
        if (rest.isBlank()) return null
        for (known in KNOWN_SPEECH_PROVIDERS) {
            val prefix = "${known}_"
            if (rest.startsWith(prefix) && rest.length > prefix.length) {
                return known to rest.removePrefix(prefix)
            }
        }
        val splitIdx = rest.indexOf('_')
        if (splitIdx <= 0 || splitIdx >= rest.lastIndex) return null
        return rest.substring(0, splitIdx) to rest.substring(splitIdx + 1)
    }

    private fun countPreferenceItems(prefs: SettingsPreferencesBackup?): Int {
        if (prefs == null) return 0
        val fields = listOf<Any?>(
            prefs.defaultFabAction,
            prefs.defaultHomeView,
            prefs.showTimelineSearchBar,
            prefs.mergeTimelineExpiredTasks,
            prefs.ganttDefaultMode,
            prefs.deadlineUrgentHours,
            prefs.deadlineSoonHours,
            prefs.reminderSoundEnabled,
            prefs.reminderVibrationEnabled,
            prefs.enableAiDestination,
            prefs.locationFootprintEnabled,
            prefs.enableAiAgent,
            prefs.enableAiAutoSubTasks,
            prefs.enableAiAutoReminders,
            prefs.enableAutoProfileAnalysis,
            prefs.calendarAutoPush,
            prefs.calendarPushIncludeDone,
            prefs.calendarPullDaysAhead,
            prefs.calendarSyncReminders,
            prefs.icsExportIncludeDone,
            prefs.scheduleAdviceUseCalendar,
            prefs.appLanguage,
            prefs.autoCheckUpdateEnabled,
            prefs.dailyAdviceAutoEnabled,
            prefs.dailyAdviceNotifyEnabled,
            prefs.dailyAdviceScheduleHour,
            prefs.dailyAdviceScheduleMinute
        )
        return fields.count { it != null }
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, AES_KEY_BITS)
        val factory = SecretKeyFactory.getInstance(EncryptedSettingsEnvelope.KDF_PBKDF2_SHA256)
        val keyBytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }
}
