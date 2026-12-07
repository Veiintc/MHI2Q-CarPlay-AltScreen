"""Exercise the usage report with deterministic synthetic measurements."""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from read_p1002_usage import MIB, summarize


class UsageReportTest(unittest.TestCase):
    def capture(self, complete=True):
        lines = ['P1002_USAGE_V1\twireless-use\t6\t2\n']
        for index in range(4):
            stamp = (10 + 2 * index) * 10**9
            free = (512 - 32 * index) * MIB
            lines.append(f'system\t{stamp}\t2\t{(20 + 3 * index) * 10**9}\t{1024*MIB}\t{free}\n')
            pid, started = (100, 1) if index < 2 else (100, 2)
            cpu = (10 + index % 2) * 10**9
            lines.append(f'process\t{stamp}\tdio_manager\t{pid}\t{started}\t{cpu}\t2\t{64*MIB}\t{16*MIB}\n')
            if index == 2:
                lines.append(f'process\t{stamp}\tmdnsd\t200\t1\t10\t3\t-\t-\n')
            start = 0 if index < 2 else 2
            rx = (index - start) * 1_000_000
            tx = (index - start) * 2_000_000
            lines.append(f'interface\t{stamp}\tuap0\t2\t54000000\t{rx}\t{tx}\t{rx//1000}\t{tx//1000}\t0\t0\t{index-start}\n')
            lines.append(f'unavailable\t{stamp}\tcarplay0\n')
        if complete:
            lines.append('P1002_USAGE_END\n')
        return lines

    def test_metrics_and_counter_resets(self):
        report = summarize(self.capture())
        self.assertTrue(report['complete'])
        self.assertEqual(report['system']['cpu_busy_pct_all_cores'], {'samples': 3, 'mean': 25.0, 'peak': 25.0})
        self.assertEqual(report['system']['min_ram_available_mib'], 416)
        self.assertEqual(report['processes']['dio_manager']['cpu_pct_one_core'], {'samples': 2, 'mean': 50.0, 'peak': 50.0})
        self.assertEqual(report['processes']['dio_manager']['private_ram_estimate_mib']['mean'], 16)
        self.assertNotIn('mapped_mib', report['processes']['mdnsd'])
        self.assertEqual(report['interfaces']['uap0']['rx_mbps']['mean'], 4)
        self.assertEqual(report['interfaces']['uap0']['tx_mbps']['mean'], 8)
        self.assertEqual(report['interfaces']['uap0']['counter_totals']['rx_queue_drops'], 2)
        self.assertIsNone(report['interfaces']['carplay0']['rx_mbps'])

    def test_partial_row(self):
        capture = self.capture(False)
        capture[-2] = capture[-2].rstrip('\n')[:-2]
        report = summarize(capture[:-1])
        self.assertFalse(report['complete'])
        self.assertEqual(report['interfaces']['uap0']['rx_mbps']['samples'], 1)
        with self.assertRaises(ValueError):
            summarize(self.capture()[:-2] + ['unexpected\n', 'P1002_USAGE_END\n'])

    def test_check_completion_and_duplicate_rows(self):
        capture = self.capture()
        with self.assertRaises(ValueError):
            summarize(capture[:5] + ['P1002_USAGE_END\n'])
        with self.assertRaises(ValueError):
            summarize(capture[:3] + [capture[2]] + capture[3:])


if __name__ == '__main__':
    unittest.main()
