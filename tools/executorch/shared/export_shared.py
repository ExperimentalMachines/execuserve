"""Export a model as one shared step: forward(tokens [1, S], rows [R]) -> logits [R, vocab], history outside the graph.

    PYTHONPATH=<ExecuPack checkout> python export_shared.py <hf snapshot folder> <out.pte> [--max-tokens 256] [--max-rows 64] [--codes codes.pt]

ExecuPack (github.com/ExperimentalMachines/execupack) supplies the checkpoint conversion, each family's parameters and the
injection of GPTQ codes. The packages are its requirements/export-*.txt.
"""
import argparse, json, time
from pathlib import Path

import torch
import shared_ops  # noqa: F401
from pipeline import convert, families, gemma3_model
from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackDynamicallyQuantizedPartitioner, XnnpackPartitioner
from executorch.examples.models.llama import attention as att, rope as ropes
from executorch.examples.models.llama import llama_transformer
from executorch.examples.models.llama.model_args import ModelArgs
from executorch.examples.models.llama.source_transformation.quantize import get_quant_embedding_transform, get_quant_weight_transform
from executorch.exir import EdgeCompileConfig, ExecutorchBackendConfig, to_edge_transform_and_lower
from executorch.exir.passes import MemoryPlanningPass
from executorch.exir.passes.quant_fusion_pass import QuantFusionPass
from executorch.exir.passes.sym_shape_eval_pass import ConstraintBasedSymShapeEvalPass
from executorch.extension.llm.export.partitioner_lib import get_xnnpack_partitioner
from executorch.extension.llm.export.config.llm_config import DtypeOverride


