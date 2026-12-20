import zlib, struct, math

W = H = 192
BG = (15, 17, 21, 255)
FG = (255, 255, 255, 255)
R = 42  # 圆角

def in_round_rect(x, y):
    if R <= x <= W - R or R <= y <= H - R:
        return 0 <= x < W and 0 <= y < H
    cx = R if x < R else W - R
    cy = R if y < R else H - R
    return (x - cx) ** 2 + (y - cy) ** 2 <= R * R

# 播放三角形
cx, cy, s = W / 2 + 6, H / 2, 44
p1 = (cx - s * 0.62, cy - s)
p2 = (cx - s * 0.62, cy + s)
p3 = (cx + s * 0.86, cy)

def sign(p, a, b):
    return (p[0] - b[0]) * (a[1] - b[1]) - (a[0] - b[0]) * (p[1] - b[1])

def in_tri(x, y):
    p = (x, y)
    d1, d2, d3 = sign(p, p1, p2), sign(p, p2, p3), sign(p, p3, p1)
    neg = (d1 < 0) or (d2 < 0) or (d3 < 0)
    pos = (d1 > 0) or (d2 > 0) or (d3 > 0)
    return not (neg and pos)

rows = []
for y in range(H):
    row = bytearray([0])
    for x in range(W):
        if in_tri(x + 0.5, y + 0.5):
            row += bytes(FG)
        elif in_round_rect(x, y):
            row += bytes(BG)
        else:
            row += bytes((0, 0, 0, 0))
    rows.append(bytes(row))
raw = b"".join(rows)

def chunk(t, d):
    c = struct.pack(">I", len(d)) + t + d
    return c + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)

png = b"\x89PNG\r\n\x1a\n"
png += chunk(b"IHDR", struct.pack(">IIBBBBB", W, H, 8, 6, 0, 0, 0))
png += chunk(b"IDAT", zlib.compress(raw, 9))
png += chunk(b"IEND", b"")
open("/root/workspace/bili-android/app/res/mipmap-xxxhdpi/ic_launcher.png", "wb").write(png)
print("icon bytes:", len(png))
