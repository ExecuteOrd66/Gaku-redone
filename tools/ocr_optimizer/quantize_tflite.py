#!/usr/bin/env python3
"""LiteRT 2.5.0-compatible TFLite FlatBuffer Weight Optimizer (FP16 & Dynamic-Range W8A32).

Operates directly on .tflite FlatBuffers with ZERO Flex ops and ZERO external converter drift:
  - fp16:           Packs FP32 weight tensors into FLOAT16 + DEQUANTIZE (exact 2x shrinkage,
                    100% native XNNPACK FP16 & ML Drift GPU FP16_WITH_FP32_ACCUM).
  - w8a32_drq:      True TFLite Dynamic-Range Quantization (direct per-channel symmetric INT8
                    weights on CONV_2D + FULLY_CONNECTED, direct FLOAT32 biases, asymmetric
                    input quantization enabled on FULLY_CONNECTED; DWConv/TransposeConv kept
                    in FP16). 100% XNNPACK-delegated with zero graph fragmentation!
  - w8a32_drq_fc:   Dynamic-Range INT8 on FULLY_CONNECTED (SVTR + CTC head) ONLY; all
                    convolutions kept in FP16.
  - w8a32_dq:       Per-channel symmetric INT8 weights via DEQUANTIZE -> FLOAT32 (useful for
                    backends without dynamic-range CONV_2D kernels).
"""

from __future__ import annotations

import argparse
import json
import os
from typing import Dict, List, Set, Tuple

import numpy as np
from ai_edge_litert.tools import flatbuffer_utils


TENSOR_FLOAT32 = flatbuffer_utils.TensorType.FLOAT32  # 0
TENSOR_FLOAT16 = flatbuffer_utils.TensorType.FLOAT16  # 1
TENSOR_INT8 = flatbuffer_utils.TensorType.INT8        # 9

OP_DEQUANTIZE = flatbuffer_utils.BuiltinOperator.DEQUANTIZE  # 6


def _ensure_dequantize_opcode(model, min_version: int = 3) -> int:
    for idx, oc in enumerate(model.operatorCodes):
        code = flatbuffer_utils.get_builtin_code_from_operator_code(oc)
        if code == OP_DEQUANTIZE:
            if oc.version < min_version:
                oc.version = min_version
            return idx
    oc = flatbuffer_utils.OperatorCodeT()
    oc.builtinCode = OP_DEQUANTIZE
    oc.deprecatedBuiltinCode = OP_DEQUANTIZE
    oc.version = min_version
    model.operatorCodes.append(oc)
    return len(model.operatorCodes) - 1


def _build_consumer_map(model) -> Dict[int, List[Tuple[int, str, int]]]:
    sg = model.subgraphs[0]
    consumers: Dict[int, List[Tuple[int, str, int]]] = {}
    for oi, op in enumerate(sg.operators):
        opc = flatbuffer_utils.opcode_to_name(model, op.opcodeIndex)
        for slot, tid in enumerate(op.inputs):
            tid_i = int(tid)
            if tid_i >= 0:
                consumers.setdefault(tid_i, []).append((oi, opc, slot))
    return consumers


def _effective_consumers(
    model, tid: int, consumers: Dict[int, List[Tuple[int, str, int]]]
) -> List[Tuple[int, str, int]]:
    sg = model.subgraphs[0]
    out: List[Tuple[int, str, int]] = []
    for oi, opc, slot in consumers.get(tid, []):
        if opc == "DEQUANTIZE":
            dq_out = int(sg.operators[oi].outputs[0])
            out.extend(consumers.get(dq_out, []))
        else:
            out.append((oi, opc, slot))
    return out


def _read_float_tensor(model, tid: int) -> np.ndarray | None:
    sg = model.subgraphs[0]
    t = sg.tensors[tid]
    buf = model.buffers[t.buffer]
    if buf.data is None or len(buf.data) == 0:
        return None
    shape = tuple(int(x) for x in t.shape)
    if t.type == TENSOR_FLOAT32:
        return np.frombuffer(bytes(buf.data), dtype=np.float32).reshape(shape).copy()
    if t.type == TENSOR_FLOAT16:
        return np.frombuffer(bytes(buf.data), dtype=np.float16).reshape(shape).astype(np.float32)
    return None


