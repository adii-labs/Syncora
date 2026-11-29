"""
Syncora — Pure-Python Zero-Dependency QR Code SVG Generator (ISO/IEC 18004)
Supports Byte mode, ECC Level L, Versions 1..6 (up to 134 bytes — plenty for
LAN pairing URLs like http://192.168.1.45:8765/?token=...).
"""

# GF(256) with primitive polynomial 0x11D
_EXP = [0] * 512
_LOG = [0] * 256
_x = 1
for _i in range(255):
    _EXP[_i] = _x
    _LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _EXP[_i] = _EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _EXP[_LOG[a] + _LOG[b]]


def _rs_gen_poly(degree: int):
    poly = [1]
    for i in range(degree):
        new_poly = [0] * (len(poly) + 1)
        for j, c in enumerate(poly):
            new_poly[j] ^= c
            new_poly[j + 1] ^= _gf_mul(c, _EXP[i])
        poly = new_poly
    return poly


def _rs_encode(data: list, ec_len: int) -> list:
    gen = _rs_gen_poly(ec_len)
    res = list(data) + [0] * ec_len
    for i in range(len(data)):
        factor = res[i]
        if factor != 0:
            for j in range(len(gen)):
                res[i + j] ^= _gf_mul(gen[j], factor)
    return res[len(data):]


# Version table for ECC Level L (single block for V1..V5, 2 blocks for V6)
# (version, size, total_data_cw, ec_per_block, num_blocks, align_centers)
_VERSIONS_L = [
    (1, 21, 19, 7, 1, []),
    (2, 25, 34, 10, 1, [6, 18]),
    (3, 29, 55, 15, 1, [6, 22]),
    (4, 33, 80, 20, 1, [6, 26]),
    (5, 37, 108, 26, 1, [6, 30]),
    (6, 41, 136, 18, 2, [6, 34]),
]


def _encode_data_bits(payload: bytes):
    for ver, size, data_cw, ec_cw, blocks, align in _VERSIONS_L:
        # Byte mode header (4 bits) + count (8 bits for V1-9) + data
        if 4 + 8 + len(payload) * 8 <= data_cw * 8:
            bits = []
            # Mode indicator: 0100 (Byte)
            bits.extend([0, 1, 0, 0])
            # Char count (8 bits)
            n = len(payload)
            for b in range(7, -1, -1):
                bits.append((n >> b) & 1)
            # Payload bits
            for byte in payload:
                for b in range(7, -1, -1):
                    bits.append((byte >> b) & 1)
            # Terminator (up to 4 zeros)
            rem = data_cw * 8 - len(bits)
            bits.extend([0] * min(4, rem))
            # Pad to byte boundary
            while len(bits) % 8 != 0:
                bits.append(0)
            # Convert to codewords
            cw = []
            for i in range(0, len(bits), 8):
                val = 0
                for bit in bits[i:i + 8]:
                    val = (val << 1) | bit
                cw.append(val)
            # Pad bytes 0xEC, 0x11
            pad_cycle = [0xEC, 0x11]
            pi = 0
            while len(cw) < data_cw:
                cw.append(pad_cycle[pi % 2])
                pi += 1
            # Split into blocks and interleave
            blk_size = data_cw // blocks
            data_blocks = [cw[i * blk_size:(i + 1) * blk_size] for i in range(blocks)]
            ec_blocks = [_rs_encode(b, ec_cw) for b in data_blocks]
            final_cw = []
            for i in range(blk_size):
                for b in data_blocks:
                    final_cw.append(b[i])
            for i in range(ec_cw):
                for b in ec_blocks:
                    final_cw.append(b[i])
            return ver, size, final_cw, align
    raise ValueError("Payload too long for QR Version 1-6")


def _format_bits(mask: int) -> int:
    # ECC Level L = 01 (binary)
    data = (0b01 << 3) | mask
    rem = data << 10
    for i in range(4, -1, -1):
        if rem & (1 << (i + 10)):
            rem ^= 0x537 << i
    return ((data << 10) | rem) ^ 0x5412


