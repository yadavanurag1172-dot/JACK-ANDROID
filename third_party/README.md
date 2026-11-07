# llama.cpp native smoke-test dependency

Unmodified upstream checkout: https://github.com/ggml-org/llama.cpp
Release: v0.8.0
Pinned commit: 8642541b255bfb5dc39cd351a178be09013a55d6
License: MIT (see llama.cpp/LICENSE).

The sibling llama.cpp directory is a detached source checkout, not a model.
CMake rejects a different HEAD. Restore it, if needed, with:

    git clone --depth 1 --branch v0.8.0 https://github.com/ggml-org/llama.cpp.git third_party/llama.cpp
    git -C third_party/llama.cpp checkout --detach 8642541b255bfb5dc39cd351a178be09013a55d6

JACK builds only its JNI target and the required upstream CPU library dependencies.
KleidiAI is disabled for this minimal smoke test to avoid another source dependency;
OpenMP, OpenSSL, GPU backends, server, tools and examples are not enabled.

Manual verification on a connected arm64 Android device (USB debugging enabled):

    .\gradlew.bat connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.anurag.jack.NativeSmokeTestInstrumentedTest"

The test must pass on-device before claiming native runtime verification.
