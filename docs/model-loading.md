# Milestone 2: local model/context loading only

This document describes the Milestone 2 loading foundation. Milestone 3 adds
local text generation; see local-generation.md. Ready means a real llama_model
and llama_context exist, not that a response has already been generated.

Use Select model, then Load selected model. ModelRepository rechecks the selected
private file; the existing structural validator runs before load. A file access
or validation error stops loading. No model selection is changed by loading,
unloading or cancellation. Selection persists; loading never resumes automatically
after process restart. Import is disabled while loaded. Selection is available
when Ready: an explicit change queues unload, persists the chosen filename and
clears the old model's conversation, then returns Offline. Load remains explicit.
Selection is disabled during loading, generation and import. See model-profiles.md
for official-file verification, current profile settings and qualification status.

Native configuration (pinned llama.cpp v0.8.0 unchanged): CPU device only, zero GPU
layers, LLAMA_LOAD_MODE_MMAP (no mlock), no extra/repacking buffers, context 2048,
batch 256, microbatch 128, one sequence, two CPU threads for both batch/context
work. The backing FILE remains owned alongside model/context. Context is freed
before model, then FILE. Backend initialization is process-wide and not torn down
while another user could reference it. Context/model allocations are scoped RAII.

Each controller uses one dedicated worker for validation, load, state confirmation
and unload. JNI adds a mutex around resource operations and per-engine ownership
IDs so stale cleanup cannot free another controller's session. Query reads only
atomic state. Native progress callbacks are synchronous on the loading worker;
callback classes are kept for JNI method lookup.

Cancellation of loadAndAwait only signals the active request. The worker waits
for native loading to return, then unloads; coroutine finally blocks never free
handles. Load progress aborts via llama.cpp's supported callback. Context creation
and metadata parsing may not promptly respond to cancellation: cancellation is
also checked immediately before/after context creation, and Ready is withheld.
close/onCleared requests cancellation and drains queued cleanup, without
shutdownNow or freeing resources on a timeout. Rotation retains the controller;
MainActivity.onStop unloads/cancels when leaving the foreground (excluding rotation).

Memory preflight now uses profile components: full mapped weights, F16 KV cache,
compute budget, process overhead and a reserve at least 512 MiB (or the system's
larger low-memory threshold). Unknown memory and Android lowMemory fail closed.
The old twice-file-size heuristic has been replaced. This is still a conservative
estimate, not a measured peak-memory prediction or an OOM guarantee.
Native null returns and allocation exceptions become structured errors; native
asserts, memory corruption, or Android low-memory process kills cannot be caught
reliably. Do not treat the validator as a security sandbox.

Testing: fake-engine JVM tests cover lifecycle/coroutine cancellation while a load
is active, readiness, serialization, errors/retry, selection changes and missing
files. Device tests opt into the existing selected file, assert load/context
creation, unload/reload and cancellation, and never import or alter models. They
skip explicitly if no model is selected. Keep
android.injected.androidTest.leaveApksInstalledAfterRun=true enabled; do not clear
app data or uninstall for a test reset. Use in-place APK updates only.

