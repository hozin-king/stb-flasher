import struct, zlib

def crc16(buf):
    crctab = []
    for i in range(256):
        crc = i
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8408 if (crc & 1) else (crc >> 1)
        crctab.append(crc)
    crc = 0xffff
    for b in buf:
        crc = crctab[(b ^ crc) & 0xff] ^ ((crc >> 8) & 0xff)
    return (~crc) & 0xffff

print("crc16('123456789') =", hex(crc16(b"123456789")))
print("crc16(b'') =", hex(crc16(b"")))

# ---------- synthetic Balong firmware ----------
# pheader 98 byte: magic(0) hdsize(4) hdversion(8) unlock[8](12) code(20)
# psize(24) date[16](28) time[16](44) version[32](60) crc u16(92) blocksize u32(94)
def build_partition(code, image, version):
    blocksize = 0x1000
    nblocks = (len(image) + blocksize - 1)//blocksize
    hdsize = 98 + nblocks*2
    hd = bytearray(98)
    struct.pack_into('<I', hd, 0, 0xa55aaa55)
    struct.pack_into('<I', hd, 4, hdsize)
    struct.pack_into('<I', hd, 8, 1)
    struct.pack_into('<I', hd, 20, code)
    struct.pack_into('<I', hd, 24, len(image))
    hd[28:44] = b"2026-12-08".ljust(16, b"\x00")
    hd[44:60] = b"12:00:00".ljust(16, b"\x00")
    hd[60:92] = version.encode().ljust(32, b"\x00")
    struct.pack_into('<I', hd, 94, blocksize)
    csum = bytearray()
    for i in range(nblocks):
        chunk = image[i*blocksize:(i+1)*blocksize]
        csum += struct.pack('<H', crc16(chunk))
    struct.pack_into('<H', hd, 92, 0)
    struct.pack_into('<H', hd, 92, crc16(bytes(hd)))
    out = bytes(hd) + bytes(csum) + image
    while len(out) % 4: out += b"\x00"
    return out

img1 = b"A"*100
part1 = build_partition(0x100000, img1, ":TEST:21.200.05.00.00")
raw2 = b"hello webui"*100
comp2 = zlib.compress(raw2)
part2 = build_partition(0x560000, comp2, ":TEST:21.200.05.00.00")
# Prefix 0x5c byte di offset 0 (byte 0 = dload_id), magic pertama di 0x60.
prefix = bytearray(0x60); prefix[0] = 1
open("/tmp/test-balong.bin","wb").write(bytes(prefix) + part1 + part2)
print("balong fixture:", 0x60 + len(part1) + len(part2), "bytes; part2 compressed:", len(comp2), "-> raw:", len(raw2))

# ---------- synthetic Aml image v1 ----------
# header 64 byte: crc u32, version u32, magic u32, size u64,
# item_align_size u32, item_num u32, reserve 36
items = []
items.append((0, 0, 0, 8, b"PARTITION", b"bootloader", 0))
verify_text = b"sha1sum " + b"a"*40
items.append((1, 0, 0, len(verify_text), b"VERIFY", b"bootloader", 1))
plat = b"Platform: 0x0811\nDDRLoad: 0x10000000\nDDRRun: 0x10000000\nControl0=0xc110419c:0xb1\nControl1=0xc1104174:0x5183\n"
items.append((2, 0, 0, len(plat), b"conf", b"platform", 0))
data_blobs = [b"12345678", verify_text, plat]
header_size = 64
item_size = 128
data_start = header_size + len(items)*item_size
off = data_start
out = bytearray()
head = struct.pack('<IIIQII', 0, 1, 0x27B51956, 0, 4, len(items)) + b"\x00"*36
assert len(head) == 64, len(head)
out += head
for idx,(iid, ftype, cur, size, main, sub, verify) in enumerate(items):
    info = struct.pack('<IIQQQ', iid, ftype, 0, off, size)
    info += main.ljust(32, b"\x00") + sub.ljust(32, b"\x00")
    info += struct.pack('<IHH', verify, 0, 0) + b"\x00"*24
    assert len(info) == 128
    out += info
    off += size
for blob in data_blobs:
    out += blob
open("/tmp/test-aml.img","wb").write(bytes(out))
print("aml fixture:", len(out), "bytes")