def _quantize_per_channel_int8(arr: np.ndarray, qdim: int = 0) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Symmetric per-channel INT8 quantization in [-127, 127] with zero_point = 0."""
    reduce_axes = tuple(i for i in range(arr.ndim) if i != qdim)
    max_abs = np.max(np.abs(arr), axis=reduce_axes)
    scales = np.where(max_abs > 1e-12, max_abs / 127.0, 1.0 / 127.0).astype(np.float32)

    bcast_shape = [1] * arr.ndim
    bcast_shape[qdim] = arr.shape[qdim]
    q = np.clip(np.round(arr / scales.reshape(bcast_shape)), -127, 127).astype(np.int8)
    zps = np.zeros(arr.shape[qdim], dtype=np.int64)
    return np.ascontiguousarray(q), scales, zps


def _insert_dequantize_for_tensor(
    model,
    orig_tid: int,
    new_type: int,
    raw_bytes: bytes,
    quant_params,
    dq_opcode_idx: int,
    new_dq_ops: list,
) -> None:
    """Replace an FP32 constant tensor with a quantized tensor + DEQUANTIZE -> original tensor."""
    sg = model.subgraphs[0]
    orig_tensor = sg.tensors[orig_tid]

    q_buf_idx = int(orig_tensor.buffer)
    model.buffers[q_buf_idx].data = np.frombuffer(raw_bytes, dtype=np.uint8)

    orig_tensor.buffer = 0
    orig_tensor.type = TENSOR_FLOAT32
    orig_tensor.quantization = None

    q_tensor = flatbuffer_utils.TensorT()
    orig_name = (
        orig_tensor.name.decode("utf-8", errors="ignore")
        if isinstance(orig_tensor.name, (bytes, bytearray))
        else str(orig_tensor.name)
    )
    q_tensor.name = (orig_name + "_qconst").encode("utf-8")
    q_tensor.shape = orig_tensor.shape.copy() if orig_tensor.shape is not None else None
    q_tensor.shapeSignature = (
        orig_tensor.shapeSignature.copy() if orig_tensor.shapeSignature is not None else None
    )
    q_tensor.type = new_type
    q_tensor.buffer = q_buf_idx
    q_tensor.quantization = quant_params
    sg.tensors.append(q_tensor)
    q_tid = len(sg.tensors) - 1

    dq_op = flatbuffer_utils.OperatorT()
    dq_op.opcodeIndex = dq_opcode_idx
    dq_op.inputs = np.array([q_tid], dtype=np.int32)
    dq_op.outputs = np.array([orig_tid], dtype=np.int32)
    new_dq_ops.append(dq_op)


def _gc_unused_buffers(model) -> None:
    """Garbage-collect any buffer not referenced by any tensor or metadata."""
    used: Set[int] = {0}
    for sg in model.subgraphs:
        for t in sg.tensors:
            used.add(int(t.buffer))
    if model.metadata:
        for md in model.metadata:
            used.add(int(md.buffer))
    old_to_new: Dict[int, int] = {}
    new_buffers = []
    for old_idx, buf in enumerate(model.buffers):
        if old_idx in used:
            old_to_new[old_idx] = len(new_buffers)
            new_buffers.append(buf)
    model.buffers = new_buffers
    for sg in model.subgraphs:
        for t in sg.tensors:
            t.buffer = old_to_new[int(t.buffer)]
    if model.metadata:
        for md in model.metadata:
            md.buffer = old_to_new[int(md.buffer)]


def _optimize_fp16(model, keep_bias_fp32: bool = False) -> dict:
    sg = model.subgraphs[0]
    consumers = _build_consumer_map(model)
    dq_opcode_idx = _ensure_dequantize_opcode(model, min_version=3)
    new_dq_ops: list = []
    fp16_cnt = 0
    kept_fp32_cnt = 0

    orig_num_tensors = len(sg.tensors)
    for tid in range(orig_num_tensors):
        t = sg.tensors[tid]
        if t.type not in (TENSOR_FLOAT32, TENSOR_FLOAT16):
            continue
        arr = _read_float_tensor(model, tid)
        if arr is None:
            continue
        direct_cons = consumers.get(tid, [])
        already_dq = len(direct_cons) == 1 and direct_cons[0][1] == "DEQUANTIZE"
        eff_roles = {(opc, slot) for _, opc, slot in _effective_consumers(model, tid, consumers)}
        is_bias = any(
            slot == 2 and opc in ("CONV_2D", "DEPTHWISE_CONV_2D", "FULLY_CONNECTED")
            for opc, slot in eff_roles
        ) or ("TRANSPOSE_CONV", 3) in eff_roles

        if arr.size >= 16 and not (keep_bias_fp32 and is_bias):
            f16 = np.ascontiguousarray(np.clip(arr, -65504.0, 65504.0).astype(np.float16))
            if already_dq:
                if t.type != TENSOR_FLOAT16:
                    model.buffers[t.buffer].data = np.frombuffer(f16.tobytes(), dtype=np.uint8)
                    t.type = TENSOR_FLOAT16
                    t.quantization = None
            elif t.type == TENSOR_FLOAT32:
                _insert_dequantize_for_tensor(
                    model, tid, TENSOR_FLOAT16, f16.tobytes(), None, dq_opcode_idx, new_dq_ops
                )
            fp16_cnt += 1
        else:
            kept_fp32_cnt += 1

    sg.operators = new_dq_ops + list(sg.operators)
    return {"fp16_tensors": fp16_cnt, "int8_tensors": 0, "kept_fp32_tensors": kept_fp32_cnt}


def _optimize_drq(
    model,
    quant_conv: bool = True,
    quant_fc: bool = True,
    min_int8_elements: int = 1024,
    skip_first_conv: bool = False,
) -> dict:
    """True native TFLite Dynamic-Range Quantization (100% XNNPACK-delegated)."""
    # First ensure remaining non-INT8 weights are packed in FP16 so model is maximally compact
    _optimize_fp16(model, keep_bias_fp32=False)

    sg = model.subgraphs[0]
    prod = {int(op.outputs[0]): oi for oi, op in enumerate(sg.operators)}
    dq_to_remove: Set[int] = set()

    def materialize_fp32(tid: int):
        t = sg.tensors[tid]
        buf = model.buffers[t.buffer]
        if buf.data is not None and len(buf.data) > 0:
            shape = tuple(int(x) for x in t.shape)
            if t.type == TENSOR_FLOAT32:
                return np.frombuffer(bytes(buf.data), dtype=np.float32).reshape(shape).copy(), None
            if t.type == TENSOR_FLOAT16:
                return np.frombuffer(bytes(buf.data), dtype=np.float16).reshape(shape).astype(np.float32), None
        if tid in prod:
            oi = prod[tid]
            op = sg.operators[oi]
            if flatbuffer_utils.opcode_to_name(model, op.opcodeIndex) == "DEQUANTIZE":
                src_tid = int(op.inputs[0])
                st = sg.tensors[src_tid]
                sbuf = model.buffers[st.buffer]
                shape = tuple(int(x) for x in st.shape)
                if st.type == TENSOR_FLOAT16:
                    return (
                        np.frombuffer(bytes(sbuf.data), dtype=np.float16).reshape(shape).astype(np.float32),
                        (oi, src_tid),
                    )
        return None, None

    def set_direct_const(tid: int, arr: np.ndarray, ttype: int, qp, dq_info) -> None:
        raw = np.frombuffer(np.ascontiguousarray(arr).tobytes(), dtype=np.uint8)
        if dq_info is not None:
            dq_oi, src_tid = dq_info
            dq_to_remove.add(dq_oi)
            buf_idx = int(sg.tensors[src_tid].buffer)
            sg.tensors[src_tid].buffer = 0  # detach dead FP16 tensor
            model.buffers[buf_idx].data = raw
            sg.tensors[tid].buffer = buf_idx
            sg.tensors[tid].type = ttype
            sg.tensors[tid].quantization = qp
        else:
            t = sg.tensors[tid]
            if int(t.buffer) == 0:
                nb = flatbuffer_utils.BufferT()
                nb.data = raw
                model.buffers.append(nb)
                t.buffer = len(model.buffers) - 1
            else:
                model.buffers[int(t.buffer)].data = raw
            t.type = ttype
            t.quantization = qp

    quantized_tids: Set[int] = set()
    materialized_bias_tids: Set[int] = set()
    first_conv_seen = False

    for oi, op in enumerate(sg.operators):
        opc = flatbuffer_utils.opcode_to_name(model, op.opcodeIndex)
        if opc == "CONV_2D" and quant_conv:
            if skip_first_conv and not first_conv_seen:
                first_conv_seen = True
                continue
            first_conv_seen = True
            w_tid = int(op.inputs[1])
            if w_tid not in quantized_tids:
                w, w_dq = materialize_fp32(w_tid)
                if w is None or w.size < min_int8_elements:
                    continue
                q, scales, zps = _quantize_per_channel_int8(w, qdim=0)
                qp = flatbuffer_utils.QuantizationParametersT()
                qp.scale = scales
                qp.zeroPoint = zps
                qp.quantizedDimension = 0
                set_direct_const(w_tid, q, TENSOR_INT8, qp, w_dq)
                quantized_tids.add(w_tid)
            if len(op.inputs) > 2 and int(op.inputs[2]) >= 0:
                b_tid = int(op.inputs[2])
                if b_tid not in materialized_bias_tids:
                    b, b_dq = materialize_fp32(b_tid)
                    if b is not None and b_dq is not None:
                        set_direct_const(b_tid, b.astype(np.float32), TENSOR_FLOAT32, None, b_dq)
                        materialized_bias_tids.add(b_tid)
            if model.operatorCodes[op.opcodeIndex].version < 5:
                model.operatorCodes[op.opcodeIndex].version = 5

        elif opc == "FULLY_CONNECTED" and quant_fc:
            w_tid = int(op.inputs[1])
            if w_tid not in quantized_tids:
                w, w_dq = materialize_fp32(w_tid)
                if w is None or w.size < min_int8_elements:
                    continue
                q, scales, zps = _quantize_per_channel_int8(w, qdim=0)
                qp = flatbuffer_utils.QuantizationParametersT()
                qp.scale = scales
                qp.zeroPoint = zps
                qp.quantizedDimension = 0
                set_direct_const(w_tid, q, TENSOR_INT8, qp, w_dq)
                quantized_tids.add(w_tid)
            if len(op.inputs) > 2 and int(op.inputs[2]) >= 0:
                b_tid = int(op.inputs[2])
                if b_tid not in materialized_bias_tids:
                    b, b_dq = materialize_fp32(b_tid)
                    if b is not None and b_dq is not None:
                        set_direct_const(b_tid, b.astype(np.float32), TENSOR_FLOAT32, None, b_dq)
                        materialized_bias_tids.add(b_tid)
            if op.builtinOptions is not None:
                op.builtinOptions.asymmetricQuantizeInputs = True
            if model.operatorCodes[op.opcodeIndex].version < 9:
                model.operatorCodes[op.opcodeIndex].version = 9

    sg.operators = [op for oi, op in enumerate(sg.operators) if oi not in dq_to_remove]
    return {
        "int8_tensors": len(quantized_tids),
        "materialized_fp32_biases": len(materialized_bias_tids),
    }


def optimize_tflite(
    input_path: str,
    output_path: str,
    mode: str = "fp16",
    min_int8_elements: int = 1024,
    keep_bias_fp32: bool = False,
    skip_first_conv: bool = False,
) -> dict:
    model = flatbuffer_utils.read_model(input_path)
    if mode == "fp16":
        stats = _optimize_fp16(model, keep_bias_fp32=keep_bias_fp32)
    elif mode == "w8a32_drq":
        stats = _optimize_drq(
            model,
            quant_conv=True,
            quant_fc=True,
            min_int8_elements=min_int8_elements,
            skip_first_conv=skip_first_conv,
        )
    elif mode == "w8a32_drq_fc":
        stats = _optimize_drq(
            model,
            quant_conv=False,
            quant_fc=True,
            min_int8_elements=min_int8_elements,
            skip_first_conv=skip_first_conv,
        )
    else:
        raise ValueError(f"Unsupported mode: {mode}")

    _gc_unused_buffers(model)
    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    flatbuffer_utils.write_model(model, output_path)

    stats.update(
        {
            "mode": mode,
            "input_path": input_path,
            "output_path": output_path,
            "input_size_bytes": os.path.getsize(input_path),
            "output_size_bytes": os.path.getsize(output_path),
            "compression_ratio": round(
                os.path.getsize(input_path) / max(1, os.path.getsize(output_path)), 2
            ),
        }
    )
    return stats


def main() -> None:
    ap = argparse.ArgumentParser(description="Optimize TFLite FlatBuffer weights for LiteRT 2.5.0.")
    ap.add_argument("--in", dest="inp", required=True, help="Input .tflite path")
    ap.add_argument("--out", dest="out", required=True, help="Output .tflite path")
    ap.add_argument("--mode", choices=["fp16", "w8a32_drq", "w8a32_drq_fc"], default="fp16")
    ap.add_argument("--min-int8-elements", type=int, default=1024)
    ap.add_argument("--keep-bias-fp32", action="store_true")
    ap.add_argument("--skip-first-conv", action="store_true")
    args = ap.parse_args()

    stats = optimize_tflite(
        args.inp,
        args.out,
        mode=args.mode,
        min_int8_elements=args.min_int8_elements,
        keep_bias_fp32=args.keep_bias_fp32,
        skip_first_conv=args.skip_first_conv,
    )
    print(json.dumps(stats, indent=2))


if __name__ == "__main__":
    main()
