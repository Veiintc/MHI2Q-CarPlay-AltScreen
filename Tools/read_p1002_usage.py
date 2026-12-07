"""Summarize raw CPU, memory and interface counters from one or more P1002 sessions."""

import argparse
from collections import defaultdict
from dataclasses import dataclass, field
import json
from pathlib import Path
from statistics import mean


PHASES = ('idle', 'wired', 'wireless-pairing', 'wireless-use', 'incident')
MIB = 1024 ** 2


@dataclass
class Sample:
    time_ns: int
    cores: int
    idle_ns: int | None
    ram: int | None
    free: int | None
    processes: dict = field(default_factory=dict)
    interfaces: dict = field(default_factory=dict)


def counter(value):
    if value == '-':
        return None
    result = int(value)
    if result < 0:
        raise ValueError('negative counter')
    return result


def read_capture(lines):
    rows = iter(lines)
    first = next(rows, '').strip()
    captured_utc = None
    if first.startswith('P1002_CAPTURE_V1\t'):
        captured_utc = first.partition('\t')[2]
        first = next(rows, '').strip()
    elif first == 'P1002_INCIDENT_V1':
        time_line = next(rows, '').strip()
        if time_line.startswith('captured_utc\t'):
            captured_utc = time_line.partition('\t')[2]
        first = next((row.strip() for row in rows if row.startswith('P1002_USAGE_V1\t')), '')
    header, phase, seconds, interval = first.split('\t')
    if header != 'P1002_USAGE_V1' or phase not in PHASES:
        raise ValueError('invalid P1002 usage header')
    seconds, interval = int(seconds), int(interval)
    if not 2 <= seconds <= 600 or not 1 <= interval <= 60 or seconds % interval:
        raise ValueError('invalid capture duration or interval')
    samples, complete = [], False
    for number, raw in enumerate(rows, 2):
        # A power or SSH interruption can cut a counter value itself in half.
        if not raw.endswith('\n'):
            break
        line = raw.strip()
        if line == 'P1002_USAGE_END':
            complete = True
            if any(rest.strip() for rest in rows):
                raise ValueError('unexpected rows after capture end')
            break
        try:
            kind, time, *values = line.split('\t')
            time = int(time)
            if kind == 'system' and len(values) == 4:
                if time <= 0 or (samples and time <= samples[-1].time_ns):
                    raise ValueError('timestamps must increase')
                cores = int(values[0])
                if cores < 0:
                    raise ValueError('invalid core count')
                samples.append(Sample(time, cores, *map(counter, values[1:])))
                continue
            if not samples or samples[-1].time_ns != time:
                raise ValueError('row has no matching system sample')
            sample = samples[-1]
            if kind == 'process' and len(values) == 7:
                role, pid, started, *data = values
                key = (role, int(pid), int(started))
                if key in sample.processes:
                    raise ValueError('duplicate process sample')
                sample.processes[key] = tuple(map(counter, data))
            elif kind == 'interface' and len(values) == 10:
                name, *data = values
                if name in sample.interfaces:
                    raise ValueError('duplicate interface sample')
                sample.interfaces[name] = tuple(map(counter, data))
            elif kind != 'unavailable' or len(values) != 1:
                raise ValueError('unknown sample row')
        except ValueError as error:
            raise ValueError(f'line {number}: {error}') from error
    count = seconds // interval + 1
    if not samples or len(samples) > count or (complete and len(samples) != count):
        raise ValueError('invalid capture sample count')
    return phase, interval, complete, samples, captured_utc


def stats(values):
    return {'samples': len(values), 'mean': round(mean(values), 3), 'peak': round(max(values), 3)} if values else None


