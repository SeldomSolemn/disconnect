"""Offline checks of what a model is said to take of the graphics memory. No model server and no card are needed.

    python3 -m unittest tests.test_vram -v
"""

import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from qwenchat import model  # noqa: E402

CLIENT = """pos:\t0
flags:\t02100002
drm-driver:\tamdgpu
drm-client-id:\t{client}
drm-pdev:\t0000:28:00.0
drm-total-vram:\t{total} KiB
drm-resident-vram:\t{resident} KiB
"""


class ServerVramTest(unittest.TestCase):
    def proc(self, tmp, files):
        for name, text in files.items():
            path = Path(tmp) / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
        return Path(tmp)

    def test_clients_are_added_up_and_each_counted_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = self.proc(tmp, {
                "10/fdinfo/3": "pos:\t0\nflags:\t02\n",  # an ordinary file
                "10/fdinfo/4": CLIENT.format(client=7, total=4096 * 1024, resident=4000 * 1024),
                "10/fdinfo/5": CLIENT.format(client=7, total=4096 * 1024, resident=4000 * 1024),  # the same client again
                "10/fdinfo/6": CLIENT.format(client=8, total=600 * 1024, resident=500 * 1024),
                "11/fdinfo/9": CLIENT.format(client=9, total=100 * 1024, resident=100 * 1024),
            })
            self.assertEqual(model.server_vram([10], proc), 4500)
            self.assertEqual(model.server_vram([10, 11, 12], proc), 4600)  # 12 is gone: nothing to read

    def test_a_driver_that_gives_no_numbers_is_not_a_zero(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = self.proc(tmp, {"10/fdinfo/3": "pos:\t0\n", "10/fdinfo/4": "drm-driver:\tx\ndrm-client-id:\t1\n"})
            self.assertIsNone(model.server_vram([10], proc))
            self.assertIsNone(model.server_vram([99], proc))

    def test_the_older_name_of_the_figure_is_read_too(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = self.proc(tmp, {"10/fdinfo/4": "drm-client-id:\t1\ndrm-memory-vram:\t2048 KiB\n"})
            self.assertEqual(model.server_vram([10], proc), 2)


class EstimateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.cfg = {"data_dir": self.tmp.name, "model_control": True, "launcher": "/bin/true", "modes": [], "models": {
            "a": {"label": "A", "modes": ["x", "y"], "vram": {"x": 5000, "nosuch": 1, "y": "many"}},
            "b": {"label": "B", "vram": 3000},
            "c": {"label": "C", "modes": ["x"], "vram": True}}}
        self.real = model.server_vram
        self.addCleanup(lambda: setattr(model, "server_vram", self.real))

    def measure(self, m, held, pids, name, mode, settled=True):
        model.server_vram = lambda _pids: held
        m.vram_at = 0  # as if the last reading were long ago
        return m._measure(pids, name, mode, settled)

    def view(self, m):
        return {entry["id"]: entry["vram"] for entry in m.models_view()}

    def test_the_config_says_it_until_it_is_measured(self):
        m = model.Model(self.cfg, None)
        self.assertEqual(self.view(m), {"a": {"x": 5000}, "b": {"": 3000}, "c": {}})
        self.measure(m, 9000, [1], "a", "x")
        self.measure(m, 2500, [1], "b", None)
        self.assertEqual(self.view(m), {"a": {"x": 9000}, "b": {"": 2500}, "c": {}})

    def test_only_a_loaded_model_that_is_awake_counts(self):
        m = model.Model(self.cfg, None)
        self.assertEqual(self.measure(m, 700, [1], "a", "x", settled=False), 700)  # loading, or asleep
        self.assertIsNone(self.measure(m, None, [1], "a", "x"))  # the driver does not say
        self.measure(m, 800, [1], None, None)  # a model the gateway does not know
        self.assertEqual(self.view(m)["a"], {"x": 5000})

    def test_a_run_counts_by_the_most_it_held_and_the_run_before_is_kept_beside_it(self):
        m = model.Model(self.cfg, None)
        for held in (9000, 9100, 9005):
            self.measure(m, held, [1], "a", "x")
        self.assertEqual(self.view(m)["a"]["x"], 9100)
        self.measure(m, 8000, [2], "a", "x")  # started again: its context is not full yet
        self.assertEqual(self.view(m)["a"]["x"], 9100)
        self.measure(m, 8200, [3], "a", "x")  # and again, with less: the estimate comes down
        self.assertEqual(self.view(m)["a"]["x"], 8200)

    def test_it_is_kept_across_a_restart_of_the_gateway(self):
        m = model.Model(self.cfg, None)
        self.measure(m, 9100, [1], "a", "x")
        self.assertEqual(json.loads((Path(self.tmp.name) / "vram.json").read_text()), {"a": {"x": [0, 9100]}})
        self.assertEqual(self.view(model.Model(self.cfg, None))["a"]["x"], 9100)
        (Path(self.tmp.name) / "vram.json").write_text("not json")
        self.assertEqual(self.view(model.Model(self.cfg, None))["a"], {"x": 5000})

    def test_readings_are_a_few_seconds_apart(self):
        m = model.Model(self.cfg, None)
        self.measure(m, 9000, [1], "a", "x")
        model.server_vram = lambda _pids: self.fail("read again too soon")
        self.assertEqual(m._measure([1], "a", "x", True), 9000)


if __name__ == "__main__":
    unittest.main()
