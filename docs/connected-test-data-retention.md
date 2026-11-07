# Preserve model data when running connected tests

JACK stores completed imports in `context.noBackupFilesDir/models/<UUID>.gguf`.
Both ModelImportController and ModelRepository use this location. The repository
accepts completed regular .gguf files without a DataStore record; a missing stored
hash or selection does not filter an existing model out. Temporary .part files,
directories and symlinks are excluded.

AGP 9.5.0 defaults `android.injected.androidTest.leaveApksInstalledAfterRun` to false.
Its connected-test runner passes the inverse to uninstall-after-tests. Uninstalling
JACK removes app-private data, including noBackupFilesDir. A later fresh install
has no model to discover. This differs from an in-place APK update, which retains
data. The project now sets this property to true. Keep it enabled on phones with
real imports; do not override it on the command line.

Regression checks:
- JVM guard asserts the project enables the retention setting.
- Android test discovers/selects an existing UUID.gguf with a fresh DataStore,
  no saved hash, and an unrelated .part file, without changing the completed file.
- When checking the connected-test lifecycle, put a uniquely named small marker
  outside models in no_backup before the run; confirm it survives afterward and
  that the package firstInstallTime has not changed. Remove only that marker.

Tests use their own temporary subdirectories and synthetic fixture bytes. Never
uninstall JACK, clear its data, or delete real model files to reset a test. Use an
in-place APK update. This setting does not preserve data if someone independently
uninstalls the app, clears app storage, changes user/profile or uses a different
application ID. noBackupFilesDir is intentionally excluded from normal backups.

Incident evidence on A015: the package was updated retaining data at 11:38 on
2026-10-30, followed by a fresh installation at 11:41:04. At investigation time,
no_backup/models did not exist and no GGUF was present in credential-encrypted or
device-protected app storage. Model bytes already removed by uninstall cannot be
reconstructed from a SHA-256 fingerprint. No model recovery/re-import is attempted.
