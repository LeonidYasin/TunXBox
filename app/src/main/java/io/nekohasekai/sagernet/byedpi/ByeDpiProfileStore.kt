package io.nekohasekai.sagernet.byedpi

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import org.json.JSONObject
import java.util.Locale

data class ByeDpiProfileConfig(
    val mode: String = ByeDpiPresets.MODE_OFF,
    val autoPickedPresetId: String? = null,
    val chosenSpeedBps: Long = 0L,
    val chosenLatencyMs: Int = -1,
    val baselineSpeedBps: Long = 0L,
    val baselineLatencyMs: Int = -1,
    val lastTunedAtMs: Long = 0L,
)

/**
 * Persistent cross-process per-profile ByeDPI mode and auto-tune benchmark results
 * stored in Room `configurationStore` (keeps existing Kryo/ProxyEntity binary blobs untouched).
 */
object ByeDpiProfileStore {
    private const val KEY = "tunxbox_byedpi_profiles_v1"
    private const val KEY_AUTO_TUNE_BG = "tunxbox_byedpi_auto_tune_bg_v1"
    private const val MAX_ENTRIES = 256
    private val lock = Any()

    fun getConfig(profileId: Long): ByeDpiProfileConfig {
        if (profileId <= 0L) return ByeDpiProfileConfig()
        return synchronized(lock) { readAllLocked()[profileId] ?: ByeDpiProfileConfig() }
    }

    fun isAutoTuneInBackgroundEnabled(): Boolean {
        val raw = runCatching { DataStore.configurationStore.getString(KEY_AUTO_TUNE_BG) }.getOrNull()
        return raw != "0"
    }

    fun setAutoTuneInBackgroundEnabled(enabled: Boolean) {
        runCatching {
            DataStore.configurationStore.putString(KEY_AUTO_TUNE_BG, if (enabled) "1" else "0")
        }
    }

    fun setMode(profileId: Long, mode: String) {
        if (profileId <= 0L) return
        updateLocked(profileId) { current ->
            current.copy(mode = mode)
        }
    }

    fun recordAutoTuneDecision(
        profileId: Long,
        decision: ByeDpiTuneDecision,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (profileId <= 0L) return
        updateLocked(profileId) {
            ByeDpiProfileConfig(
                mode = ByeDpiPresets.MODE_AUTO,
                autoPickedPresetId = decision.chosenModeOrPresetId,
                chosenSpeedBps = decision.chosenSpeedBps,
                chosenLatencyMs = decision.chosenLatencyMs,
                baselineSpeedBps = decision.baselineSpeedBps,
                baselineLatencyMs = decision.baselineLatencyMs,
                lastTunedAtMs = nowMs,
            )
        }
    }

    fun resolveEffectivePreset(
        entity: ProxyEntity,
        outerBean: AbstractBean?,
        overridePresetId: String? = null,
    ): ByeDpiPreset? {
        val isStandalone = ByeDpiPresets.isStandaloneByeDpiBean(outerBean)
        if (!ByeDpiPresets.supportsByeDpiBean(outerBean)) return null

        if (overridePresetId != null) {
            return when (overridePresetId) {
                ByeDpiPresets.MODE_OFF -> if (isStandalone) ByeDpiPresets.defaultStandalonePreset() else null
                else -> ByeDpiPresets.findPreset(overridePresetId)
                    ?: if (isStandalone) ByeDpiPresets.defaultStandalonePreset() else null
            }
        }

        val cfg = getConfig(entity.id)
        val effectiveId = ByeDpiPresets.resolveEffectivePresetId(
            configuredMode = cfg.mode,
            autoPickedPresetId = cfg.autoPickedPresetId,
            isStandalone = isStandalone,
        )
        return ByeDpiPresets.findPreset(effectiveId)
    }

