package com.justtobesafe.app.ui.screens

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.justtobesafe.app.BuildConfig
import com.justtobesafe.app.data.EncryptedHouseholdState
import com.justtobesafe.app.data.HouseholdApiFailure
import com.justtobesafe.app.data.HouseholdNotice
import com.justtobesafe.app.data.HouseholdWorkspace
import com.justtobesafe.app.data.SupabaseHouseholdApi
import com.justtobesafe.app.data.objects
import com.justtobesafe.app.data.sharedConflictVersion
import com.justtobesafe.app.ui.components.SoftCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

private object SharedHouseholdController {
    val gate = Mutex()
    private var workspace: HouseholdWorkspace? = null

    fun get(context: Context): HouseholdWorkspace = synchronized(this) {
        workspace ?: HouseholdWorkspace(
            SupabaseHouseholdApi(BuildConfig.FAMILY_PROJECT, BuildConfig.FAMILY_KEY),
            EncryptedHouseholdState(context, BuildConfig.FAMILY_PROJECT)
        ).also { workspace = it }
    }
}

private data class EditField(val label: String, val initial: String = "", val limit: Int = 60,
    val required: Boolean = true, val type: KeyboardType = KeyboardType.Text)
private data class EditForm(val title: String, val fields: List<EditField>, val save: (List<String>) -> Unit)
private data class Confirmation(val title: String, val description: String, val accept: () -> Unit)

