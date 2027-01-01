"""Independently check a QuickShareInteropTest PNG, including files larger than 4 GiB."""

import argparse
import hashlib
import io
import struct
import sys
import zlib
from contextlib import nullcontext

SLICE = 1 << 20
PATTERN = bytes(range(256)) * 256
ZIP_LIMIT = 0xffffffff


def check(condition, message):
    if not condition:
        raise ValueError(message)


def read(source, length):
    data = source.read(length)
    check(len(data) == length, "truncated input")
    return data


def chunk(source):
    length, name = struct.unpack(">I4s", read(source, 8))
    check(length <= 8 * SLICE, "unexpected PNG chunk size")
    data = read(source, length)
    crc, = struct.unpack(">I", read(source, 4))
    check(crc == zlib.crc32(data, zlib.crc32(name)), "bad PNG CRC")
    return name, data


def record(data, kind, index):
    check(data[:5] == struct.pack(">BI", kind, index), "unexpected inMu record")
    return data[5:]


def metadata(source, sizes, preset):
    check(read(source, 8) == b"\x89PNG\r\n\x1a\n", "bad PNG signature")
    check(chunk(source)[0] == b"IHDR", "missing IHDR")
    digest = hashlib.sha256()
    for kind in (0, 1):
        name, data = chunk(source)
        check(name == b"inMu", "missing OpenINMU metadata")
        body = record(data, kind, 0)
        digest.update(body)
        if kind == 0:
            header = b"INMU114514" + struct.pack(">BBHH", 1, len(sizes) > 1, len(sizes), len(preset))
            check(body == header + preset, "wrong format, count or preset")
    manifest = io.BytesIO(body)
    entries = []
    for expected in sizes:
        for limit in (4096, 512):
            length, = struct.unpack(">H", read(manifest, 2))
            check(0 < length <= limit, "invalid metadata string")
            read(manifest, length).decode("utf-8")
        size, sha, crc = struct.unpack(">Q32sI", read(manifest, 44))
        check(size == expected, "wrong fixture size or order")
        entries.append((size, sha, crc))
    check(not manifest.read(1), "extra metadata")
    return entries, digest


def slices(source, digest):
    sequence = total = image = 0
    idat = False
    while True:
        name, data = chunk(source)
        if name != b"inMu":
            check(not sequence and name != b"IEND", "missing or interrupted payload")
            idat |= name == b"IDAT"
            image += len(data) + 12
            check(image <= 8 * SLICE, "unexpected image size")
            continue
        check(idat, "missing IDAT")
        if data[:1] == b"\x03":
            footer = record(data, 3, sequence)
            check(footer == struct.pack(">Q", total) + digest.digest(), "wrong payload digest")
            check(chunk(source) == (b"IEND", b"") and not source.read(1), "bad PNG end")
            return
        block = record(data, 2, sequence)
        check(total % SLICE == 0 and 0 < len(block) <= SLICE, "bad payload slice")
        sequence += 1
        total += len(block)
        digest.update(block)
        yield block


def check_directory(data, offsets, start, entries):
    """Validate only the directory of the numbered, uncompressed test bundle."""
    count = len(entries)
    check(len(data) <= count * 256 + 256, "oversized ZIP directory")
    directory = io.BytesIO(data)
    for index, (size, _, crc) in enumerate(entries):
        position = offsets[index]
        fields = struct.unpack("<4s6H3I5H2I", read(directory, 46))
        check(fields[0] == b"PK\x01\x02" and fields[4] == 0, "bad ZIP record")
        length = min(size, ZIP_LIMIT)
        check(fields[7:10] == (crc, length, length), "mismatched directory entry")
        check(fields[12:14] == (0, 0) and fields[-1] == min(position, ZIP_LIMIT), "bad ZIP offset")
        check(read(directory, fields[10]) == str(index).encode(), "bad directory name")
        extra = read(directory, fields[11])
        large = b"".join(struct.pack("<Q", n) for n in (size, size, position) if n >= ZIP_LIMIT)
        if large:
            check(extra.startswith(struct.pack("<HH", 1, len(large)) + large), "bad ZIP64 record")
    length = directory.tell()
    if start >= ZIP_LIMIT:
        end = struct.unpack("<4sQ2H2I4Q", read(directory, 56))
        check(end[:2] == (b"PK\x06\x06", 44) and end[4:] == (0, 0, count, count, length, start),
              "bad ZIP64 end")
        check(read(directory, 20) == struct.pack("<4sIQI", b"PK\x06\x07", 0, start + length, 1),
              "bad ZIP64 locator")
    expected = struct.pack("<4s4H2IH", b"PK\x05\x06", 0, 0, count, count, length, min(start, ZIP_LIMIT), 0)
    check(directory.read() == expected, "bad ZIP end")


def verify(source, sizes, preset):
    check(1 <= len(sizes) <= 256 and all(n >= 0 for n in sizes), "invalid sizes")
    entries, digest = metadata(source, sizes, preset)
    blocks = slices(source, digest)
    tail = memoryview(b"")

    def take(count):
        nonlocal tail
        if len(tail) < count:
            block = next(blocks, b"")
            check(len(tail) + len(block) >= count, "truncated payload")
            tail = memoryview(bytes(tail) + block if tail else block)
        data, tail = tail[:count], tail[count:]
        return data

    offsets = []
    position = 0
    for index, (size, sha, crc) in enumerate(entries):
        if len(entries) > 1:
            # Only the numbered STORED local records emitted by the Android test.
            fields = struct.unpack("<4s5H3I2H", take(30))
            check(fields[0] == b"PK\x03\x04" and fields[3] == 0, "expected STORED entry")
            check(fields[6] == crc and fields[9] + fields[10] <= 256, "bad ZIP header")
            check(take(fields[9]) == str(index).encode(), "bad ZIP name")
            extra = take(fields[10])
            offsets.append(position)
            position += 30 + fields[9] + fields[10] + size
            length = min(ZIP_LIMIT, size)
            check(fields[7:9] == (length, length), "bad ZIP lengths")
            if size >= ZIP_LIMIT:
                check(extra[:20] == struct.pack("<HHQQ", 1, 16, size, size), "bad ZIP64 sizes")
        content = hashlib.sha256()
        checksum = 0
        for offset in range(0, size, len(PATTERN)):
            data = take(min(len(PATTERN), size - offset))
            check(data == PATTERN[:len(data)], f"incorrect bytes in file {index} at {offset}")
            content.update(data)
            checksum = zlib.crc32(data, checksum)
        check(content.digest() == sha and checksum == crc, f"bad digest for file {index}")

    # Finish the generator to check every CRC, the inMu footer and IEND.
    directory = bytearray(tail)
    for block in blocks:
        directory.extend(block)
        check(len(directory) <= len(entries) * 256 + 256, "oversized ZIP directory")
    if len(entries) == 1:
        check(not directory, "extra data")
    else:
        check_directory(directory, offsets, position, entries)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("png", help="received PNG path, or - for binary stdin")
    parser.add_argument("sizes", nargs="+", type=int, help="original file sizes in bytes, in order")
    parser.add_argument("--preset", default="mur", help="preset ID (default mur)")
    args = parser.parse_args()
    try:
        with nullcontext(sys.stdin.buffer) if args.png == "-" else open(args.png, "rb") as stream:
            verify(stream, args.sizes, args.preset.encode("ascii"))
    except (ValueError, OSError, struct.error) as error:
        sys.exit(f"Check failed: {error}")
    print(f"OK: {len(args.sizes)} files, {sum(args.sizes)} bytes, PNG CRC, SHA-256 and byte comparison")
