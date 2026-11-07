# 3B conversation intelligence milestone — 2026-10-31

## Outcome and evidence boundary

Identity/prompt, profile sampling and incomplete-decoding changes are implemented.
JVM tests, debug APK, test APK and lint pass. Targeted instrumentation completed on
A015 / Android 16 with retained APKs/private data. **Actual 3B answer quality was
not evaluated:** unchanged memory preflight required 3487 MiB available and observed
2590 MiB. The opt-in quality test therefore explicitly skipped before model/context
creation or generation. Its artifact is `conversation-intelligence-quality.json` in
this directory, exported from the test-owned app file.

No claim of improved identity accuracy, creative quality, instruction following or
refusal rate follows from deterministic tests. Those remain device quality gates.

## Investigation

- Existing native code uses the loaded GGUF's actual chat template and vocabulary.
  Profile qualification checks GPT-2/Qwen2 tokenizer metadata, special IDs 151643 /
  151644 / 151645 and the ChatML template. Both verified files use that normal branch.
  Hardened tokenization already isolates body text from trusted template control IDs.
  These protections were retained; extra system messages are still rejected at JNI.
- Every request already supplied successful prior turns and one leading system
  instruction. Native token budgeting uses actual segmented tokens and removes only
  oldest complete pairs. There was no evidence that all prior history was missing.
- The previous system prompt had no authoritative JACK creator/application/model
  distinction. A base model could answer from its training identity or guess.
- Both models previously used greedy sampling; this can repeat a high-probability
  wording but is not evidence that it caused a particular refusal.
- No application refusal classifier, creative-answer substitution or auto-refusal
  branch exists. A harmless refusal would be generated model text. There is no
  captured reproducible 3B refusal baseline from this milestone, so a specific cause
  or a measured refusal reduction is not established.
- LIMIT was already labelled incomplete and excluded from history, but decoder
  finalization flushed cut UTF-8 with a replacement character. A LIMIT before readable
  text also became EMPTY_RESPONSE and its empty UI status could look like generation.

## Stable identity and prompt policy

`JackIdentity.CORE` defines JACK's name; Anurag Yadav as creator/application
developer; purpose as Anurag's personal AI assistant; helpful, honest, professional,
friendly personality; and the distinction between application and model provenance.
It explicitly rejects attribution of JACK's creation to Anthropic, OpenAI or another
organization. Knowing the configured owner does not identify every chat participant.

The one leading system message combines:

1. Immutable application identity.
2. General behavior instructions for direct/multipart answers, requested structure,
   line counts, natural language/Roman Hinglish, harmless creative work, avoiding
   repeated greetings, unknown facts and correction/source handling.
3. Runtime model identity from the successfully qualified active profile: normally
   Qwen2.5-3B-Instruct; truthfully Qwen2.5-0.5B-Instruct when fallback is active.
   Both base models are attributed to the Qwen team at Alibaba Cloud, separately
   from JACK's application creator.

The core is reconstructed on every request and new Conversation instance; trimming,
clear, process restart and model switching cannot remove application facts. No
database, learned identity cache or persistent personal memory is introduced.
Personal professions/addresses/birthdays are not configured facts and still need
actual retained user statements. No question-specific name/profession extraction,
creative script, canned answer, refusal suppression or hidden regeneration is added.

## Generation and output changes

| Setting | 0.5B | 3B |
|---|---|---|
| Sampler | Existing greedy | Bounded stochastic profile |
| Temperature | 0 | 0.6 |
| Top-k / top-p / min-p | Inactive | 40 / 0.9 / 0.05 |
| Repeat penalty | Inactive | 1.05 over last 64 generated tokens |
| Seed | Greedy | Random upstream default |
| Default output tokens | 192 | 256 |
| Hard output maximum | 256 | 256 |
| Context / batch / microbatch | 2048 / 256 / 128 | unchanged, same |
| CPU threads, mmap, F16 KV, memory policy | unchanged | unchanged |

