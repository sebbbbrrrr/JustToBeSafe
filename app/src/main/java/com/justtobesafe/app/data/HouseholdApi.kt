package com.justtobesafe.app.data

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal class HouseholdApiFailure(val status: Int, val code: String) : Exception()

internal interface HouseholdApi {
    fun signIn(email: String, password: String): JSONObject
    fun refresh(token: String): JSONObject
    fun signOut(access: String)
    fun households(access: String): JSONArray
    fun snapshot(access: String, id: String): JSONObject?
    fun invites(access: String, id: String): JSONArray
    fun command(access: String, action: String, id: String?, payload: JSONObject): JSONObject
}

internal class SupabaseHouseholdApi(private val project: String, private val key: String) : HouseholdApi {
    init {
        require(project.matches(Regex("[a-z]{20}")))
        require(key.matches(Regex("sb_publishable_[A-Za-z0-9_-]+")))
    }

    override fun signIn(email: String, password: String) =
        request("/auth/v1/token?grant_type=password", body = JSONObject().put("email", email).put("password", password)) as JSONObject

    override fun refresh(token: String) =
        request("/auth/v1/token?grant_type=refresh_token", body = JSONObject().put("refresh_token", token)) as JSONObject

    override fun signOut(access: String) { request("/auth/v1/logout?scope=local", access, JSONObject()) }

    override fun households(access: String) =
        request("/rest/v1/households?select=id,name&order=name,id", access) as JSONArray

    override fun snapshot(access: String, id: String) =
        request("/rest/v1/rpc/household_snapshot", access, JSONObject().put("p_household", id)) as? JSONObject

    override fun invites(access: String, id: String): JSONArray {
        require(java.util.UUID.fromString(id).toString() == id)
        return request("/rest/v1/household_invites?household_id=eq.$id&select=id,role,expires_at,consumed_at,revoked_at&order=expires_at.desc", access) as JSONArray
    }

    override fun command(access: String, action: String, id: String?, payload: JSONObject) =
        request("/rest/v1/rpc/household_command", access, JSONObject().put("p_action", action)
            .put("p_household", id ?: JSONObject.NULL).put("p_payload", payload)) as JSONObject

    private fun request(path: String, access: String? = null, body: JSONObject? = null): Any? {
        val connection = URI("https://$project.supabase.co$path").toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 12_000
            connection.useCaches = false
            connection.setRequestProperty("apikey", key)
            connection.setRequestProperty("Accept", "application/json")
            if (access != null) connection.setRequestProperty("Authorization", "Bearer $access")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val success = status in 200..299
            val stream = if (success) connection.inputStream else connection.errorStream
            val limit = 4 * 1024 * 1024
            val raw = stream?.buffered()?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > limit) throw java.io.IOException()
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }.orEmpty()
            if (!success) {
                val code = runCatching { JSONObject(raw).optString("code") }.getOrDefault("")
                throw HouseholdApiFailure(status, code)
            }
            return if (raw.isBlank()) null else JSONTokener(raw).nextValue()
        } finally {
            connection.disconnect()
        }
    }
}