@Composable
internal fun SharedHouseholdScreen() {
    if (BuildConfig.FAMILY_PROJECT.isBlank()) {
        Text("Shared households are off in this build. Local inventory and plans still work.",
            modifier = Modifier.padding(16.dp))
        return
    }
    val context = LocalContext.current
    val workspace = remember(context) { SharedHouseholdController.get(context) }
    val gate = SharedHouseholdController.gate
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var invite by remember { mutableStateOf<String?>(null) }
    var activeInvites by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var form by remember { mutableStateOf<EditForm?>(null) }
    var confirm by remember { mutableStateOf<Confirmation?>(null) }
    var exportHouseholdId by remember { mutableStateOf<String?>(null) }

    // Capture an immutable UI view under the same lock as the disk/network operations.
    var rendered by remember { mutableStateOf(WorkspaceView()) }
    suspend fun runAction(block: suspend HouseholdWorkspace.() -> Unit) {
        gate.withLock {
            busy = true
            message = null
            val oldSelection = rendered.selected
            try {
                withContext(Dispatchers.IO) { workspace.load(); workspace.block() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (notice: HouseholdNotice) {
                message = notice.message
            } catch (_: java.io.IOException) {
                message = if (workspace.queue.isNotEmpty()) "Sync could not finish. Encrypted unsent edits are listed below."
                    else "Could not reach sync or save securely. Check your connection and try again."
            } catch (_: HouseholdApiFailure) {
                message = "The service could not complete that request. Refresh before trying again."
            } catch (_: Exception) {
                message = "Shared data could not be opened or saved securely."
            } finally {
                rendered = WorkspaceView(workspace.signedIn, workspace.households, workspace.selected,
                    workspace.snapshot, workspace.queue, workspace.role, workspace.userId, workspace.lastChecked)
                if (oldSelection != rendered.selected || rendered.role != "owner") {
                    invite = null
                    activeInvites = emptyList()
                }
                if (!rendered.signedIn) exportHouseholdId = null
                busy = false
            }
        }
    }

    val act: (suspend HouseholdWorkspace.() -> Unit) -> Unit = { block ->
        if (!busy && !gate.isLocked) scope.launch { runAction(block) }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val exported = exportHouseholdId
        exportHouseholdId = null
        if (uri != null && exported != null) scope.launch {
            runAction {
                // Re-check server access after the potentially long document picker.
                if (selected != exported) throw HouseholdNotice("Household selection changed. No data exported.")
                val latest = export()
                context.contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(latest.toByteArray(Charsets.UTF_8))
                } ?: throw java.io.IOException()
                withContext(Dispatchers.Main) { message = "Household export saved." }
            }
        }
    }
    LaunchedEffect(exportHouseholdId) {
        if (exportHouseholdId != null) exportLauncher.launch("justincase-household.json")
    }

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                if (!gate.isLocked) runAction { sync() }
                delay(30_000)
            }
        }
    }

    fun write(action: String, payload: JSONObject) = act { queue(action, payload); sync() }
    fun manage(action: String, payload: JSONObject = JSONObject()) = act { command(action, payload); sync() }
    fun field(title: String, spec: EditField, save: (String) -> Unit) {
        form = EditForm(title, listOf(spec)) { values -> save(values.single()) }
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Shared household", style = MaterialTheme.typography.headlineSmall)
            Text("Private validation only. Use fictional data. Your existing pantry, plans and contacts stay on this device.")
            if (busy) Text("Checking shared data…")
            if (message != null) Text(message.orEmpty(), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (!rendered.signedIn) {
            item {
                var email by remember { mutableStateOf("") }
                var password by remember { mutableStateOf("") }
                OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), label = { Text("Test account email") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), singleLine = true)
                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Password") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(), singleLine = true)
                Button(enabled = !busy && email.isNotBlank() && password.isNotEmpty(), onClick = {
                    val address = email
                    val secret = password
                    password = ""
                    act { signIn(address, secret) }
                }) { Text("Sign in") }
                Text("Sign-ups are closed. Use a provisioned test account.")
            }
        } else {
            item {
                TextButton(enabled = !busy, onClick = { act { sync() } }) { Text("Sync now") }
                TextButton(enabled = !busy, onClick = {
                    confirm = Confirmation("Sign out?", "This clears shared data and any unsent edits from this device.") {
                        act { signOut() }
                    }
                }) { Text("Sign out") }
            }
            item {
                HouseholdCard("Choose a household") {
                    rendered.households.forEach { home ->
                        val id = home.getString("id")
                        TextButton(enabled = !busy && id != rendered.selected, onClick = { act { select(id) } }) {
                            Text(home.getString("name") + if (id == rendered.selected) " (selected)" else "")
                        }
                    }
                    TextButton(enabled = !busy && rendered.queue.isEmpty(), onClick = {
                        field("Create a shared household", EditField("Fictional household name")) { name ->
                            act { select(command("create", JSONObject().put("name", name), global = true).getString("household_id")) }
                        }
                    }) { Text("Create household") }
                    TextButton(enabled = !busy && rendered.queue.isEmpty(), onClick = {
                        field("Join a shared household", EditField("Single-use invite code", limit = 36)) { token ->
                            act { select(command("accept_invite", JSONObject().put("token", token), global = true).getString("household_id")) }
                        }
                    }) { Text("Enter invite code") }
                }
            }
            val snapshot = rendered.snapshot
            if (snapshot != null) {
                val editable = rendered.role == "editor" || rendered.role == "owner"
                val home = snapshot.getJSONObject("household")
                item {
                    Text(home.getString("name"), style = MaterialTheme.typography.titleLarge)
                    Text("Role: ${rendered.role ?: "unknown"}")
                    if (rendered.checked > 0) {
                        val localTime = java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm")
                            .withZone(java.time.ZoneId.systemDefault()).format(Instant.ofEpochSecond(rendered.checked))
                        Text("Last checked: $localTime. Access and changes may be out of date offline.")
                    }
                }
                if (rendered.queue.isNotEmpty()) item {
                    HouseholdCard("Unsent edits (${rendered.queue.size})") {
                        rendered.queue.forEach { edit ->
                            val payload = edit.getJSONObject("body")
                            val label = when (edit.getString("action")) {
                                "pantry" -> payload.optString("name").ifEmpty { "Remove pantry item" }
                                "plan" -> "Meeting point"
                                else -> payload.optString("title").ifEmpty { "Remove task" }
                            }
                            val status = when (edit.optString("status")) {
                                "conflict" -> "Changed on another device. Review the latest version before reapplying."
                                "rejected" -> "Not accepted. Check the current version before trying again."
                                else -> "Waiting to sync"
                            }
                            Text("$label · $status")
                            val current = if (edit.optString("status") == "conflict")
                                sharedConflictVersion(snapshot, edit) else null
                            if (editable && current != null) {
                                val currentLabel = when (edit.getString("action")) {
                                    "plan" -> current.getString("meeting_point").ifBlank { "(empty)" }
                                    "pantry" -> "${current.getString("name")} × ${current.getInt("quantity")} · ${current.getString("location")}"
                                    else -> current.getString("title") + if (current.getBoolean("completed")) " (done)" else " (to do)"
                                }
                                val mine = when {
                                    payload.optBoolean("delete") -> "Remove item"
                                    edit.getString("action") == "plan" -> payload.getString("meeting_point").ifBlank { "(empty)" }
                                    edit.getString("action") == "pantry" -> "$label × ${payload.getInt("quantity")} · ${payload.getString("location")}"
                                    else -> label + if (payload.optBoolean("completed")) " (done)" else " (to do)"
                                }
                                Text("Online: $currentLabel")
                                Text("Your edit: $mine")
                                TextButton(enabled = !busy, onClick = {
                                    confirm = Confirmation("Apply your edit?", "This replaces the online version shown above with your edit.") {
                                        act { retryAgainst(payload.getString("mutation_id"), current.getLong("revision")) }
                                    }
                                }) { Text("Apply my edit") }
                            }
                            TextButton(enabled = !busy, onClick = {
                                confirm = Confirmation("Discard this edit?", "This does not change the online version.") {
                                    act { discard(payload.getString("mutation_id")) }
                                }
                            }) { Text("Discard edit") }
                        }
                    }
                }
                item {
                    val plan = snapshot.optJSONObject("plan")
                    HouseholdCard("Shared plan") {
                        Text(plan?.optString("meeting_point")?.ifBlank { "No meeting point set" } ?: "No meeting point set")
                        if (editable) TextButton(enabled = !busy, onClick = {
                            field("Shared meeting point", EditField("Fictional meeting point",
                                plan?.optString("meeting_point").orEmpty(), 240, required = false)) {
                                write("plan", JSONObject().put("meeting_point", it)
                                    .put("expected_revision", plan?.getLong("revision") ?: 0))
                            }
                        }) { Text("Edit meeting point") }
                        Text("Private contacts and personal notes are never shared here.")
                    }
                }
                item {
                    HouseholdCard("Shared tasks") {
                        snapshot.getJSONArray("tasks").objects().filter { it.isNull("deleted_at") }.forEach { task ->
                            val id = task.getString("id")
                            val revision = task.getLong("revision")
                            val title = task.getString("title")
                            val done = task.getBoolean("completed")
                            fun editTask(value: String, completed: Boolean) {
                                write("task", JSONObject().put("id", id).put("expected_revision", revision)
                                    .put("title", value).put("completed", completed))
                            }
                            Text((if (done) "Done · " else "To do · ") + title)
                            if (editable) {
                                TextButton(enabled = !busy, onClick = { editTask(title, !done) }) {
                                    Text(if (done) "Reopen task" else "Mark done")
                                }
                                TextButton(enabled = !busy, onClick = {
                                    field("Edit shared task", EditField("Title", title, 160)) { editTask(it, done) }
                                }) { Text("Edit task") }
                                TextButton(enabled = !busy, onClick = {
                                    confirm = Confirmation("Remove task?", title) {
                                        write("task", JSONObject().put("id", id).put("expected_revision", revision).put("delete", true))
                                    }
                                }) { Text("Remove task") }
                            }
                        }
                        if (editable) TextButton(enabled = !busy, onClick = {
                            field("Add shared task", EditField("Title", limit = 160)) {
                                write("task", JSONObject().put("id", UUID.randomUUID().toString()).put("expected_revision", 0)
                                    .put("title", it).put("completed", false))
                            }
                        }) { Text("Add task") }
                    }
                }
                item {
                    HouseholdCard("Shared pantry") {
                        fun editPantry(row: JSONObject?) {
                            form = pantryForm(row) { patch -> write("pantry", patch) }
                        }
                        snapshot.getJSONArray("pantry").objects().filter { it.isNull("deleted_at") }.forEach { row ->
                            val name = row.getString("name")
                            val reserve = if (row.getBoolean("emergency_reserve")) " · Reserve" else ""
                            Text("$name × ${row.getInt("quantity")} · ${row.getString("location")}$reserve")
                            if (editable) {
                                TextButton(enabled = !busy, onClick = { editPantry(row) }) { Text("Edit pantry item") }
                                TextButton(enabled = !busy, onClick = {
                                    confirm = Confirmation("Remove pantry item?", name) {
                                        write("pantry", JSONObject().put("id", row.getString("id"))
                                            .put("expected_revision", row.getLong("revision")).put("delete", true))
                                    }
                                }) { Text("Remove pantry item") }
                            }
                        }
                        if (editable) TextButton(enabled = !busy, onClick = { editPantry(null) }) { Text("Add pantry item") }
                        Text("This shared pantry is separate from on-device items and scans.")
                    }
                }
                item {
                    HouseholdCard("Dependants and pets") {
                        snapshot.getJSONArray("dependants").objects().forEach { row ->
                            Text("${row.getString("nickname")} · ${row.getString("kind")}")
                            if (editable) TextButton(enabled = !busy, onClick = {
                                confirm = Confirmation("Remove nickname?", "This removes the entry for all members.") {
                                    manage("delete_dependant", JSONObject().put("id", row.getString("id")))
                                }
                            }) { Text("Remove nickname") }
                        }
                        if (editable) listOf("dependant", "pet").forEach { kind ->
                            TextButton(enabled = !busy, onClick = {
                                field("Add $kind", EditField("Fictional nickname", limit = 40)) {
                                    manage("add_dependant", JSONObject().put("kind", kind).put("nickname", it))
                                }
                            }) { Text("Add $kind") }
                        }
                    }
                }
                item {
                    HouseholdCard("Membership and access") {
                        Text(if (rendered.role == "owner") "You are the owner." else
                            "The owner manages invites and access.")
                        // The backend intentionally returns no accounts or email addresses.
                        snapshot.getJSONArray("members").objects().forEach { member ->
                            val id = member.getString("user_id")
                            val role = member.getString("role")
                            val label = if (id == rendered.userId) "You" else "Member ${id.takeLast(8)}"
                            Text("$label · $role")
                            if (rendered.role == "owner") {
                                val next = if (role == "editor") "viewer" else "editor"
                                TextButton(enabled = !busy, onClick = {
                                    confirm = Confirmation("Make $label a $next?", "This changes what they can edit.") {
                                        manage("set_role", JSONObject().put("user_id", id).put("role", next))
                                    }
                                }) { Text("Make $next") }
                                TextButton(enabled = !busy, onClick = {
                                    confirm = Confirmation("Remove $label?", "They will lose online access immediately.") {
                                        manage("remove_member", JSONObject().put("user_id", id))
                                    }
                                }) { Text("Remove access") }
                                TextButton(enabled = !busy, onClick = {
                                    confirm = Confirmation("Transfer ownership to $label?", "You will become an editor.") {
                                        manage("transfer", JSONObject().put("user_id", id))
                                    }
                                }) { Text("Transfer ownership") }
                            }
                        }
                        if (rendered.role == "owner") {
                            TextButton(enabled = !busy, onClick = {
                                field("Rename shared household", EditField("Name", home.getString("name"))) {
                                    manage("rename", JSONObject().put("name", it))
                                }
                            }) { Text("Rename shared household") }
                            listOf("editor", "viewer").forEach { role ->
                                TextButton(enabled = !busy, onClick = {
                                    act {
                                        val result = command("invite", JSONObject().put("role", role))
                                        val token = result.getString("token")
                                        withContext(Dispatchers.Main) { invite = token }
                                    }
                                }) { Text("Create $role invite") }
                            }
                            if (invite != null) {
                                Text("Single-use code: ${invite.orEmpty()}")
                                Text("Expires after 24 hours. Share only with the intended test member.")
                                TextButton(enabled = !busy, onClick = {
                                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                        .putExtra(Intent.EXTRA_TEXT, invite)
                                    context.startActivity(Intent.createChooser(send, "Share invite code"))
                                    invite = null
                                }) { Text("Share code") }
                                TextButton(onClick = { invite = null }) { Text("Hide code") }
                            }
                            TextButton(enabled = !busy, onClick = {
                                act {
                                    val current = activeInvites()
                                    withContext(Dispatchers.Main) { activeInvites = current }
                                }
                            }) { Text("List active invites") }
                            activeInvites.forEach { row ->
                                Text("Invite ${row.getString("id").takeLast(8)} · ${row.getString("role")}")
                                TextButton(enabled = !busy, onClick = {
                                    act {
                                        command("revoke_invite", JSONObject().put("invite_id", row.getString("id")))
                                        val current = activeInvites()
                                        withContext(Dispatchers.Main) {
                                            invite = null
                                            activeInvites = current
                                        }
                                    }
                                }) { Text("Revoke invite") }
                            }
                        }
                    }
                }
                item {
                    HouseholdCard("Shared data controls") {
                        TextButton(enabled = !busy && exportHouseholdId == null, onClick = {
                            confirm = Confirmation("Export shared household?", "The chosen file is not encrypted by this app.") {
                                act {
                                    val id = selected
                                    export()
                                    withContext(Dispatchers.Main) { exportHouseholdId = id }
                                }
                            }
                        }) { Text("Export household") }
                        val owner = rendered.role == "owner"
                        TextButton(enabled = !busy, onClick = {
                            confirm = Confirmation(if (owner) "Delete shared household?" else "Leave household?",
                                if (owner) "This permanently removes shared data and revokes everyone’s access."
                                else "This removes your access and clears unsent shared edits.") {
                                act { depart(owner) }
                            }
                        }) { Text(if (owner) "Delete shared household" else "Leave household") }
                    }
                }
            }
        }
    }

    form?.let { configured ->
        val values = remember(configured) { androidx.compose.runtime.mutableStateListOf(*configured.fields.map { it.initial }.toTypedArray()) }
        val valid = configured.fields.zip(values).all { (spec, value) ->
            (!spec.required || value.isNotBlank()) && value.length <= spec.limit && value.none { Character.isISOControl(it) }
        }
        AlertDialog(onDismissRequest = { form = null }, title = { Text(configured.title) }, text = {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(configured.fields.size) { index ->
                    val spec = configured.fields[index]
                    OutlinedTextField(values[index], { if (it.length <= spec.limit) values[index] = it },
                        Modifier.fillMaxWidth(), singleLine = true, label = { Text(spec.label) },
                        keyboardOptions = KeyboardOptions(keyboardType = spec.type))
                }
            }
        }, confirmButton = {
            TextButton(enabled = valid && !busy, onClick = {
                form = null
                configured.save(values.map { it.trim() })
            }) { Text("Save") }
        }, dismissButton = { TextButton(onClick = { form = null }) { Text("Cancel") } })
    }
    confirm?.let { choice ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(choice.title) },
            text = { Text(choice.description) },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                confirm = null
                choice.accept()
            }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
}

