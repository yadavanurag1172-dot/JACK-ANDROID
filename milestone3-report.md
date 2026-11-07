# JACK Milestone 3 implementation and verification

Milestone 3 is complete: local streamed generation reuses the existing loaded
Qwen model/context. No cloud API, networking dependency, additional model,
voice feature or wake-word feature was introduced.

## Exact changed/new files

Implementation:
- app/src/main/cpp/CMakeLists.txt
- app/src/main/cpp/llama_engine.cpp
- app/src/main/java/com/anurag/jack/chat/Conversation.kt (new)
- app/src/main/java/com/anurag/jack/engine/Utf8StreamDecoder.kt (new)
- app/src/main/java/com/anurag/jack/engine/ModelLoadCoordinator.kt
- app/src/main/java/com/anurag/jack/engine/NativeModelEngine.kt
- app/src/main/java/com/anurag/jack/MainActivity.kt
- app/src/main/java/com/anurag/jack/ui/JackScreen.kt
- app/src/main/java/com/anurag/jack/ui/ModelImportPanel.kt

Tests:
- app/src/test/java/com/anurag/jack/chat/ConversationGenerationTest.kt (new)
- app/src/test/java/com/anurag/jack/engine/Utf8StreamDecoderTest.kt (new)
- app/src/androidTest/java/com/anurag/jack/LocalGenerationInstrumentedTest.kt (new)
- app/src/androidTest/java/com/anurag/jack/JackScreenTest.kt

Documentation and verification artifacts:
- docs/local-generation.md (new)
- docs/model-loading.md
- generation-performance.jsonl (new; exported device measurements)
- generation-build.log (new)
- generation-device-tests.log (new)
- hinglish-device-test.log (new; focused language check)
- milestone3-report.md (this report, new)

Unchanged: importer, repository, structural validator, smoke-test API, Gradle/SDK
versions and llama.cpp v0.8.0 commit 8642541b255bfb5dc39cd351a178be09013a55d6.

## Implementation

Inspected the actual GGUF metadata: qwen2 architecture, 291 tensors, embedded
Qwen2.5 tool-aware ChatML template. Generation uses that template through the
pinned llama_chat_apply_template API for ordinary chat, with a qwen2-only ChatML
fallback if metadata is absent. Tools are not enabled.

A scoped sampler performs deterministic greedy sampling. Native code tokenizes,
prefills <=256 tokens/batch, decodes one sampled token at a time and stops at EOG,
Stop or the output cap. Default cap: 192 tokens; maximum: 256. Tokenized prompt
plus output reserve must fit 2048; oldest complete turns are removed as needed.
The model/context are not reloaded per turn. KV state is cleared per request.

The existing dedicated worker serializes resource operations; Stop only sets an
owner-checked atomic flag read by the CPU abort callback. No coroutine cancellation
or UI action frees an active context. UTF-16 input is converted to standard UTF-8;
streamed output is decoded incrementally across token-byte boundaries.

Chat now shows actual responses. Offline Send is disabled. Pending/empty/error
status text is explicitly distinguished from model output. Stop preserves visible
partial output. Failed/stopped turns are excluded from future prompt history.
History/display have bounds; chat is not persisted after process death.

## Final checks

| Check | Tests | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| JVM | 51 | 50 | 0 | 0 | 1 |
| A015 instrumented | 37 | 37 | 0 | 0 | 0 |

JVM: 11 conversation/generation, 3 UTF-8, 10 loading, 13 import, 12 repository,
1 test-retention guard and 1 starter test. The existing Windows symlink test is
skipped because the host lacks symlink privilege; Android symlink coverage passes.

A015: 6 generation, 3 UI (including real Load/Send/Stop visibility and displayed
answer), 21 GGUF fixtures, 2 loading, 3 repository, 1 JNI smoke and 1 app-context.
Device runner exit code: 0. Full device task: BUILD SUCCESSFUL in 2m 34s.
Debug APK, Android test APK, JVM tests and lint: BUILD SUCCESSFUL. Lint: 18 warnings,
0 errors. See the generated HTML/XML reports for individual cases.

## Final A015 generation measurements

Native request times exclude model loading and Android frame/display latency.
First token is first emitted token-byte piece. CPU threads remain 2.

| Case | Prompt tokens | Sampled output tokens | First token ms | Total ms | Result |
|---|---:|---:|---:|---:|---|
| What is 2 + 2? | 73 | 8 | 2614 | 3323 | 2 + 2 equals 4. |
| Apna introduction do. | 169 | 29 | 4780 | 6213 | Roman Hinglish response |
| Remember my name | 77 | 7 | 2100 | 2474 | Acknowledgement |
| What is my name? | 102 | 6 | 2783 | 3159 | Your name is Ravi. |
| Stop after first text | 77 | 1 | 2210 | 2214 | STOPPED, partial I |
| Overflow | 1965 | 0 | n/a | 11 | Structured CONTEXT_OVERFLOW |
| Recovery after overflow | 69 | 9 | 1945 | 2361 | Successful new response |
| Long context 1 | 769 | 1 | 21745 | 21804 | OK |
| Long context 2 | 1484 | 1 | 43652 | 43716 | OK |
| Long context 3 | 1484 | 1 | 42822 | 42884 | OK; oldest turn dropped |

Actual Hinglish output:
Namaste! Main aapki madad kar sakta hoon. Bataiye, aapko kya jaanna hai?

Observed before/after process PSS snapshots: 597297-699859 KiB (583.3-683.5 MiB).
These are snapshots, not a measured peak. Measurements vary with thermals and
background activity. Debug kernels now use -O2 with symbols/assertions retained;
the original -O0 diagnostic arithmetic response took 97146 ms. Optimizing debug
CPU kernels was necessary; no architecture/backend/version upgrade was made.

## Preservation and limitations

The pre-existing selected file is still:
no_backup/models/a519c51b-c12c-4b4f-9699-fb66abb9b07e.gguf
Size: 491400032 bytes.
SHA-256 before and after all runs:
74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db

Selection preservation is asserted in device teardown. Installed app identity
remained at firstInstallTime 2026-10-30 11:41:04 IST. A unique private retention
marker survived testing and was then removed; no model file was changed.
Every connected run explicitly used leaveApksInstalledAfterRun=true. No uninstall,
clear-data, model deletion, model move, overwrite or re-import was performed.

Long prompts remain slow on this conservative CPU setup. The small model can
misunderstand instructions, copy style examples, hallucinate or switch languages.
Roman Hinglish detection is heuristic with prompt examples, not a language model
upgrade or guaranteed fluency. Greedy sampling can repeat; token-limit completions
can end mid-sentence. Stop waits for current CPU work/cleanup to return. Native
assertions/upstream bugs or Android low-memory kills are not crash-proof.

No milestone beyond Milestone 3 was implemented.
