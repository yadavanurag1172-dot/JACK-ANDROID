# Conversation and scrolling improvements

## Implementation

The audit found successful prior messages already reached native inference. The
observed small-model problem was participant/identity confusion, not evidence that
all history had been missing. Conversation now stores canonical complete turns and
commits against the exact submitted snapshot; failures cannot erase successful
history. Every request retains the same leading JACK system instruction.

An optional final system-role grounding cue derives user names only from actual,
bounded user messages and reinforces whose name the current question requests.
It supplies suggested wording to the model, but never substitutes a response.
Original user and assistant messages remain verbatim. This is a narrow heuristic,
not general semantic memory. Native output still supplies every displayed reply.

Native generation accepts this optional system cue, renders the actual embedded
GGUF chat template, tokenizes with special-token parsing, reserves output tokens
against the actual context capacity, and removes only whole oldest turn pairs.
Model loading, JNI smoke APIs, validator, importer, selection and versions are
unchanged.

The independently scrolling conversation retains the fixed, IME-aware composer.
A full-width trailing sentinel exposes the end of tall replies. User scrolling
upward suspends following; reaching the bottom or Latest messages resumes it.
Accepted own sends follow the new reply. Stable message IDs preserve scroll anchors
when the bounded display list evicts older messages. Styling remains unchanged.

## Changed source/test/document files

- app/src/main/java/com/anurag/jack/chat/Conversation.kt
- app/src/main/java/com/anurag/jack/ui/JackScreen.kt
- app/src/main/cpp/llama_engine.cpp (generation only)
- app/src/test/java/com/anurag/jack/chat/ConversationGenerationTest.kt
- app/src/test/java/com/anurag/jack/chat/ConversationContextTest.kt (new)
- app/src/androidTest/java/com/anurag/jack/ConversationContextInstrumentedTest.kt (new)
- app/src/androidTest/java/com/anurag/jack/ChatScrollingInstrumentedTest.kt (new)
- docs/local-generation.md
- docs/conversation-ui-verification.md (this report)
- docs/conversation-sequence.json (exported real-device evidence)

## Real model sequence

CMF A015 / Android 16, existing Qwen2.5-0.5B-Instruct Q4_K_M, embedded template.
All responses below are real native output. No turns were trimmed or errored.

| User | Actual reply | Prompt tokens | Generated tokens | Elapsed ms |
|---|---|---:|---:|---:|
| Hi Jack. | Hello! How can I assist you today? | 124 | 9 | 3765 |
| Mera naam Anurag hai. | Mera naam Anurag hai. | 196 | 8 | 5746 |
| Mera naam kya hai? | Aapka naam Anurag hai. | 228 | 9 | 6625 |
| Tumhara naam kya hai? | Mera naam JACK hai. | 245 | 6 | 7009 |

The required recall and assistant identity assertions pass. The model still echoes
the declaration on turn two, so this does not establish fluent or universally
correct Hinglish. Measurements include prompt evaluation and vary with thermals.

## Verification

Tests use the existing selected private model. UI layout
tests use explicitly synthetic messages; they exercise long text, manual scrolling,
stream updates, new messages, bottom following, actual keyboard resizing and Send.

Command: `gradlew.bat assembleDebug testDebugUnitTest lintDebug connectedDebugAndroidTest -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true --console=plain`

Final run: **BUILD SUCCESSFUL in 3m 13s**. Debug APK built successfully.

| Suite | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| JVM total | 60 | 0 | 0 | 1 |
| A015 total | 41 | 0 | 0 | 0 |
| New JVM conversation regressions (included above) | 9 | 0 | 0 | 0 |
| New real-model four-turn regression (included above) | 1 | 0 | 0 | 0 |
| New scroll/keyboard regressions (included above) | 3 | 0 | 0 | 0 |

JVM: 59 passed; the existing symlink privilege assumption skips one repository test
on this Windows host. Lint: 0 errors, 18 warnings. A015 also passed existing GGUF
validator fixtures (21), native loading (2), local generation (6), existing chat UI
(3), repository (3), JNI smoke (1), and example device test (1).
JNI assertion: `JACK native OK: llama.cpp mmap supported` matched exactly.

Reports: `app/build/reports/tests/testDebugUnitTest/index.html`,
`app/build/reports/androidTests/connected/debug/index.html`,
`app/build/reports/lint-results-debug.html`. Full command log:
`conversation-full-verification.log`. Focused/diagnostic logs generated during this
work: `conversation-baseline-test.log` (device unavailable, no baseline assertion),
`conversation-sequence-test.log`, `conversation-ui-focused-tests.log`, and
`conversation-ui-build.log`. Earlier unsuccessful tuning runs are superseded by
the full successful run; semantic assertions were retained.

## Preservation

Both the command flag and existing Gradle property retain APKs after connected
tests. No uninstall, data clear, model import or model mutation was performed.
The test-created private retention marker survived and only that marker was
removed afterward. Existing selection preferences still select
`a519c51b-c12c-4b4f-9699-fb66abb9b07e.gguf` with the original stored SHA-256.

- Model size: 491400032 bytes; unchanged modification time: 2026-10-30 11:52.
- Actual SHA-256 after suite: `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db`.
- Original first install time retained: 2026-10-30 11:41:04 (device local time).
- llama.cpp unchanged: `8642541b255bfb5dc39cd351a178be09013a55d6` (v0.8.0).
- No Gradle, SDK, dependency, cloud, voice or loading changes.
