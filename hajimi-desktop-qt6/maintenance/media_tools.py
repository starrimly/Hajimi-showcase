"""Find X8s media index, verified PC backups and one-way inbox.
Remote writes are limited to explicit send_file() calls in an exclusive folder.
"""
from __future__ import annotations

import base64
import collections
import datetime as dt
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import secrets
import shlex
import shutil
import sqlite3
import subprocess
import tarfile
import tempfile
import threading
import time
from typing import NamedTuple

from device import DATA
BASE = DATA/'media'
ROOTS = ("DCIM", "Pictures", "Movies", "Music")
PHOTO = set("jpg jpeg gif png bmp webp heic heif avif dng tif tiff".split())
VIDEO = set("mp4 m4v mov webm avi mkv 3gp ts flv mts m2ts".split())
AUDIO = set("aac m4a mp3 wav flac ogg amr wma aiff ape opus".split())
TZ = dt.timezone(dt.timedelta(hours=8))
MIB = 1024 ** 2
GIB = 1024 ** 3
UPLOAD_LIMIT = 32 * MIB
_LOCK = threading.Lock()


class Media(NamedTuple):
    path: str  # validated, /sdcard/ relative
    size: int
    mtime: int
    kind: str

    @property
    def name(self):
        return self.path.rsplit("/", 1)[-1]

    @property
    def album(self):
        return self.path.rsplit("/", 1)[0]

    @property
    def remote(self):
        return "/sdcard/" + self.path

    def display(self):
        return {"name": self.name, "album": self.album, "bytes": self.size}


def _kind(path):
    if not path.startswith("/sdcard/") or "\\" in path or "\ufffd" in path:
        return None
    parts = path[8:].split("/")
    if len(parts) < 2 or parts[0] not in ROOTS:
        return None
    if any(not x or x.startswith(".") for x in parts) or re.search(r"[\x00-\x1f\x7f]", path):
        return None
    ext = PurePosixPath(path).suffix.casefold().lstrip(".")
    if ext in PHOTO:
        return "photos"
    if ext in VIDEO:
        return "videos"
    if ext in AUDIO:
        return "audio"
    if ext == "apk":
        return "apk"
    return None


def _inventory(shell):
    if shell("getprop ro.product.model").strip() != "PKT110":
        raise RuntimeError("只允许已连接的 OPPO Find X8s（PKT110）。")
    # Toybox find does not follow symlinks by default. Prune before recursing.
    roots = " ".join("/sdcard/" + s for s in ROOTS)
    raw = shell("find " + roots + r""" -name '.*' -prune -o -type f -printf '%s %T@ %p\0'""", 120)
    files, rejected = [], 0
    for line in raw.split("\0"):
        if not line:
            continue
        found = re.fullmatch(r"(\d+) (-?\d+)(?:\.\d+)? (.+)", line)
        if not found:
            rejected += 1
            continue
        size, mtime, path = found.groups()
        kind = _kind(path)
        if kind:
            files.append(Media(path[8:], int(size), int(mtime), kind))
        elif "\ufffd" in path or "\\" in path or re.search(r"[\r\n\t]", path):
            rejected += 1
    if raw and not files and rejected:
        raise RuntimeError("未能读取手机目录，请检查 ADB 的文件读取权限与连接。")
    return files, rejected


def _batches(files):
    group, chars, size = [], 0, 0
    for f in files:
        width = len(shlex.quote(f.remote).encode()) + 1
        if group and (chars + width > 11000 or size + f.size > 128*MIB or len(group) >= 128):
            yield group
            group, chars, size = [], 0, 0
        group.append(f)
        chars += width
        size += f.size
    if group:
        yield group


