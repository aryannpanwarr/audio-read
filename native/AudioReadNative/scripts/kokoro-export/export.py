"""Export Kokoro-7M-Distill (oddadmix, Apache-2.0) to ONNX with per-token durations.

Inputs  : input_ids [1, T] int64 (padded with 0 at both ends), ref_s [1, 256] float32, speed [1] float32
Outputs : audio [samples] float32 (24 kHz), durations [T] int64 (decoder frames per input token)
          len(audio) == sum(durations) * 600

    venv/bin/python export.py   # writes out/model.{fp32,int8}.onnx, out/voices.bin, out/tokens.txt

The notch FIR is designed here from a spec (notches at the iSTFT hop rate 24000/5 = 4800 Hz,
its harmonic 9600 Hz, and Nyquist); no weights are taken from any other export.
"""
import json
import sys
from pathlib import Path

import numpy as np
import onnx
import torch
import torch.nn.functional as F
from onnx import helper, numpy_helper
from scipy.signal import firls

HERE = Path(__file__).resolve().parent
SRC = HERE / "src"
OUT = HERE / "out"
sys.path.insert(0, str(SRC / "kokoro_patched"))
from kokoro.model import KModel  # noqa: E402

SR = 24000
SAMPLES_PER_FRAME = 600  # 2x upsample in the decoder * 10 * 6 upsample * 5 iSTFT hop
NOTCH_TAPS = 129


def design_notch(taps=NOTCH_TAPS):
    """Linear-phase least-squares FIR: unity gain except ~-25 dB notches at k*4800 Hz."""
    f = np.linspace(0, SR / 2, 2049)
    gain = np.ones_like(f)
    for fc, depth_db, sigma in ((4800, -25, 235), (9600, -25, 235), (12000, -26, 760)):
        g = 10 ** (depth_db / 20)
        gain *= 1 - (1 - g) * np.exp(-0.5 * ((f - fc) / sigma) ** 2)
    bands = np.repeat(f, 2)[1:-1]
    desired = np.repeat(gain, 2)[1:-1]
    h = firls(taps, bands, desired, fs=SR)
    return (h / h.sum()).astype(np.float32)  # exact unity DC gain


