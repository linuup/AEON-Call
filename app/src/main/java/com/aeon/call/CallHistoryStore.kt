package com.aeon.call

import android.content.Context
import com.aeon.call.NumberParser.DialMode
import com.aeon.call.NumberParser.ParsedNumber
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地持久化拨打记录存储（基于 SharedPreferences + JSON，零额外依赖）。
 * 同时用于支撑“短时间重复识别提醒”，即使重启 App 也能防止重复误拨。
 */
class CallHistoryStore(context: Context) {

    companion object {
        private const val PREF_NAME = "aeon_call_history"
        private const val KEY_RECORDS = "records_json"
        private const val MAX_RECORDS = 200
    }

    data class CallRecord(
        val id: Long,
        val phone: String,
        val ext: String?,
        val appendHash: Boolean,
        val modeName: String,
        val timestamp: Long
    ) {
        val hasExtension: Boolean get() = !ext.isNullOrBlank()

        fun toParsedNumber(): ParsedNumber = ParsedNumber(phone, ext, appendHash)

        fun dialMode(): DialMode =
            DialMode.entries.firstOrNull { it.name == modeName } ?: DialMode.AUTO_4S
    }

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getRecords(): List<CallRecord> {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<CallRecord>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val extVal = obj.optString("ext", "").takeIf { it.isNotBlank() }
                list.add(
                    CallRecord(
                        id = obj.optLong("id", obj.optLong("ts", 0L)),
                        phone = obj.getString("phone"),
                        ext = extVal,
                        appendHash = obj.optBoolean("hash", true),
                        modeName = obj.optString("mode", DialMode.AUTO_4S.name),
                        timestamp = obj.getLong("ts")
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addRecord(
        number: ParsedNumber,
        mode: DialMode,
        now: Long = System.currentTimeMillis()
    ): CallRecord {
        val list = getRecords().toMutableList()
        val record = CallRecord(
            id = now,
            phone = number.phone,
            ext = number.ext,
            appendHash = number.appendHash,
            modeName = mode.name,
            timestamp = now
        )
        list.add(0, record)
        val trimmed = if (list.size > MAX_RECORDS) list.subList(0, MAX_RECORDS) else list
        save(trimmed)
        return record
    }

    /**
     * 查询某号码最近一次拨打时间戳（用于短时间防重拨拦截）。
     */
    fun findLastDialTimestamp(number: ParsedNumber): Long? {
        return getRecords().firstOrNull {
            it.phone == number.phone && it.ext == number.ext
        }?.timestamp
    }

    fun deleteRecord(id: Long) {
        val updated = getRecords().filterNot { it.id == id }
        save(updated)
    }

    fun clearAll() {
        prefs.edit().remove(KEY_RECORDS).apply()
    }

    private fun save(records: List<CallRecord>) {
        val arr = JSONArray()
        for (item in records) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("phone", item.phone)
                put("ext", item.ext ?: "")
                put("hash", item.appendHash)
                put("mode", item.modeName)
                put("ts", item.timestamp)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_RECORDS, arr.toString()).apply()
    }
}
