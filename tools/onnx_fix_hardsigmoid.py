"""Rewrite ONNX HardSigmoid nodes whose alpha != 1/6 into Mul/Add/Clip (MindSpore Lite 2.6 maps HardSigmoid to
the fixed relu6(x+3)/6 kernel and ignores alpha)."""
import sys,onnx,numpy as np
from onnx import helper,numpy_helper
m=onnx.load(sys.argv[1]); g=m.graph; new=[]; n_fix=0
print("opset",[o.version for o in m.opset_import])
for n in g.node:
    a={x.name:x.f for x in n.attribute}
    if n.op_type=="HardSigmoid" and abs(a.get("alpha",0.2)-1/6)>1e-6:
        k=f"hsfix{n_fix}"; n_fix+=1
        for nm,v in [("a",a.get("alpha",0.2)),("b",a.get("beta",0.5)),("lo",0.0),("hi",1.0)]:
            g.initializer.append(numpy_helper.from_array(np.array(v,np.float32),f"{k}_{nm}"))
        new+= [helper.make_node("Mul",[n.input[0],f"{k}_a"],[f"{k}_m"]),helper.make_node("Add",[f"{k}_m",f"{k}_b"],[f"{k}_s"]),
               helper.make_node("Clip",[f"{k}_s",f"{k}_lo",f"{k}_hi"],[n.output[0]])]
    else: new.append(n)
del g.node[:]; g.node.extend(new); onnx.checker.check_model(m); onnx.save(m,sys.argv[2]); print("rewrote",n_fix)
