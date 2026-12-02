package com.justtobesafe.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val OWNER = "00000000-0000-4000-8000-000000000001"
private const val HOME = "00000000-0000-4000-8000-000000000010"
private const val OTHER = "00000000-0000-4000-8000-000000000020"

private class MemoryState : HouseholdStateStore {
    private var json = "{}"
    override fun read() = JSONObject(json)
    override fun write(state: JSONObject) { json = state.toString() }
}

private class TestApi : HouseholdApi {
    var offline = false
    var loseResponse = false
    var revoked = false
    var editor = true
    var loggedOut = false
    var authRejected = false
    var refreshes = 0
    var posts = 0
    var revision = 0L
    var point = ""
    private val receipts = mutableMapOf<String, Pair<String, Long>>()

    private val home get() = JSONObject().put("id", HOME).put("name", "Fictional household")
    private fun session() = JSONObject().put("user", JSONObject().put("id", OWNER))
        .put("access_token", "synthetic-access").put("refresh_token", "synthetic-refresh").put("expires_in", 1000)
    override fun signIn(email: String, password: String) = session()
    override fun refresh(token: String): JSONObject {
        if (authRejected) throw HouseholdApiFailure(400, "refresh_token_not_found")
        refreshes++
        return session()
    }
    override fun signOut(access: String) { loggedOut = true }
    override fun households(access: String): JSONArray {
        if (offline) throw IOException()
        return JSONArray(if (revoked) emptyList<JSONObject>() else listOf(home, JSONObject().put("id", OTHER)))
    }
    override fun snapshot(access: String, id: String): JSONObject? = if (revoked) null else
        JSONObject().put("household", home.put("owner_id", if (editor) OWNER else OTHER))
            .put("members", if (editor) JSONArray() else JSONArray(listOf(JSONObject().put("user_id", OWNER).put("role", "viewer"))))
            .put("plan", if (revision == 0L) JSONObject.NULL else JSONObject().put("revision", revision).put("meeting_point", point))
            .put("tasks", JSONArray()).put("pantry", JSONArray()).put("dependants", JSONArray())
    override fun invites(access: String, id: String) = JSONArray()

    override fun command(access: String, action: String, id: String?, payload: JSONObject): JSONObject {
        posts++
        check(action == "plan" && id == HOME)
        val key = payload.getString("mutation_id")
        val result = receipts[key]
        if (result != null) {
            check(result.first == payload.toString())
            return JSONObject().put("revision", result.second)
        }
        if (revision != payload.getLong("expected_revision")) throw HouseholdApiFailure(409, "40001")
        revision++
        point = payload.getString("meeting_point")
        receipts[key] = payload.toString() to revision
        if (loseResponse) {
            loseResponse = false
            throw IOException()
        }
        return JSONObject().put("revision", revision)
    }
}

fun main() {
    val api = TestApi()
    val storage = MemoryState()
    var time = 100L
    var model = HouseholdWorkspace(api, storage) { time }
    fun plan(point: String, revision: Long) = JSONObject().put("meeting_point", point).put("expected_revision", revision)
    model.signIn("owner@example.invalid", "fixture")
    model.select(HOME)
    check(model.role == "owner")
    api.offline = true
    model.queue("plan", plan("Blue bench", 0))
    check(runCatching { model.sync() }.exceptionOrNull() is IOException)
    val firstKey = model.queue.single().getJSONObject("body").getString("mutation_id")
    check(runCatching { model.select(OTHER) }.exceptionOrNull() is HouseholdNotice)
    check(runCatching { model.queue("plan", plan("Unsafe duplicate", 0)) }.exceptionOrNull() is HouseholdNotice)
    model = HouseholdWorkspace(api, storage) { time }
    model.load()
    check(model.queue.single().getJSONObject("body").getString("mutation_id") == firstKey)
    api.offline = false
    api.loseResponse = true
    check(runCatching { model.sync() }.exceptionOrNull() is IOException)
    check(api.revision == 1L && model.queue.size == 1)
    model.sync()
    check(api.posts == 2 && api.revision == 1L && model.queue.isEmpty())
    check(model.snapshot!!.getJSONObject("plan").getString("meeting_point") == "Blue bench")

    model.queue("plan", plan("East gate", 1))
    api.revision = 2
    api.point = "West gate"
    model.sync()
    val conflicted = model.queue.single()
    check(conflicted.getString("status") == "conflict")
    check(model.export().contains("West gate"))
    val conflictKey = conflicted.getJSONObject("body").getString("mutation_id")
    check(conflictKey != firstKey)
    val before = api.posts
    model.sync()
    check(api.posts == before && api.point == "West gate")
    check(runCatching { model.retryAgainst(conflictKey, 1) }.exceptionOrNull() is HouseholdNotice)
    model.retryAgainst(conflictKey, 2)
    check(api.point == "East gate" && api.revision == 3L && model.queue.isEmpty())

    model.queue("plan", plan("Do not upload", 3))
    api.editor = false
    model.sync()
    check(model.role == "viewer" && model.queue.isEmpty() && api.point == "East gate")
    check(runCatching { model.queue("plan", plan("Cannot edit", 3)) }.exceptionOrNull() is HouseholdNotice)
    api.editor = true
    model.sync()
    model.queue("plan", plan("Clear on removal", 3))
    api.revoked = true
    check(runCatching { model.sync() }.exceptionOrNull() is HouseholdNotice)
    check(model.selected == null && model.snapshot == null && model.queue.isEmpty() && model.households.isEmpty())
    check(storage.read().optJSONObject("snapshot") == null)

    time += 1100
    api.revoked = false
    model.sync()
    check(api.refreshes == 1)
    model.select(HOME)
    time += 1100
    api.authRejected = true
    check(runCatching { model.sync() }.exceptionOrNull() is HouseholdNotice)
    check(!model.signedIn && model.snapshot == null && storage.read().length() == 0)
    api.authRejected = false
    model.signIn("owner@example.invalid", "fixture")
    model.signOut()
    check(api.loggedOut && storage.read().length() == 0)
    println("Household workspace smoke passed: offline restart, lost reply replay, conflict, role downgrade, revocation, token refresh, logout.")
}
