r"""
Syncora v1.0.0 — Full PC File Explorer, Thumbnails, Copy/Move & HTTP 206 Range Streaming
Supports:
  - Toggleable PC File Access (OFF by default; defaults to All Drives when enabled)
  - Hidden-file filtering (OFF by default) + Sorting (Name, Date, Size; Asc/Desc)
  - Browse drives/folders, Upload, Download (file OR folder as ZIP), Mkdir, Rename, Copy, Move, Delete
  - Cached JPEG Image Thumbnails + Live Text/Code Preview + HTTP 206 Range Media Streaming
"""

import io
import mimetypes
import os
import re
import shutil
import stat
import string
import sys
import zipfile
from pathlib import Path

try:
    from PIL import Image
    HAS_PIL = True
except Exception:
    HAS_PIL = False

VIDEO_EXTS = {".mp4", ".mkv", ".webm", ".mov", ".m4v", ".avi", ".ogg"}
AUDIO_EXTS = {".mp3", ".wav", ".m4a", ".flac", ".aac", ".opus"}
IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp"}
TEXT_EXTS = {
    ".txt", ".md", ".py", ".js", ".ts", ".html", ".css", ".json", ".xml", ".csv",
    ".log", ".bat", ".sh", ".kt", ".java", ".c", ".cpp", ".yml", ".yaml", ".ini"
}
SYSTEM_HIDDEN_NAMES = {
    "system volume information", "$recycle.bin", "desktop.ini", "thumbs.db",
    "hiberfil.sys", "pagefile.sys", "swapfile.sys", "recovery", "msocache", "config.msi"
}


def format_size(n: int) -> str:
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024.0:
            return f"{n:.1f} {unit}" if unit != "B" else f"{n} B"
        n /= 1024.0
    return f"{n:.1f} PB"


def sanitize_filename(name: str) -> str:
    name = os.path.basename(name or "uploaded_file").strip()
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name)
    return name or "uploaded_file"


def is_hidden_item(name: str, st) -> bool:
    low = name.lower()
    if name.startswith(".") or name.startswith("$") or low in SYSTEM_HIDDEN_NAMES:
        return True
    attrs = getattr(st, "st_file_attributes", 0)
    if attrs & (getattr(stat, "FILE_ATTRIBUTE_HIDDEN", 0x2) | getattr(stat, "FILE_ATTRIBUTE_SYSTEM", 0x4)):
        return True
    return False


def get_windows_drives() -> list[dict]:
    if sys.platform != "win32":
        return [{"name": "/", "path": "/", "is_dir": True, "size": 0, "size_str": "", "kind": "drive", "mtime": 0}]
    drives = []
    for letter in string.ascii_uppercase:
        root = f"{letter}:\\"
        if os.path.exists(root):
            drives.append({
                "name": f"Local Disk ({letter}:)",
                "path": root,
                "is_dir": True,
                "size": 0,
                "size_str": "",
                "kind": "drive",
                "mtime": 0,
            })
    return drives


def classify_file(path: Path) -> str:
    ext = path.suffix.lower()
    if ext in VIDEO_EXTS:
        return "video"
    if ext in AUDIO_EXTS:
        return "audio"
    if ext in IMAGE_EXTS:
        return "image"
    if ext in TEXT_EXTS:
        return "text"
    if ext == ".pdf":
        return "pdf"
    return "file"


