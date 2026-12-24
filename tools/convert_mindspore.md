# MindSpore Lite (Huawei flavor) model conversion

Toolchain: MindSpore Lite 2.6.0 win-x64 (`G:\dev\mslite\mindspore-lite-2.6.0-win-x64`). `converter_lite.exe` needs the
MinGW GCC 7.3 runtime DLLs (`G:\dev\mingwrt\v73\*.dll`) copied into `tools\converter\lib` and
`PATH=<lib>;C:\Windows\System32`.

Sources: `G:\dev\models\raw\det_736_sim.onnx`, `G:\dev\models\raw\rec_640_sim.onnx` (the same ONNX the TFLite models come from).

## Two converter problems (MindSpore Lite 2.6)

1. **HardSigmoid alpha is ignored.** MS Lite maps ONNX `HardSigmoid` to its fixed `relu6(x+3)/6` kernel. The det model
   has 8 HardSigmoid nodes with `alpha=0.2` (the rest use 1/6), and those come out wrong. That gave a det prob-map max abs
   diff of 0.12–0.20 vs ONNX (TFLite: 0.0004). Fix: rewrite those nodes as Mul/Add/Clip before converting
   (`tools/onnx_fix_hardsigmoid.py`). The rec model only has alpha=1/6 nodes and is not affected.
2. **`ReshapeReshapeFusion` breaks the rec SVTR attention block.** It wrongly merges the Reshape before the 5-D
   `Transpose(perm=2,0,3,1,4)` of the QKV split. Rec softmax max abs diff was 0.90–0.999, with 3–7 CTC argmax frames
   per line flipping at char/blank boundaries. Desktop x86 still decoded these lines correctly, but the margin is thin,
   which explains the `！!` / `無。` errors on ARM. Fix: blacklist only that fusion; all other fusions stay on.

After both fixes, vs ONNX on the 4 bundled samples: det max abs 1e-4 (0 binarized pixels differ), rec max abs 2.3e-4,
0 argmax differences. CPU speed is unchanged (x86, 4 threads: rec 19.3 ms, det ~70 ms).

## Commands (Git Bash)

```sh
M=/g/dev/mslite/mindspore-lite-2.6.0-win-x64/tools/converter
printf '[registry]\nfusion_blacklists=ReshapeReshapeFusion\n' > ms_fusion.cfg
python tools/onnx_fix_hardsigmoid.py G:/dev/models/raw/det_736_sim.onnx G:/dev/models/raw/det_736_sim_hsfix.onnx
cd $M/converter
PATH="$M/lib:/c/Windows/System32" ./converter_lite.exe --fmk=ONNX --modelFile=G:/dev/models/raw/rec_640_sim.onnx \
  --outputFile=<out>/ppocrv6_small_rec_640 --fp16=off --inputShape="x:1,3,48,640" --configFile=<abs>/ms_fusion.cfg
PATH="$M/lib:/c/Windows/System32" ./converter_lite.exe --fmk=ONNX --modelFile=G:/dev/models/raw/det_736_sim_hsfix.onnx \
  --outputFile=<out>/ppocrv6_small_det_736 --fp16=off --inputShape="x:1,3,736,736" --configFile=<abs>/ms_fusion.cfg
```

`--optimize` is left at `general` (the default). `--optimize=none` or `[registry] disable_fusion=on` also fixes rec, but
it gives up every other fusion. The converted models keep NHWC inputs (`1,48,640,3` / `1,736,736,3`), which
`inferLayout` handles as before.

NPU (Kirin/HiAI): the models are still general CPU/NPU MindIR, fp32 and static-shape. The changes only add plain
Mul/Add/Clip ops and keep two Reshapes separate, and HiAI supports all of these. `ascend_oriented` does not apply
to Kirin. NPU numerics (fp16 on the NPU) were not checked on device.

## Verification

Run the .ms models on desktop through the MindSpore Lite C API (`libmindspore-lite.dll` via ctypes) and compare them
with onnxruntime on `tools/ocr_ref.py` det/rec inputs from `app/src/main/assets/samples/*.png`.
