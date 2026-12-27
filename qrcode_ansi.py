"""纯 Python 标准库 QR Code 生成与终端渲染模块（ISO/IEC 18004, Byte 模式, ECC Level L）。

支持 Version 1 到 10（最大 271 字节），足以容纳局域网 URL 与随机令牌。
"""

from __future__ import annotations

# Version 1..10 (ECC Level L):
# (total_data_codewords, ec_codewords_per_block, group1_blocks, group1_data_cw, group2_blocks, group2_data_cw)
_VERSION_TABLE: dict[int, tuple[int, int, int, int, int, int]] = {
    1: (19, 7, 1, 19, 0, 0),
    2: (34, 10, 1, 34, 0, 0),
    3: (55, 15, 1, 55, 0, 0),
    4: (80, 20, 1, 80, 0, 0),
    5: (108, 26, 1, 108, 0, 0),
    6: (136, 18, 2, 68, 0, 0),
    7: (156, 20, 2, 78, 0, 0),
    8: (194, 24, 2, 97, 0, 0),
    9: (232, 30, 2, 116, 0, 0),
    10: (274, 18, 2, 68, 2, 69),
}

# Alignment pattern center coordinates for Version 2..10
_ALIGNMENT_COORDS: dict[int, list[int]] = {
    1: [],
    2: [6, 18],
    3: [6, 22],
    4: [6, 26],
    5: [6, 30],
    6: [6, 34],
    7: [6, 22, 38],
    8: [6, 24, 42],
    9: [6, 26, 46],
    10: [6, 28, 50],
}

# Precomputed GF(256) exp/log tables with primitive polynomial 0x11D
_GF_EXP = [0] * 512
_GF_LOG = [0] * 256
_x = 1
for _i in range(255):
    _GF_EXP[_i] = _x
    _GF_LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_generator_poly(degree: int) -> list[int]:
    poly = [1]
    for i in range(degree):
        next_poly = [0] * (len(poly) + 1)
        factor = _GF_EXP[i]
        for j, coef in enumerate(poly):
            next_poly[j] ^= coef
            next_poly[j + 1] ^= _gf_mul(coef, factor)
        poly = next_poly
    return poly


def _rs_encode(data: list[int], ec_len: int) -> list[int]:
    gen = _rs_generator_poly(ec_len)
    res = list(data) + [0] * ec_len
    for i in range(len(data)):
        coef = res[i]
        if coef != 0:
            for j in range(1, len(gen)):
                res[i + j] ^= _gf_mul(gen[j], coef)
    return res[len(data) :]


def _select_version(byte_len: int) -> int:
    for version in range(1, 11):
        total_data_cw = _VERSION_TABLE[version][0]
        count_bits = 8 if version <= 9 else 16
        # 4-bit mode indicator + count_bits + payload bits
        needed_bits = 4 + count_bits + byte_len * 8
        if needed_bits <= total_data_cw * 8:
            return version
    raise ValueError(f"数据长度 {byte_len} 字节超出 QR Version 10 (L) 上限")


def _encode_data_codewords(payload: bytes, version: int) -> list[int]:
    total_data_cw = _VERSION_TABLE[version][0]
    total_bits = total_data_cw * 8
    count_bits = 8 if version <= 9 else 16

    bits: list[int] = []

    def append_bits(val: int, length: int) -> None:
        for shift in range(length - 1, -1, -1):
            bits.append((val >> shift) & 1)

    # Byte mode = 0100
    append_bits(0b0100, 4)
    append_bits(len(payload), count_bits)
    for b in payload:
        append_bits(b, 8)

    # Terminator (up to 4 zero bits)
    term_len = min(4, total_bits - len(bits))
    append_bits(0, term_len)

    # Pad to byte boundary
    while len(bits) % 8 != 0:
        bits.append(0)

    codewords = [
        int("".join(str(b) for b in bits[i : i + 8]), 2)
        for i in range(0, len(bits), 8)
    ]

    pad_bytes = (0xEC, 0x11)
    pad_idx = 0
    while len(codewords) < total_data_cw:
        codewords.append(pad_bytes[pad_idx % 2])
        pad_idx += 1

    return codewords


