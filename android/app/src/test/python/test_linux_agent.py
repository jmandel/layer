"""Host-side checks. Run with python3 -B android/app/src/test/python/test_linux_agent.py."""
import io
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/assets/linux"))
import agent


class AgentTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_overlapping_uploads_and_short_read(self):
        path = self.root / "script"
        path.write_bytes(b"old")
        path.chmod(0o751)
        req = {"path": str(path), "size": 3}

        def overlap(n):
            agent.op_put(Mock(recv=io.BytesIO(b"one").read), req)
            self.assertEqual(path.read_bytes(), b"one")
            return b"two"

        with patch.object(agent, "inside", side_effect=lambda p: p):
            agent.op_put(Mock(recv=overlap), req)
            with self.assertRaises(EOFError):
                agent.op_put(Mock(recv=io.BytesIO(b"x").read), req)
        self.assertEqual(path.read_bytes(), b"two")
        self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o751)
        self.assertEqual(list(self.root.iterdir()), [path])

    def test_status_ignores_dead_and_counts_zombies(self):
        machine = Mock()
        machine.poll.return_value = None
        states = iter([b"Z", b"X", b"S"])
        with patch.object(agent, "inside_pid", (machine, 1)), patch.object(agent, "WORK", self.root), \
                patch("os.listdir", return_value=["1", "2", "3", "4"]), patch("os.readlink", return_value="pid"), \
                patch.object(Path, "read_bytes", side_effect=lambda: b"2 (a ) b) " + next(states)):
            status = agent.op_status(None, {})
        self.assertEqual((status["jobs"], status["zombies"]), (1, 1))
        self.assertTrue(status["bootId"])
        self.assertEqual(status["bootId"], agent.op_status(None, {})["bootId"])

    def test_workload_scope_and_fallback(self):
        work = self.root / "layer-work.slice"
        with patch.object(agent, "WORK", work):
            self.assertIsNone(agent.run_group("chat", "run"))
            (self.root / "cgroup.controllers").write_text("memory")
            group = agent.run_group("a/b", "x/y")
            self.assertEqual(group.parent, work / "chat-a_b")
            self.assertNotEqual(group, agent.run_group("a/b", "x/y"))
            self.assertEqual((group / "memory.oom.group").read_text(), "1")
            self.assertEqual((work / "memory.high").read_text(), "2147483648")
            self.assertEqual((work / "memory.max").read_text(), "2576980377")
            (work / "cgroup.events").write_text("populated 1\nfrozen 0\n")
            self.assertEqual(agent.jobs(), (1, 0))

        # Exercise the actual pre-exec shell with ordinary files in place of procfs and cgroupfs.
        score = self.root / "score"
        score.write_text("-900")
        args = agent.workload(["cat", score, group / "cgroup.procs"], group)
        args[2] = args[2].replace("/proc/self/oom_score_adj", str(score))
        self.assertEqual(subprocess.check_output(args), b"0\n0\n")
        with patch("os.killpg") as killpg:
            agent.kill(Mock(pid=42), group)
            killpg.assert_called_once_with(42, agent.signal.SIGKILL)
        self.assertEqual((group / "cgroup.kill").read_text(), "1")

    def test_stop_after_foreground_exit_and_retry_cleanup(self):
        group = self.root / "run"
        group.mkdir()
        marker = group / "cgroup.kill"
        marker.touch()
        with patch.object(agent, "pending", {}):
            agent.retire(group, "a")
            agent.op_stop(None, {"run": "b"})
            self.assertEqual(marker.read_text(), "")
            agent.op_stop(None, {"run": "a"})
            self.assertEqual(marker.read_text(), "1")
            marker.unlink()
            agent.op_status(None, {})
            self.assertFalse(group.exists())
            self.assertFalse(agent.pending)

    def test_resize_only_with_room_to_grow(self):
        fs = Mock(f_blocks=97, f_frsize=512)
        with patch.object(Path, "read_text", return_value="100"), patch("os.statvfs", return_value=fs), \
                patch("subprocess.run") as run:
            agent.grow_disk()
            run.assert_not_called()
            fs.f_blocks = 20
            agent.grow_disk()
            run.assert_called_once_with(["resize2fs", "/dev/vda"], capture_output=True)

    def test_drop_in_reloads_once(self):
        drop = self.root / "service.d/10-oom.conf"
        with patch.object(agent, "Path", return_value=drop), patch("subprocess.run") as run:
            agent.ensure_oom_policy()
            agent.ensure_oom_policy()
            run.assert_called_once_with(["systemctl", "daemon-reload"], check=True, timeout=10)
        self.assertEqual(drop.read_text(), "[Service]\nOOMPolicy=continue\n")


if __name__ == "__main__":
    unittest.main()