    fun formatStatusLabel(profileId: Long, entity: ProxyEntity?): String? {
        val bean = runCatching { entity?.requireBean() }.getOrNull()
        val isStandalone = ByeDpiPresets.isStandaloneByeDpiBean(bean)
        val cfg = getConfig(profileId)
        val effective = ByeDpiPresets.resolveEffectivePresetId(cfg.mode, cfg.autoPickedPresetId, isStandalone)
        val preset = ByeDpiPresets.findPreset(effective)
        return when {
            cfg.mode == ByeDpiPresets.MODE_AUTO -> {
                val chosenLabel = preset?.shortLabel ?: "напрямую"
                val speed = formatMbpsShort(cfg.chosenSpeedBps)
                if (speed != null) "ByeDPI авто: $chosenLabel ($speed)" else "ByeDPI авто: $chosenLabel"
            }
            preset != null -> "ByeDPI: ${preset.shortLabel}"
            isStandalone -> "ByeDPI: ${ByeDpiPresets.defaultStandalonePreset().shortLabel}"
            else -> null
        }
    }

    suspend fun ensureStandaloneProfile(
        groupId: Long,
        presetId: String = ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID,
    ): ProxyEntity {
        val existing = SagerDatabase.proxyDao.getByGroup(groupId).firstOrNull {
            ByeDpiPresets.isStandaloneByeDpiBean(runCatching { it.requireBean() }.getOrNull())
        }
        val preset = ByeDpiPresets.findPreset(presetId) ?: ByeDpiPresets.defaultStandalonePreset()
        if (existing != null) {
            setMode(existing.id, preset.id)
            return existing
        }
        val bean = SOCKSBean().apply {
            name = "ByeDPI · Локальный обход DPI"
            serverAddress = ByeDpiPresets.STANDALONE_HOST
            serverPort = ByeDpiPresets.STANDALONE_PORT
            protocol = SOCKSBean.PROTOCOL_SOCKS5
        }
        val created = ProfileManager.createProfile(groupId, bean)
        setMode(created.id, preset.id)
        return created
    }

    fun formatMbpsShort(bytesPerSecond: Long): String? {
        if (bytesPerSecond <= 0L) return null
        val mbps = (bytesPerSecond * 8.0) / 1_000_000.0
        return if (mbps >= 10.0) {
            String.format(Locale.US, "%.0f Мбит/с", mbps)
        } else {
            String.format(Locale.US, "%.1f Мбит/с", mbps)
        }
    }

    private inline fun updateLocked(
        profileId: Long,
        transform: (ByeDpiProfileConfig) -> ByeDpiProfileConfig,
    ) {
        synchronized(lock) {
            val all = readAllLocked().toMutableMap()
            all[profileId] = transform(all[profileId] ?: ByeDpiProfileConfig())
            if (all.size > MAX_ENTRIES) {
                val keep = all.entries.sortedByDescending { it.value.lastTunedAtMs }.take(MAX_ENTRIES)
                all.clear()
                keep.forEach { (k, v) -> all[k] = v }
            }
            writeAllLocked(all)
        }
    }

    private fun readAllLocked(): Map<Long, ByeDpiProfileConfig> {
        val raw = runCatching { DataStore.configurationStore.getString(KEY) }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<Long, ByeDpiProfileConfig>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val id = key.toLongOrNull() ?: continue
            val item = obj.optJSONObject(key) ?: continue
            out[id] = ByeDpiProfileConfig(
                mode = item.optString("m", ByeDpiPresets.MODE_OFF),
                autoPickedPresetId = item.optString("ap", "").ifBlank { null },
                chosenSpeedBps = item.optLong("cs", 0L),
                chosenLatencyMs = item.optInt("cl", -1),
                baselineSpeedBps = item.optLong("bs", 0L),
                baselineLatencyMs = item.optInt("bl", -1),
                lastTunedAtMs = item.optLong("t", 0L),
            )
        }
        return out
    }

    private fun writeAllLocked(map: Map<Long, ByeDpiProfileConfig>) {
        val obj = JSONObject()
        map.forEach { (id, cfg) ->
            obj.put(
                id.toString(),
                JSONObject()
                    .put("m", cfg.mode)
                    .put("ap", cfg.autoPickedPresetId ?: "")
                    .put("cs", cfg.chosenSpeedBps)
                    .put("cl", cfg.chosenLatencyMs)
                    .put("bs", cfg.baselineSpeedBps)
                    .put("bl", cfg.baselineLatencyMs)
                    .put("t", cfg.lastTunedAtMs),
            )
        }
        DataStore.configurationStore.putString(KEY, obj.toString())
    }
}
