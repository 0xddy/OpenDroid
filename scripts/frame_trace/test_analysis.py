"""Run with python3 -B scripts/frame_trace/test_analysis.py."""
from collections import Counter
import csv
from pathlib import Path
import struct
import unittest
from unittest.mock import Mock, patch

from analysis import Event, LAYOUT, Timeline, events, infer_slots, STAGES, owner
from dispatch import analyze, overlaps

DATA = Path(__file__).resolve().parents[2] / 'docs/frame-trace'


def point(t, image, kind, code=0, context=0):
    return Event(t, image, code, context, 1, 2, kind, 1)


class Attribution(unittest.TestCase):
    def test_sibling_is_not_a_peer(self):
        snapshot = Mock()
        snapshot.read_text.return_value = '22 23 19 0 ta worker\n22 24 19 0 ta sibling\n'
        trace = Mock()
        trace.query.return_value = []
        states = [(0, 2, 'S', -1, -1), (2, 3, 'R', -1, 24), (5, 1, 'Running', 1, -1),
                  (6, 1, 'S', -1, -1), (7, 2, 'R', -1, 23), (9, 1, 'Running', 1, -1)]
        with patch('dispatch.runs', return_value=[(11, states)]), \
             patch('dispatch.busy', return_value={1: Timeline([(0, 10, 'idle')])}):
            costs, wakes = analyze(trace, {'game': 11, 'worker': 23}, [0, 10], snapshot)
        self.assertEqual([row[-1] for row in wakes], ['instance', 'worker'])
        self.assertEqual(costs['game'][0]['wake'], 5)
        self.assertEqual(costs['game'][0]['from_peer'], 2)

    def test_missing_idle_events(self):
        tasks = {1: Timeline([(1, 5, 'idle'), (5, 12, 'other')])}
        row = overlaps(1, 2, 9, tasks, {})
        self.assertEqual(row['on_idle'], 3)
        self.assertEqual(row['on_other'], 4)
        self.assertEqual(row['idle_unobserved'], 7)
        self.assertEqual(row['in_c1'], 0)

    def test_torn_or_armed(self):
        data = bytearray(64) + LAYOUT.pack(*point(1, 5, 4))
        struct.pack_into('<II',data,0,0,1)
        self.assertEqual(events(data)[0].a,5)
        for pos in (0,4,len(data)-4):
            with self.subTest(pos=pos):
                corrupt = data.copy()
                corrupt[pos] ^= 1
                with self.assertRaises(ValueError):
                    events(corrupt)

    def test_interval_boundaries(self):
        table = Timeline([(1,5,'run'), (5,9,'blocked'), (10,11,'run')])
        self.assertEqual(table.times(3,10), {'run':2,'blocked':4})
        self.assertFalse(table.times(9,10))
        with self.assertRaises(ValueError):
            Timeline([(1,4,'x'),(3,6,'y')])

    def test_owner_is_not_sequence_alone(self):
        sent = [point(10,1,5,2)]
        one = point(15,1,10,2,9)
        self.assertEqual(owner(sent,[one,point(15,1,10,3,8)]),9)
        with self.assertRaises(ValueError):
            owner(sent,[one,point(15,1,10,2,8)])

    def test_reused_slots(self):
        releases = [point(10*i+4,i%3,4) for i in range(12)]
        acquire = [point(10*i,i%3,2) for i in range(12)]
        passes = [(10*i+6,101+i%3,8,10*i+8) for i in range(12)]
        self.assertIsNone(infer_slots(releases,acquire,passes,{})[0])
        passes = [(a,b,c,t+4) for a,b,c,t in passes]
        slots, scores = infer_slots(releases,acquire,passes,{})
        self.assertEqual(len(scores),6)
        self.assertEqual(slots,{101:0,102:1,103:2})
        self.assertIsNone(infer_slots(releases,[],passes,{})[0])
        self.assertIsNone(infer_slots(releases,acquire,passes,{4:1000})[0])

    def test_published_ledgers(self):
        with (DATA/'game.csv').open() as f:
            games = {(r['window'],r['game_n']):r for r in csv.DictReader(f)}
        self.assertEqual(len(games),6235)
        for row in games.values():
            for key,fields in [('period','run ready blocked uncovered'),
                               ('read','before gate decode after unknown')]:
                if row[key]:
                    self.assertAlmostEqual(float(row[key]),sum(float(row[k]) for k in fields.split()),delta=.0004)
        linked, long = Counter(), Counter()
        with (DATA/'display.csv').open() as f:
            for row in csv.DictReader(f):
                tag = row['window'][0]
                if float(row['period']) > 50:
                    self.assertEqual(row['step_n'],'1')
                    long[tag] += 1
                if not row['step_n']:
                    continue
                linked[tag] += 1
                game = games[row['window'],row['game_n']]
                self.assertEqual(row['production'],game['period'])
                self.assertAlmostEqual(float(row['period']),float(row['production'])+
                    sum(float(row['d_'+k]) for k in STAGES), delta=.0005)
        self.assertEqual(linked,{'b':2182,'s':2210})
        self.assertEqual(long,{'b':140,'s':17})


if __name__ == '__main__':
    unittest.main()
