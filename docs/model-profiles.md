# Qwen2.5 3B local brain integration

Subsequent conversation milestone: see `conversation-intelligence.md` for current
identity, 3B sampling and output defaults. Model files, memory budgets and load
configuration below remain unchanged; the original 192-token 3B output default
described here is superseded by 256 within the existing hard cap.

## Status

Implemented and built on 2026-10-30. Debug APK is available for a controlled manual
in-place update and device qualification. **Not yet runtime-qualified on A015.**
ADB listed no device. No APK was installed, no model binary/weights were downloaded
or bundled, and no private model file or selected filename was touched by this work.
Official repository JSON, tokenizer/config/license documents and bounded GGUF
headers/descriptors were inspected over HTTPS. Only metadata was read into memory;
the streams were closed before tensor payload and no GGUF file was saved.

## Exact official files

| Profile | Official filename | Bytes | Publisher SHA-256 |
|---|---|---:|---|
| 0.5B fallback | qwen2.5-0.5b-instruct-q4_k_m.gguf | 491400032 | 74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db |
| 3B primary candidate | qwen2.5-3b-instruct-q4_k_m.gguf | 2104932768 | 626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d |

Official 3B repository:
https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF

Exact audited revision: `7dabda4d13d513e3e842b20f0d435c732f172cbe`.
Manual download URL (not automatically fetched by JACK):
https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/7dabda4d13d513e3e842b20f0d435c732f172cbe/qwen2.5-3b-instruct-q4_k_m.gguf

Publisher file details:
https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/blob/7dabda4d13d513e3e842b20f0d435c732f172cbe/qwen2.5-3b-instruct-q4_k_m.gguf

0.5B reference revision: `9217f5db79a29953eb74d5343926648285ec7e67` in
https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF

The importer retains its **2147483648-byte / 2 GiB** actual-size cap. The target
fits by **42550880 bytes**, so no limit was changed in importer, native validator
or native load. Known-length import requires target bytes plus the existing
536870912-byte reserve: 2641803680 free bytes. Unknown-length import conservatively
requires 2 GiB plus the reserve. The original provider document also remains where
the user obtained it; importing creates one private copy, completed by atomic rename.
Both completed private models occupy 2596332800 bytes together, excluding small
catalog data. The old model is never replaced or deleted.

## Verified metadata and source compatibility

Both exact files use little-endian GGUF v3, architecture `qwen2`, file type 15
(Q4_K_M), quantization version 2, metadata context length 32768, RoPE base 1000000,
RMS epsilon approximately 1e-6, GPT-2 tokenizer model with Qwen2 pre-tokenizer and
151936 vocabulary entries. Special IDs: 151643 `<|endoftext|>`, 151644 `<|im_start|>`,
151645 `<|im_end|>`. BOS insertion is disabled. Their tool-aware Jinja ChatML
templates have the normal chat branch recognized by the pinned upstream formatter.
JACK retains hardened segmented body/control tokenization and does not expose tools.

| Observed field | 0.5B | 3B |
|---|---:|---:|
| Layers | 24 | 36 |
| Embedding width | 896 | 2048 |
| Feed-forward width | 4864 | 11008 |
| Attention heads / KV heads | 14 / 2 | 16 / 2 |
| Tensors | 291 | 435 |
| Header/descriptors before padding | 5947741 bytes | 5955998 bytes |

Exact type inventories differ despite the shared Q4_K_M label:

- 3B: F32 181, Q4_K 217, Q6_K 37.
- 0.5B: F32 121, Q5_0 133, Q8_0 13, Q4_K 12, Q6_K 12.

Independent header inspection checked every expected tensor name/shape, encoding,
contiguous aligned offset and final payload bound. Both payload ends match the
publisher's exact file sizes. Headers fit 32 MiB, item counts fit the existing
validator budget, and tensors fit the retained 2 GiB range calculations.

The base 3B model card advertises approximately 3.09B parameters. The serialized
GGUF reports a 3.4B size label and contains both output and token embedding tensors;
identity is therefore not inferred from advertised parameter count or filename.

The pinned checkout remains clean at
`8642541b255bfb5dc39cd351a178be09013a55d6` (llama.cpp v0.8.0). Its Qwen2 model
implementation explicitly handles 36-layer 3B models and these tensor shapes;
its CPU quantization code supports the observed types and Qwen2 tokenizer.
**Static/source compatibility is established; actual 3B load/inference success,
latency and RAM peak on this phone are not established.** No dependency, toolchain,
ABI or source-pin upgrade was necessary.

