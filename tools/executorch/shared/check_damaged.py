"""Damaged copies of a shared-step model must be refused with a message: no crash, and no step computed.

    python check_damaged.py <shared_check> <model.pte> [--flips 200]

Each copy has one thing wrong that the operators or ExecuTorch rely on. --flips adds copies with random bytes changed in the
program (not in the weights); those may still run, for a byte may not matter, but must not crash. Run it with a shared_check
built with -fsanitize=address to see every access outside memory, and with the exporter's Python (README.md).
"""
import argparse, copy, json, os, random, struct, subprocess, sys, tempfile

from executorch.exir._serialize._program import deserialize_pte_binary, serialize_pte_binary
from executorch.exir.schema import Int, KernelCall, String, Tensor

ap = argparse.ArgumentParser()
ap.add_argument("check"); ap.add_argument("model"); ap.add_argument("--flips", type=int, default=0)
a = ap.parse_args()
original = open(a.model, "rb").read()
sound = deserialize_pte_binary(original)
size, begin = struct.unpack_from("<QQ", original, original.index(b"eh00", 0, 64) + 8)
folder = tempfile.mkdtemp()
ids, path = f"{folder}/ids.i64", f"{folder}/model.pte"
open(ids, "wb").write(struct.pack("<200q", *range(100, 300)))


def run(data):
    open(path, "wb").write(data)
    r = subprocess.run([a.check, "mix", path, ids, "3", "1"], capture_output=True, text=True, errors="replace", timeout=600, env={**os.environ, "ASAN_OPTIONS": "detect_container_overflow=0:abort_on_error=0:exitcode=99"})
    outside = next((l for l in r.stderr.splitlines() if "ERROR: AddressSanitizer" in l), "")
    # shared_check also ends with 1 when it computed and the numbers differ (2 here): that is no refusal.
    return 99 if outside else 2 if r.returncode == 1 and "mixed steps" in r.stdout else r.returncode, outside or (r.stderr.strip().splitlines() or r.stdout.strip().splitlines() or [""])[-1]


def plan(program, name): return next(p for p in program.execution_plan if p.name == name)


def calls(program, name):
    """The values and, for each call of this operator, which of them are its arguments."""
    p = plan(program, "forward")
    return p.values, [i.instr_args.args for c in p.chains for i in c.instructions if isinstance(i.instr_args, KernelCall) and p.operators[i.instr_args.op_index].name == name]


def argument(name, index, value):
    def change(program):
        values, all_calls = calls(program, name)
        values.append(copy.deepcopy(values[all_calls[0][index]])); values[-1].val = value if isinstance(value, String) else Int(value)
        all_calls[0][index] = len(values) - 1  # a value of its own: others may share the number
    return change


def tensor(name, index, **fields):
    def change(program):
        values, all_calls = calls(program, name)
        for k, v in fields.items(): setattr(values[all_calls[0][index]].val, k, v(getattr(values[all_calls[0][index]].val, k)))
    return change


def constant(name, value):
    def change(program):
        p = plan(program, name); p.values[p.outputs[0]].val = value
    return change


def layers(**fields):
    def change(program):
        p = plan(program, "get_layers"); all_layers = json.loads(p.values[p.outputs[0]].val.string_val)
        next(l for l in all_layers if set(fields) <= set(l)).update(fields); constant("get_layers", String(json.dumps(all_layers)))(program)
    return change


def swap(name, a, b):
    def change(program):
        args = calls(program, name)[1][0]; args[a], args[b] = args[b], args[a]
    return change


def missing(name, count):
    def change(program): del calls(program, name)[1][0][-count:]
    return change


def no_layers(program): constant("get_layers", String("[]"))(program)


ATTEND, CONV, HUGE = "execuserve::attend", "execuserve::short_conv", 2**40
cases = {
    "a layer number past the last": argument(ATTEND, 4, 999), "a negative layer number": argument(ATTEND, 4, -1), "a huge layer number": argument(ATTEND, 4, HUGE),
    "no heads": argument(ATTEND, 5, 0), "more heads than the query has": argument(ATTEND, 5, 64), "no key heads": argument(ATTEND, 6, 0), "more key heads than a page has": argument(ATTEND, 6, 9),
    "another window": argument(ATTEND, 7, 7), "the query laid out by columns": tensor(ATTEND, 0, dim_order=lambda d: [0, 2, 1]), "a layer number that is text": argument(ATTEND, 4, String("one")), "a tensor and a number swapped": swap(ATTEND, 0, 4), "arguments missing": missing(ATTEND, 4), "fewer frequencies": tensor(ATTEND, 3, sizes=lambda s: [s[0] // 2]),
    "fewer key heads in the page": layers(kv_heads=1), "a smaller head in the page": layers(head_dim=16), "a head of no multiple of 16": layers(head_dim=40), "a huge head": layers(head_dim=2**31 - 16),
    "a head too large for a number": layers(head_dim=2**70), "no layers": no_layers,
    "a larger vocabulary than the result": constant("get_vocab_size", Int(10**6)), "no vocabulary": constant("get_vocab_size", Int(0)), "a vocabulary that is text": constant("get_vocab_size", String("many")),
    "a negative number of rows": constant("get_max_step_rows", Int(-1)), "layers that are a number": constant("get_layers", Int(1)),
}
if calls(sound.program, CONV)[1]:
    cases |= {"a convolution that says it is an attention layer": argument(CONV, 2, next(i for i, l in enumerate(json.loads(plan(sound.program, "get_layers").values[plan(sound.program, "get_layers").outputs[0]].val.string_val)) if l["kind"] == "attention")),
              "a smaller state": layers(dim=16), "no taps": layers(taps=0), "one tap": layers(taps=1), "more taps than the weight": layers(taps=9)}

code, said = run(original)
assert code == 0, f"the sound model itself: {said}"
bad = 0
for name, change in cases.items():
    broken = copy.copy(sound); broken.program = copy.deepcopy(sound.program); change(broken.program)
    code, said = run(bytes(serialize_pte_binary(broken, extract_delegate_segments=True)))
    bad += code != 1; print("ok  " if code == 1 else "BAD ", name, "->", code, said[:160], flush=True)
for name, data in {"cut off in the program": original[: size // 2], "cut off in the weights": original[: len(original) // 2], "zeros inside the program": original[: size // 2] + bytes(2000) + original[size // 2 + 2000 :]}.items():
    code, said = run(data); bad += code != 1; print("ok  " if code == 1 else "BAD ", name, "->", code, said[:160], flush=True)
rng, seen = random.Random(1), {}
for n in range(a.flips):
    data = bytearray(original)
    for _ in range(rng.choice([1, 4, 32])): data[rng.randrange(8, size)] = rng.randrange(256)
    code, said = run(data); seen[code] = seen.get(code, 0) + 1
    if code not in (0, 1, 2): bad += 1; print("BAD  random bytes, copy", n, "->", code, said[:160], flush=True)
if a.flips: print("random bytes: ended with", seen)
print("bad:", bad); sys.exit(bad > 0)
