# localvqe

Neural echo cancellation for the microphone path: LocalVQE's GTCRN-AEC model (about 49K parameters,
with LocalVQE's adaptive-filter front-end embedded in the same file) run by LocalVQE's C++ engine on
ggml, behind a small JNI bridge (`LocalVqe`).

- Engine: https://github.com/localai-org/LocalVQE (Apache-2.0), fetched by CMake at a pinned commit
  together with its pinned ggml submodule (MIT). LocalVQE's own configure applies its ggml patch.
  The first native build needs git and network access, as for `:sendspin`.
- Model: `src/main/assets/localvqe/localvqe-pi-aec-v1-49k-f32.gguf` (2.3 MB, Apache-2.0, unmodified,
  from https://huggingface.co/LocalAI-io/LocalVQE). `LocalVqe.create` copies it to app storage and
  checks its SHA-256 before loading it. LICENSE, LICENSE-ggml and NOTICE sit next to it.
- ABIs: arm64-v8a and armeabi-v7a. The 32-bit build needs VFPv4; `LocalVqe.unsupportedReason`
  checks for it before the library is loaded.
- 16 kHz mono PCM, 256-sample (16 ms) hops in and out; the output trails the input by one hop.

The app uses it from `audio/NeuralEchoCanceller.kt`.