def _hashes(shell, group):
    lookup = {f.remote: f for f in group}
    cmd = "sha256sum " + " ".join(shlex.quote(p) for p in lookup)
    raw = shell(cmd, max(60, sum(f.size for f in group)//(5*MIB)))
    got = {}
    for line in raw.split("\n"):
        m = re.fullmatch(r"([0-9a-fA-F]{64})\s+(/sdcard/.*)", line.rstrip("\r"))
        if m and m[2] in lookup:
            got[lookup[m[2]]] = m[1].lower()
    return got


_DATE = re.compile(
    r"(?<!\d)((?:19[89]|20[0-3])\d)[-_]?([01]\d)[-_]?([0-3]\d)"
    r"(?:[_ T-]*([0-2]\d)[-_.:]?([0-5]\d)[-_.:]?([0-5]\d)(?:\d{1,3})?)?(?!\d)"
)


def _named_date(f):
    match = _DATE.search(f.name)
    if not match:
        return None
    try:
        return dt.datetime(*(int(v or 0) for v in match.groups()), tzinfo=TZ)
    except ValueError:
        return None


def _time_issue(f, now):
    if f.mtime < 315532800 or f.mtime > now + 86400:
        return "修改时间早于 1980 年或超出明天"
    if f.kind == "photos":
        stamp = _named_date(f)
        if stamp and abs(stamp.timestamp() - f.mtime) > 7 * 86400:
            return "文件名日期与修改时间相差超过 7 天"
    return ""


def _trash(shell):
    raw = shell("du -sk /sdcard/.MediaTrash /sdcard/.FileManagerRecycler", 60)
    sizes = [int(n) for n in re.findall(
        r"(?m)^(\d+)\s+/sdcard/\.(?:MediaTrash|FileManagerRecycler)\s*$", raw)]
    return sum(sizes)*1024 if sizes else None


def _safe_dir(path):
    if path.is_symlink() or (hasattr(os.path, "isjunction") and os.path.isjunction(path)):
        raise ValueError("备份目录不能是链接。")
    path.mkdir(parents=True, exist_ok=True)
    return path


def _brief(n):
    if n is None:
        return "未取得"
    if n >= GIB:
        return f"{n / GIB:.2f} GiB"
    if n >= MIB:
        return f"{n / MIB:.2f} MiB"
    return f"{n:,} 字节"


def _md(s):
    return re.sub(r"([\\\[\]<>\x60*_#|])", r"\\\1", s)


def _duplicate_note(items):
    kinds = collections.defaultdict(list)
    for item in items:
        kinds[PurePosixPath(item["name"]).suffix[1:].upper()].append(item)
    if not kinds:
        return "本轮未发现通过校验的完全重复媒体。"
    lines = ["按每组首份文件的扩展名汇总。音频可能属于应用素材，请先核对来源和用途。", "",
             "| 类型 | 组数 | 多余份数 | 多余占用 |", "|---|---:|---:|---:|"]
    for kind, rows in sorted(kinds.items()):
        count = sum(row["copies"] - 1 for row in rows)
        size = sum((row["copies"] - 1) * row["bytes"] for row in rows)
        lines.append(f"| {kind} | {len(rows)} | {count} | {_brief(size)} |")
    return "\n".join(lines)


def _report(out, groups, apks, conflicts, issues):
    folder = _safe_dir(BASE)
    path = folder / ("媒体体检-" + dt.datetime.now().strftime("%Y%m%d-%H%M%S-%f") + ".md")
    text = ["# Find X8s 媒体只读体检", "",
            f"{out['scanned_at']}。范围为 DCIM、Pictures、Movies 和 Music 的可见常规媒体，跳过隐藏目录。回收站仅读取占用总量。", "",
            f"共 {out['count']:,} 个媒体文件，合计 {_brief(out['bytes'])}。其中照片 {out['photos']:,} 张、视频 {out['videos']:,} 个、音频 {out['audio']:,} 个。",
            f"回收站合计 {_brief(out['trash_bytes'])}。清空前请先在手机上检查有无需要恢复的内容。",
            f"照片总量 {_brief(out['photo_bytes'])}，近 30 天修改的照片 {_brief(out['recent30_bytes'])}。当前备份盘剩余 {_brief(out['pc_free_bytes'])}。",
            "", "## 完全重复", "",
            f"仅对同体积的非空文件进行 SHA-256 校验，已校验 {out['hashed']} / {out['hash_candidates']} 份。"
            f"发现 {out['duplicate_groups']} 组完全重复文件。每组保留一份，其余 {out['duplicate_files']} 份占 {_brief(out['duplicate_bytes'])}。未删除任何文件。"]
    text.extend(["", _duplicate_note([dict(g[0].display(), copies=len(g)) for g in groups])])
    for i, group in enumerate(groups, 1):
        text.extend(["", f"### 第 {i} 组，单份 {_brief(group[0].size)}", ""])
        text.extend("- " + _md(f.path) for f in group)
    text.extend(["", "## 体积最大的文件", "", "| 文件 | 占用 |", "|---|---:|"])
    text.extend(f"| {_md(f['album']+'/'+f['name'])} | {_brief(f['bytes'])} |" for f in out["large"])
    text.extend(["", "## 相册与文件夹", "", "| 文件夹 | 数量 | 占用 |", "|---|---:|---:|"])
    text.extend(f"| {_md(a['name'])} | {a['count']} | {_brief(a['bytes'])} |" for a in out["albums"])
    text.extend(["", "## 文件名与时间", "",
                 f"共有 {len(conflicts)} 组同名文件，按不区分大小写统计。相册合并时需保留文件夹层级并校验内容。以下最多列举 10 组。", ""])
    text.extend(f"- {_md(rows[0].name)}，共 {len(rows)} 份" for rows in conflicts[:10])
    text.extend(["", f"{len(issues)} 个文件存在时间疑点，以下最多列举 25 个。文件修改日期与拍摄时间可不同。建议核对原始拍摄日期，仅在电脑备份副本上整理，保留原始像素和元数据。", ""])
    text.extend(f"- {_md(f.path)}，{reason}" for f, reason in issues[:25])
    text.extend(["", "## 可见安装包", "", f"指定范围内找到 {len(apks)} 个 APK。其他目录未扫描。", ""])
    text.extend(f"- {_md(f.path)}，{_brief(f.size)}，修改于 {dt.datetime.fromtimestamp(f.mtime, TZ):%Y-%m-%d}" for f in apks)
    if out["warnings"]:
        text.extend(["", "## 范围说明", ""] + ["- "+w for w in out["warnings"]])
    with path.open("x", encoding="utf-8") as fp:
        fp.write("\n".join(text)+"\n")
    return str(path)


def scan(shell, progress=None):
    """Analyze file metadata and hash same-size candidates on the device."""
    notify = progress or (lambda _: None)
    notify("正在读取四个公开媒体目录，跳过隐藏目录")
    all_files, rejected = _inventory(shell)
    warnings = []
    if rejected:
        warnings.append(f"{rejected} 条目录记录无法可靠解析，已跳过。")
    files = [f for f in all_files if f.kind != "apk"]
    apks = [f for f in all_files if f.kind == "apk"]
    now = int(time.time())
    sizes = collections.Counter(f.size for f in files)
    candidates = [f for f in files if f.size and sizes[f.size] > 1]
    hashed = {}
    for group in _batches(candidates):
        notify(f"正在手机端校验同体积文件 {len(hashed)} / {len(candidates)}")
        try:
            hashed.update(_hashes(shell, group))
        except (RuntimeError, OSError, subprocess.SubprocessError):
            continue
    if len(hashed) != len(candidates):
        warnings.append(f"{len(candidates)-len(hashed)} 个同体积候选未完成校验，未计入重复文件。")
    by_hash = collections.defaultdict(list)
    by_name = collections.defaultdict(list)
    by_album = collections.defaultdict(list)
    for f in files:
        if f in hashed:
            by_hash[(f.size, hashed[f])].append(f)
        by_name[f.name.casefold()].append(f)
        by_album[f.album].append(f)
    groups = sorted((g for g in by_hash.values() if len(g)>1), key=lambda g: -g[0].size*(len(g)-1))
    conflicts = sorted((g for g in by_name.values() if len(g)>1), key=lambda g: -len(g))
    issues = [(f, reason) for f in files if (reason := _time_issue(f, now))]
    albums = sorted(({"name": album, "count": len(g), "bytes": sum(f.size for f in g)}
                     for album, g in by_album.items()), key=lambda a: -a["bytes"])
    notify("正在汇总回收站占用及相册分布")
    try:
        trash = _trash(shell)
    except (RuntimeError, OSError, subprocess.SubprocessError):
        trash = None
    if trash is None:
        warnings.append("回收站体积暂时无法读取。")
    photos = [f for f in files if f.kind == "photos"]
    out = dict(scanned_at=dt.datetime.now(TZ).strftime("%Y-%m-%d %H:%M:%S"),
               count=len(files), bytes=sum(f.size for f in files),
               photos=len(photos), videos=sum(f.kind=="videos" for f in files),
               audio=sum(f.kind=="audio" for f in files), trash_bytes=trash,
               apk_count=len(apks), apk_bytes=sum(f.size for f in apks),
               duplicate_groups=len(groups), duplicate_files=sum(len(g)-1 for g in groups),
               duplicate_bytes=sum(g[0].size*(len(g)-1) for g in groups),
               conflicts=len(conflicts), time_issues=len(issues),
               hash_candidates=len(candidates), hashed=len(hashed),
               albums=albums, large=[f.display() for f in sorted(files, key=lambda f:-f.size)[:25]],
               duplicates=[dict(g[0].display(), copies=len(g)) for g in groups[:50]],
               issues=[dict(f.display(), reason=r) for f, r in issues[:25]],
               photo_bytes=sum(f.size for f in photos), warnings=warnings,
               recent30_bytes=sum(f.size for f in photos if now-f.mtime <= 30*86400),
               recent7_bytes=sum(f.size for f in photos if now-f.mtime <= 7*86400),
               pc_free_bytes=shutil.disk_usage(_safe_dir(BASE)).free)
    out["report"] = _report(out, groups, apks, conflicts, issues)
    notify("只读扫描完成，未删除任何文件")
    return out


def _target_device(shell, serial, adb):
    if not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9_.:\[\]%-]{1,160}", serial):
        raise ValueError("无效的 ADB 设备标识。")
    prefix = [str(adb), "-s", serial]
    check = "getprop ro.product.model; getprop ro.serialno; am get-current-user"
    direct = subprocess.run(prefix+["shell", check], capture_output=True, timeout=15, check=True,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    output = direct.stdout.decode("utf-8", "replace").strip().splitlines()
    if (len(output) != 3 or output[0] != "PKT110" or output[1].lower() in {"","null","unknown"}
            or output[2] != "0" or output != shell(check).strip().splitlines()):
        raise RuntimeError("设备连接或主用户不匹配。")
    return prefix, hashlib.sha256(output[1].encode()).hexdigest()


def _local_name(text, limit):
    clean = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", text).strip(" .")
    if re.match(r"(?i)^(CON|AUX|PRN|NUL|COM\d|LPT\d)(\.|$)", clean):
        clean = "_" + clean
    if len(clean)>limit:
        ext = PurePosixPath(clean).suffix[:9]
        clean = clean[:limit-len(ext)-9]+"-"+hashlib.sha256(text.encode()).hexdigest()[:8]+ext
    return clean or "未命名"


def _backup_stamp(f, fix_times):
    if fix_times and f.kind=="photos" and re.match(r"(?i)^(?:IMG|PXL|Screenshot|Photo|ScreenShot)[_-]?\d{4}", f.name):
        match = _DATE.search(f.name)
        found = _named_date(f)
        if found and match[4] and found.timestamp() <= time.time():
            return int(found.timestamp())
    return f.mtime


def _destination(root, f, stamp):
    moment = dt.datetime.fromtimestamp(stamp, TZ)
    folder = root
    for segment in (moment.strftime("%Y"), moment.strftime("%m"), _local_name(f.album.replace("/", " · "), 60)):
        folder = _safe_dir(folder/segment)
    return folder/_local_name(f.name, 80)


def _write_checked(root, f, source, digest, stamp):
    """Write and verify a new file; collision resolution never overwrites existing data."""
    dest = _destination(root, f, stamp)
    handle = tempfile.NamedTemporaryFile(dir=dest.parent, prefix=".x8-", delete=False)
    tmp = Path(handle.name)
    try:
        with handle:
            shutil.copyfileobj(source, handle, MIB)
        if tmp.stat().st_size != f.size or _file_hash(tmp) != digest:
            raise ValueError("副本校验失败")
        if stamp >= 0:
            os.utime(tmp, (stamp, stamp))
        candidate = dest
        for i in range(1, 5000):
            try:
                if os.name == "nt":
                    os.rename(tmp, candidate)  # non-replacing on Windows
                else:
                    os.link(tmp, candidate)
                return candidate, True
            except FileExistsError:
                if (not candidate.is_symlink() and candidate.is_file()
                        and candidate.stat().st_size == f.size and _file_hash(candidate)==digest
                        and int(candidate.stat().st_mtime) == stamp):
                    return candidate, False
                candidate = dest.with_name(f"{dest.stem} ({i}){dest.suffix}")
        raise RuntimeError("同名文件过多。")
    finally:
        tmp.unlink(missing_ok=True)


def _file_hash(path):
    with path.open("rb") as fp:
        return hashlib.file_digest(fp, "sha256").hexdigest()


def _copy_batch(prefix, group, root, expected, fix_times, recorded):
    # Read only selected files via tar streaming. Never extract paths from the archive.
    lookup = {f.path:f for f in group if f in expected}
    if not lookup:
        return
    args = " ".join(shlex.quote(p) for p in lookup)
    cmd = "tar -cf - -C /sdcard --no-recursion " + args
    with subprocess.Popen(prefix+["exec-out", cmd], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)) as proc:
        timer = threading.Timer(max(120, sum(f.size for f in group)/(2*MIB)), proc.kill)
        timer.daemon = True
        timer.start()
        try:
            with tarfile.open(fileobj=proc.stdout, mode="r|", bufsize=MIB) as tf:
                for entry in tf:
                    f = lookup.pop(entry.name, None)
                    if not f or not entry.isreg() or entry.size != f.size:
                        continue
                    stamp = _backup_stamp(f, fix_times)
                    with tf.extractfile(entry) as src:
                        dest, created = _write_checked(root, f, src, expected[f], stamp)
                    recorded(f, dest, expected[f], created)
            if proc.wait(timeout=10) != 0:
                raise RuntimeError("手机传输中断。")
        finally:
            timer.cancel()
            if proc.poll() is None:
                proc.kill()


def _cached(row, f, root, stamp):
    if not row:
        return False
    size, mtime, oldstamp, relative, local_ns, checksum = row
    if (size, mtime, oldstamp) != (f.size, f.mtime, stamp):
        return False
    path = root / relative
    if not path.resolve().is_relative_to(root.resolve()) or path.is_symlink() or not path.is_file():
        return False
    st = path.stat()
    return st.st_size == size and (st.st_mtime_ns == local_ns or _file_hash(path)==checksum)


def backup(shell, serial, progress=None, *, photos_only=True, fix_times=False,
           adb="adb", since_days=0, max_files=0):
    """Explicit pull only. A zero date/file limit means no restriction."""
    if type(since_days) is not int or type(max_files) is not int or min(since_days,max_files)<0:
        raise ValueError("备份范围需为非负整数。")
    if type(photos_only) is not bool or type(fix_times) is not bool:
        raise ValueError("无效的备份选项。")
    notify = progress or (lambda _: None)
    if not _LOCK.acquire(False):
        raise RuntimeError("另一个备份任务正在运行。")
    db = None
    try:
        prefix, device = _target_device(shell, serial, adb)
        notify("正在核对媒体清单和备份空间")
        files, rejected = _inventory(shell)
        threshold = int(time.time()) - since_days*86400
        files = sorted((f for f in files if f.kind != "apk" and f.size and
                        (not photos_only or f.kind == "photos") and (not since_days or f.mtime >= threshold)),
                       key=lambda f: (-f.mtime, f.path))
        if max_files:
            files = files[:max_files]
        root = _safe_dir(_safe_dir(BASE)/"backup")
        db = sqlite3.connect(BASE/"index.sqlite")
        db.execute("""CREATE TABLE IF NOT EXISTS files (device TEXT, path TEXT,
                   size INTEGER, mtime INTEGER, stamp INTEGER, saved TEXT, local_ns INTEGER, digest TEXT,
                   PRIMARY KEY(device,path,stamp))""")
        rows = {(r[0],r[3]):r[1:] for r in db.execute(
            "SELECT path,size,mtime,stamp,saved,local_ns,digest FROM files WHERE device=?", (device,))}
        todo = []
        for f in files:
            stamp = _backup_stamp(f,fix_times)
            if not _cached(rows.get((f.path,stamp)), f, root, stamp):
                todo.append(f)
        result = dict(copied=0, skipped=len(files)-len(todo), failed=0, bytes=0, path=str(root), warnings=[])
        if rejected:
            result["warnings"].append(f"已跳过 {rejected} 条无法可靠解析的记录。")
        needed = sum(f.size for f in todo)
        if todo and shutil.disk_usage(root).free < needed + GIB:
            raise RuntimeError(f"备份需要 {_brief(needed)} 并预留 1 GiB。当前空间不足，请缩小备份时间范围。")
        done = set()

        def recorded(f, dest, digest, created):
            db.execute("INSERT OR REPLACE INTO files VALUES (?,?,?,?,?,?,?,?)",
                       (device, f.path, f.size, f.mtime, _backup_stamp(f,fix_times),
                        str(dest.relative_to(root)), dest.stat().st_mtime_ns, digest))
            done.add(f)
            result["copied" if created else "skipped"] += 1
            if created:
                result["bytes"] += f.size

        for batch in _batches(todo):
            notify(f"备份及 SHA-256 校验 {len(done)} / {len(todo)}，已跳过 {len(files)-len(todo)} 个未变化文件")
            try:
                if shutil.disk_usage(root).free < GIB + sum(f.size for f in batch):
                    raise RuntimeError("备份盘空间不足。")
                _copy_batch(prefix, batch, root, _hashes(shell, batch), fix_times, recorded)
                db.commit()
            except (RuntimeError, subprocess.SubprocessError, OSError, tarfile.TarError, ValueError):
                db.commit()
                result["warnings"].append("传输未完成，已保留通过校验的副本。请检查空间和连接后再次备份。")
                break
        result["failed"] = len(todo)-len(done)
        if result["failed"] and not result["warnings"]:
            result["warnings"].append("部分文件在备份时发生变化或无法校验，未写入备份清单。")
        notify(f"新增 {result['copied']} 个，跳过 {result['skipped']} 个，未完成 {result['failed']} 个")
        return result
    finally:
        if db is not None:
            db.close()
        _LOCK.release()


def _check_upload(name, raw):
    if (not isinstance(name, str) or not name or len(name.encode()) > 180 or
            name.startswith(".") or name != _local_name(name, 180) or
            re.search(r"[\u202a-\u202e\u2066-\u2069]", name)):
        raise ValueError("文件名无效，请选择普通文件。")
    if not 0 < len(raw) <= UPLOAD_LIMIT:
        raise ValueError("仅允许 1 字节至 32 MiB 的文件。")
    ext = PurePosixPath(name).suffix.lower()
    if ext in (".txt", ".md"):
        text = raw.decode("utf-8-sig", "strict")
        if not re.search(r"[\x00-\x08\x0b\x0c\x0e-\x1f]", text):
            return "Documents"
    if any(mark in raw for mark in (b"ftyp", b"\x1aE\xdf\xa3", b"MotionPhoto", b"MicroVideo",
                                      b"RIFF", b"video/mp4", b"moov\x00")):
        raise ValueError("不允许发送视频或动态照片。")
    if ext in (".jpg", ".jpeg") and raw.startswith(b"\xff\xd8\xff") and raw.endswith(b"\xff\xd9"):
        return "Pictures"
    if (ext == ".png" and raw.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR")
            and raw.endswith(b"IEND\xaeB\x60\x82") and b"acTL" not in raw):
        return "Pictures"
    if (ext == ".pdf" and raw.startswith(b"%PDF-") and raw.rstrip().endswith(b"%%EOF")
            and not re.search(br"/(?:EmbeddedFile|Movie|RichMedia|Encrypt|FileAttachment|Launch|JavaScript)", raw)):
        return "Documents"
    raise ValueError("仅接收静态 JPG/PNG、普通 PDF 或 UTF-8 TXT/MD，请检查文件内容。")


def send_file(shell, serial, local_path, *, adb="adb", name=None):
    """Only a trusted backend may pass a local source path, never an HTTP client."""
    source = Path(local_path)
    if source.is_symlink() or not source.is_file() or source.stat().st_size > UPLOAD_LIMIT:
        raise ValueError("请选择不超过 32 MiB 的常规文件。")
    for folder in (Path("D:/Pictures"), Path.home()/"Pictures"/"Screenshots"):
        if source.resolve().is_relative_to(folder.resolve()):
            raise ValueError("此文件属于保留的电脑参考目录。")
    with source.open("rb") as fp:
        raw = fp.read(UPLOAD_LIMIT + 1)
    name = source.name if name is None else name
    kind = _check_upload(name, raw)
    prefix, _ = _target_device(shell, serial, adb)
    inbox = "/sdcard/"+kind+"/FindX8sInbox"
    folder = inbox+"/"+time.strftime("%Y%m%d_%H%M%S")+"-"+secrets.token_hex(6)
    target = folder+"/"+name
    quoted = shlex.quote(target)
    # Some Windows adb shell builds perform DOS newline conversion and stop
    # at byte 0x1a even with -T. Base64 lets us keep shell noclobber guarantees.
    cmd = (f"set -C; test ! -L /sdcard/{kind} && test ! -L {inbox} && "
           f"mkdir -p {inbox} && mkdir {folder} && base64 -d > {quoted} && sha256sum -b {quoted}")
    sent = subprocess.run(prefix+["shell", "-T", cmd], input=base64.b64encode(raw), capture_output=True, timeout=180,
                          creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if sent.returncode or sent.stdout.strip() != hashlib.sha256(raw).hexdigest().encode():
        raise RuntimeError("手机接收或校验失败，请检查新建目录。原有文件未覆盖。")
    if kind == "Pictures":
        try:
            scan_image(shell, target)
        except (OSError, RuntimeError, subprocess.SubprocessError):
            pass  # The verified copy remains valid even when MediaScanner is busy.
    return {"name":name,"path":target,"bytes":len(raw)}


def scan_image(shell, target):
    """Ask MediaStore to index just the new image, never scan the whole volume."""
    from urllib.parse import quote
    if not re.fullmatch(r"/sdcard/Pictures/FindX8sInbox/\d{8}_\d{6}-[0-9a-f]{12}/[^/]+",target):
        raise ValueError("仅允许扫描本工具发送的新图片。")
    uri = "file://" + quote(target.replace("/sdcard/", "/storage/emulated/0/", 1), safe="/")
    return shell("am broadcast --user 0 -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d " + shlex.quote(uri))