## License

3B is under the **Qwen Research License**, not Apache 2.0:
https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/blob/main/LICENSE

Its grant is for non-commercial research/evaluation; commercial use requires
requesting a separate license from the publisher. Redistribution has license-copy,
attribution and modification-notice conditions. Review those terms before shipping
weights or commercial use. The 0.5B repository separately declares Apache-2.0.
JACK does not bundle weights and this milestone adds no downloader or license
acceptance workflow. llama.cpp's software license does not replace model terms.

## Qualification and model-specific configuration

Existing SAF streaming, UUID naming, temporary `.part` cleanup, cancellation,
SHA-256 calculation, sync and atomic import completion remain unchanged. Import
success does not imply compatibility or publisher verification.

Every load on the engine owner worker performs:

1. Canonical private regular/readable-file checks.
2. Exact supported byte-size check and full, cancellable current-byte SHA-256.
3. Identification against the two audited publisher references, never filenames.
4. Bounded metadata and full tensor inventory/schema inspection, with typed fields,
   cancellation and no tensor payload reads/allocations.
5. Existing native structural validator.
6. Model-specific memory preflight and separate catalog qualification recording.
7. Native model/context creation with bounded profile settings; Ready only after
   both handles exist and the selected file is rechecked.

Unknown variants can still be imported and preserved but are not loaded under a
guessed profile. The policy deliberately supports these two exact official files.
New conversions/revisions need an audited reference and qualification, not a raised
limit or filename exception.

DataStore keeps observed metadata and publisher-verified SHA separately from the
importer's fingerprint. Size/mtime invalidates cached display records; loading
always rehashes, even if the cached record matches. Publisher verification here
means byte equality with the pinned publisher SHA obtained over HTTPS, not a
separate digital-signature verification or a guarantee about model behavior.

Both profiles start CPU-only, mmap/no mlock, 2048-token context, batch 256,
microbatch 128, one sequence, two CPU threads, F16 K/V. Default output is 192 tokens
and maximum is 256. Runtime settings flow from Kotlin profiles into JNI with native
bounds checks. Advertised model/tokenizer context capacity is not used to enlarge
the phone's context automatically.

## Memory policy

Available memory and the system low-memory flag/threshold come from ActivityManager.
Unknown/inconsistent readings and lowMemory reject loading before weights/context.
The estimate includes the full weight file, F16 KV cache, compute buffers, app
overhead and headroom for other applications:

| Component | 0.5B | 3B |
|---|---:|---:|
| Full mapped/resident weight allowance | 491400032 bytes | 2104932768 bytes |
| F16 KV at 2048 context | 24 MiB | 72 MiB |
| Compute allowance | 256 MiB | 512 MiB |
| Process/Android overhead allowance | 384 MiB | 384 MiB |
| Reserve | max(512 MiB, system threshold) | same |
| Required available RAM at 512 MiB reserve | 1724525408 bytes (~1645 MiB) | 3656825248 bytes (~3487 MiB) |

KV formula: layers × context × KV heads × head width × K/V × 2 bytes.
These are conservative initial budgets, **not measured peak RAM guarantees**.
Available memory can change after preflight. Native null/allocation failures have
structured errors and RAII cleanup; native assertions, corruption and OS process
kills remain outside Kotlin recovery. A015's 8 GB physical RAM is not treated as
available application RAM. Insufficient memory preserves files and selection;
the user must explicitly choose the fallback.

## Selection and switching

The existing selection remains primary until the user changes it. Import never
silently selects 3B or replaces the 0.5B fallback. The panel shows reference name,
size, quantization, cached qualification status, licensing and truthful engine state.

Changing selection while Ready queues native unload on the existing owner worker,
then persists the explicit selection and clears the previous model's conversation.
It returns Offline; Load is a separate action. Switching is rejected during active
load/generation/import. The old session is gone before another is loaded, and
selection changes during load prevent stale Ready publication. Native global mutex,
owner IDs, atomic Stop and RAII remain intact. Context/KV/token IDs are never carried
between model sessions. No automatic fallback or background load is introduced.

## Exact changed files

- `app/src/main/java/com/anurag/jack/model/ModelProfiles.kt` (new): two references,
  runtime configs, metadata representation, current-byte qualifier and memory policy.
- `app/src/main/java/com/anurag/jack/model/ModelCompatibilityInspector.kt` (new):
  bounded metadata/tokenizer/tensor schema checks in addition to native validation.
