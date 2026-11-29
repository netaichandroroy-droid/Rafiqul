package com.example.data

import android.content.Context
import androidx.core.content.edit
import com.example.model.MemberTakaJoma
import com.example.model.TakaJomaStatus
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class MemberTakaJomaStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun loadAll(): List<MemberTakaJoma> {
        synchronized(storeLock) {
            return loadAllLocked()
        }
    }

    private fun loadAllLocked(): List<MemberTakaJoma> {
        val rawFromPrefs = if (prefs.contains(KEY_SUBMISSIONS)) prefs.getString(KEY_SUBMISSIONS, null) else null
        val parsedFromPrefs = rawFromPrefs?.let { parseSubmissionsJson(it) }
        val prefsRevision = prefs.getLong(KEY_SUBMISSIONS_UPDATED_AT, 0L)

        val rawFromVault = DurableLocalVault.getSection(appContext, VAULT_SECTION)
        val parsedFromVault = rawFromVault?.let { parseSubmissionsJson(it) }
        val vaultRevision = DurableLocalVault.getSection(appContext, VAULT_UPDATED_AT_SECTION)
            ?.toLongOrNull() ?: 0L

        if (parsedFromPrefs != null && parsedFromVault != null) {
            val vaultIsNewer = vaultRevision > prefsRevision ||
                (parsedFromPrefs.isEmpty() && prefsRevision == 0L && parsedFromVault.isNotEmpty())
            if (vaultIsNewer) {
                prefs.edit(commit = true) {
                    putString(KEY_SUBMISSIONS, rawFromVault)
                    putLong(KEY_SUBMISSIONS_UPDATED_AT, vaultRevision)
                }
                return parsedFromVault
            }
            if (prefsRevision > vaultRevision || (parsedFromPrefs.isNotEmpty() && parsedFromVault.isEmpty() && vaultRevision == 0L)) {
                DurableLocalVault.putSection(appContext, VAULT_SECTION, rawFromPrefs)
                if (prefsRevision > 0L) {
                    DurableLocalVault.putSection(appContext, VAULT_UPDATED_AT_SECTION, prefsRevision.toString())
                }
            }
            return parsedFromPrefs
        }

        if (parsedFromPrefs != null) {
            if (rawFromVault == null) {
                DurableLocalVault.putSection(appContext, VAULT_SECTION, rawFromPrefs)
                if (prefsRevision > 0L) {
                    DurableLocalVault.putSection(appContext, VAULT_UPDATED_AT_SECTION, prefsRevision.toString())
                }
            }
            return parsedFromPrefs
        }

        if (parsedFromVault != null) {
            prefs.edit(commit = true) {
                putString(KEY_SUBMISSIONS, rawFromVault)
                putLong(KEY_SUBMISSIONS_UPDATED_AT, vaultRevision)
            }
            return parsedFromVault
        }
        return emptyList()
    }

    private fun parseSubmissionsJson(raw: String): List<MemberTakaJoma>? {
        return runCatching {
            val array = JSONArray(raw)
            val list = ArrayList<MemberTakaJoma>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() }
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                list.add(
                    MemberTakaJoma(
                        id = id,
                        memberId = obj.optString("memberId", "").trim(),
                        name = name,
                        code = obj.optString("code", "").trim(),
                        depot = obj.optString("depot", "").trim(),
                        designation = obj.optString("designation", "").trim(),
                        area = obj.optString("area", "").trim(),
                        bankName = obj.optString("bankName", "").trim(),
                        amount = obj.optDouble("amount", 0.0).takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0,
                        date = obj.optString("date", "").trim(),
                        note = obj.optString("note", "").trim(),
                        photoPath = obj.optString("photoPath", "").trim(),
                        slipHash = obj.optString("slipHash", "").trim(),
                        submittedByRole = obj.optString("submittedByRole", "MEMBER").ifBlank { "MEMBER" },
                        createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                        approvalStatus = TakaJomaStatus.fromRaw(
                            obj.optString("approvalStatus", TakaJomaStatus.APPROVED.wireValue)
                        ).wireValue,
                        reviewedAtMs = obj.optLong("reviewedAtMs", 0L)
                    )
                )
            }
            sortSubmissions(list)
        }.getOrNull()
    }

    fun loadForMember(memberId: String): List<MemberTakaJoma> {
        if (memberId.isBlank()) return emptyList()
        return loadAll().filter { it.memberId == memberId }
    }

    fun saveAll(submissions: List<MemberTakaJoma>) {
        saveAllVerified(submissions)
    }

    fun saveAllVerified(submissions: List<MemberTakaJoma>): Boolean {
        synchronized(storeLock) {
            return saveAllLocked(submissions)
        }
    }

    fun updateAtomic(
        transform: (List<MemberTakaJoma>) -> List<MemberTakaJoma>
    ): Result<List<MemberTakaJoma>> {
        synchronized(storeLock) {
            val current = loadAllLocked()
            val updated = sortSubmissions(transform(current))
            return if (saveAllLocked(updated)) {
                Result.success(updated)
            } else {
                Result.failure(IllegalStateException("Could not save deposit records to device storage."))
            }
        }
    }

    private fun saveAllLocked(submissions: List<MemberTakaJoma>): Boolean {
        val sorted = sortSubmissions(submissions)
        val array = JSONArray()
        for (item in sorted) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("memberId", item.memberId)
                put("name", item.name)
                put("code", item.code)
                put("depot", item.depot)
                put("designation", item.designation)
                put("area", item.area)
                put("bankName", item.bankName)
                put("amount", item.amount)
                put("date", item.date)
                put("note", item.note)
                put("photoPath", item.photoPath)
                put("slipHash", item.slipHash)
                put("submittedByRole", item.submittedByRole)
                put("createdAtMs", item.createdAtMs)
                put("approvalStatus", item.resolvedStatus.wireValue)
                put("reviewedAtMs", item.reviewedAtMs)
            }
            array.put(obj)
        }
        val json = array.toString()
        val prevPrefsRev = prefs.getLong(KEY_SUBMISSIONS_UPDATED_AT, 0L)
        val prevVaultRev = DurableLocalVault.getSection(appContext, VAULT_UPDATED_AT_SECTION)
            ?.toLongOrNull() ?: 0L
        val writeRevision = maxOf(System.currentTimeMillis(), maxOf(prevPrefsRev, prevVaultRev) + 1L)
        val prefsOk = prefs.edit()
            .putString(KEY_SUBMISSIONS, json)
            .putLong(KEY_SUBMISSIONS_UPDATED_AT, writeRevision)
            .commit()
        val vaultJsonOk = DurableLocalVault.putSection(appContext, VAULT_SECTION, json)
        val vaultRevOk = DurableLocalVault.putSection(appContext, VAULT_UPDATED_AT_SECTION, writeRevision.toString())
        return prefsOk || (vaultJsonOk && vaultRevOk)
    }

    fun isDuplicateSlip(slipHash: String, photoPath: String = ""): Boolean {
        val cleanHash = slipHash.trim()
        val cleanPath = photoPath.trim()
        if (cleanHash.isEmpty() && cleanPath.isEmpty()) return false
        return loadAll().any { existing ->
            (cleanHash.isNotEmpty() && existing.slipHash.equals(cleanHash, ignoreCase = true)) ||
                (cleanPath.isNotEmpty() && existing.photoPath == cleanPath)
        }
    }

    fun tryAddSubmission(entry: MemberTakaJoma): Result<List<MemberTakaJoma>> {
        synchronized(storeLock) {
            val current = loadAllLocked()
            if (current.any { it.id == entry.id }) {
                return Result.failure(
                    IllegalStateException("This deposit entry is already saved.")
                )
            }
            val cleanHash = entry.slipHash.trim()
            val cleanPath = entry.photoPath.trim()
            val hasDuplicateSlip = current.any { existing ->
                (cleanHash.isNotEmpty() && existing.slipHash.equals(cleanHash, ignoreCase = true)) ||
                    (cleanPath.isNotEmpty() && existing.photoPath == cleanPath)
            }
            if (hasDuplicateSlip) {
                return Result.failure(
                    IllegalStateException("This slip has already been submitted. Duplicate slips are not allowed.")
                )
            }
            val updated = sortSubmissions(listOf(entry) + current)
            if (!saveAllLocked(updated)) {
                return Result.failure(
                    IllegalStateException("Could not save deposit entry to device storage.")
                )
            }
            return Result.success(updated)
        }
    }

    fun addSubmission(entry: MemberTakaJoma): List<MemberTakaJoma> {
        return tryAddSubmission(entry).getOrElse { loadAll() }
    }

    fun tryUpdateApprovalStatus(
        submissionId: String,
        status: TakaJomaStatus,
        reviewedAtMs: Long = System.currentTimeMillis()
    ): Result<List<MemberTakaJoma>> {
        synchronized(storeLock) {
            val current = loadAllLocked()
            var changed = false
            val updated = sortSubmissions(
                current.map { item ->
                    if (item.id == submissionId) {
                        changed = true
                        item.copy(
                            approvalStatus = status.wireValue,
                            reviewedAtMs = reviewedAtMs
                        )
                    } else {
                        item
                    }
                }
            )
            if (changed && !saveAllLocked(updated)) {
                return Result.failure(
                    IllegalStateException("Could not save deposit approval status to device storage.")
                )
            }
            return Result.success(updated)
        }
    }

    fun updateApprovalStatus(
        submissionId: String,
        status: TakaJomaStatus,
        reviewedAtMs: Long = System.currentTimeMillis()
    ): List<MemberTakaJoma> {
        return tryUpdateApprovalStatus(submissionId, status, reviewedAtMs).getOrElse { loadAll() }
    }

    fun tryDeleteSubmission(
        submissionId: String,
        requesterMemberId: String? = null
    ): Result<List<MemberTakaJoma>> {
        synchronized(storeLock) {
            val current = loadAllLocked()
            val updated = sortSubmissions(
                current.filterNot { item ->
                    item.id == submissionId && (requesterMemberId == null || item.memberId == requesterMemberId)
                }
            )
            if (updated.size != current.size && !saveAllLocked(updated)) {
                return Result.failure(
                    IllegalStateException("Could not delete deposit record from device storage.")
                )
            }
            val scoped = if (requesterMemberId != null) {
                updated.filter { it.memberId == requesterMemberId }
            } else {
                updated
            }
            return Result.success(scoped)
        }
    }

    fun deleteSubmission(
        submissionId: String,
        requesterMemberId: String? = null
    ): List<MemberTakaJoma> {
        return tryDeleteSubmission(submissionId, requesterMemberId).getOrElse {
            if (requesterMemberId != null) loadForMember(requesterMemberId) else loadAll()
        }
    }

    private fun sortSubmissions(list: List<MemberTakaJoma>): List<MemberTakaJoma> {
        return list.sortedWith(
            compareByDescending<MemberTakaJoma> { it.date }
                .thenByDescending { it.createdAtMs }
        )
    }

    companion object {
        private val storeLock = Any()
        private const val PREFS_NAME = "hisab_member_taka_joma_prefs"
        private const val KEY_SUBMISSIONS = "submissions_json"
        private const val KEY_SUBMISSIONS_UPDATED_AT = "submissions_updated_at"
        private const val VAULT_SECTION = "taka_joma_json"
        private const val VAULT_UPDATED_AT_SECTION = "taka_joma_updated_at"
    }
}