class Export(torch.nn.Module):
    def __init__(self, kmodel, fir):
        super().__init__()
        self.kmodel = kmodel
        self.register_buffer("notch_fir_w", torch.from_numpy(fir).view(1, 1, -1))

    def forward(self, input_ids, ref_s, speed):
        audio, durations = self.kmodel.forward_with_tokens(input_ids, ref_s, speed)
        audio = F.conv1d(audio.view(1, 1, -1), self.notch_fir_w, padding=NOTCH_TAPS // 2).view(-1)
        return audio, durations.view(-1)


METADATA = {
    "model_type": "kokoro", "sample_rate": str(SR), "n_speakers": "1", "style_dim": "510,1,256",
    "has_espeak": "1", "max_token_len": "510", "version": "1", "language": "English", "voice": "en-us",
    "id2speaker": "0->af_msa", "speaker2id": "af_msa->0", "speaker_names": "af_msa",
    "samples_per_frame": str(SAMPLES_PER_FRAME),
    "outputs": "audio[samples] float32; durations[T] int64 frames per input token, len(audio)=sum(durations)*600",
    "source": "oddadmix/Kokoro-7M-Distill@9357717e6499717b769ab65de61797aa7c501c86 (Apache-2.0)",
    "license": "Apache-2.0",
}


def set_metadata(model, comment):
    del model.metadata_props[:]
    for k, v in {**METADATA, "comment": comment}.items():
        p = model.metadata_props.add()
        p.key, p.value = k, v


def export_fp32(path):
    torch.manual_seed(0)
    km = KModel(repo_id="oddadmix/Kokoro-7M-Distill", config=str(SRC / "config.json"),
                model=str(SRC / "kokoro_en_7m.pth"), disable_complex=True).eval()
    mod = Export(km, design_notch()).eval()
    pack = torch.load(SRC / "af_msa.pt", map_location="cpu", weights_only=True)
    ids = torch.LongTensor([[0, *range(43, 43 + 40), 0]])
    torch.onnx.export(
        mod, (ids, pack[39], torch.tensor([1.0])), str(path),
        input_names=["input_ids", "ref_s", "speed"], output_names=["audio", "durations"],
        dynamic_axes={"input_ids": {1: "T"}, "audio": {0: "samples"}, "durations": {0: "T"}},
        opset_version=17, do_constant_folding=True, dynamo=False,
    )
    m = onnx.load(str(path))
    set_metadata(m, "Kokoro-7M-Distill English FP32, iSTFT + hop-rate notch FIR, per-token durations output")
    onnx.save(m, str(path))
    onnx.checker.check_model(str(path))


# Weight-only int8, symmetric, per output channel, for every weight with > 4096 elements --
# the same scheme as the community int8 build (DequantizeLinear on weights, float compute).
QUANT_MIN_ELEMS = 4096


def quant_axis(op, input_index, node, ndim):
    if op == "MatMul":
        return ndim - 1                       # W [K, N]: per output column
    if op == "Gemm":
        tb = next((helper.get_attribute_value(a) for a in node.attribute if a.name == "transB"), 0)
        return 0 if tb else 1
    if op in ("ConvTranspose", "LSTM"):
        return 1                              # [Cin, Cout/g, k] / [dirs, 4H, in]
    return 0                                  # Conv [Cout, Cin, k], Gather [V, D], others


def quantize_int8(src, dst):
    m = onnx.load(str(src))
    g = m.graph
    inits = {i.name: i for i in g.initializer}
    consumers = {}
    for n in g.node:
        for k, i in enumerate(n.input):
            consumers.setdefault(i, []).append((n, k))
    new_nodes, n_q, n_bytes = [], 0, 0
    for name, init in list(inits.items()):
        if init.data_type != onnx.TensorProto.FLOAT:
            continue
        w = numpy_helper.to_array(init)
        if w.size <= QUANT_MIN_ELEMS or w.ndim < 2:
            continue
        uses = consumers.get(name, [])
        if not uses:
            continue
        # LSTM: only W and R (inputs 1, 2), never the bias; skip weights used as non-weight inputs.
        if any((n.op_type == "LSTM" and k not in (1, 2)) for n, k in uses):
            continue
        n0 = uses[0][0]
        if n0.op_type == "Identity":  # weight shared through Identity: look at the real consumer
            n0 = consumers.get(n0.output[0], [(n0, 0)])[0][0]
        axis = quant_axis(n0.op_type, uses[0][1], n0, w.ndim)
        red = tuple(i for i in range(w.ndim) if i != axis)
        scale = np.max(np.abs(w), axis=red) / 127.0
        scale = np.where(scale == 0, 1.0, scale).astype(np.float32)
        shape = [1] * w.ndim
        shape[axis] = -1
        q = np.clip(np.round(w / scale.reshape(shape)), -127, 127).astype(np.int8)
        g.initializer.remove(init)
        g.initializer.extend([
            numpy_helper.from_array(q, name + "_quantized"),
            numpy_helper.from_array(scale, name + "_scale"),
            numpy_helper.from_array(np.zeros_like(scale, dtype=np.int8), name + "_zero_point"),
        ])
        new_nodes.append(helper.make_node("DequantizeLinear", [name + "_quantized", name + "_scale", name + "_zero_point"],
                                          [name], name=name + "_DequantizeLinear", axis=axis))
        n_q += 1
        n_bytes += w.size * 3
    # Dequantize nodes have no graph inputs, so putting them first keeps topological order.
    nodes = list(g.node)
    del g.node[:]
    g.node.extend(new_nodes + nodes)
    set_metadata(m, "Kokoro-7M-Distill English INT8 (weight-only, per-channel symmetric), iSTFT + hop-rate notch FIR, per-token durations output")
    onnx.save(m, str(dst))
    onnx.checker.check_model(str(dst))
    return n_q, n_bytes


def write_voice_and_tokens(out: Path) -> None:
    """voices.bin: the af_msa style pack as raw float32 rows of 256 (one per
    utterance length). tokens.txt: "<symbol> <id>" per line, from config.json."""
    pack = torch.load(SRC / "af_msa.pt", map_location="cpu", weights_only=True)
    pack.detach().float().numpy().reshape(-1, 256).tofile(out / "voices.bin")
    vocab = json.loads((SRC / "config.json").read_text())["vocab"]
    lines = [f"{sym} {idx}" for sym, idx in sorted(vocab.items(), key=lambda kv: kv[1])]
    (out / "tokens.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    fp32, int8 = OUT / "model.fp32.onnx", OUT / "model.int8.onnx"
    export_fp32(fp32)
    n_q, saved = quantize_int8(fp32, int8)
    np.save(OUT / "notch_fir.npy", design_notch())
    write_voice_and_tokens(OUT)
    print(json.dumps({"fp32": fp32.stat().st_size, "int8": int8.stat().st_size, "quantized_weights": n_q,
                      "bytes_saved": saved}, indent=1))
