# Milestone 3: local text generation

The same loaded model/context are reused across messages. No network, cloud API,
model download, speech or wake-word capability is added. Model selection remains
in the existing DataStore. Load explicitly, chat, Stop if needed, Unload when done.
Leaving the foreground cancels and unloads safely; rotation retains conversation.
Conversation is bounded in memory and is not persisted after process death.

## Native request path

All resource operations use the existing JACK-model-worker and the JNI operation
mutex. A native generation owns a scoped sampler while borrowing the session's
model/context. Unload waits for decode to return. Stop only writes an owner-checked
atomic flag; the CPU abort callback reads it during decode. Coroutine cancellation
also sets the flag. Every request resets the abort callback and clears KV state
before returning, including failures and stopped prompts. Fatal decode errors
invalidate the session and require reload. Weights are never reloaded per message.

Actual GGUF inspected on A015: architecture qwen2, 291 tensors, Qwen2.5's tool-aware
ChatML Jinja template. The pinned llama_chat_apply_template recognizes its normal
chat branch; tool calls are not supported/exposed. Pass the model's embedded
chat template, not a hardcoded template. Only an absent template on qwen2 permits
the ChatML fallback. An unknown embedded template fails with TEMPLATE.

Format system + complete user/assistant turns + current user, tokenize using the
model vocabulary, and enforce prompt tokens + output reserve <= 2048. Drop oldest
complete turns until it fits; never remove the system/current user. A still-too-long
message returns CONTEXT_OVERFLOW without decoding. User input is capped at 4096
UTF-16 code units; native prompt input is capped at 128 KiB, 26 messages.
Output defaults to 192 tokens on 0.5B and 256 on 3B (hard maximum 256 for both).
Prefill batches are <= 256 tokens.

Sampling is profile-driven via a scoped llama sampler chain. The 0.5B fallback
retains greedy sampling; 3B uses temperature 0.6, top-k 40, top-p 0.9, min-p 0.05
and generated-token repeat penalty 1.05 over 64 tokens, with a random seed. Its
default output reserve is 256 (0.5B 192); the hard maximum remains 256 for both.
Stop on model EOG, Stop, or output cap; unexpected non-EOG control tokens are errors.
There is no sampling-temperature UI yet. Report sampled
non-EOG token count, prompt tokens, first-token-piece latency, total native request
latency, trimmed turn count, template source and EOG/LIMIT/STOPPED reason.

JNI converts Java UTF-16 to standard UTF-8 (including surrogate pairs). Output
pieces are byte arrays, never NewStringUTF text. A Kotlin streaming CharsetDecoder
carries incomplete bytes across tokens. On Stop or LIMIT, an incomplete trailing
character is discarded; on EOG completion malformed terminal bytes are replaced.

## Conversation and UI

JACK's concise system instruction asks for helpful, honest, professional, friendly
answers, matching English/Roman Hinglish. The same base system instruction is kept
on every turn. JackIdentity supplies application-owned name/creator/purpose facts,
separate from the verified runtime base-model identity. Constants reconstruct it
on restart and every request, so history trimming cannot remove it; no personal
memory/database is added. See conversation-intelligence.md for qualification status.
Actual user/assistant turns are preserved verbatim. The former
regex-derived name summary and suggested answers have been removed: they could
outlive their source turns during native trimming. The prompt instructs the model
to use explicit retained USER statements, prefer the latest correction, distinguish
unknown facts, follow all parts/formats, and avoid repeated greetings. It contains
no predetermined creative answers. Interpretation remains the model's responsibility;
the 0.5B model may still misunderstand or hallucinate.
Only nonempty EOG-completed successful turns enter subsequent context. Stopped/failed replies
remain visibly labelled but are excluded from future prompt history. Keep <= 12
prior turns/24k characters as a preliminary bound; native token counts are final.
Display <= 40 messages. LIMIT replies are visibly labelled INCOMPLETE / OUTPUT LIMIT
and excluded from subsequent prompt history, including their pending user turn.
Unknown completion reasons are explicit errors. Prior successful history survives
failure, Stop and LIMIT even if that interrupted native request trimmed old turns.

Native budgeting tokenizes the actual embedded-template prompt and reserves the
output budget against llama_n_ctx. It drops whole oldest user/assistant pairs while
preserving the base system instruction and latest user message. Facts are never
copied into a privileged cue that could survive their source messages.
Failed requests cannot erase previously successful history.

For boundary protection, native code first verifies that the model's template
renders plain ChatML. Trusted template delimiters are tokenized with special-token
parsing enabled; every message body (including prior assistant text) is tokenized
with it disabled. Literal control-token strings remain unchanged text. A native
guard rejects body tokens classified as control/EOG. BOS insertion is performed
only for the initial template segment. Budgeting uses these actual segmented tokens.
Other template layouts fail closed with TEMPLATE. This protects token boundaries,
not general semantic resistance to persuasive fake instructions in user content.

The chat list scrolls independently of the bottom IME-aware composer. Streaming
follows the end until the user scrolls upward; Latest messages resumes following.
Stable message keys preserve the reader's anchor when older display rows expire.

Empty responses, native errors and overflow are explicit errors, not fabricated
assistant replies. Placeholder preview sending is removed. Offline Send is disabled;
loading is separate. Streaming updates one JACK bubble and disables duplicate Send.
Empty generating/error/stopped messages are labelled STATUS/SYSTEM, not AI text.

## Performance and safety

Debug native kernels now use -O2 while retaining debug symbols and assertions.
The old -O0 build took 97.146 s for the eight-token arithmetic response on A015,
including 84.385 s to first token. This motivated optimization; final measurements
are recorded separately in generation-performance.jsonl after real device tests.
No CPU architecture bump, KleidiAI dependency or Gradle/SDK/version change is made.

PSS observations are before/after process snapshots, not a measured peak or a RAM
availability guarantee. Measurements include JNI callbacks/formatting/prefill and
may vary with thermals/background apps. Model loading memory preflight remains a
heuristic. Native assertions, OOM process kills and upstream bugs are not contained
by Kotlin exceptions. The validator remains structural, not a sandbox.

Connected tests explicitly retain APK/data. Real-model tests use the already
selected private model and never import, delete, move or rewrite it. Verify its
SHA-256, selection and app install identity before/after the suite. Test metrics
are written to files/milestone3-generation-metrics.jsonl, an owned test artifact.