def make_qr_matrix(text: str) -> list:
    ver, size, codewords, align = _encode_data_bits(text.encode("utf-8"))
    mat = [[None] * size for _ in range(size)]
    is_func = [[False] * size for _ in range(size)]

    def set_func(r, c, val):
        if 0 <= r < size and 0 <= c < size:
            mat[r][c] = bool(val)
            is_func[r][c] = True

    # Finder patterns + separators
    def draw_finder(r0, c0):
        for r in range(-1, 8):
            for c in range(-1, 8):
                rr, cc = r0 + r, c0 + c
                if 0 <= rr < size and 0 <= cc < size:
                    in_border = (0 <= r <= 6 and 0 <= c <= 6) and (
                        r in (0, 6) or c in (0, 6) or (2 <= r <= 4 and 2 <= c <= 4)
                    )
                    set_func(rr, cc, in_border)

    draw_finder(0, 0)
    draw_finder(0, size - 7)
    draw_finder(size - 7, 0)

    # Alignment patterns
    for r0 in align:
        for c0 in align:
            if is_func[r0][c0]:
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    val = max(abs(dr), abs(dc)) != 1
                    set_func(r0 + dr, c0 + dc, val)

    # Timing patterns
    for i in range(8, size - 8):
        if not is_func[6][i]:
            set_func(6, i, i % 2 == 0)
        if not is_func[i][6]:
            set_func(i, 6, i % 2 == 0)

    # Dark module
    set_func(size - 8, 8, True)

    # Reserve format info areas
    for i in range(9):
        if not is_func[8][i]:
            set_func(8, i, False)
        if not is_func[i][8]:
            set_func(i, 8, False)
    for i in range(8):
        set_func(8, size - 1 - i, False)
        set_func(size - 1 - i, 8, False)

    # Place data bits (zigzag upward/downward)
    bit_stream = []
    for cw in codewords:
        for b in range(7, -1, -1):
            bit_stream.append((cw >> b) & 1)

    bi = 0
    upward = True
    col = size - 1
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for r in rows:
            for dc in (0, -1):
                c = col + dc
                if not is_func[r][c]:
                    mat[r][c] = bool(bit_stream[bi]) if bi < len(bit_stream) else False
                    bi += 1
        upward = not upward
        col -= 2

    # Apply mask 0: (r + c) % 2 == 0
    mask = 0
    for r in range(size):
        for c in range(size):
            if not is_func[r][c] and (r + c) % 2 == 0:
                mat[r][c] = not mat[r][c]

    # Write format info bits (mask 0, ECC L)
    fmt = _format_bits(mask)
    for i in range(6):
        mat[8][i] = bool((fmt >> (14 - i)) & 1)
    mat[8][7] = bool((fmt >> 8) & 1)
    mat[8][8] = bool((fmt >> 7) & 1)
    mat[7][8] = bool((fmt >> 6) & 1)
    for i in range(6):
        mat[5 - i][8] = bool((fmt >> (5 - i)) & 1)

    for i in range(7):
        mat[size - 1 - i][8] = bool((fmt >> (14 - i)) & 1)
    for i in range(8):
        mat[8][size - 8 + i] = bool((fmt >> (7 - i)) & 1)

    return mat


def make_qr_svg(text: str, fg: str = "#0b1120", bg: str = "#ffffff", quiet: int = 4) -> str:
    mat = make_qr_matrix(text)
    size = len(mat)
    total = size + quiet * 2
    rects = []
    for r in range(size):
        for c in range(size):
            if mat[r][c]:
                rects.append(f'<rect x="{c + quiet}" y="{r + quiet}" width="1" height="1"/>')
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {total} {total}" '
        f'shape-rendering="crispEdges">'
        f'<rect width="{total}" height="{total}" fill="{bg}" rx="2"/>'
        f'<g fill="{fg}">{"".join(rects)}</g></svg>'
    )
