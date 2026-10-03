# Kokoro-7M export

Builds the voice model the app ships: an ONNX export of
[oddadmix/Kokoro-7M-Distill](https://huggingface.co/oddadmix/Kokoro-7M-Distill)
(Apache-2.0) with a second output, `durations`, which gives exact word timing
for the highlight. Every file comes from that repository's own weights.

| output | size | sha256 |
|---|---|---|
| `model.int8.onnx` (shipped as `model.onnx`) | 8.7 MB | `08f1fe697f4824fc53f816a33df0807dc6946db9b940771d612fe820dd5dccf7` |
| `model.fp32.onnx` | 30.6 MB | `2daf7f187d05b44665ebd7b75595933e4a234d30844ed32752179f6d8202e736` |
| `voices.bin` | 510 KB | the `af_msa` style pack, raw float32 |
| `tokens.txt` | <1 KB | the model's vocabulary |

## Interface

- **Inputs:**
  - `input_ids` [1, T] int64: `[0] + ids + [0]`, with T ≤ 512
  - `ref_s` [1, 256] float32: row `len(ids) - 1` of `voices.bin`
  - `speed` [1] float32
- **Outputs:**
  - `audio`: 24 kHz float32
  - `durations` [T] int64: decoder frames per input token, after speed scaling, exactly as the decoder used them
- **Frames:** `len(audio) == sum(durations) * 600`, so 25 ms per frame.
- **Index mapping:** `durations[0]` is the leading silence, and `durations[k + 1]` belongs to `ids[k]`.

## Build

```bash
R=https://huggingface.co/oddadmix/Kokoro-7M-Distill/resolve/9357717e6499717b769ab65de61797aa7c501c86
mkdir -p src/kokoro_patched/kokoro
for f in config.json kokoro_en_7m.pth af_msa.pt kokoro_patched/kokoro/{__init__,custom_stft,istftnet,model,modules,pipeline}.py; do
  curl -fL "$R/$f" -o "src/$f"; done
uv venv -p 3.12 venv
uv pip install -p venv/bin/python --index-url https://download.pytorch.org/whl/cpu torch==2.5.1
uv pip install -p venv/bin/python onnx==1.17.0 onnxruntime==1.20.1 transformers==4.46.3 loguru==0.7.3 \
  huggingface-hub==0.36.2 numpy scipy "misaki[en]==0.9.4" \
  "en_core_web_sm @ https://github.com/explosion/spacy-models/releases/download/en_core_web_sm-3.8.0/en_core_web_sm-3.8.0-py3-none-any.whl"
venv/bin/python export.py
```

Source checksums:
- `kokoro_en_7m.pth`: `9141c14220e26a16f3b6f3c4f3188aa7d0887dffe1be84b073c75cd06c77e75a`
- `af_msa.pt`: `9324145629d870a899078ef0a70eabc0706c219ccbf002fa6a18278a201c9664`
- `config.json`: `4e203206481813c0d3cb9e1b8c308d54c10f9e416dd6931036deb2c7e03b241e`

## How it is built

- **Model:** `KModel(disable_complex=True)`, the conv iSTFT, exported with opset 17 and dynamic T.
- **Notch filter:** a 129-tap linear-phase FIR follows the decoder. It is designed here (`scipy.signal.firls`), with notches at the iSTFT hop rate (4800 Hz), its harmonic (9600 Hz) and Nyquist, to remove a small tonal artefact of the raw model.
- **int8:** weight-only. Weights over 4096 elements are stored as int8 with per-output-channel symmetric scales and run through `DequantizeLinear`; compute stays in float.

## Measured

Each measure compares this export with an earlier community export of the same model, both run through the misaki G2P (25 sentences).

- **Clarity:** speech-recognition word error rate 1.3%, vs 1.6% for the community export.
- **Naturalness:** predicted MOS within noise of the community export.
- **Audio:** identical length on all 308 test sentences.
- **Word timing:** against forced alignment, word starts land within a median 27 ms (p90 44 ms). The app moves each start one frame early.
