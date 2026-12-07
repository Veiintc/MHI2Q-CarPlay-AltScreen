"""Emit loopback tcpdump filters for iAP2 exchanges between the iPhone and MMI."""

import argparse


MESSAGES = {
    'identification-information': ('src', 0x1D01),
    'identification-accepted': ('dst', 0x1D02),
    'identification-rejected': ('dst', 0x1D03),
    'authentication-accepted': ('dst', 0xAA05),
    'authentication-rejected': ('dst', 0xAA04),
    'wifi-config-request': ('dst', 0x5702),
    'wifi-config-response': ('src', 0x5703),
    'carplay-availability': ('dst', 0x4300),
    'carplay-start-session': ('src', 0x4301),
    'wireless-carplay-update': ('dst', 0x4E0D),
}


def event_filter(name):
    """Match a control header at a TCP payload boundary, optionally after the graft header."""
    direction, message_id = MESSAGES[name]
    opposite = 'src' if direction == 'dst' else 'dst'
    payload = '((tcp[12] & 0xf0) >> 2)'

    def control_at(offset):
        link = f'{payload}+{offset}'
        return (f'tcp[{link}:2] = 0xff5a and tcp[{link}+7] = 10 and '
                f'tcp[{link}+9:2] = 0x4040 and tcp[{link}+13:2] = {message_id:#06x}')

    return (f'ip and tcp {direction} port 57342 and not tcp {opposite} port 57342 and '
            'src host 127.0.0.1 and dst host 127.0.0.1 and '
            f'(({control_at(0)}) or (tcp[{payload}:2] = 0x0200 and {control_at(8)}))')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('event', choices=MESSAGES)
    args = parser.parse_args()
    print(event_filter(args.event))
