#!/usr/bin/env python3
"""Regenerates pc-server-cpp/embedded_web.hpp whenever web-client HTML files change."""
import pathlib

root = pathlib.Path(__file__).resolve().parent.parent
web = root / "web-client"
out = root / "pc-server-cpp" / "embedded_web.hpp"

def to_c_array(name: str, data: bytes) -> str:
    lines = [f"static const unsigned char {name}_BYTES[] = {{"]
    for i in range(0, len(data), 20):
        lines.append("  " + ",".join(str(b) for b in data[i:i+20]) + ",")
    lines.append("  0\n};")
    lines.append(f"static const char* {name} = reinterpret_cast<const char*>({name}_BYTES);")
    lines.append(f"static const size_t {name}_LEN = {len(data)};\n")
    return "\n".join(lines)

content = "#pragma once\n#include <cstddef>\nnamespace syncora {\n"
content += to_c_array("EMBEDDED_DASHBOARD_HTML", (web / "dashboard.html").read_bytes())
content += to_c_array("EMBEDDED_PHONE_HTML", (web / "phone.html").read_bytes())
content += "} // namespace syncora\n"
out.write_text(content, encoding="utf-8")
print("Updated", out)
