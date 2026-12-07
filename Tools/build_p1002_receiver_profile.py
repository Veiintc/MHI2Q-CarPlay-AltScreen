#!/usr/bin/env python3
"""Resolve the reviewed stock210 receiver fingerprints in the captured P1002 library."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct


P1002_SHA256 = 'ea2c64202f41fe8ad1fbd3cdf9b3ce2b7a2889a333d5e9b49b1b3aaf83be3950'
REFERENCE_COMMIT = '36d1ec23d9c1574d7c57fb1dc2e2ca170882a4ec'
REFERENCE_SHA256 = '2d841620838516d0e7b27825ba47ba070dfb4a7392580fce41a45bfab5541197'
PUBLIC_ANCHORS = {
    0x6c324: 'HTTPServerCreate',
    0x25278: 'AirPlayReceiverSessionStart',
}


def pinned_bytes(path, expected_digest):
    data = path.read_bytes()
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected_digest:
        raise ValueError(f'{path}: expected SHA-256 {expected_digest}, found {actual}')
    return data


class ArmLibrary:
    """Read native ARM32 load segments, symbols, and import entries."""

    def __init__(self, data, elf_type=3):
        self.data = data
        if data[:6] != b'\x7fELF\x01\x01' or struct.unpack_from('<HH', data, 16) != (elf_type, 40):
            raise ValueError('ELF class, byte order, ARM machine, or file type does not match')
        program_offset, section_offset = struct.unpack_from('<II', data, 28)
        prog_size, prog_count, sec_size, sec_count, string_index = struct.unpack_from('<HHHHH', data, 42)
        programs = [struct.unpack_from('<8I', data, program_offset + index * prog_size)
                    for index in range(prog_count)]
        self.loads = [header for header in programs if header[0] == 1]
        self.base = min(header[2] for header in self.loads)
        self.sections = [struct.unpack_from('<10I', data, section_offset + index * sec_size)
                         for index in range(sec_count)]
        self.section_names = {}
        if string_index and self.sections:
            strings = self.sections[string_index][4]
            self.section_names = {self.cstring(strings + row[0]): row for row in self.sections}

    def cstring(self, start):
        return self.data[start:self.data.index(b'\0', start)].decode('ascii')

    def executable_matches(self, code):
        matches = []
        for _, offset, address, _, length, _, flags, _ in self.loads:
            if not flags & 1:
                continue
            start = offset
            while (match := self.data.find(code, start, offset + length)) != -1:
                relative = address + match - offset - self.base
                if relative % 4 == 0:
                    matches.append(relative)
                start = match + 1
        return sorted(set(matches))

    def executable_words(self, relative, count):
        address = self.base + relative
        size = count * 4
        for _, offset, start, _, length, _, flags, _ in self.loads:
            if flags & 1 and start <= address and address + size <= start + length:
                return struct.unpack_from(f'<{count}I', self.data, offset + address - start)
        raise ValueError(f'Code range {relative:#x}+{size:#x} is outside executable data')

    def symbol_name(self, symbol_table, name):
        start = self.sections[symbol_table[6]][4] + name
        return self.cstring(start)

    def exported_symbol(self, target):
        matches = set()
        for table in self.sections:
            if table[1] != 11:  # SHT_DYNSYM
                continue
            offset, size, entry_size = table[4], table[5], table[9]
            for position in range(offset, offset + size, entry_size):
                name, value, _, info, _, section = struct.unpack_from('<IIIBBH', self.data, position)
                if not name or not section or info & 0xf != 2:  # STT_FUNC
                    continue
                if self.symbol_name(table, name) == target:
                    matches.add(value - self.base)
        if len(matches) != 1:
            raise ValueError(f'Expected one defined ELF export for {target}, found {len(matches)}')
        return next(iter(matches))

    def plt_import(self, relative):
        """Resolve a standard ARM PLT entry through its JUMP_SLOT relocation."""
        add_pc, add_ip, load_pc = self.executable_words(relative, 3)
        masks = tuple(word & 0xfffff000 for word in (add_pc, add_ip, load_pc))
        if masks != (0xe28fc000, 0xe28cc000, 0xe5bcf000):
            return None
        address = (self.base + relative + 8 + arm_immediate(add_pc)
                   + arm_immediate(add_ip) + (load_pc & 0xfff))
        for table in self.sections:
            if table[1] != 9:  # SHT_REL
                continue
            symbol_table = self.sections[table[6]]
            for offset in range(table[4], table[4] + table[5], table[9]):
                target, info = struct.unpack_from('<II', self.data, offset)
                if target == address and info & 0xff == 22:  # R_ARM_JUMP_SLOT
                    symbol = symbol_table[4] + (info >> 8) * symbol_table[9]
                    name, = struct.unpack_from('<I', self.data, symbol)
                    return self.symbol_name(symbol_table, name)
        return None

    def arm_plt_imports(self):
        """Enumerate the reviewed ARM PLT layout without assuming relocation order."""
        plt = self.section_names['.plt']
        relocations = self.section_names['.rel.plt']
        count, remainder = divmod(relocations[5], relocations[9])
        header_size = plt[5] - 12 * count
        if remainder or header_size != 20:
            raise ValueError('Expected the ARM PLT header and 12-byte import entries')
        first = plt[3] - self.base + header_size
        for relative in range(first, first + 12 * count, 12):
            name = self.plt_import(relative)
            if name is None:
                raise ValueError(f'Unresolved ARM PLT entry at relative address {relative:#x}')
            yield name, relative


def arm_immediate(word):
    immediate = word & 0xff
    rotate = ((word >> 8) & 0xf) * 2
    return ((immediate >> rotate) | (immediate << (32 - rotate))) & 0xffffffff


def arm_link_target(relative, word):
    if word >> 24 != 0xeb:
        raise ValueError(f'Expected ARM branch with link at {relative:#x}')
    displacement = (word & 0xffffff) << 2
    if displacement & 0x2000000:
        displacement -= 0x4000000
    return relative + 8 + displacement


def require_words(library, relative, expected, failure):
    if any(library.executable_words(relative + off, 1)[0] != word for off, word in expected.items()):
        raise ValueError(failure)


def require_import_call(library, relative, expected):
    branch, = library.executable_words(relative, 1)
    if library.plt_import(arm_link_target(relative, branch)) != expected:
        raise ValueError(f'Expected {expected} at receiver call {relative:#x}')


def verify_delegate_installation(library, selected):
    """Resolve the actual stock delegate passed to HTTPServerCreate from its PIC literals."""
    caller = 0x2e94c
    instructions = {
        0x04: 0xe59f41dc, 0x10: 0xe08f4004,  # r4 = PIC data base
        0xf0: 0xe28d100c,                    # r1 = address of the stack delegate
        0xf8: 0xe59fe108, 0xfc: 0xe59f2108, 0x100: 0xe59fc108,
        0x104: 0xe084e00e, 0x10c: 0xe0842002, 0x114: 0xe084c00c,
        0x140: 0xe58de024, 0x144: 0xe58dc028, 0x148: 0xe58d2030,
    }
    require_words(library, caller, instructions, 'P1002 HTTP delegate initialization changed')

    def literal(offset):
        relative = caller + offset
        word, = library.executable_words(relative, 1)
        value, = library.executable_words(relative + 8 + (word & 0xfff), 1)
        return value

    pic_base = library.base + caller + 0x10 + 8 + literal(0x04)
    delegates = {slot: ((pic_base + literal(offset)) & 0xffffffff) - library.base
                 for slot, offset in ((6, 0xf8), (7, 0x100), (9, 0xfc))}
    require_import_call(library, caller + 0x14c, 'HTTPServerCreate')
    if delegates[7] != selected[0x2ebc4] or delegates[9] != selected[0x302e0]:
        raise ValueError('P1002 installed delegate does not match finalizer and request fingerprints')
    library.executable_words(delegates[6], 1)
    return {'initialize_slot': 6, 'initialize_rva': delegates[6],
            'finalize_slot': 7, 'finalize_rva': delegates[7],
            'request_slot': 9, 'request_rva': delegates[9]}


def verify_connection_layout(library):
    connection = library.exported_symbol('HTTPConnectionCreate')
    require_words(library, connection, {0x98: 0xe28400c4, 0xa8: 0xe28400c8},
                  'P1002 request/response pointer slots changed')
    for offset in (0x9c, 0xac):
        require_import_call(library, connection + offset, 'HTTPMessageCreate')

    start = library.exported_symbol('HTTPConnectionStart')
    require_words(library, start, {0x28: 0xe5940038}, 'P1002 connection descriptor field changed')
    require_import_call(library, start + 0x30, 'SocketSetNonBlocking')
    return {'socket_descriptor': 56, 'request_message': 196, 'response_message': 200}


def verify_http_message(library):
    read_message = library.exported_symbol('HTTPMessageReadMessage')
    reader_accesses = {
        0x04: 0xe3026098, 0x10: 0xe7d13006,    # Header-read flag, byte access at 0x2098.
        0x1c: 0xe3026018, 0x20: 0xe7943006,    # Bytes carried beyond the header.
        0x2c: 0xe302209c, 0x3c: 0xe7941002,    # Body pointer.
        0x30: 0xe2843d82, 0x38: 0xe2833028,    # Address of the body offset passed to the reader.
        0x40: 0xe30220a0, 0x44: 0xe7942002,    # Body length.
        0x50: 0xe2811010,                      # Embedded HTTP header passed to the stock parser.
        0x64: 0xe3022088, 0x6c: 0xe7941002,    # Low word of Content-Length.
        0x60: 0xe2843d82, 0x68: 0xe2833008, 0x74: 0xe5933004,  # High word.
        0x80: 0xe30230a4, 0x84: 0xe7943003,    # Body limit before allocation.
        0xb4: 0xe3028014, 0xc0: 0xe7941008,    # Extra-data source passed to memmove.
        0xd8: 0xe30230a8, 0xfc: 0xe7847003,    # Body offset updated after the copy.
    }
    require_words(library, read_message, reader_accesses, 'P1002 HTTP reader object layout changed')
    require_import_call(library, read_message + 0x54, 'SocketReadHTTPHeader')
    require_import_call(library, read_message + 0x94, 'HTTPMessageSetBodyLength')

    read_header = library.exported_symbol('SocketReadHTTPHeader')
    require_words(library, read_header, {0x00: 0xe3a03a02, 0x10: 0xe7916003,
                                        0xfc: 0xe3a03a02, 0x108: 0xe78a2003},
                  'P1002 embedded header length field changed')

    parse_header = library.exported_symbol('HTTPHeader_Parse')
    require_words(library, parse_header, {
        0x0c: 0xe1a04000, 0x40: 0xe284aa02, 0x4c: 0xe28aa01c,  # URL result starts at header+0x201c.
        0x16c: 0xe302200c, 0x17c: 0xe7844002,  # Method pointer.
        0x174: 0xe0641003, 0x180: 0xe3022010, 0x184: 0xe7841002,  # Method length.
        0x1e8: 0xe1a0200a,                    # URL result structure passed in r2.
    }, 'P1002 HTTP method or URL result layout changed')
    require_import_call(library, parse_header + 0x1f4, 'URLParseComponents')
    url_parser = library.exported_symbol('URLParseComponents')
    require_words(library, url_parser, {0x150: 0xe582b024, 0x174: 0xe5824020},
                  'P1002 URL path output fields changed')
    return {'header': 16, 'header_length': 8208, 'extra_pointer': 8212, 'extra_length': 8216,
            'method_pointer': 8220, 'method_length': 8224, 'path_pointer': 8268, 'path_length': 8272,
            'content_length': 8328, 'header_read_flag': 8344, 'body_pointer': 8348,
            'body_length': 8352, 'body_limit': 8356, 'body_offset': 8360}


def verify_media_layout(library, selected):
    setup = selected[0x272b8]  # AirPlayReceiverSessionSetup
    require_words(library, setup, {
        0x154: 0xe3013414, 0x158: 0xe7980003,  # Load the screen object before its setup callback.
        0x1fc: 0xe288ee2d, 0x204: 0xe2881eb5,  # Main and alternate contexts.
        0x218: 0xe58de058, 0x22c: 0xe58d1054,
        0x35c: 0xe3500064, 0x360: 0x0a00000e, 0x3a8: 0xe59d4058,  # Stream 100.
        0x364: 0xe3500065, 0x368: 0x0a0000e1, 0x6fc: 0xe59d4054,  # Stream 101.
        0x47c: 0xe5843640, 0x49c: 0xe5842640,  # Format bytes per frame, including fallback calculation.
        0x55c: 0xe2840020, 0x564: 0xe5942640,  # Same context's jitter object and frame width.
    }, 'P1002 screen slot or audio setup layout changed')
    require_import_call(library, setup + 0x15c, 'AirPlayReceiverSessionScreen_SetClientModelCode')
    require_import_call(library, setup + 0x568, 'RTPJitterBufferInit')

    screen_security = selected[0x2a9d8]
    require_words(library, screen_security, {
        0x04: 0xe5d031e4, 0x1c: 0x028050c8, 0x24: 0xe1a00005, 0x34: 0x05c631e4,
    }, 'P1002 screen AES context layout changed')
    require_import_call(library, screen_security + 0x28, 'AES_CTR_Init')

    screen = selected[0x2b154]
    require_words(library, screen, {
        0x08: 0xe1a06000, 0x10: 0xe58d1030, 0x14: 0xe2864048, 0x2c: 0xe58d403c,
        0x2d8: 0xe3a01080, 0x2dc: 0xe59d0030, 0x2ec: 0xe1a02001,
        0x2f0: 0xe590c014, 0x2f4: 0xe59d303c, 0x2f8: 0xe12fff3c,
    }, 'P1002 screen frame header or NetSocket read callback changed')

    audio = selected[0x261c4]
    require_words(library, audio, {
        0x1c: 0xe58d003c, 0x140: 0xe59dc03c, 0x150: 0xe28cc020, # Same context's embedded jitter buffer.
        0x168: 0xe58dc038, 0x238: 0xe59d0038,
        0x250: 0xe59d203c, 0x25c: 0xe5920010, 0x264: 0xe3a02d17,  # Context fd and 1472-byte receive limit.
    }, 'P1002 audio worker buffer or UDP socket layout changed')
    require_import_call(library, audio + 0x244, 'RTPJitterBufferGetFreeNode')
    require_import_call(library, audio + 0x280, 'SocketRecvFrom')

    session = selected[0x25278]
    require_words(library, session, {0x188: 0xe30133d4, 0x190: 0xe79ab003},
                  'P1002 receiver session timing slot changed')
    return {
        'session': {'main_audio_context': 720, 'alternate_audio_context': 2896,
                    'screen_pointer': 5140, 'timing_slot': 5076},
        'screen': {'header_offset': 72, 'header_length': 128, 'aes_context': 200, 'aes_valid': 484},
        'net_socket': {'read_callback': 20},
        'audio': {'socket_descriptor': 16, 'jitter_buffer': 32, 'bytes_per_frame': 1600,
                  'udp_receive_limit': 1472},
    }


def verify_object_layout(library, anchors):
    server = anchors[0x6c324]
    # HTTPServerCreate copies the delegate in 4+4+3 words. Three unrelated
    # instructions between the transfers are deliberately outside the check.
    moves = {
        0x58: 0xe8b4000f, 0x5c: 0xe285c040, 0x64: 0xe8ac000f,
        0x6c: 0xe8b4000f, 0x70: 0xe8ac000f, 0x74: 0xe8940007, 0x78: 0xe88c0007,
    }
    require_words(library, server, moves, 'P1002 HTTP server delegate copy does not match the reviewed layout')

    session = anchors[0x25278]
    matches = []
    words = library.executable_words(session, 240)
    for index, (add, _, branch) in enumerate(zip(words, words[1:], words[2:])):
        # The ABI puts the address of the session-owned client slot in r0.
        if add & 0xfffff000 != 0xe28a0000 or arm_immediate(add) != 704 or branch >> 24 != 0xeb:
            continue
        target = arm_link_target(session + (index + 2) * 4, branch)
        if library.plt_import(target) == 'HTTPClientCreateWithSocket':
            matches.append(index)
    if len(matches) != 1:
        raise ValueError('Could not verify one P1002 session client creation at the expected slot')
    return {'http_server_delegate_offset': 64, 'http_server_delegate_words': 11,
            'session_http_client_slot': 704, 'session_client_import': 'HTTPClientCreateWithSocket'}


def reference_probes(header):
    probes = {}
    for address, octets in re.findall(rb'{\s*(0x[0-9a-f]+)\s*,\s*{([^}]+)}\s*}', header, re.I):
        offset = int(address, 16)
        sequence = bytes(int(word.strip(), 16) for word in octets.split(b',') if word.strip())
        if offset in probes or len(sequence) != 16:
            raise ValueError('Duplicate or invalid reference probe')
        probes[offset] = sequence
    if len(probes) != 23 or not PUBLIC_ANCHORS.keys() <= probes.keys():
        raise ValueError('Expected the pinned stock210 reference probes and public anchors')
    return probes


def select_probe_locations(matches, anchors):
    """Only resolve repeated byte sequences when a neighboring unique probe supports the shift."""
    attributable = {offset: hits[0] for offset, hits in matches.items() if len(hits) == 1}
    for offset, address in anchors.items():
        if address not in matches[offset]:
            raise ValueError('Public symbol disagrees with the executable fingerprint')
        attributable[offset] = address
    locations = sorted(attributable.items())
    selected = dict(attributable)
    for offset, hits in sorted(matches.items()):
        if offset in selected:
            continue
        lower = next(((ref, val) for ref, val in reversed(locations) if ref < offset), None)
        upper = next(((ref, val) for ref, val in locations if ref > offset), None)
        if not lower or not upper:
            raise ValueError(f'Unbracketed receiver probe at reference offset {offset:#x}')
        local_deltas = {val - ref for ref, val in (lower, upper)}
        supported = [hit for hit in hits if lower[1] < hit < upper[1] and hit - offset in local_deltas]
        if len(supported) != 1:
            raise ValueError(f'No unique neighboring relocation for probe at {offset:#x}')
        selected[offset] = supported[0]
    ordered = [selected[key] for key in sorted(selected)]
    if ordered != sorted(set(ordered)):
        raise ValueError('The receiver probe order changed or targets overlap')
    return selected


def build(library_path, reference_header):
    library = ArmLibrary(pinned_bytes(library_path, P1002_SHA256))
    probes = reference_probes(pinned_bytes(reference_header, REFERENCE_SHA256))
    candidates = {offset: library.executable_matches(probe) for offset, probe in probes.items()}
    if any(not hits for hits in candidates.values()):
        raise ValueError('A reference receiver instruction sequence is missing')
    anchors = {offset: library.exported_symbol(name) for offset, name in PUBLIC_ANCHORS.items()}
    selected = select_probe_locations(candidates, anchors)
    return {
        'target': 'MHI2Q_CN_AUG22_P1002',
        'library_sha256': P1002_SHA256,
        'upstream_commit': REFERENCE_COMMIT,
        'reference_header_sha256': REFERENCE_SHA256,
        'public_anchors': [
            {'name': name, 'reference_offset': offset, 'p1002_offset': anchors[offset]}
            for offset, name in sorted(PUBLIC_ANCHORS.items())
        ],
        'verified_object_layout': verify_object_layout(library, anchors),
        'verified_delegate_installation': verify_delegate_installation(library, selected),
        'verified_http_connection': verify_connection_layout(library),
        'verified_http_message': verify_http_message(library),
        'verified_media_layout': verify_media_layout(library, selected),
        'unchanged_addresses': sum(ref == target for ref, target in selected.items()),
        'ambiguous_sequences_resolved': sum(len(hits) > 1 for hits in candidates.values()),
        'relocation_deltas': sorted({target - ref for ref, target in selected.items()}),
        'probes': [
            {'reference_offset': ref, 'p1002_offset': selected[ref], 'bytes': probes[ref].hex()}
            for ref in sorted(probes)
        ],
        'candidate_scope': 'receiver executable probes, public entries, and reviewed HTTP and media layout',
        'runtime_binding_verified': False,
    }


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--library', required=True, type=Path)
    parser.add_argument('--reference-header', required=True, type=Path)
    parser.add_argument('--verify', type=Path, help='Verify a previously generated profile against its source files')
    args = parser.parse_args()
    try:
        profile = build(args.library, args.reference_header)
        if args.verify:
            if json.loads(args.verify.read_text(encoding='utf-8')) != profile:
                raise ValueError('Stored receiver profile does not match the pinned inputs')
            print(f'Verified {len(profile["probes"])} receiver probes')
        else:
            print(json.dumps(profile, indent=2))
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