def _interleave_blocks(data_cw: list[int], version: int) -> list[int]:
    _, ec_len, g1_blocks, g1_cw, g2_blocks, g2_cw = _VERSION_TABLE[version]
    data_blocks: list[list[int]] = []
    ec_blocks: list[list[int]] = []
    pos = 0
    for _ in range(g1_blocks):
        block = data_cw[pos : pos + g1_cw]
        pos += g1_cw
        data_blocks.append(block)
        ec_blocks.append(_rs_encode(block, ec_len))
    for _ in range(g2_blocks):
        block = data_cw[pos : pos + g2_cw]
        pos += g2_cw
        data_blocks.append(block)
        ec_blocks.append(_rs_encode(block, ec_len))

    result: list[int] = []
    max_data_len = max(len(b) for b in data_blocks)
    for i in range(max_data_len):
        for block in data_blocks:
            if i < len(block):
                result.append(block[i])
    for i in range(ec_len):
        for ec in ec_blocks:
            result.append(ec[i])
    return result


def _format_bits(mask: int) -> int:
    # ECC Level L = 01
    data = (0b01 << 3) | mask
    rem = data << 10
    poly = 0b10100110111
    for shift in range(4, -1, -1):
        if rem & (1 << (shift + 10)):
            rem ^= poly << shift
    return ((data << 10) | rem) ^ 0b101010000010010


def _version_bits(version: int) -> int:
    rem = version << 12
    poly = 0b1111100100101
    for shift in range(5, -1, -1):
        if rem & (1 << (shift + 12)):
            rem ^= poly << shift
    return (version << 12) | rem


def _build_base_matrix(version: int) -> tuple[list[list[int | None]], list[list[bool]]]:
    size = 17 + 4 * version
    matrix: list[list[int | None]] = [[None] * size for _ in range(size)]
    is_func: list[list[bool]] = [[False] * size for _ in range(size)]

    def set_func(r: int, c: int, val: int) -> None:
        if 0 <= r < size and 0 <= c < size:
            matrix[r][c] = val
            is_func[r][c] = True

    # Finder patterns + separators
    for top, left in ((0, 0), (0, size - 7), (size - 7, 0)):
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                r, c = top + dr, left + dc
                if 0 <= r < size and 0 <= c < size:
                    in_outer = 0 <= dr <= 6 and 0 <= dc <= 6
                    on_border = dr in (0, 6) or dc in (0, 6)
                    in_center = 2 <= dr <= 4 and 2 <= dc <= 4
                    val = 1 if (in_outer and (on_border or in_center)) else 0
                    set_func(r, c, val)

    # Timing patterns
    for i in range(8, size - 8):
        bit = 1 if i % 2 == 0 else 0
        set_func(6, i, bit)
        set_func(i, 6, bit)

    # Alignment patterns
    coords = _ALIGNMENT_COORDS[version]
    for r in coords:
        for c in coords:
            if is_func[r][c]:
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    val = 1 if (max(abs(dr), abs(dc)) in (0, 2)) else 0
                    set_func(r + dr, c + dc, val)

    # Dark module
    set_func(4 * version + 9, 8, 1)

    # Reserve format info areas
    for i in range(9):
        if i != 6:
            set_func(8, i, 0)
            set_func(i, 8, 0)
    for i in range(8):
        set_func(8, size - 1 - i, 0)
        set_func(size - 1 - i, 8, 0)

    # Version info for Version >= 7
    if version >= 7:
        vbits = _version_bits(version)
        for i in range(18):
            bit = (vbits >> i) & 1
            r = i // 3
            c = size - 11 + (i % 3)
            set_func(r, c, bit)
            set_func(c, r, bit)

    return matrix, is_func


def _place_data(
    matrix: list[list[int | None]],
    is_func: list[list[bool]],
    codewords: list[int],
) -> None:
    size = len(matrix)
    bits: list[int] = []
    for cw in codewords:
        for shift in range(7, -1, -1):
            bits.append((cw >> shift) & 1)

    bit_idx = 0
    col = size - 1
    upward = True
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for row in rows:
            for dc in (0, -1):
                c = col + dc
                if not is_func[row][c]:
                    matrix[row][c] = bits[bit_idx] if bit_idx < len(bits) else 0
                    bit_idx += 1
        col -= 2
        upward = not upward


