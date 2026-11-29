"""
Syncora — Phase 2 File Manager & HTTP 206 Range Media Streaming Engine
Zero external dependencies! Supports:
  - Toggleable PC File Access (OFF by default for privacy)
  - Scope modes: "home" (User Home Folder), "all_drives" (Windows C:\, D:\, etc.), or custom folder
  - Directory listing (folders first, media classification, sizes, timestamps)
  - Path traversal protection
  - HTTP 206 Partial Content byte-range streaming for instant Movie/Audio playback & seeking
  - Streaming file uploads (Phone -> PC) + Phone -> PC Cinema Casting
"""

import mimetypes
import os
import re
import string
import sys
from pathlib import Path

VIDEO_EXTS = {".mp4", ".mkv", ".webm", ".mov", ".m4v", ".avi", ".ogg"}
AUDIO_EXTS = {".mp3", ".wav", ".m4a", ".flac", ".aac", ".opus"}
IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp"}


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


def get_windows_drives() -> list[dict]:
    if sys.platform != "win32":
        return [{"name": "/", "path": "/", "is_dir": True, "size": 0, "size_str": "", "kind": "drive"}]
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
    if ext == ".pdf":
        return "pdf"
    return "file"


class SyncoraFileManager:
    def __init__(self, base_dir: Path):
        self.enabled: bool = False  # Privacy-first: user toggles ON from PC Dashboard
        self.scope: str = "home"  # "home" | "all_drives" | "custom"
        self.home_dir: Path = Path.home().resolve()
        self.custom_root: Path = self.home_dir
        self.received_dir: Path = (base_dir / "Syncora_Received").resolve()
        self.received_dir.mkdir(parents=True, exist_ok=True)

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
        if self.scope == "custom":
            return self.custom_root
        return self.home_dir

    def resolve_safe_path(self, req_path: str, allow_received: bool = False) -> Path:
        """Resolve a requested path while preventing path-traversal outside allowed scope."""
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

    def list_directory(self, req_path: str = "") -> dict:
        if not self.enabled:
            return {
                "enabled": False,
                "error": "PC File Access is OFF. Enable it on the Syncora PC Dashboard.",
                "items": [],
            }

        # Special root listing when scope == "all_drives" and no path given
        if self.scope == "all_drives" and not req_path:
            return {
                "enabled": True,
                "path": "",
                "parent": None,
                "items": get_windows_drives(),
            }

        target = self.resolve_safe_path(req_path)
        if not target.exists() or not target.is_dir():
            raise FileNotFoundError(f"Directory not found: {target}")

        items = []
        try:
            with os.scandir(target) as it:
                for entry in it:
                    try:
                        st = entry.stat(follow_symlinks=False)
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

        items.sort(key=lambda x: (not x["is_dir"], x["name"].lower()))

        parent = None
        if self.scope == "all_drives":
            if target.parent != target:
                parent = str(target.parent)
            else:
                parent = ""  # Back to drives list
        else:
            root = self.get_root_path()
            if target != root:
                parent = str(target.parent)

        return {
            "enabled": True,
            "path": str(target),
            "parent": parent,
            "items": items[:500],
        }

    def make_dir(self, req_path: str, folder_name: str) -> str:
        if not self.enabled:
            raise PermissionError("PC File Access is OFF.")
        parent = self.resolve_safe_path(req_path)
        safe_name = sanitize_filename(folder_name)
        new_dir = (parent / safe_name).resolve()
        # Re-verify inside allowed scope
        self.resolve_safe_path(str(new_dir))
        new_dir.mkdir(parents=True, exist_ok=True)
        return str(new_dir)

    def get_upload_destination(self, req_path: str, filename: str, for_cast: bool = False) -> Path:
        safe_name = sanitize_filename(filename)
        if for_cast or not req_path or not self.enabled:
            dest_dir = self.received_dir
        else:
            dest_dir = self.resolve_safe_path(req_path)
            if not dest_dir.is_dir():
                dest_dir = self.received_dir
        dest = dest_dir / safe_name
        # Avoid overwriting existing files silently
        if dest.exists():
            stem, suf = dest.stem, dest.suffix
            counter = 1
            while (dest_dir / f"{stem}_{counter}{suf}").exists():
                counter += 1
            dest = dest_dir / f"{stem}_{counter}{suf}"
        return dest

    def parse_range_header(self, range_header: str, file_size: int):
        """Parse HTTP Range header -> (start, end, is_partial)."""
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
            ".mp4": "video/mp4",
            ".webm": "video/webm",
            ".mkv": "video/x-matroska",
            ".mov": "video/quicktime",
            ".mp3": "audio/mpeg",
            ".wav": "audio/wav",
            ".m4a": "audio/mp4",
        }
        if ext in overrides:
            return overrides[ext]
        ctype, _ = mimetypes.guess_type(str(path))
        return ctype or "application/octet-stream"
