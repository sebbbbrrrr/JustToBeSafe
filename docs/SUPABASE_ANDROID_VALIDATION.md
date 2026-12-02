# Android shared household: private validation

## Entry points and isolation

- Debug builds opt in with both Gradle properties `justInCaseFamilyProject` and `justInCaseFamilyPublishableKey`. Use **only** a publishable key for the dedicated validation project. Release builds and ordinary debug builds have household sharing disabled. The validation APK has a separate Android application ID and launcher name, so it can install alongside the local prototype without replacing its data.
- Open Profile → Open shared household, or use the shared entry point in Inventory or Plans. Sign in with a pre-provisioned test account. There is no public registration, password recovery flow, or auto-delivered invite. The owner shares a single-use 24-hour code using Android’s share sheet.
- The scanner, original pantry, contacts and local plan remain on the device. Nothing in them is imported or uploaded automatically. Shared pantry and plans are explicit, separate surfaces. Use made-up labels and nicknames only in the pilot.
- Household owners manage roles, invites, access, transfer and household deletion. Editors manage records; viewers read. Saving an export asks for a destination and re-checks online access before writing unencrypted JSON to it. Household export is not an account-wide export; sign-out is not account deletion.

## Offline and failure behavior

- The selected household's server snapshot, pending pantry/meeting-point/task edits, and session stay in Android app-private no-backup storage, encrypted with an Android Keystore key. Passwords and invite codes are not persisted. An already-loaded household can be edited offline; household creation, access management, dependant/pet edits and export require a connection.
- Sync runs on opening/resuming the shared screen, every 30 seconds while it is open and started, and on manual request. There is no background upload job. Pending edits are separate from the last confirmed snapshot; only one pending edit per item is accepted.
- Writes use stable IDs on retry. A conflict keeps the edit separate and presents the current value and the pending edit. The user can discard it or explicitly apply it against the revision they reviewed. If the item has been deleted online, discard or create a new item; it is not silently resurrected. Changing households is blocked while edits are pending.
- Successful online confirmation of lost access clears that household's local snapshot and queue; a change to viewer drops any pending writes. Data already seen offline or exported elsewhere cannot be recalled. Sign-out clears the device before trying to revoke its remote session; validate account-level erasure separately before launch.

## Verification

- Run `python3 scripts/static_qa.py` and `gradle :app:testDebugUnitTest :app:assembleDebug --no-daemon` with the existing Android SDK 36 setup. The dependency-free household engine has a standalone JVM suite in `scripts/validation`; use the AOSP libcore `org.json` implementation on the classpath, not Android stub methods. It exercises queue persistence, replay after a lost response, conflicts, access downgrade, revocation, refresh and sign-out.
- Ran the same Kotlin transport and workspace logic against the dedicated London Supabase project with two temporary, administrator-provisioned fictional Auth accounts. Verified password sign-in, owner-created invite, editor pantry/plan/task writes, conflict and deliberate retry, dependant/pet nickname, scoped export, role downgrade, removal, stale-cache clearing and household deletion. Removed both test accounts and verified the Auth user list was empty. No mail was sent and signup was not enabled.
- Physical-device acceptance still requires two Android installs with fictional accounts (including process kill, airplane mode, share sheet, document picker, Android Keystore, and role removal while offline). Backend and JVM checks do not substitute for those checks.