class SyncoraFileManager:
    def __init__(self, base_dir: Path):
        self.enabled: bool = False
        self.scope: str = "all_drives"  # "all_drives" | "home" | "custom"
        self.home_dir: Path = Path.home().resolve()
        self.custom_root: Path = self.home_dir
        self.received_dir: Path = (base_dir / "Syncora_Received").resolve()
        self.received_dir.mkdir(parents=True, exist_ok=True)
        self._thumb_cache: dict[tuple[str, int], bytes] = {}

    def get_settings(self) -> dict:
        return {
            "pc_files_enabled": self.enabled,
            "scope": self.scope,
            "shared_root": str(self.get_root_path()) if self.scope != "all_drives" else "ALL_DRIVES",
            "received_dir": str(self.received_dir),
        }

    def update_settings(self, enabled=None, scope=None, custom_root=None) -> dict:
        if enabled is not None:
            self.enabled = bool(enabled)
        if scope in ("home", "all_drives", "custom"):
            self.scope = scope
        if custom_root:
            p = Path(custom_root).expanduser().resolve()
            if p.exists() and p.is_dir():
                self.custom_root = p
                self.scope = "custom"
        return self.get_settings()

    def get_root_path(self) -> Path:
        return self.custom_root if self.scope == "custom" else self.home_dir

    def resolve_safe_path(self, req_path: str, allow_received: bool = False) -> Path:
        if not req_path:
            return self.get_root_path()
        target = Path(req_path).expanduser().resolve()
        if allow_received:
            try:
                target.relative_to(self.received_dir)
                return target
            except ValueError:
                pass
        if self.scope == "all_drives":
            return target
        root = self.get_root_path()
        try:
            target.relative_to(root)
            return target
        except ValueError:
            raise PermissionError("Access denied: path is outside the shared PC folder.")

    def list_directory(
        self,
        req_path: str = "",
        show_hidden: bool = False,
        sort_by: str = "name",
        sort_order: str = "asc",
    ) -> dict:
        if not self.enabled:
            return {"enabled": False, "error": "PC File Access is OFF. Enable it on Syncora PC Dashboard.", "items": []}
        if self.scope == "all_drives" and not req_path:
            return {"enabled": True, "path": "", "parent": None, "items": get_windows_drives(), "sig": "drives"}

        target = self.resolve_safe_path(req_path)
        if not target.exists() or not target.is_dir():
            raise FileNotFoundError(f"Directory not found: {target}")

        items = []
        try:
            with os.scandir(target) as it:
                for entry in it:
                    try:
                        st = entry.stat(follow_symlinks=False)
                        if not show_hidden and is_hidden_item(entry.name, st):
                            continue
                        is_dir = entry.is_dir(follow_symlinks=False)
                        p = Path(entry.path)
                        items.append({
                            "name": entry.name,
                            "path": str(p),
                            "is_dir": is_dir,
                            "size": 0 if is_dir else st.st_size,
                            "size_str": "" if is_dir else format_size(st.st_size),
                            "kind": "folder" if is_dir else classify_file(p),
                            "mtime": int(st.st_mtime),
                        })
                    except (PermissionError, OSError):
                        continue
        except PermissionError:
            raise PermissionError(f"Permission denied reading: {target}")

        reverse = (sort_order == "desc")
        dirs = [x for x in items if x["is_dir"]]
        files = [x for x in items if not x["is_dir"]]

        def _sort_key(x):
            if sort_by == "date":
                return (x["mtime"], x["name"].lower())
            if sort_by == "size":
                return (x["size"], x["name"].lower())
            return x["name"].lower()

        dirs.sort(key=_sort_key, reverse=reverse)
        files.sort(key=_sort_key, reverse=reverse)
        sorted_items = (dirs + files)[:600]

        parent = None
        if self.scope == "all_drives":
            parent = str(target.parent) if target.parent != target else ""
        else:
            if target != self.get_root_path():
                parent = str(target.parent)

        sig = f"{len(sorted_items)}:{sum(x['mtime'] for x in sorted_items)}:{sum(x['size'] for x in sorted_items)}"
        return {"enabled": True, "path": str(target), "parent": parent, "items": sorted_items, "sig": sig}

    def make_dir(self, req_path: str, folder_name: str) -> str:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        parent = self.resolve_safe_path(req_path)
        new_dir = (parent / sanitize_filename(folder_name)).resolve()
        self.resolve_safe_path(str(new_dir))
        new_dir.mkdir(parents=True, exist_ok=True)
        return str(new_dir)

    def rename_item(self, req_path: str, new_name: str) -> str:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        src = self.resolve_safe_path(req_path)
        if not src.exists():
            raise FileNotFoundError("File or folder not found.")
        dst = (src.parent / sanitize_filename(new_name)).resolve()
        self.resolve_safe_path(str(dst))
        src.rename(dst)
        return str(dst)

    def delete_item(self, req_path: str) -> bool:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        target = self.resolve_safe_path(req_path)
        if not target.exists():
            raise FileNotFoundError("File or folder not found.")
        if target.parent == target or target == self.home_dir:
            raise PermissionError("Cannot delete root directory.")
        if target.is_dir():
            shutil.rmtree(target)
        else:
            target.unlink()
        return True

    def move_item(self, src_path: str, dest_dir_path: str) -> str:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        src = self.resolve_safe_path(src_path)
        dest_dir = self.resolve_safe_path(dest_dir_path)
        if not src.exists():
            raise FileNotFoundError("Source not found.")
        if not dest_dir.exists() or not dest_dir.is_dir():
            raise FileNotFoundError("Destination folder not found.")
        dst = (dest_dir / src.name).resolve()
        self.resolve_safe_path(str(dst))
        shutil.move(str(src), str(dst))
        return str(dst)

    def copy_item(self, src_path: str, dest_dir_path: str) -> str:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        src = self.resolve_safe_path(src_path)
        dest_dir = self.resolve_safe_path(dest_dir_path)
        if not src.exists():
            raise FileNotFoundError("Source not found.")
        if not dest_dir.exists() or not dest_dir.is_dir():
            raise FileNotFoundError("Destination folder not found.")
        dst = (dest_dir / src.name).resolve()
        if dst.exists():
            stem = src.stem if src.is_file() else src.name
            suf = src.suffix if src.is_file() else ""
            i = 1
            while (dest_dir / f"{stem}_copy{i if i > 1 else ''}{suf}").exists():
                i += 1
            dst = (dest_dir / f"{stem}_copy{i if i > 1 else ''}{suf}").resolve()
        self.resolve_safe_path(str(dst))
        if src.is_dir():
            shutil.copytree(str(src), str(dst))
        else:
            shutil.copy2(str(src), str(dst))
        return str(dst)

    def list_tree(self, req_path: str, max_files: int = 1500) -> dict:
        """Recursively list every subfolder and file for real non-ZIP folder download."""
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        target = self.resolve_safe_path(req_path)
        if not target.exists() or not target.is_dir():
            raise FileNotFoundError("Folder not found.")
        root_name = target.name or "PC_Folder"
        dirs = []
        files = []
        for root, dnames, fnames in os.walk(target):
            rp = Path(root)
            rel_dir = rp.relative_to(target).as_posix()
            if rel_dir != ".":
                dirs.append(rel_dir)
            for fn in fnames:
                if len(files) >= max_files:
                    break
                fp = rp / fn
                try:
                    sz = fp.stat().st_size
                    files.append({
                        "name": fn,
                        "path": str(fp),
                        "rel": fp.relative_to(target).as_posix(),
                        "size": sz,
                    })
                except (PermissionError, OSError):
                    continue
        return {"ok": True, "root_name": root_name, "dirs": dirs, "files": files}

    def make_folder_zip_bytes(self, req_path: str, max_bytes: int = 150_000_000) -> tuple[str, bytes]:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        target = self.resolve_safe_path(req_path)
        if not target.exists() or not target.is_dir():
            raise FileNotFoundError("Folder not found.")
        buf = io.BytesIO()
        total = 0
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            for root, _, files in os.walk(target):
                for fn in files:
                    fp = Path(root) / fn
                    try:
                        sz = fp.stat().st_size
                        if total + sz > max_bytes:
                            continue
                        total += sz
                        zf.write(fp, fp.relative_to(target))
                    except (PermissionError, OSError):
                        continue
        return f"{target.name or 'folder'}.zip", buf.getvalue()

    def make_image_thumbnail(self, req_path: str, max_size: int = 160) -> bytes | None:
        if not self.enabled or not HAS_PIL:
            return None
        fp = self.resolve_safe_path(req_path)
        if not fp.exists() or not fp.is_file() or fp.suffix.lower() not in IMAGE_EXTS:
            return None
        key = (str(fp), int(fp.stat().st_mtime))
        if key in self._thumb_cache:
            return self._thumb_cache[key]
        try:
            with Image.open(fp) as im:
                im = im.convert("RGB")
                im.thumbnail((max_size, max_size), Image.Resampling.LANCZOS)
                out = io.BytesIO()
                im.save(out, format="JPEG", quality=72)
                data = out.getvalue()
                if len(self._thumb_cache) > 300:
                    self._thumb_cache.clear()
                self._thumb_cache[key] = data
                return data
        except Exception:
            return None

    def read_text_preview(self, req_path: str, max_bytes: int = 200_000) -> dict:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        fp = self.resolve_safe_path(req_path)
        if not fp.exists() or not fp.is_file():
            raise FileNotFoundError("File not found.")
        raw = fp.read_bytes()[:max_bytes]
        text = raw.decode("utf-8", errors="replace")
        return {"name": fp.name, "size": fp.stat().st_size, "truncated": fp.stat().st_size > max_bytes, "text": text}

    def get_upload_destination(self, req_path: str, filename: str, for_cast: bool = False, relpath: str = "") -> Path:
        safe_name = sanitize_filename(filename)
        if for_cast or not req_path or not self.enabled:
            dest_dir = self.received_dir
        else:
            dest_dir = self.resolve_safe_path(req_path)
            if not dest_dir.is_dir():
                dest_dir = self.received_dir
        if relpath:
            parts = [sanitize_filename(seg) for seg in relpath.replace("\\", "/").split("/") if seg and seg not in (".", "..")]
            if len(parts) > 1:
                dest_dir = (dest_dir / Path(*parts[:-1])).resolve()
                self.resolve_safe_path(str(dest_dir), allow_received=True)
                dest_dir.mkdir(parents=True, exist_ok=True)
            if parts:
                safe_name = parts[-1]
        dest = dest_dir / safe_name
        if dest.exists():
            stem, suf = dest.stem, dest.suffix
            counter = 1
            while (dest_dir / f"{stem}_{counter}{suf}").exists():
                counter += 1
            dest = dest_dir / f"{stem}_{counter}{suf}"
        return dest

    def parse_range_header(self, range_header: str, file_size: int):
        if not range_header or not range_header.startswith("bytes="):
            return 0, max(0, file_size - 1), False
        spec = range_header[len("bytes="):].split(",")[0].strip()
        m = re.match(r"^(\d*)-(\d*)$", spec)
        if not m:
            return 0, max(0, file_size - 1), False
        s_str, e_str = m.groups()
        if s_str and e_str:
            start, end = int(s_str), min(int(e_str), file_size - 1)
        elif s_str:
            start, end = int(s_str), file_size - 1
        elif e_str:
            length = int(e_str)
            start, end = max(0, file_size - length), file_size - 1
        else:
            return 0, max(0, file_size - 1), False
        if start > end or start >= file_size:
            return None, None, True
        return start, end, True

    def guess_mime(self, path: Path) -> str:
        ext = path.suffix.lower()
        overrides = {
            ".mp4": "video/mp4", ".webm": "video/webm", ".mkv": "video/x-matroska",
            ".mov": "video/quicktime", ".mp3": "audio/mpeg", ".wav": "audio/wav", ".m4a": "audio/mp4",
        }
        if ext in overrides:
            return overrides[ext]
        ctype, _ = mimetypes.guess_type(str(path))
        return ctype or "application/octet-stream"
