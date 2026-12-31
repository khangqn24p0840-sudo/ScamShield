# Third-party speech recognition notices

## Sherpa-ONNX runtime
- Project: sherpa-onnx
- Source: https://github.com/k2-fsa/sherpa-onnx
- Android dependency: `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.4`
- Runtime license: Apache License 2.0 (see the upstream project).

## Vietnamese Zipformer model
- Model: sherpa-onnx-zipformer-vi-int8-2025-04-20 (Vietnamese), INT8 ONNX package
- Original model repository: https://huggingface.co/zzasdf/viet_iter3_pseudo_label
- Model source/maintainer account: zzasdf
- Sherpa-ONNX distribution archive: `sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2`
- The original Hugging Face repository declares Apache License 2.0 in its model metadata.
- Sherpa-ONNX documents this model as trained on approximately 70,000 hours of Vietnamese speech data.
- The INT8 archive is approximately 60.2 MB to download and approximately 74 MB after extraction; the encoder is approximately 68 MB.
- This application downloads the upstream archive at first use; model weights are not bundled in the APK.

Retain the upstream attribution and Apache License 2.0 notice when redistributing or modifying this application. Refer to the original model repository and Sherpa-ONNX model documentation for the current terms and model details.
