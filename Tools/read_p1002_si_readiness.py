"""Check the running P1002 Smartphone Integrator without enqueueing a job."""

import argparse
import json
from pathlib import Path
import re
import struct
from subprocess import TimeoutExpired

from build_p1002_receiver_profile import ArmLibrary, arm_link_target, pinned_bytes
from check_p1002_si_baseline import CONNECT_LISTENER, P1002, dispatch, readiness
from p1002_vehicle_trial import ssh


ROOT = Path(__file__).resolve().parents[1]
EXE = '/mnt/app/eso/bin/apps/smartphone_integrator'
STOCK = ROOT / 'outputs/p1002-wireless-native-baseline/stock-support' / EXE.lstrip('/')


def checked_profile():
    image = ArmLibrary(pinned_bytes(STOCK, P1002), elf_type=2)
    job, _ = dispatch(image)
    _, _, _, branch = image.executable_words(CONNECT_LISTENER['p1002'] - image.base, 4)
    connect = arm_link_target(CONNECT_LISTENER['p1002'] + 12, branch | 0x01000000)
    return readiness(image, 'p1002', job, connect)


def snapshot(read_word, profile):
    """Read bounded pointers and return named readiness checks, never raw memory."""
    def pointer(value):
        return value % 4 == 0 and 0x100000 <= value <= 0xffffc000

    def address(name):
        return int(profile[name], 16)

    controller = read_word(address('controller_ptr'))
    if not pointer(controller):
        return {'ready': False, 'stage': 'controller_unavailable'}
    if read_word(controller) != address('controller_vptr'):
        return {'ready': False, 'stage': 'controller_type_mismatch'}
    impl_slot = controller + profile['impl_offset']
    impl = read_word(impl_slot)
    if not pointer(impl):
        return {'ready': False, 'stage': 'implementation_unavailable'}
    state_address = impl + profile['impl_state_offset']
    state = read_word(state_address)
    if state != profile['ready_state']:
        return {'ready': False, 'stage': 'startup_incomplete', 'startup_state': state}
    listener_slot = address('listener_array') + profile['carplay_ao'] * 4
    listener = read_word(listener_slot)
    if listener != controller + profile['listener_offset']:
        return {'ready': False, 'stage': 'carplay_listener_unavailable'}
    vptr_slot = listener + profile['listener_vptr_offset']
    vptr = read_word(vptr_slot)
    if vptr != address('listener_vptr'):
        return {'ready': False, 'stage': 'listener_type_mismatch'}
    if read_word(vptr + profile['listener_slot_offset']) != address('listener_slot_target'):
        return {'ready': False, 'stage': 'listener_dispatch_mismatch'}
    stable = all(read_word(slot) == value for slot, value in (
        (address('controller_ptr'), controller), (impl_slot, impl), (state_address, state),
        (listener_slot, listener), (vptr_slot, vptr)))
    return {'ready': stable, 'stage': 'ready' if stable else 'state_changed_during_read'}


def find_si_pid():
    output = ssh('pidin ar | grep -E "(^|/)[s]martphone_integrator( |$)"; echo END_SI', timeout=12)
    ids = re.findall(rb'(?m)^\s*(\d+)\s+(?:\S*/)?smartphone_integrator(?:[ \t]|$)', output)
    if len(ids) != 1:
        raise ValueError('Expected one running stock Smartphone Integrator')
    return int(ids[0])


def check_vehicle():
    profile = checked_profile()
    sha = ssh(f'OPENSSL_CONF=/dev/null /mnt/app/armle/usr/bin/openssl dgst -sha256 {EXE}', timeout=14)
    if not sha.decode('ascii').strip().endswith('= ' + P1002):
        raise ValueError('Vehicle Smartphone Integrator is not the pinned P1002 build')
    pid = find_si_pid()

    def read_word(address):
        data = ssh(f'dd if=/proc/{pid}/as bs=4 skip={address // 4} count=1 2>/dev/null', timeout=12)
        if len(data) != 4:
            raise ValueError(f'Incomplete SI process read at {address:#x}')
        return struct.unpack('<I', data)[0]

    status = snapshot(read_word, profile)
    if find_si_pid() != pid:
        status = {'ready': False, 'stage': 'process_changed_during_read'}
    return {'si_sha256': P1002, 'pid': pid, **status}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, help='Save only the readiness result on the host')
    args = parser.parse_args()
    try:
        result = json.dumps(check_vehicle(), indent=2) + '\n'
    except (OSError, RuntimeError, ValueError, TimeoutExpired) as error:
        raise SystemExit(str(error)) from error
    if args.output:
        args.output.write_text(result, encoding='ascii')
    print(result, end='')
