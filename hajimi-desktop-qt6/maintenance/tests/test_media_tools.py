"""Synthetic media tests; no adb or personal file access is used."""
import base64
import datetime as dt
import hashlib
import io
from pathlib import Path
import shlex
import tarfile
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace
import time

import media_tools as m


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


class FakePhone:
    def __init__(self):
        self.files = {
            "DCIM/Camera/IMG_20250203_150001.jpg": b"1234",
            "Pictures/Copied/IMG_20250203_150001.jpg": b"1234",
            "Pictures/Sp ace/o'hare.jpg": b"4321",
            "Music/Al/b.mp3": b"5",
            "Movies/a.mov": b"67890",
            "DCIM/file.apk": b"0123456789",
        }
        self.when = int(time.time())
        self.commands = []
        self.transfer = 0
        self.bad = False

    def shell(self, cmd, timeout=30):
        self.commands.append(cmd)
        if cmd == "getprop ro.product.model":
            return "PKT110"
        if cmd.startswith("find "):
            assert " -name '.*' -prune" in cmd
            return "".join(f"{len(raw)} {self.when}.0 /sdcard/{path}\0" for path,raw in self.files.items())
        if cmd.startswith("sha256sum "):
            return "\n".join(digest(self.files[x[8:]])+"  "+x for x in shlex.split(cmd)[1:])
        if cmd.startswith("du "):
            return "2048\t/sdcard/.MediaTrash\n4\t/sdcard/.FileManagerRecycler"
        raise AssertionError(cmd)

    def stream(self, args, **kwargs):
        self.transfer += 1
        paths = shlex.split(args[-1])
        names = paths[paths.index("--no-recursion")+1:]
        assert all(not n.endswith(".apk") for n in names)
        data = io.BytesIO()
        with tarfile.open(fileobj=data,mode="w") as tf:
            # Ignore extraneous traversal names and symbolic links.
            wrong = tarfile.TarInfo("../../outside.jpg")
            wrong.size = 4
            tf.addfile(wrong, io.BytesIO(b"1234"))
            link = tarfile.TarInfo("Pictures/Copied/not_in_plan.jpg")
            link.type = tarfile.SYMTYPE
            link.linkname = "../../outside.jpg"
            tf.addfile(link)
            for path in names:
                blob = self.files[path]
                member = tarfile.TarInfo(path)
                member.size = len(blob)
                tf.addfile(member, io.BytesIO(b"x"*len(blob) if self.bad else blob))
        class Stream:
            def __enter__(self):
                self.stdout = io.BytesIO(data.getvalue())
                return self
            def __exit__(self,*args):
                self.stdout.close()
            def poll(self):
                return 0
            def wait(self,timeout=None):
                return 0
            def kill(self):
                pass
        return Stream()


