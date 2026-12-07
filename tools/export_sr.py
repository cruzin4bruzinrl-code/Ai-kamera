"""Builds the on-device AI model: Real-ESRGAN general x4v3 (SRVGGNetCompact, BSD-3) exported to ONNX."""
import sys, urllib.request
import numpy as np
import torch, torch.nn as nn, torch.nn.functional as F

URL = "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-x4v3.pth"


class SRVGGNetCompact(nn.Module):
    def __init__(self, num_in_ch=3, num_out_ch=3, num_feat=64, num_conv=32, upscale=4):
        super().__init__()
        self.upscale = upscale
        self.body = nn.ModuleList()
        self.body.append(nn.Conv2d(num_in_ch, num_feat, 3, 1, 1))
        self.body.append(nn.PReLU(num_parameters=num_feat))
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1))
            self.body.append(nn.PReLU(num_parameters=num_feat))
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)

    def forward(self, x):
        out = x
        for m in self.body:
            out = m(out)
        out = self.upsampler(out)
        return out + F.interpolate(x, scale_factor=self.upscale, mode="nearest")


out_path = sys.argv[1]
import os
os.makedirs(os.path.dirname(out_path), exist_ok=True)
urllib.request.urlretrieve(URL, "w.pth")
sd = torch.load("w.pth", map_location="cpu")
sd = sd.get("params_ema", sd.get("params", sd))
m = SRVGGNetCompact()
m.load_state_dict(sd, strict=True)
m.eval()
torch.onnx.export(
    m, torch.rand(1, 3, 64, 64), out_path, opset_version=17,
    input_names=["input"], output_names=["output"],
    dynamic_axes={"input": {2: "h", 3: "w"}, "output": {2: "h4", 3: "w4"}},
)

import onnxruntime as ort
s = ort.InferenceSession(out_path)
y = s.run(None, {"input": np.random.rand(1, 3, 40, 56).astype(np.float32)})[0]
assert y.shape == (1, 3, 160, 224), y.shape
with torch.no_grad():
    x = torch.rand(1, 3, 32, 32)
    d = np.abs(m(x).numpy() - s.run(None, {"input": x.numpy()})[0]).max()
assert d < 1e-3, d
print("model ok", y.shape, "maxdiff", d)
