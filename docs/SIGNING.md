# Release signing with GitHub Secrets

The release workflow never stores signing material in the repository. It decodes
the keystore from `ANDROID_KEYSTORE_BASE64` into `$RUNNER_TEMP`, builds, verifies
the signature, and removes the keystore in an `if: always()` cleanup step.

## Required secrets

| Secret | Format | Example / notes |
| --- | --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 text of the `.jks`/`.keystore` bytes | single line is fine; newlines are also accepted by `base64 --decode` |
| `ANDROID_STORE_PASSWORD` | plain text | keystore store password |
| `ANDROID_KEY_ALIAS` | plain text | alias of the release key inside the keystore |
| `ANDROID_KEY_PASSWORD` | plain text | password of that key |

`ANDROID_KEYSTORE_FILE` is **not** a secret: the workflow sets it to the decoded
file path. Gradle reads all four variables.

## Populating the secrets

Use an existing release keystore from your secure signing store. Encode the file
as base64 in that secure environment, then paste the text into the repository
secret. Do not commit the keystore and do not regenerate it in CI: CI only
consumes the existing material.

Repository → **Settings → Secrets and variables → Actions → New repository
secret**.

## What the workflow does

1. Fails immediately if any of the four secrets is empty.
2. `printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 --decode > $RUNNER_TEMP/release.jks`
3. `chmod 600` the file; exports `ANDROID_KEYSTORE_FILE`.
4. Runs `./gradlew assembleRelease bundleRelease` with the environment-driven
   `signingConfig`.
5. Verifies the APK using the SDK's `apksigner verify --print-certs`.
6. Deletes `$RUNNER_TEMP/release.jks` and any `keystore.properties`.
7. Publishes the signed APK/AAB on the tag's GitHub Release.

## Gradle contract

`app/build.gradle.kts` only creates the release signing config when
`ANDROID_KEYSTORE_FILE` points at an existing file. Without the secrets the
release build is simply unsigned (useful for pull-request checks), so debug
builds never need signing material.

## Rotating a key

1. Publish a new app version signed with the new key (Android requires the same
   signing identity for updates, so plan a migration path for existing installs).
2. Update all four secrets atomically.
3. Push a new `v*` tag; verify the Release assets and the certificate printed by
   `apksigner`.
4. Keep the old keystore backed up until no supported installs remain.

## Troubleshooting

| Symptom | Cause |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64 secret is missing` | secret not created for this repository/environment |
| `Keystore was tampered with, or password was incorrect` | store password does not match |
| `Cannot recover key` | key password or alias mismatch |
| `apksigner verify` fails | Gradle used the unsigned variant; check that the keystore step ran and the env vars were exported |
| Release step skipped | the workflow was dispatched on a branch, not a `v*` tag |

## Security checklist

* Keystore file is never committed (`*.jks`, `*.keystore` are in `.gitignore`).
* The decoded file lives in `$RUNNER_TEMP` only.
* Cleanup runs even on failure.
* Workflow permissions are minimal: `contents: write` for the release job only.
* Secrets are not echoed; only presence checks and file paths are logged.