@Composable
private fun HouseholdCard(title: String, contents: @Composable () -> Unit) {
    SoftCard {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            contents()
        }
    }
}

private data class WorkspaceView(
    val signedIn: Boolean = false,
    val households: List<JSONObject> = emptyList(),
    val selected: String? = null,
    val snapshot: JSONObject? = null,
    val queue: List<JSONObject> = emptyList(),
    val role: String? = null,
    val userId: String = "",
    val checked: Long = 0
)

private fun pantryForm(row: JSONObject?, save: (JSONObject) -> Unit): EditForm {
    val expiry = row?.takeUnless { it.isNull("expires_on") }?.optString("expires_on").orEmpty()
    return EditForm(if (row == null) "Add shared pantry item" else "Edit shared pantry item", listOf(
        EditField("Name", row?.optString("name").orEmpty(), 120),
        EditField("Quantity (1–9999)", row?.optInt("quantity")?.toString() ?: "1", 4, type = KeyboardType.Number),
        EditField("Location", row?.optString("location") ?: "Pantry", 80),
        EditField("Brand", row?.optString("brand").orEmpty(), 120, required = false),
        EditField("Pack size", row?.optString("pack_size").orEmpty(), 80, required = false),
        EditField("Barcode (optional)", row?.optString("barcode").orEmpty(), 14, required = false, type = KeyboardType.Number),
        EditField("Expiry (YYYY-MM-DD)", expiry, 10, required = false),
        EditField("Emergency reserve (yes/no)", if (row?.optBoolean("emergency_reserve") == true) "yes" else "no", 3)
    )) { v ->
        save(JSONObject().put("id", row?.getString("id") ?: UUID.randomUUID().toString())
            .put("expected_revision", row?.getLong("revision") ?: 0)
            .put("name", v[0]).put("quantity", v[1]).put("location", v[2])
            .put("brand", v[3]).put("pack_size", v[4]).put("barcode", v[5])
            .put("expires_on", v[6]).put("emergency_reserve", v[7]))
    }
}
