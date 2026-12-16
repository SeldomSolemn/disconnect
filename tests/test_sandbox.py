"""What the box for running code keeps in and out (qwenchat/sandbox.py), tried directly.

    python3 -m unittest tests.test_sandbox -v

These need bubblewrap; without it they are skipped. The memory and process limits need the user's
systemd and are skipped where that is not there.
"""

import http.server
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from qwenchat.sandbox import Sandbox  # noqa: E402


@unittest.skipUnless(shutil.which("bwrap"), "bubblewrap is not installed")
class SandboxTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        base = Path(cls.tmp.name)
        (base / "skills" / "demo").mkdir(parents=True)
        (base / "skills" / "demo" / "SKILL.md").write_text("---\nname: demo\ndescription: d\n---\nbody\n")
        (base / "secret.txt").write_text("outside the box")
        cls.box = Sandbox({"code": True, "data_dir": str(base / "data"), "code_timeout": 3, "code_memory_mb": 256,
                           "code_disk_mb": 8, "skills_dir": str(base / "skills")})
        if not cls.box.available:
            raise unittest.SkipTest(f"the box cannot be made here: {cls.box.problem}")
        cls.base = base

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_py(self, code, chat="chat-a", **kw):
        return self.box.run(chat, "python", code, **kw)

    def test_it_runs_and_reports(self):
        done = self.run_py("print('hello'); raise SystemExit(3)")
        self.assertTrue(done["text"].startswith("Exit code 3"), done["text"])
        self.assertIn("hello", done["text"])
        self.assertIsNone(done["error"])
        self.assertIn("Exit code 0", self.box.run("chat-a", "bash", "echo $HOME $PWD")["text"])

    def test_no_network_not_even_this_machine(self):
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), http.server.BaseHTTPRequestHandler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            done = self.run_py(
                "import socket\n"
                f"for target in (('127.0.0.1', {server.server_address[1]}), ('1.1.1.1', 443)):\n"
                "    try:\n        socket.create_connection(target, timeout=2); print('REACHED', target)\n"
                "    except OSError as exc:\n        print('no', type(exc).__name__)\n"
                "print(sorted(n for n in __import__('os').listdir('/sys/class/net')) if __import__('os').path.isdir('/sys/class/net') else 'no /sys')")
        finally:
            server.shutdown()
            server.server_close()
        self.assertNotIn("REACHED", done["text"])
        self.assertEqual(done["text"].count("no "), 3, done["text"])  # two refusals and no /sys

    def test_the_machine_s_files_are_not_there(self):
        home = str(Path.home())
        done = self.run_py(
            "import os\n"
            f"for path in ({home!r}, '/home', '/root', '/var', '/run', '/mnt', '/srv', {str(self.base)!r}):\n"
            "    print(path, os.path.exists(path))\n"
            "print('etc', sorted(os.listdir('/etc')))\nprint('root', sorted(os.listdir('/')))\n"
            "print('pids', len([p for p in os.listdir('/proc') if p.isdigit()]))\n"
            "print('env', sorted(os.environ))")
        text = done["text"]
        self.assertNotIn("True", text)
        self.assertIn("etc ['group', 'ld.so.cache', 'localtime', 'passwd']", text)
        self.assertIn("root ['bin', 'dev', 'etc', 'lib', 'lib64', 'proc', 'sbin', 'skills', 'tmp', 'usr', 'work']", text)
        self.assertIn("pids 2", text)  # bubblewrap and the script: nothing of the machine's
        for name in ("SSH_AUTH_SOCK", "DBUS_SESSION_BUS_ADDRESS", "XDG_RUNTIME_DIR", "USER"):
            self.assertNotIn(name, text.split("env ")[1])

    def test_nothing_can_be_changed_outside_the_work_folder(self):
        done = self.run_py(
            "import os\n"
            "for path in ('/usr/x', '/etc/x', '/skills/demo/x', '/skills/demo/SKILL.md', '/x'):\n"
            "    try:\n        open(path, 'w').write('x'); print('WROTE', path)\n"
            "    except OSError as exc:\n        print('no', path)\n"
            "print(open('/skills/demo/SKILL.md').read()[:3])\n"
            "print('caps', [l.split()[1] for l in open('/proc/self/status') if l.startswith('Cap')])\n"
            "import subprocess\nprint('userns', subprocess.run(['unshare', '-U', 'true'], capture_output=True).returncode)")
        self.assertNotIn("WROTE", done["text"])
        self.assertIn("---", done["text"])  # the skills folder can be read
        self.assertIn("caps ['0000000000000000', '0000000000000000', '0000000000000000', '0000000000000000', '0000000000000000']", done["text"])
        self.assertIn("userns 1", done["text"])  # no namespaces of its own to work on a way out

    def test_a_link_left_in_the_work_folder_is_not_followed(self):
        target = self.base / "secret.txt"
        self.box.run("chat-link", "bash", f"ln -s {target} /work/attached; ln -s {self.base} /work/.run-x; echo ok")
        work = self.box.folder("chat-link")
        self.assertTrue((work / "attached").is_symlink())
        # the next run brings a file along: it must not be written through the link
        done = self.run_py("import os; print(os.path.islink('/work/attached'), os.listdir('/work/attached'))", chat="chat-link",
                           files=[{"name": "../../secret.txt", "text": "REPLACED"}])
        self.assertIn("False ['secret.txt']", done["text"])
        self.assertEqual(target.read_text(), "outside the box")
        # and so for the script itself
        self.box.run("chat-link", "bash", f"rm -rf /work/.run; ln -s {self.base} /work/.run; echo ok")
        self.run_py("print(1)", chat="chat-link")
        self.assertFalse((self.base / "main.py").exists())
        self.box.forget("chat-link")
        self.assertFalse(work.exists())
        self.assertTrue(target.exists())

    def test_chats_do_not_see_each_other(self):
        self.run_py("open('/work/mine.txt', 'w').write('a')", chat="chat-one")
        done = self.run_py("import os; print(sorted(os.listdir('/work')))", chat="chat-two")
        self.assertIn("['.run']", done["text"])
        again = self.run_py("print(open('/work/mine.txt').read())", chat="chat-one")
        self.assertIn("Exit code 0", again["text"])  # its own folder stays between runs

    def test_time_limit_and_nothing_left_running(self):
        marker = "sleep 31337"
        began = time.time()
        done = self.box.run("chat-a", "bash", f"echo begun; {marker} & {marker}; echo NEVER")
        self.assertLess(time.time() - began, 8)
        self.assertIn("time limit", done["error"])
        self.assertIn("begun", done["text"])
        self.assertNotIn("NEVER", done["text"])
        time.sleep(0.5)
        left = subprocess.run(["pgrep", "-f", f"^{marker}$"], capture_output=True, text=True).stdout.split()
        self.assertEqual(left, [])

    def test_stop(self):
        cancel = threading.Event()
        threading.Timer(0.8, cancel.set).start()
        began = time.time()
        done = self.box.run("chat-a", "bash", "sleep 30", cancel=cancel)
        self.assertLess(time.time() - began, 3)
        self.assertTrue(done["stopped"])

    def test_memory_and_process_limits(self):
        if not self.box.scope:
            self.skipTest("no systemd scope here: memory and processes are not limited")
        done = self.run_py("data = bytearray(700 * 1024 * 1024)\nprint('ALLOCATED')")
        self.assertNotIn("ALLOCATED", done["text"])
        self.assertIn("memory", done["error"] or "", done["text"])
        done = self.run_py("import subprocess\nn = 0\ntry:\n    while n < 400:\n        subprocess.Popen(['sleep', '2']); n += 1\n"
                           "except OSError as exc:\n    print('refused', exc)\nprint('started', n)")
        self.assertIn("refused", done["text"])
        started = int(done["text"].split("started")[1].split()[0])
        self.assertLess(started, 128, done["text"])

    def test_disk_limits(self):
        done = self.box.run("chat-disk", "bash", "head -c 20000000 /dev/zero > big; echo rc=$?; stat -c %s big")
        self.assertIn("rc=153", done["text"])  # one file cannot grow past the limit
        done = self.box.run("chat-disk", "bash", "for i in 1 2 3 4 5 6 7 8; do head -c 3000000 /dev/zero > f$i; sleep 0.4; done; echo wrote")
        self.assertIn("work folder", done["error"])
        self.assertFalse(self.box.folder("chat-disk").exists())

    def test_a_lot_of_output_is_cut_in_the_middle(self):
        done = self.run_py("for i in range(100000): print('line', i)")
        self.assertLess(len(done["text"]), 13_000)
        self.assertIn("line 0\n", done["text"])
        self.assertIn("line 99999", done["text"])
        self.assertIn("left out", done["text"])

    def test_off_unless_turned_on(self):
        off = Sandbox({"code": False, "data_dir": str(self.base / "data2"), "skills_dir": ""})
        self.assertFalse(off.available)
        self.assertFalse((self.base / "data2").exists())


if __name__ == "__main__":
    unittest.main()
