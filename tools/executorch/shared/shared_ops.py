"""The two operators a shared-step export calls for everything a conversation must remember.

The graph holds no history: no KV cache, no convolution state, no position and no context window. One forward pass takes a
flat list of tokens that may belong to any number of requests; the runtime tells the kernels, outside the graph, which
request and position each token has (native/shared_step.h). So one file serves any window and any number of requests.
"""
import torch

_lib = torch.library.Library("execuserve", "DEF")
# q [1, S, n_heads * head_dim], k and v [1, S, n_kv_heads * head_dim], before rotation; inv_freq [head_dim / 2].
# window: 0 keeps all history, otherwise the newest `window` tokens. interleaved: Meta's (even, odd) pairs, else HF's halves.
_ATTEND = "Tensor q, Tensor k, Tensor v, Tensor inv_freq, int layer, int n_heads, int n_kv_heads, int window, bool interleaved"
_lib.define(f"attend({_ATTEND}) -> Tensor")
_lib.define(f"attend.out({_ATTEND}, *, Tensor(a!) out) -> Tensor(a!)")
# x [1, S, dim], weight [dim, taps], oldest tap first: a depthwise causal convolution along each request's own tokens.
_lib.define("short_conv(Tensor x, Tensor weight, int layer) -> Tensor")
_lib.define("short_conv.out(Tensor x, Tensor weight, int layer, *, Tensor(a!) out) -> Tensor(a!)")


@torch.library.register_fake("execuserve::attend")
def _attend(q, k, v, inv_freq, layer, n_heads, n_kv_heads, window, interleaved):
    return torch.empty_like(q)


@torch.library.register_fake("execuserve::attend.out")
def _attend_out(q, k, v, inv_freq, layer, n_heads, n_kv_heads, window, interleaved, *, out):
    return out


@torch.library.register_fake("execuserve::short_conv")
def _conv(x, weight, layer):
    return torch.empty_like(x)


@torch.library.register_fake("execuserve::short_conv.out")
def _conv_out(x, weight, layer, *, out):
    return out