def _mask_condition(mask: int, r: int, c: int) -> bool:
    if mask == 0:
        return (r + c) % 2 == 0
    if mask == 1:
        return r % 2 == 0
    if mask == 2:
        return c % 3 == 0
    if mask == 3:
        return (r + c) % 3 == 0
    if mask == 4:
        return ((r // 2) + (c // 3)) % 2 == 0
    if mask == 5:
        return ((r * c) % 2) + ((r * c) % 3) == 0
    if mask == 6:
        return (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
    return (((r + c) % 2) + ((r * c) % 3)) % 2 == 0


def _apply_format(matrix: list[list[int]], mask: int) -> None:
    size = len(matrix)
    fbits = _format_bits(mask)
    # 0..14 from LSB to MSB
    coords1 = [
        (8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8),
        (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8),
    ]
    coords2 = [
        (size - 1, 8), (size - 2, 8), (size - 3, 8), (size - 4, 8),
        (size - 5, 8), (size - 6, 8), (size - 7, 8),
        (8, size - 8), (8, size - 7), (8, size - 6), (8, size - 5),
        (8, size - 4), (8, size - 3), (8, size - 2), (8, size - 1),
    ]
    for i in range(15):
        bit = (fbits >> (14 - i)) & 1
        r1, c1 = coords1[i]
        r2, c2 = coords2[i]
        matrix[r1][c1] = bit
        matrix[r2][c2] = bit


def _penalty(matrix: list[list[int]]) -> int:
    size = len(matrix)
    score = 0

    # Rule 1: adjacent same-color runs >= 5
    for r in range(size):
        run_color = matrix[r][0]
        run_len = 1
        for c in range(1, size):
            if matrix[r][c] == run_color:
                run_len += 1
            else:
                if run_len >= 5:
                    score += 3 + (run_len - 5)
                run_color = matrix[r][c]
                run_len = 1
        if run_len >= 5:
            score += 3 + (run_len - 5)

    for c in range(size):
        run_color = matrix[0][c]
        run_len = 1
        for r in range(1, size):
            if matrix[r][c] == run_color:
                run_len += 1
            else:
                if run_len >= 5:
                    score += 3 + (run_len - 5)
                run_color = matrix[r][c]
                run_len = 1
        if run_len >= 5:
            score += 3 + (run_len - 5)

    # Rule 2: 2x2 blocks
    for r in range(size - 1):
        for c in range(size - 1):
            v = matrix[r][c]
            if v == matrix[r][c + 1] == matrix[r + 1][c] == matrix[r + 1][c + 1]:
                score += 3

    # Rule 3: finder-like patterns
    pat1 = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0]
    pat2 = [0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1]
    for r in range(size):
        row = matrix[r]
        for c in range(size - 10):
            seg = row[c : c + 11]
            if seg == pat1 or seg == pat2:
                score += 40
    for c in range(size):
        col = [matrix[r][c] for r in range(size)]
        for r in range(size - 10):
            seg = col[r : r + 11]
            if seg == pat1 or seg == pat2:
                score += 40

    # Rule 4: dark ratio balance
    dark = sum(sum(row) for row in matrix)
    total = size * size
    pct = (dark * 100) / total
    diff = abs(pct - 50)
    score += int(diff // 5) * 10

    return score


def make_qr_matrix(text: str) -> list[list[int]]:
    """生成 QR Code 二维矩阵（1=黑模块，0=白模块）。"""
    payload = text.encode("utf-8")
    version = _select_version(len(payload))
    data_cw = _encode_data_codewords(payload, version)
    final_cw = _interleave_blocks(data_cw, version)

    base, is_func = _build_base_matrix(version)
    _place_data(base, is_func, final_cw)

    size = len(base)
    best_matrix: list[list[int]] | None = None
    best_score = 10**9

    for mask in range(8):
        cand: list[list[int]] = [[0] * size for _ in range(size)]
        for r in range(size):
            for c in range(size):
                val = base[r][c] or 0
                if not is_func[r][c] and _mask_condition(mask, r, c):
                    val ^= 1
                cand[r][c] = val
        _apply_format(cand, mask)
        sc = _penalty(cand)
        if sc < best_score:
            best_score = sc
            best_matrix = cand

    assert best_matrix is not None
    return best_matrix


def render_qr_terminal(text: str, border: int = 2, invert: bool = True) -> str:
    """将 QR Code 渲染为紧凑的终端 Unicode 半高方块字符串。

    invert=True 时白模块用亮色方块、黑模块留空，适配深色终端背景；
    浅色终端可传 invert=False。
    """
    matrix = make_qr_matrix(text)
    size = len(matrix)
    full_size = size + border * 2
    padded = [[0] * full_size for _ in range(full_size)]
    for r in range(size):
        for c in range(size):
            padded[r + border][c + border] = matrix[r][c]

    lines: list[str] = []
    for r in range(0, full_size, 2):
        row_chars: list[str] = []
        for c in range(full_size):
            top = padded[r][c]
            bottom = padded[r + 1][c] if r + 1 < full_size else 0
            if invert:
                top = 1 - top
                bottom = 1 - bottom
            if top and bottom:
                row_chars.append("█")
            elif top and not bottom:
                row_chars.append("▀")
            elif not top and bottom:
                row_chars.append("▄")
            else:
                row_chars.append(" ")
        lines.append("".join(row_chars))
    return "\n".join(lines)
