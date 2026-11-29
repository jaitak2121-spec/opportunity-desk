#!/bin/sh
set -eu
umask 077
root="$HOME/Library/Application Support/Opportunity Desk/Voice"
model_url="https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
model_hash="53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b"
python3 -c 'import sys; assert (3, 9) <= sys.version_info[:2] <= (3, 14), "Use Python 3.9–3.14."'
mkdir -p "$root"
chmod 700 "$root"
model_tmp=$(mktemp "$root/model.XXXXXX")
trap 'rm -f "$model_tmp"' EXIT
curl -fLSs --retry 2 --max-time 180 "$model_url" -o "$model_tmp"
printf '%s  %s\n' "$model_hash" "$model_tmp" | shasum -a 256 -c -
python3 -m venv "$root/runtime"
"$root/runtime/bin/python" -m pip install --disable-pip-version-check --only-binary=:all: sherpa-onnx==1.13.8 'numpy>=1.26,<3'
"$root/runtime/bin/python" -c 'import numpy, sherpa_onnx'
mv -f "$model_tmp" "$root/model.onnx"
printf '%s\n' 'Voice matching is ready. Open Desk Assistant → Voice setup → Owner voice.'