Sampling parameters are checked in Kotlin and independently at JNI, including finite
float bounds. The pinned v0.8.0 penalties API takes vocabulary size as its first
argument; code uses that actual API. Top-k precedes penalties, then top-p, min-p,
temperature and distribution. Prompt tokens are not accepted into penalty history,
so a user's source name is not penalized merely because it appears in the prompt.
Sampler stages are scoped/checked for allocation and freed on every path. The
stochastic 3B path is compiled but not runtime-qualified in this memory-blocked run.

EOG detection remains vocabulary-driven. Unexpected non-EOG control-token output is
an explicit CONTROL_TOKEN error; partial text stays labelled as error and is not
committed. There is no hardcoded stop-string scan that could truncate literal user
text or a legitimate generated explanation of token strings.

EOG responses fully flush UTF-8. LIMIT/Stop discard only pending incomplete bytes;
already decoded text, newlines and complete Unicode remain intact. A LIMIT with no
readable characters is now an explicit SYSTEM incomplete/output-limit status, never
ongoing generation or fabricated assistant text. Only nonempty EOG completions enter
future history. Stop, LIMIT and error preserve earlier successful history.

## Exact changed files

- `app/src/main/java/com/anurag/jack/chat/JackIdentity.kt` — new application identity,
  general behavior policy and verified-runtime prompt builder.
- `app/src/main/java/com/anurag/jack/chat/Conversation.kt` — use that builder on every
  request; validate identity before mutating pending state; empty LIMIT stays incomplete.
- `app/src/main/java/com/anurag/jack/engine/ModelLoadCoordinator.kt` — bind conversation
  to the engine's verified active-model name. Native ownership/worker policy unchanged.
- `app/src/main/java/com/anurag/jack/engine/NativeModelEngine.kt` — active profile
  identity, bounded sampler arguments and finish-reason-aware decoding.
- `app/src/main/java/com/anurag/jack/engine/Utf8StreamDecoder.kt` — response finalization
  that does not invent a replacement character on an unfinished response.
- `app/src/main/java/com/anurag/jack/model/ModelProfiles.kt` — validated sampler config;
  3B output default 256 and temperature profile; fallback remains greedy/default 192.
- `app/src/main/cpp/llama_engine.cpp` — sampler arguments/bounds/RAII stages and explicit
  unexpected-control error. Load configuration, owner guard, mutex and Stop unchanged.
- `app/src/main/java/com/anurag/jack/ui/JackScreen.kt` — truthful empty LIMIT status
  wording only; no layout/design changes.
- `app/src/test/java/com/anurag/jack/chat/JackIdentityTest.kt` — 8 new deterministic
  identity, restart/switch/trim, source, creative/format, injection and LIMIT tests.
- `app/src/test/java/com/anurag/jack/chat/ConversationGenerationTest.kt` — additional
  fake-engine identity binding across an explicit model switch.
- `app/src/test/java/com/anurag/jack/chat/PromptHardeningTest.kt` — configured creator
  identity is allowed; guessed user profession still must not enter the system prompt.
- `app/src/test/java/com/anurag/jack/engine/Utf8StreamDecoderTest.kt` — 2 added tests for
  partial fragments, Unicode and three-line preservation.
- `app/src/test/java/com/anurag/jack/model/ModelProfilesTest.kt` — updated profile
  expectations; context, batch, threads, memory and hard output cap unchanged.
- `app/src/androidTest/java/com/anurag/jack/ConversationIntelligenceQualityTest.kt` —
  opt-in real 3B observation suite; separate from deterministic policy assertions.
- `app/src/androidTest/java/com/anurag/jack/ChatScrollingInstrumentedTest.kt` — empty
  LIMIT is a system status, not an AI reply or a generating placeholder.
- `docs/local-generation.md` and `docs/model-profiles.md` — current policy references.
- `docs/conversation-intelligence.md` — this report.
- `docs/conversation-intelligence-quality.json` — exported actual memory-block artifact.

