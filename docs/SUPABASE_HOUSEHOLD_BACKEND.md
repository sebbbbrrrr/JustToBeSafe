# JustInCase household backend (validation)

This is a private validation backend for the Android concept; it does not enable public sign-ups in the app, collect participant data, enable subscriptions or change local encrypted storage. Keep emergency content and alerts separate. No service-role key, credentials, real locations or household records belong in Git.

| Family roadmap | Server capability |
| --- | --- |
| F2 | Uses Supabase Auth user IDs; household create/rename; owner, editor and viewer roles; opaque 24-hour single-use/revocable invitation tokens, stored only as hashes. No invitation emails or user-account data are returned. |
| F3 | Shared pantry lines with UUIDs, backend revisions, replay-safe mutation IDs and redacted deletion markers. Existing catalogue and scanner remain local. |
| F4 | Shared text meeting point and checklist tasks with household permissions; contacts and personal plan notes remain local. |
| F5 | Optional dependant/pet nickname and kind only. No birth dates, health notes or coordinates. |
| F6 | Owner transfer to a current member, revocation, voluntary leave, deletion of the household and household-scoped JSON export. Ownership must be transferred or household deleted before deleting the owner's Auth account. Auth account deletion and account-wide export are separate release work. |

## Android validation client

See [Android shared household validation](SUPABASE_ANDROID_VALIDATION.md) for the opt-in client, access rules and current test coverage. The evidence below describes the original database-only rollout.

## Client contract and offline behaviour

- Call `household_command` with `p_action`, `p_household` and `p_payload`. `create` needs name; `invite` needs role (editor/viewer); `accept_invite` needs only token; `revoke_invite` needs invite_id. Owner commands are `rename`, `set_role`, `remove_member`, `transfer` and `delete_household`. Non-owners can `leave`. Roles are assigned in Postgres, never from user-editable JWT metadata. Do not log raw invite tokens.
- Editors and owners can write `pantry`, `plan` and `task`. Send a stable mutation_id, expected_revision (0 for creation), and client-generated id for pantry/task. Send the complete new value, or delete:true for pantry/task. Plan takes meeting_point; task takes title/completed; pantry uses name, quantity, barcode, brand, pack_size, location, expires_on and emergency_reserve. `add_dependant` takes kind and nickname; `delete_dependant` takes id.
- List households from `households` under RLS. Read/export a household via `household_snapshot`. A null snapshot after an authenticated online refresh is no access, not a transient network error. Drop its pending writes and clear encrypted shared cache on access loss/sign-out; previously seen data cannot be recalled while a device is offline. Do not silently replace a pending local edit; SQLSTATE 40001 requires a refresh and deliberate conflict handling. Exact replays return the original revision. Tombstones are retained until household deletion; choose a retention and full-resync policy before wider rollout.
- Keep the local prototype authoritative until an explicit opt-in and an approved privacy review. No automatic upload of existing plans, contacts or inventory. Before enabling app integration, test genuine Auth sessions, two devices, offline queue persistence, conflicting edits, revocation and secure cache clearing. No Android client or public release is implied by the schema.

## Verification

Run `supabase/tests/household_backend.sql` only as the database operator in the separate validation project. It creates synthetic users and impersonates authenticated users using JWT claim settings, verifies permissions/data paths, and rolls all fixtures back. It does not prove Android integration, real Auth sign-in, token lifecycle, or concurrent-request/device behaviour.

### Validation evidence — 2 December 2026

- The separate London JustInCase project passed a rolled-back full-schema trial, then applied the same SQL atomically in the Supabase SQL Editor. All seven exposed household tables were verified to have row-level security.
- The role and sync smoke suite passed against the installed backend with four synthetic identities; the post-test query found zero remaining household rows and zero remaining fixture users.
- Public and anonymous signup were verified off in Auth settings. Confirm email remains on. No Android client, real user or household data was connected.
- Because the project was not accessible through the scoped connector, the SQL Editor application does not register this migration in CLI history. The Git migration matches the applied SQL. Before using CLI deployment on this same instance, reconcile migration history using the official Supabase CLI after confirming the schema; do not rerun the initial migration here. New environments should apply it normally.