def inv_freq(params: ModelArgs) -> torch.Tensor:
    d = params.head_dim
    f = 1.0 / (params.rope_freq_base ** (torch.arange(0, d, 2)[: d // 2].double() / d))
    return (ropes.apply_scaling(f, params.rope_scale_factor, params.high_freq_factor) if params.use_scaled_rope else f).float()


def attend(self, x, freqs_cos=None, freqs_sin=None, **_):
    b, s, _d = x.shape
    q, k, v = self.wq(x), self.wk(x), self.wv(x)
    if self.use_qk_norm:
        assert self.qk_norm_before_rope
        q = self.q_norm_fn(q.view(b, s, self.n_heads, self.head_dim)).reshape(b, s, -1)
        k = self.k_norm_fn(k.view(b, s, self.n_kv_heads, self.head_dim)).reshape(b, s, -1)
    y = torch.ops.execuserve.attend(q, k, v, self.inv_freq, self.layer_id, self.n_heads, self.n_kv_heads, self.window, self.interleaved)
    return self.wo(y), None


def conv(self, x, input_pos=None):
    y = torch.ops.execuserve.short_conv(self.B_proj(x) * self.x_proj(x), self.taps, self.layer_id)
    return self.out_proj(self.C_proj(x) * y)


def ends(source, cfg):
    """Every token that ends a text: Llama 3 and Gemma 3 name several, and only generation_config.json has them all."""
    g = source / "generation_config.json"
    e = (json.loads(g.read_text()) if g.exists() else {}).get("eos_token_id", cfg.get("eos_token_id"))
    return e if isinstance(e, list) else [e]


class SharedStep(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model

    def forward(self, tokens, rows):
        m = self.model
        h = m.tok_embeddings(tokens)
        for layer in m.layers:
            h, _ = layer(h, None, None, {})
        return m.output(m.norm(h[0].index_select(0, rows)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("source", type=Path); ap.add_argument("out", type=Path)
    ap.add_argument("--max-tokens", type=int, default=256); ap.add_argument("--max-rows", type=int, default=64)
    ap.add_argument("--codes"); ap.add_argument("--fp32", action="store_true")
    a = ap.parse_args(); t0 = time.time()
    cfg = json.loads((a.source / "config.json").read_text())
    plan = families.xnnpack_plan(families.family_for(cfg), cfg)
    ckpt = a.out.parent / f"{a.out.stem}.pth"
    if not ckpt.exists(): convert.convert(a.source, ckpt, plan.converter, families.text_config(cfg))
    params = ModelArgs(**plan.params, max_seq_len=8, max_context_len=8, max_batch_size=1, use_kv_cache=False)
    gemma3_model.apply()
    model = llama_transformer.construct_transformer(params)
    missing, unexpected = model.load_state_dict(torch.load(ckpt, mmap=True, weights_only=True), strict=False, assign=True)
    assert not unexpected and all("mask" in m or "conv_state" in m or "freqs" in m for m in missing), (missing[:5], unexpected[:5])
    model = model.to(torch.float32).eval()
    kinds = params.layer_types or ["full_attention"] * params.n_layers
    layers = []
    for i, layer in enumerate(model.layers):
        if hasattr(layer, "conv"):
            c = layer.conv; c.layer_id = i
            c.register_buffer("taps", c.conv.weight.detach().squeeze(1).clone()); del c.conv, c.conv_state
            c.forward = conv.__get__(c); layers.append({"kind": "conv", "dim": c.dim, "taps": c.L_cache})
            continue
        at = layer.attention
        layer.sliding = False  # Gemma's block would look its rotation up in the graph; the operator has it
        at.window = int(params.sliding_window or 0) if kinds[i] == "sliding_attention" else 0
        at.interleaved = not params.use_hf_rope
        at.register_buffer("inv_freq", inv_freq(at.rope.params)); at.mask = None
        at.forward = attend.__get__(at)
        layers.append({"kind": "attention", "kv_heads": at.n_kv_heads, "head_dim": at.head_dim, "window": at.window})
    model.rope = None
    if not a.fp32:
        from executorch.extension.llm.export.builder import DType
        model = get_quant_embedding_transform("8,0", False, DType.fp32, False)(model)
        if a.codes:
            from pipeline import export_with_codes
        model = get_quant_weight_transform(quantization_mode="8da4w", group_size=32, computation_dtype=DType.fp32, checkpoint_dtype=DType.fp32, quantize_with_hqq=False)(model)
        if a.codes:
            export_with_codes.inject(model, torch.load(a.codes, weights_only=True))
    step = SharedStep(model)
    s, r = torch.export.Dim("s", min=1, max=a.max_tokens), torch.export.Dim("r", min=1, max=a.max_rows)
    ex = (torch.randint(0, 100, (1, 7)), torch.tensor([2, 6, 4]))
    with torch.no_grad():
        ep = torch.export.export(step, ex, dynamic_shapes={"tokens": {1: s}, "rows": {0: r}}, strict=False)
    print(f"exported {time.time()-t0:.0f}s", flush=True)
    meta = {"get_shared_step": 1, "get_vocab_size": params.vocab_size, "get_max_step_tokens": a.max_tokens, "get_max_step_rows": a.max_rows, "get_layers": json.dumps(layers),
            "get_max_context_len": int(families.text_config(cfg).get("max_position_embeddings") or 32768), "get_eos_ids": ends(a.source, cfg)}
    edge = to_edge_transform_and_lower(ep, partitioner=[get_xnnpack_partitioner(dynamic_quant_only_partitioner=True), get_xnnpack_partitioner(dynamic_quant_only_partitioner=False)],
                                       compile_config=EdgeCompileConfig(_check_ir_validity=False, _skip_dim_order=True), constant_methods=meta)
    prog = edge.to_executorch(ExecutorchBackendConfig(extract_delegate_segments=True, passes=[QuantFusionPass()], do_quant_fusion_and_const_prop=True,
                              memory_planning_pass=MemoryPlanningPass(alloc_graph_input=False), sym_shape_eval_pass=ConstraintBasedSymShapeEvalPass()))
    with open(a.out, "wb") as f: prog.write_to_file(f)
    p = prog.executorch_program.execution_plan[0]
    ops = {}
    for ins in p.chains[0].instructions:
        n = type(ins.instr_args).__name__; o = p.operators[ins.instr_args.op_index].name if n == "KernelCall" else n
        ops[o] = ops.get(o, 0) + 1
    print(json.dumps({"file": a.out.name, "bytes": a.out.stat().st_size, "seconds": round(time.time() - t0), "planned": p.non_const_buffer_sizes, "calls": ops}, indent=1))


if __name__ == "__main__":
    main()
