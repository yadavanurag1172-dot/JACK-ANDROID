# Conversation and prompt hardening

## Changes and reasons

- `app/src/main/java/com/anurag/jack/chat/Conversation.kt`: strengthen the stable
  system instruction for direct/multipart requests, output format, original creative
  work, English/Roman Hinglish, corrections, unknown facts and avoiding repeated
  greetings. Remove regex-derived names, privileged personal-fact summaries and
  suggested answer wording. Keep actual successful user/assistant turns verbatim.
  Add INCOMPLETE for output LIMIT; only nonempty EOG completions commit a turn.
  Unknown finish reasons are errors. Stop/failure/LIMIT preserve prior successful
  history and never commit the pending partial turn.
- `app/src/main/cpp/llama_engine.cpp`: generation-only changes. Require one leading
  system message and complete user/assistant pairs followed by the latest user.
  Verify the actual embedded template renders plain ChatML, then tokenize template
  delimiters and message bodies separately. Control parsing is disabled in bodies,
  including old assistant messages; literal token-like text is not rewritten.
  Reject any resulting body control/EOG token. Count the actual segmented tokens
  for context budgeting. Retain whole-pair trimming and native ownership/cancellation.
- `app/src/main/java/com/anurag/jack/ui/JackScreen.kt`: add the truthful
  `JACK · INCOMPLETE / OUTPUT LIMIT` label. No layout or visual redesign.
- `app/src/test/java/com/anurag/jack/chat/ConversationContextTest.kt`: update nine
  existing tests to verify source messages and one unchanged system instruction,
  replacing assertions about the removed derived-name cue.
- `app/src/test/java/com/anurag/jack/chat/ConversationGenerationTest.kt`: add a
  fake-engine output-limit/retry regression; verify engine reuse and history exclusion.
- `app/src/test/java/com/anurag/jack/chat/PromptHardeningTest.kt`: ten new deterministic
  tests covering identity/profession sources, English/Hinglish corrections, unknown
  and quoted facts, multipart/direct/creative/three-line requests, literal role and
  ChatML strings, count/character/native-trim policy, Stop/failure/LIMIT and invalid
  completion reasons. Creative quality is never asserted against model output.
- `app/src/androidTest/java/com/anurag/jack/PromptBoundaryInstrumentedTest.kt`: new
  existing-model test for four malicious/literal payloads through real JNI
  tokenization. It relies on the native control-token guard and checks structural
  completion/errors, not whether the model obeys an attack or produces good prose.
- `app/src/androidTest/java/com/anurag/jack/ChatScrollingInstrumentedTest.kt`: add
  an explicit incomplete-output label assertion with synthetic layout-only text.
- `docs/local-generation.md`: document current prompt, tokenization and partial-turn
  policies; correct native message bound to 26.
- `docs/prompt-hardening.md`: this report.

Generated verification logs: `prompt-hardening-verification.log` and
`prompt-hardening-test-apk.log`.

## Bugs fixed

1. A copied name in a final system cue could remain after native removed its source
   user turn. Facts now exist only in their original messages. There is no extracted
   name cache to become stale after a correction, question or quoted example.
2. LIMIT replies were silently classified COMPLETE and added to later history.
   They now remain visible as incomplete and are excluded, including their pending
   user turn. A new request retains older successful turns; it may retry trimming.
3. Whole-prompt tokenization enabled special-token parsing inside user and assistant
   content. Segmented tokenization confines actual control IDs to trusted delimiters.
4. Arbitrary finish reasons could be accepted as success. Only EOG, LIMIT and STOPPED
   are recognized; other values produce an explicit error.

## Verification on 2026-10-30

Command:

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug lintDebug assembleDebugAndroidTest --console=plain
```

Result: **BUILD SUCCESSFUL in 18s**. ARM64 `jack_native` was rebuilt successfully.

| JVM suite | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| ConversationContextTest | 9 | 0 | 0 | 0 |
| ConversationGenerationTest | 12 | 0 | 0 | 0 |
| PromptHardeningTest | 10 | 0 | 0 | 0 |
| ModelLoadCoordinatorTest | 10 | 0 | 0 | 0 |
| Utf8StreamDecoderTest | 3 | 0 | 0 | 0 |
| ExampleUnitTest | 1 | 0 | 0 | 0 |
| ConnectedTestDataRetentionTest | 1 | 0 | 0 | 0 |
| ModelImporterTest | 13 | 0 | 0 | 0 |
| ModelRepositoryTest | 12 | 0 | 0 | 1 |
| Total | 71 | 0 | 0 | 1 |

70 tests passed. The existing Windows symlink-privilege assumption skipped one
repository test. Lint: **0 errors, 18 warnings**, including the previously reported
incompatible lifecycle lint checks. No dependency upgrades were made.

After adjusting the new device-test payload to avoid the coordinator's existing
outer-whitespace trim, `assembleDebugAndroidTest` passed again in 2s.

ADB returned an empty device list. **No connected tests, fresh JNI runtime calls,
real-model accuracy checks or device hash checks were performed in this milestone.**
Older device reports describe older code and are not current verification.

The new native boundary test and incomplete-label UI test are compiled, not run.
Existing native smoke, validator, loading, four-turn recall and UI suites also
require a connected phone before claiming runtime regression verification.

When A015 is available, run the complete suite with retained APKs:

```powershell
.\gradlew.bat connectedDebugAndroidTest -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true --console=plain
```

Before/after that approved device run, verify the existing selection, model size and
SHA-256. Do not uninstall or clear data. The model identity recorded previously is
`a519c51b-c12c-4b4f-9699-fb66abb9b07e.gguf`, 491400032 bytes, SHA-256
`74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db`.

## Preservation and limits

No APK was installed, and private storage was not touched. Importer, validator,
repository, native loading/unloading, native Stop/ownership, model limits, ABI,
NDK, Gradle configuration, dependencies and test-retention settings are unchanged.
The upstream checkout remains clean at
`8642541b255bfb5dc39cd351a178be09013a55d6` (v0.8.0).

Boundary protection prevents literal user control strings from becoming structural
message controls. It does not guarantee semantic immunity to prompt injection.
Non-plain-ChatML templates deliberately fail closed; supporting another layout
requires its own boundary-aware implementation and tests.

Corrections and unknown facts are now supplied through intact source messages and
explicit instructions, not a heuristic fact extractor. The 0.5B model can still
misinterpret corrections, hallucinate facts, repeat greetings, miss parts of a
question, or violate requested line counts. Removing suggested name answers changes
the prompt and requires real-device requalification of prior recall results.
No general reasoning or creative-quality guarantee follows from deterministic
prompt-policy tests. The expanded instruction consumes additional context tokens.

Only successful complete turns form history. Facts in a stopped/failed/limited
pending turn are not retained for later prompts. Display history remains bounded
to 40 messages, context remains 2048 tokens, and conversation is still memory-only.
Persistent storage, performance/cache optimization, model changes, voice and other
architecture work are intentionally deferred.
