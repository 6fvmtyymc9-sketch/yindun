"""Window boundary, silence, aggregation and server fallback regression tests."""

import base64
import io
from unittest import TestCase, main
from unittest.mock import patch

import numpy as np
import soundfile as sf

import sft_server as server
from sft_windows import SAMPLE_RATE, aggregate, can_stop, voiced_windows, window_bounds


def audio_payload(audio):
    encoded = io.BytesIO()
    sf.write(encoded, audio, SAMPLE_RATE, format="WAV")
    return {"audio_b64": base64.b64encode(encoded.getvalue()).decode()}


def model_reply(conv, audio, **kwargs):
    if len(conv) == 1:
        return '{"scene":"咨询客服"}', 1
    confidence = 1 if np.max(audio) > 0.5 else 0.9
    return '{"is_fraud":true,"confidence":%s,"reason":"测试"}' % confidence, 4


class WindowsTest(TestCase):
    def test_boundaries(self):
        for length, seconds in (
            (0, []), (29, [(0, 29)]), (30, [(0, 30)]),
            (31, [(0, 30), (20, 31)]), (61, [(0, 30), (20, 50), (40, 61)]),
            (92, [(0, 30), (20, 50), (40, 70), (60, 90)]),
        ):
            with self.subTest(length=length):
                self.assertEqual(list(window_bounds(length * SAMPLE_RATE, limit=4)),
                                 [(a * SAMPLE_RATE, b * SAMPLE_RATE) for a, b in seconds])

    def test_silent_first_window_omitted(self):
        audio = np.zeros(45 * SAMPLE_RATE)
        audio[-2 * SAMPLE_RATE:] = 0.8
        selected = list(voiced_windows(audio, 20, 4, server._voiced_sec, server.MIN_VOICED_SEC))
        self.assertEqual([(start, end) for start, end, _ in selected],
                         [(20 * SAMPLE_RATE, 45 * SAMPLE_RATE)])
        with patch.object(server, "_generate", model_reply):
            base = server._judge(audio_payload(audio))
            self.assertTrue(base["skipped"])
            self.assertNotIn("perWindow", base)
            result = server._judge({**audio_payload(audio), "windows": 4})
        self.assertEqual(result["p"], 1)
        self.assertEqual(result["perWindow"][0]["t0"], 20)

    def test_aggregation(self):
        rows = [{"t0": 0, "p": 0.72}, {"t0": 20, "p": 0.9}, {"t0": 40, "p": 0.86}]
        self.assertEqual(aggregate(rows, "first"), 0.72)
        self.assertEqual(aggregate(rows, "max"), 0.9)
        self.assertAlmostEqual(aggregate(rows, "top2mean"), 0.88)
        self.assertAlmostEqual(aggregate(rows, "consec2"), 0.86)
        self.assertEqual(aggregate(rows[1:], "first"), None)
        self.assertEqual(aggregate([{"t0": 0, "p": 1}, rows[2]], "consec2"), 0)
        self.assertAlmostEqual(aggregate(rows, "noisyor", scale=0.9), 0.896472)

    def test_early_stop_and_collect_override(self):
        self.assertTrue(can_stop([{"t0": 0, "p": 1}], "max"))
        self.assertFalse(can_stop([{"t0": 0, "p": 1}], "top2mean"))
        self.assertFalse(can_stop([{"t0": 0, "p": 0.95}], "max"))
        payload = {**audio_payload(np.full(80 * SAMPLE_RATE, 0.75)), "windows": 4, "agg": "max"}
        with patch.object(server, "WINDOWS_BATCH", False), patch.object(server, "_generate", model_reply):
            self.assertEqual(server._judge(payload)["windowsUsed"], 1)
            self.assertEqual(server._judge({**payload, "collect_windows": True})["windowsUsed"], 4)

    def test_batch_falls_back_to_serial(self):
        audio = np.full(45 * SAMPLE_RATE, 0.1)
        with (patch.object(server, "DEV", "cpu"),
              patch.object(server, "WINDOWS_BATCH", True),
              patch.object(server, "_judge_batch", side_effect=RuntimeError),
              patch.object(server, "_generate", model_reply)):
            result = server._judge({**audio_payload(audio), "windows": 4, "agg": "max"})
        self.assertEqual(result["inference"], "serial")
        self.assertEqual(result["windowsUsed"], 2)


if __name__ == "__main__":
    main()
