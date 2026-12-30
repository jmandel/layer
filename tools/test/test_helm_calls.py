"""python3 tools/test/test_helm_calls.py   (needs numpy; uses synthetic audio and no phone)"""
import contextlib, importlib.machinery, importlib.util, io, json, os, re, struct, sys, tempfile, unittest

import numpy as np

sys.dont_write_bytecode = True
path = os.path.join(os.path.dirname(__file__), "..", "helm-calls")
loader = importlib.machinery.SourceFileLoader("helm_calls", path)
calls = importlib.util.module_from_spec(importlib.util.spec_from_loader("helm_calls", loader))
loader.exec_module(calls)

RATE, SECONDS = 16000, 12


def wav(rate, *channels):
    data = (np.clip(np.stack(channels, 1), -1, 32767 / 32768) * 32768).astype("<i2").tobytes()
    n = len(channels)
    return (b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVEfmt " +
            struct.pack("<IHHIIHH", 16, 1, n, rate, rate * 2 * n, 2 * n, 16) + b"data" + struct.pack("<I", len(data)) + data)


def speech():
    """Band-limited noise with syllables. Steady enough that every hole we cut is in speech."""
    n = RATE * SECONDS
    spectrum = np.fft.rfft(np.random.default_rng(1).standard_normal(n))
    hz = np.fft.rfftfreq(n, 1 / RATE)
    spectrum[(hz < 200) | (hz > 3400)] = 0
    x = np.fft.irfft(spectrum, n)
    return .5 * x / np.abs(x).max() * (.8 + .2 * np.sin(2 * np.pi * 3 * np.arange(n) / RATE))


def output(f, *args):
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        f(*args)
    return out.getvalue()


class Audio(unittest.TestCase):
    def setUp(self):
        self.tx = speech()
        self.noise = np.random.default_rng(2).standard_normal(len(self.tx)) * .0005
        self.holes = self.tx.copy()
        for i in range(8):
            self.holes[(i + 1) * RATE + 5000:(i + 1) * RATE + 5000 + RATE // 25] = 0

    def test_counts_only_abrupt_gaps(self):
        self.assertEqual([], calls.chops(np, self.tx, RATE))
        found = calls.chops(np, self.holes, RATE)
        self.assertEqual(8, len(found))
        self.assertTrue(all(30 <= ms <= 40 for _, ms in found), found)
        fade = np.minimum(1, np.abs(np.arange(len(self.tx)) - 6 * RATE) / (RATE / 2))
        self.assertEqual([], calls.chops(np, self.tx * fade, RATE))

    def test_finds_the_echo_delay(self):
        echo = self.noise.copy()
        echo[4800:] += .1 * self.tx[:-4800]
        self.assertIn("300ms round trip", output(calls.analyze, wav(RATE, echo, self.tx)))
        self.assertIn("none found", output(calls.analyze, wav(RATE, self.noise * 20, self.tx)))

    def test_compares_a_recording_with_what_was_sent(self):
        with tempfile.TemporaryDirectory() as d:
            ref = os.path.join(d, "call.wav")
            with open(ref, "wb") as f:
                f.write(wav(RATE, self.noise, self.tx))
            for sent, missing in ((self.tx, 0), (self.holes, 320)):
                late = np.concatenate((np.zeros(2 * RATE), sent))
                heard = calls.resample(np, late, RATE, 8000) * .5
                heard += np.random.default_rng(3).standard_normal(len(heard)) * .003
                text = output(calls.analyze, wav(8000, heard), None, ref)
                self.assertIn("starting +2.00s", text)
                # Frame edges and the codec-tolerant threshold leave some slack.
                self.assertAlmostEqual(missing, int(re.search(r"missing within those seconds: (\d+)ms", text)[1]), delta=90)

    def test_reads_an_unfinished_recording(self):
        data = bytearray(wav(RATE, self.tx, self.tx))
        data[40:44] = bytes(4)
        rate, x = calls.decode(bytes(data) + b"\1")
        self.assertEqual((RATE, len(self.tx), 2), (rate, *x.shape))

    def test_clipping_and_silence(self):
        self.assertIn("clipped 50.000%", output(calls.report_channel, np, "x", np.repeat([1.0, 0.1], RATE), RATE))
        self.assertIn("silent", output(calls.report_channel, np, "x", np.zeros(RATE), RATE))


class Phone(unittest.TestCase):
    ID = "00000000-0000-4000-8000-000000000001"

    def setUp(self):
        bridge = {"type": "bridge", "rxRate": 16000, "txRate": 16000, "trackUnderruns": 0, "txRearms": 1, "micMute": False}
        events = [
            {"tMs": 0, "type": "dial"}, {"tMs": 900, **bridge, "at": "open"},
            {"tMs": 2000, "type": "bargeIn", "generation": 1, "rxRms": .1, "txRms": 0, "rxPeakRms500": .1, "txPeakRms500": .2},
            {"tMs": 2005, "type": "flush", "generation": 1, "reason": "BARGE_IN", "durationMs": 3.2},
            {"tMs": 2010, "type": "transcript", "text": "SECRET"},
            {"tMs": 3000, **bridge, "at": "end", "trackUnderruns": 4, "txRearms": 3},
            {"tMs": 3001, "type": "end", "reason": "Hung up"},
        ]
        row = {"id": self.ID, "at": 0, "line": "cellular", "state": "ENDED", "durationMs": 3000,
               "endReason": "Hung up", "driver": "gemini_live", "diagnostics": True}
        self.files = {"calls": json.dumps([row]).encode(), "calls/" + self.ID: "\n".join(map(json.dumps, events)).encode() + b'\n{"tM',
                      f"calls/{self.ID}/audio": wav(RATE, np.zeros(RATE), np.zeros(RATE))}
        self.read, calls.read = calls.read, self.files.__getitem__

    def tearDown(self):
        calls.read = self.read

    def test_list_and_show(self):
        self.assertIn(self.ID, output(calls.main, []))
        text = output(calls.main, ["show", "1"])
        for part in ("AudioTrack underruns 4", "trackUnderruns +4, txRearms +2", "generation 1, BARGE_IN, took 3.2ms",
                     "received -20 dBFS", "Hung up", "silent"):
            self.assertIn(part, text)
        self.assertNotIn("SECRET", text)
        self.assertNotIn("not final", text)

    def test_pull_stays_out_of_the_repository(self):
        with tempfile.TemporaryDirectory() as d:
            output(calls.main, ["pull", self.ID, d])
            self.assertEqual({self.ID + ".wav", self.ID + ".jsonl"}, set(os.listdir(d)))
        with self.assertRaises(SystemExit):
            calls.main(["pull", "1", os.path.dirname(__file__)])


if __name__ == "__main__":
    unittest.main()
