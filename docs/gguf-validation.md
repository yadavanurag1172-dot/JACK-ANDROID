# GGUF structure validation (Part B)

`GgufValidator.validate(context, file)` is an explicit, blocking API. Run it on a
worker thread for a completed file directly inside `noBackupFilesDir/models/`.
It does not alter Part A, select a model, update the UI, or enable inference.
The native descriptor is duplicated and all FILE/GGUF handles are scoped with RAII.

Policy: files <= 2 GiB; little-endian GGUF v2/v3; <= 8192 metadata entries and
8192 tensors; <= 32 MiB serialized header; strings <= 1 MiB; keys <= 256 bytes;
architecture <= 128 bytes; <= 1,048,576 aggregate generic metadata elements;
alignment is a power of two <= 4096. Tensor shapes/ranges use checked unsigned
arithmetic and bounded products. Only qwen2 is accepted initially (including the
Qwen2.5 family). Allowed tensor types: F32, F16, BF16, Q4_0, Q4_1, Q5_0, Q5_1,
Q8_0, Q2_K, Q3_K, Q4_K, Q5_K, Q6_K. Other otherwise-valid models may be rejected.
Split metadata and zero-tensor/vocabulary-only files are rejected.

A bounded preflight scan reads only the header, metadata and tensor descriptors,
then gives an immutable metadata snapshot to pinned upstream GGUF parsing with
`no_alloc=true`, `ctx=nullptr`. No weight payload is read/mapped, no llama model is
loaded, and no inference context is created. Array counts/string sizes are checked
before allocation. Upstream still allocates bounded metadata; `no_alloc` does NOT
mean zero allocations. Metadata types are checked before upstream typed getters.

VALID means structural acceptance only. The validator does not verify that all
architecture-specific required tensors exist, weight values, a trained model's
quality, checksum provenance, RAM fit or inference compatibility. The synthetic
valid tests intentionally contain one tiny tensor, not an executable language model.

Native limitations: upstream may assert/abort, contain bugs, or allocate more than
the serialized metadata size. Limits bound input-driven sizes, not the allocator's
exact peak RSS. C++ exception handling cannot contain native aborts or memory
corruption; arbitrary malformed inputs are NOT crash-proof. In-process validation
is not a security sandbox. A separate validator process is a future hardening step.
No payload snapshot is taken; concurrent mutation by other app code is unsupported.
Keep private completed files immutable while validation runs.
