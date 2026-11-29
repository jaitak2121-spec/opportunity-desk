"""Emit an offline speaker embedding from mono Float32 PCM on stdin."""

import json
import sys


def main():
    model, raw_rate = sys.argv[1:]
    rate = int(raw_rate)
    if not 8_000 <= rate <= 192_000:
        return 2
    raw = sys.stdin.buffer.read(rate * 4 * 13 + 1)
    if len(raw) % 4 or len(raw) > rate * 4 * 13:
        return 2

    import numpy as np
    import sherpa_onnx

    samples = np.frombuffer(raw, dtype="<f4")
    frame_size = rate // 20
    frames = samples[: len(samples) // frame_size * frame_size].reshape(-1, frame_size)
    if len(frames) == 0 or not np.isfinite(frames).all():
        return 2
    rms = np.sqrt(np.mean(frames * frames, axis=1))
    voiced = np.flatnonzero(rms >= max(0.002, rms.max() * 0.08))
    if len(voiced) < 12:
        return 2
    frames = frames[max(0, voiced[0] - 1):voiced[-1] + 2]
    config = sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=model, num_threads=2, provider="cpu")
    if not config.validate():
        return 2
    extractor = sherpa_onnx.SpeakerEmbeddingExtractor(config)
    stream = extractor.create_stream()
    stream.accept_waveform(sample_rate=rate, waveform=frames.reshape(-1))
    stream.input_finished()
    if not extractor.is_ready(stream):
        return 2
    embedding = list(extractor.compute(stream))
    if not embedding or not np.isfinite(embedding).all():
        return 2
    print(json.dumps(embedding))
    return 0


if __name__ == "__main__":
    sys.exit(main())