def summarize(lines):
    phase, interval, complete, samples, captured_utc = read_capture(lines)
    cpu, used, available = [], [], []
    tasks, network = defaultdict(lambda: defaultdict(list)), defaultdict(lambda: defaultdict(list))
    for sample in samples:
        if sample.ram and sample.free is not None and sample.free <= sample.ram:
            available.append(sample.free / MIB)
            used.append((sample.ram - sample.free) / MIB)
        by_role = defaultdict(list)
        for (name, _, _), (_, *memory) in sample.processes.items():
            by_role[name].append(memory)
        for name, instances in by_role.items():
            for metric, scale, values in zip(('threads', 'mapped_mib', 'private_ram_estimate_mib'),
                                             (1, MIB, MIB), zip(*instances)):
                if None not in values:
                    tasks[name][metric].append(sum(values) / scale)
        for name, (link, speed, *_) in sample.interfaces.items():
            if link is not None:
                network[name]['link_states'].append(link)
            if speed:
                network[name]['reported_link_mbps'].append(speed / 1_000_000)

    for before, after in zip(samples, samples[1:]):
        delta_ns = after.time_ns - before.time_ns
        capacity = delta_ns * after.cores
        if after.cores == before.cores and capacity > 0 and None not in (before.idle_ns, after.idle_ns):
            idle = after.idle_ns - before.idle_ns
            if 0 <= idle <= capacity:
                cpu.append(100 * (1 - idle / capacity))
        roles_before, roles_after = defaultdict(dict), defaultdict(dict)
        for key, (current, *_) in before.processes.items():
            roles_before[key[0]][key] = current
        for key, (current, *_) in after.processes.items():
            roles_after[key[0]][key] = current
        for name, current in roles_after.items():
            previous = roles_before[name]
            if current.keys() != previous.keys() or None in current.values() or None in previous.values():
                continue
            deltas = [current[key] - previous[key] for key in current]
            if all(value >= 0 for value in deltas) and sum(deltas) <= capacity:
                tasks[name]['cpu_pct_one_core'].append(100 * sum(deltas) / delta_ns)
        for name, current in after.interfaces.items():
            previous = before.interfaces.get(name)
            if not previous or current[0] is None or current[0] != previous[0] or None in current[2:] or None in previous[2:]:
                continue
            deltas = [end - begin for begin, end in zip(previous[2:], current[2:])]
            if any(value < 0 for value in deltas):
                continue
            rx, tx, rx_packets, tx_packets, rx_errors, tx_errors, drops = deltas
            # bytes × 8 divided by elapsed seconds and by 10^6.
            for metric, value in (('rx_mbps', rx * 8000 / delta_ns), ('tx_mbps', tx * 8000 / delta_ns),
                                  ('rx_bytes', rx), ('tx_bytes', tx), ('rx_packets', rx_packets),
                                  ('tx_packets', tx_packets), ('rx_errors', rx_errors),
                                  ('tx_errors', tx_errors), ('rx_queue_drops', drops)):
                network[name][metric].append(value)

    interfaces = {}
    for name in ('uap0', 'carplay0'):
        metrics = network[name]
        interfaces[name] = {'link_states': sorted(set(metrics['link_states'])),
                            'reported_link_mbps': stats(metrics['reported_link_mbps']),
                            'rx_mbps': stats(metrics['rx_mbps']), 'tx_mbps': stats(metrics['tx_mbps']),
                            'counter_totals': {key: sum(metrics[key]) if metrics[key] else None for key in
                                               ('rx_bytes', 'tx_bytes', 'rx_packets', 'tx_packets',
                                                'rx_errors', 'tx_errors', 'rx_queue_drops')}}
    return {'phase': phase, 'complete': complete, 'samples': len(samples), 'captured_utc': captured_utc, 'interval_seconds': interval,
            'elapsed_seconds': round((samples[-1].time_ns - samples[0].time_ns) / 1e9, 3),
            'system': {'cpu_busy_pct_all_cores': stats(cpu), 'ram_used_mib': stats(used),
                       'ram_available_mib': stats(available), 'min_ram_available_mib': round(min(available), 3) if available else None},
            'processes': {role: {name: stats(values) for name, values in metrics.items()}
                          for role, metrics in sorted(tasks.items())},
            'interfaces': interfaces}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('captures', nargs='+', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    result = []
    for path in args.captures:
        try:
            with path.open(encoding='utf-8-sig') as capture:
                result.append({'file': path.name, **summarize(capture)})
        except (OSError, ValueError) as error:
            parser.error(f'{path}: {error}')
    report = json.dumps(result, indent=2) + '\n'
    if args.output:
        args.output.write_text(report, encoding='utf-8')
    else:
        print(report, end='')
