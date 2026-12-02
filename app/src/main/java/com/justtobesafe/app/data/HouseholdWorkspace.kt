package com.justtobesafe.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal fun JSONArray.objects(): List<JSONObject> =
    (0 until length()).map { getJSONObject(it) }

internal interface HouseholdStateStore {
    fun read(): JSONObject
    fun write(state: JSONObject)
}

internal class HouseholdNotice(message: String) : Exception(message)

internal class HouseholdWorkspace(
    private val api: HouseholdApi,
    private val storage: HouseholdStateStore,
    private val now: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    var state = JSONObject()
        private set
    private var loaded = false
    val signedIn get() = state.optJSONObject("session") != null
    val userId get() = state.optJSONObject("session")?.optString("id").orEmpty()
    val households get() = state.optJSONArray("households")?.objects().orEmpty()
    val selected get() = state.optString("selected").ifEmpty { null }
    val snapshot get() = state.optJSONObject("snapshot")
    val queue get() = state.optJSONArray("queue")?.objects().orEmpty()
    val lastChecked get() = state.optLong("checked")
    val role: String? get() {
        val data = snapshot ?: return null
        if (data.getJSONObject("household").getString("owner_id") == userId) return "owner"
        return data.getJSONArray("members").objects().firstOrNull { it.getString("user_id") == userId }
            ?.getString("role")
    }
    val canEdit get() = role in listOf("owner", "editor")

    fun load() {
        if (!loaded) {
            state = storage.read()
            loaded = true
        }
    }

    private fun save(change: JSONObject.() -> Unit) {
        val next = JSONObject(state.toString()).apply(change)
        storage.write(next)
        state = next
    }

    private fun saveSession(response: JSONObject) {
        val id = response.optJSONObject("user")?.getString("id") ?: userId
        require(UUID.fromString(id).toString() == id)
        require(!signedIn || id == userId)
        val newSession = JSONObject().put("id", id).put("access", response.getString("access_token"))
            .put("refresh", response.getString("refresh_token")).put("expires", now() + response.getLong("expires_in"))
        save { put("session", newSession) }
    }

    fun signIn(email: String, password: String) {
        load()
        check(!signedIn)
        val response = try { api.signIn(email.trim(), password) } catch (e: HouseholdApiFailure) {
            if (e.status == 400 || e.status == 401) throw HouseholdNotice("Sign-in failed. Use a provisioned test account.")
            throw e
        }
        saveSession(response)
        sync()
    }

    private fun refreshSession() {
        try {
            saveSession(api.refresh(state.getJSONObject("session").getString("refresh")))
        } catch (e: HouseholdApiFailure) {
            if (e.status in setOf(400, 401, 403)) {
                clearAll()
                throw HouseholdNotice("Session ended. Shared data was cleared from this device.")
            }
            throw e
        }
    }

    private fun <T> authenticated(call: (String) -> T): T {
        val session = state.optJSONObject("session") ?: throw HouseholdNotice("Sign in first.")
        if (session.getLong("expires") <= now() + 30) refreshSession()
        try {
            return call(state.getJSONObject("session").getString("access"))
        } catch (e: HouseholdApiFailure) {
            if (e.status != 401) throw e
            refreshSession()
            return call(state.getJSONObject("session").getString("access"))
        }
    }

    private fun clearAll() {
        // Hide private data even if durable storage fails. Propagate the write error.
        state = JSONObject()
        storage.write(state)
    }

    fun signOut() {
        load()
        val access = state.optJSONObject("session")?.getString("access")
        clearAll()
        if (access != null) {
            try { api.signOut(access) } catch (_: Exception) {
                throw HouseholdNotice("Cleared this device. The server could not confirm session revocation.")
            }
        }
    }

    private fun JSONObject.clearSelected() {
        listOf("selected", "snapshot", "queue", "checked").forEach { remove(it) }
    }

    private fun clearAccess() {
        try { save { clearSelected() } } catch (e: Exception) {
            state.clearSelected()
            throw e
        }
    }

    fun select(id: String) {
        load()
        if (id != selected) {
            if (queue.isNotEmpty()) throw HouseholdNotice("Sync or discard queued edits before switching.")
            save { clearSelected(); put("selected", id) }
        }
        sync()
    }

    fun command(action: String, payload: JSONObject = JSONObject(), global: Boolean = false): JSONObject {
        load()
        return authenticated { api.command(it, action, if (global) null else selected, payload) }
    }

    fun depart(owner: Boolean) {
        if (selected == null) return
        command(if (owner) "delete_household" else "leave")
        clearAccess()
        sync()
    }

    fun activeInvites(): List<JSONObject> {
        val id = selected ?: return emptyList()
        if (role != "owner") return emptyList()
        return authenticated { api.invites(it, id) }.objects().filter {
            it.isNull("consumed_at") && it.isNull("revoked_at") &&
                runCatching { java.time.OffsetDateTime.parse(it.getString("expires_at")).toEpochSecond() > now() }
                    .getOrDefault(false)
        }
    }

    fun queue(action: String, body: JSONObject) {
        load()
        if (!canEdit || selected == null) throw HouseholdNotice("You don't have editing access.")
        require(action in setOf("pantry", "plan", "task"))
        if (action == "pantry" && !body.optBoolean("delete")) {
            val quantity = body.optInt("quantity")
            val reserve = body.optString("emergency_reserve").lowercase(java.util.Locale.ROOT)
            val barcode = body.optString("barcode")
            val expiry = body.optString("expires_on")
            val date = if (expiry.isBlank()) null else runCatching { java.time.LocalDate.parse(expiry) }.getOrNull()
            if (quantity !in 1..9999) throw HouseholdNotice("Enter a pantry quantity between 1 and 9999.")
            if (reserve !in listOf("yes", "no")) throw HouseholdNotice("Enter yes or no for emergency reserve.")
            if (barcode.isNotEmpty() && !barcode.matches(Regex("[0-9]{8,14}"))) {
                throw HouseholdNotice("Enter a barcode of 8 to 14 digits, or leave it blank.")
            }
            if (expiry.isNotEmpty() && (date == null || date.year !in 1900..9999)) {
                throw HouseholdNotice("Enter a valid expiry using YYYY-MM-DD, or leave it blank.")
            }
            body.put("quantity", quantity).put("emergency_reserve", reserve == "yes")
        }
        val entity = body.optString("id")
        if (queue.any { it.getString("action") == action && it.getJSONObject("body").optString("id") == entity }) {
            throw HouseholdNotice("This item already has a pending edit. Sync or discard it first.")
        }
        if (queue.size >= 100) throw HouseholdNotice("Sync or discard pending edits before adding more.")
        val payload = JSONObject(body.toString()).put("mutation_id", UUID.randomUUID().toString())
        save { put("queue", JSONArray(queue + JSONObject().put("action", action).put("body", payload))) }
    }

    fun discard(id: String) {
        save { put("queue", JSONArray(queue.filterNot { it.getJSONObject("body").getString("mutation_id") == id })) }
    }

    fun retryAgainst(id: String, observedRevision: Long) {
        if (!canEdit) throw HouseholdNotice("You don't have editing access.")
        val row = queue.singleOrNull {
            it.getJSONObject("body").getString("mutation_id") == id && it.optString("status") == "conflict"
        } ?: throw HouseholdNotice("This conflict is no longer pending.")
        if (currentRevision(row) != observedRevision) throw HouseholdNotice("The online version changed. Review it again.")
        save {
            val match = getJSONArray("queue").objects().single {
                it.getJSONObject("body").getString("mutation_id") == id
            }
            match.remove("status")
            match.getJSONObject("body").put("expected_revision", observedRevision)
                .put("mutation_id", UUID.randomUUID().toString())
        }
        sync()
    }

    private fun currentRevision(entry: JSONObject): Long? =
        sharedConflictVersion(snapshot, entry)?.getLong("revision")

    private fun flag(id: String, status: String) {
        save {
            val entries = optJSONArray("queue") ?: return@save
            entries.objects().firstOrNull { it.getJSONObject("body").getString("mutation_id") == id }
                ?.put("status", status)
        }
    }

    private fun fetchSnapshot(id: String): Boolean {
        val fresh = authenticated { api.snapshot(it, id) }
        if (fresh == null) {
            clearAccess()
            return false
        }
        // An online downgrade preserves the authorized read-only cache, but drops write intents.
        val stillEditor = fresh.getJSONObject("household").getString("owner_id") == userId ||
            fresh.getJSONArray("members").objects().any { it.getString("user_id") == userId && it.getString("role") == "editor" }
        save {
            put("snapshot", fresh)
            put("checked", now())
            if (!stillEditor) remove("queue")
        }
        return true
    }

    fun sync() {
        load()
        if (!signedIn) return
        val available = authenticated { api.households(it) }
        val id = selected
        if (id != null && available.objects().none { it.getString("id") == id }) {
            clearAccess()
            save { put("households", available) }
            throw HouseholdNotice("You no longer have access. The shared copy was removed from this device.")
        }
        save { put("households", available) }
        if (id == null || !fetchSnapshot(id)) return
        var applied = false
        for (entry in queue.filter { it.optString("status").isEmpty() }) {
            val payload = entry.getJSONObject("body")
            val mutation = payload.getString("mutation_id")
            try {
                authenticated { api.command(it, entry.getString("action"), id, payload) }
                discard(mutation)
                applied = true
            } catch (e: HouseholdApiFailure) {
                when {
                    e.code == "40001" -> flag(mutation, "conflict")
                    e.code == "42501" || e.status == 403 -> {
                        fetchSnapshot(id)
                        throw HouseholdNotice("Access changed. Shared permissions were refreshed.")
                    }
                    e.status == 400 || e.status == 409 -> flag(mutation, "rejected")
                    else -> throw e
                }
            }
        }
        if (applied || queue.any { it.optString("status") == "conflict" }) fetchSnapshot(id)
    }

    fun export(): String {
        val id = selected ?: throw HouseholdNotice("Choose a household first.")
        if (!fetchSnapshot(id)) throw HouseholdNotice("You no longer have access to this household.")
        val copy = JSONObject(snapshot!!.toString())
        // Exclude redacted tombstones from a human export.
        listOf("pantry", "tasks").forEach { type ->
            copy.put(type, JSONArray(copy.getJSONArray(type).objects().filter { it.isNull("deleted_at") }))
        }
        return copy.toString(2)
    }
}


internal fun sharedConflictVersion(snapshot: JSONObject?, entry: JSONObject): JSONObject? {
    val data = snapshot ?: return null
    val id = entry.getJSONObject("body").optString("id")
    val row = when (entry.getString("action")) {
        "plan" -> data.optJSONObject("plan")
        "task" -> data.getJSONArray("tasks").objects().find { it.getString("id") == id }
        "pantry" -> data.getJSONArray("pantry").objects().find { it.getString("id") == id }
        else -> null
    }
    return row?.takeIf { it.isNull("deleted_at") }
}