class Tests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)/"media"
        self.host = FakePhone()
        state = patch.object(m,"BASE",self.base)
        state.start()
        self.addCleanup(state.stop)

    def test_scan(self):
        out = m.scan(self.host.shell)
        self.assertEqual((out["count"],out["apk_count"],out["videos"],out["audio"]),(5,1,1,1))
        self.assertEqual((out["duplicate_groups"],out["duplicate_bytes"],out["hashed"]),(1,4,3))
        self.assertEqual(out["conflicts"],1)
        self.assertEqual(out["trash_bytes"],2052*1024)
        self.assertTrue(Path(out["report"]).is_file())
        self.assertTrue(all(c.startswith(("find ", "sha256sum ", "du ", "getprop ")) for c in self.host.commands))
        self.assertFalse((self.base/"backup").exists())

    def test_protected_paths(self):
        for path in ("DCIM/../Pictures/1.jpg","Pictures/.android/secret.jpg","Music/.x.mp3",
                     "Starrim/test.jpg","Android/cache.jpg","Download/file.jpg","DCIM/a\nb.jpg",
                     "Music/a\\file.mp3","Pictures///a.jpg","DCIM/.cache/p.mp4","Music/a.exe"):
            self.assertIsNone(m._kind("/sdcard/"+path),path)
        with self.assertRaises(RuntimeError):
            m.scan(lambda _: "other")

    def test_media_dates(self):
        f = m.Media("DCIM/IMG_20250315_143212.jpg", 22, self.host.when, "photos")
        self.assertEqual(m._backup_stamp(f, True),int(dt.datetime(2025,3,15,14,32,12,tzinfo=m.TZ).timestamp()))
        self.assertEqual(m._backup_stamp(f,False),self.host.when)
        for filename in ("IMG_20251131_112233.jpg","IMG_20241101.jpg","a20241115.jpg"):
            self.assertEqual(m._backup_stamp(f._replace(path="DCIM/"+filename),True),self.host.when)

    def backup(self,**kw):
        with patch.object(m,"_target_device", return_value=(["FAKE"], "test")), \
             patch.object(m.subprocess,"Popen",side_effect=self.host.stream):
            return m.backup(self.host.shell, "test",**kw)

    def test_incremental_and_verification(self):
        first=self.backup(fix_times=True)
        self.assertEqual((first["copied"],first["bytes"],first["failed"]),(3,12,0))
        files=list((self.base/"backup").rglob("*.jpg"))
        self.assertEqual(len(files),3)
        self.assertTrue(any("2025" in x.parts and "02" in x.parts for x in files))
        self.assertFalse(list(self.base.parent.rglob("outside.jpg")))
        second=self.backup(fix_times=True)
        self.assertEqual((second["copied"],second["skipped"],self.host.transfer),(0,3,1))
        files[0].write_bytes(b"modified")
        result=self.backup(fix_times=True)
        self.assertEqual(result["copied"],1)
        self.assertEqual(files[0].read_bytes(),b"modified")
        result=self.backup(photos_only=False,fix_times=True)
        self.assertEqual(result["copied"],2)
        self.assertEqual(result["skipped"],3)

    def test_interruption_and_limits(self):
        self.host.bad=True
        bad=self.backup(max_files=1)
        self.assertEqual((bad["copied"],bad["failed"]),(0,1))
        self.assertFalse(any(f.is_file() for f in (self.base/"backup").rglob("*")))
        self.host.bad=False
        self.assertEqual(self.backup(max_files=1)["copied"],1)
        self.host.when-=80*86400
        self.assertEqual(self.backup(since_days=30)["copied"],0)
        with patch.object(m.shutil,"disk_usage",return_value=SimpleNamespace(free=10)):
            with self.assertRaises(RuntimeError):
                self.backup()

    def test_send(self):
        source=self.base.parent/"hello.txt"
        source.write_bytes(b"Hello")
        with patch.object(m,"_target_device",return_value=(["fake"],"test")), \
             patch.object(m.subprocess,"run",return_value=SimpleNamespace(returncode=0,stdout=digest(b"Hello").encode())) as run:
            one=m.send_file(self.host.shell,"test",source,name="a'b 2.txt")
            two=m.send_file(self.host.shell,"test",source,name="a'b 2.txt")
            self.assertNotEqual(one["path"],two["path"])
            self.assertIn("set -C",run.call_args.args[0][-1])
            self.assertIn("mkdir /sdcard/Documents/FindX8sInbox/",run.call_args.args[0][-1])
            run.return_value=SimpleNamespace(returncode=0,stdout=b"wrong_hash")
            with self.assertRaises(RuntimeError):
                m.send_file(self.host.shell,"test",source)
        self.assertEqual(source.read_bytes(),b"Hello")

    def test_reject_videos_and_unsafe_names(self):
        for name, raw in (("a.mp4",b"text"),("x.jpg",b"ftypmp42"),("b.png",b"\x00\x00\x00\x18ftyp"),
                          ("a.jpg",b"\xff\xd8\xffMotionPhoto\xff\xd9"),("a.txt",b"\x1aE\xdf\xa3"),
                          ("x.pdf",b"%PDF-1.3 /Movie %%EOF"),("a.exe",b"x"),("a.sh",b"a"),
                          ("/a.txt",b"ok"),("../a.txt",b"ok"),("x\\b.txt",b"t"),("AUX.txt",b"x"),
                          (".txt",b"x"),("b.txt",b"\x00xx"),("c.txt",b"")):
            with self.assertRaises(ValueError,msg=name):
                m._check_upload(name,raw)
        self.assertEqual(m._check_upload("资料.pdf",b"%PDF-1.3 data\n%%EOF"),"Documents")
        self.assertEqual(m._check_upload("照片.jpg",b"\xff\xd8\xffraw\xff\xd9"),"Pictures")

    def test_binary_transport_and_single_media_index(self):
        raw=base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        source=self.base.parent/"中文 图片.png"
        source.write_bytes(raw)
        calls=[]
        with patch.object(m,"_target_device",return_value=(["fake"],"test")), \
             patch.object(m.subprocess,"run",return_value=SimpleNamespace(returncode=0,stdout=digest(raw).encode())) as run:
            result=m.send_file(calls.append,"test",source)
            self.assertEqual(base64.b64decode(run.call_args.kwargs["input"]),raw)
            self.assertIn("base64 -d",run.call_args.args[0][-1])
            self.assertEqual(result["bytes"],len(raw))
            self.assertEqual(len(calls),1)
            self.assertIn("MEDIA_SCANNER_SCAN_FILE",calls[0])
            self.assertIn("%20",calls[0])
            self.assertNotIn("scan_volume",calls[0])


if __name__=="__main__":
    unittest.main()