Generated logs: `conversation-intelligence-build.log`,
`conversation-intelligence-device.log`.

## Exact verification

JVM/build/lint command:

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug lintDebug assembleDebugAndroidTest --console=plain
```

Final result: **BUILD SUCCESSFUL in 4s** after the final JVM regression addition.
Native/Kotlin implementation had already built successfully and was tested on A015.
JVM: **100 tests, 99 passed, 0 failures, 0 errors, 1 skipped**. The skip remains the
existing Windows symlink-privilege assumption. Lint: **0 errors, 18 existing warnings**;
the previously noted lifecycle lint-check incompatibility remains unmodified.

Targeted device command used NativeSmokeTestInstrumentedTest,
GgufValidatorInstrumentedTest, ChatScrollingInstrumentedTest,
PromptBoundaryInstrumentedTest and ConversationIntelligenceQualityTest, with:

```text
-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true
-Pandroid.testInstrumentationRunnerArguments.jack.runQualityEvaluation=true
```

Device build: **BUILD SUCCESSFUL in 1m 15s**. A015 / Android 16 results:

| Suite | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| JNI smoke | 1 | 0 | 0 | 0 |
| Native GGUF fixtures | 21 | 0 | 0 | 0 |
| Chat scrolling/IME/status UI | 5 | 0 | 0 | 0 |
| Actual native literal-token boundaries (selected 0.5B) | 1 | 0 | 0 | 0 |
| Opt-in 3B quality evaluation | 1 | 0 | 0 | 1 |
| Total | 29 | 0 | 0 | 1 |

JNI assertion matched `JACK native OK: llama.cpp mmap supported`. The quality test
passed current-byte publisher/schema qualification and native validation, then
stopped at LOW_MEMORY before creating a 3B session. Zero quality responses were
recorded. The test-only 3B file selection never changes DataStore selection. The
test includes creator/provenance, Anurag/Motion Graphics Designer context recall,
unknown address, advertisement concept, exactly-three-line wish, multipart question,
Roman Hinglish and literal controls for a future safe run. Assertions check pipeline
structure/errors; subjective quality must be reviewed from actual captured text.

## Preservation, discrepancies and remaining work

The device's selection on arrival was **0.5B**, not the 3B selection described in
the request. It was preserved as found rather than silently rewritten. Both UUIDs,
sizes, mtimes and SHA-256 values matched before/after testing:

- 0.5B: `a519c51b-c12c-4b4f-9699-fb66abb9b07e.gguf`, 491400032 bytes,
  `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db`.
- 3B: `ed5e6ba5-53db-4726-9b11-232e29ae5500.gguf`, 2104932768 bytes,
  `626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d`.

The original app installation time remains 2026-10-30 11:41:04 (device local time).
Instrumentation updated APKs in place and retained them; no uninstall/pm clear was
run. No model was imported, deleted or overwritten. Model qualification may refresh
existing model-catalog metadata, but selection remains unchanged. Native source is
still clean at `8642541b255bfb5dc39cd351a178be09013a55d6`; NDK/Gradle/ABI, import and
validation limits, memory preflight, native ownership and APK-retention settings are
unchanged. No voice, cloud, persistent personal memory or unrelated feature was added.

The updated debug APK is ready for further device testing at
`app/build/outputs/apk/debug/app-debug.apk`. It was installed safely by the targeted
instrumentation run. 3B quality qualification needs sufficient safely available RAM
under the existing policy; no other apps were killed to force a result. Future runs
must preserve the user's actual selection and recheck model fingerprints.

Small/quantized models can still hallucinate identity/personal facts, misread context,
refuse harmless tasks, repeat greetings or miss line counts. Prompt instructions and
bounded sampling are not guarantees. Sampling introduces variability and consumes a
small additional native sampler state; an expanded system prompt also leaves less
room for history within the unchanged context. Literal-token isolation is structural
protection, not semantic immunity to persuasive fake instructions. No before/after
quality improvement or performance improvement is established by this milestone.