- `app/src/main/java/com/anurag/jack/model/ModelRepository.kt`: separate observed
  metadata/publisher verification records and reference-aware catalog fields.
- `app/src/main/java/com/anurag/jack/model/ModelImportController.kt`: remove unused
  direct-selection entry point; UI selection now uses serialized engine orchestration.
  Import implementation is unchanged.
- `app/src/main/java/com/anurag/jack/engine/NativeModelEngine.kt`: qualification,
  memory preflight, catalog recording and profile JNI/runtime config.
- `app/src/main/java/com/anurag/jack/engine/ModelLoadCoordinator.kt`: serialized
  explicit selection changes, post-load selection race guard and profile output default.
- `app/src/main/cpp/llama_engine.cpp`: bounded runtime configuration arguments and
  explicit F16 KV types. CPU/mmap, ownership, Stop and prompt hardening retained.
- `app/src/main/java/com/anurag/jack/ui/ModelImportPanel.kt`: model/profile/status
  text and safe selection action; existing visual layout retained.
- `app/src/test/java/com/anurag/jack/model/ModelProfilesTest.kt` (new): 12 tests.
- `app/src/test/java/com/anurag/jack/engine/ModelSwitchingTest.kt` (new): 5 tests.
- `app/src/test/java/com/anurag/jack/model/ModelRepositoryTest.kt`: one extra test.
- `app/src/androidTest/java/com/anurag/jack/ModelProfilesInstrumentedTest.kt` (new):
  selected-file qualification and optional both-model load/switch/generation tests.
- `docs/model-loading.md`: current memory and selection behavior.
- `docs/model-profiles.md`: this report and manual qualification instructions.

Generated log: `model-profiles-build.log`.

## Actual build/test results

Command:

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug lintDebug assembleDebugAndroidTest --console=plain
```

Final run: **BUILD SUCCESSFUL in 6s**. Debug native library, application APK and
instrumentation APK built successfully. An initial Kotlin trailing-lambda compile
error was fixed; no broad build/configuration change was made.

- JVM: **89 tests; 88 passed, 0 failures, 0 errors, 1 skipped**.
- The skip is the existing Windows symlink-privilege assumption.
- New profile tests: 12 passed (exact identity, config, memory, size/storage,
  cancellable hashing, metadata serialization, both profile schemas, malformed
  types/shapes/quantization/tokenizer and truncated/cancelled inspection).
- New switching tests: 5 passed (unload/persist/load order, no simultaneous session,
  active-generation rejection, cancellation, selection failure and load-time race).
- New repository test: passed; misleading filenames never create publisher trust,
  and changing selection preserves both files. Existing persistence tests pass.
- All existing JVM importer/cancellation, native-owner fake-engine and conversation
  hardening regressions passed.
- Lint: **0 errors, 18 existing warnings**. Previously noted lifecycle lint-tool
  incompatibility remains; no dependencies were upgraded.
- Device: **not run; ADB device list empty**. New instrumented tests compile but
  are unexecuted. Old device reports are not fresh verification of this APK.

## Manual next steps and unresolved risks

1. Preserve and inspect the installed package, model UUID, selection and original
   SHA before a manual **in-place** APK update using the same signing key. Never
   uninstall or clear data. APK:
   `app/build/outputs/apk/debug/app-debug.apk`.
2. If permitted by the intended use/license, manually obtain the exact official
   3B file above and import through JACK. Keep the existing 0.5B file intact.
3. Explicitly select 3B, Load and record actual load time, first-token latency,
   sustained decoding, peak PSS, thermal behavior, Stop latency and repeated cycles.
   Memory rejection is a valid safety outcome, not proof that the model can fit.
4. After manual installation/authorization, run the full connected suite with
   `-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true`. This setting
   is unchanged in gradle.properties. Both-model qualification skips explicitly if
   both imported publisher-fingerprint references are not present. Its test-only
   in-memory selection leaves real DataStore selection untouched.
5. Recheck model hashes, UUIDs and selection afterward. The historical 0.5B UUID is
   `a519c51b-c12c-4b4f-9699-fb66abb9b07e.gguf`; it was not accessed or changed here.

Native safety limits do not make arbitrary inputs crash-proof. Actual device
memory, runtime compatibility and quality remain qualification gates. No production
performance claim is made. Conversation stays in memory; no database, voice, cloud,
fine-tuning, Windows synchronization or automatic model download was added.
