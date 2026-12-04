import sys
import unittest
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'infra'))
from gpu_mock import generate

class MockTests(unittest.TestCase):
 def test_replay_and_bounds(self):
  for mode in ('NORMAL','TRAINING','CONFLICT','RELEASE','PARTIAL_LOSS'):
   for t in range(0,720,7):
    data=generate(t,mode)
    self.assertEqual(data,generate(t,mode))
    self.assertEqual(len(data),4 if mode=='PARTIAL_LOSS' else 5)
    self.assertEqual(len({g['uuid'] for g in data}),len(data))
    for g in data:
     self.assertTrue(0<=g['memoryUsedMiB']<=g['memoryTotalMiB'])
     self.assertTrue(0<=g['utilizationPercent']<=100)
     self.assertTrue(0<=g['temperatureC']<=100)
     self.assertTrue(0<=g['powerW']<=600)
     self.assertTrue(0<=g['fanPercent']<=100)
 def test_low_utilization_still_holds_memory(self):
  for g in generate(80,'CONFLICT'):
   self.assertGreater(g['memoryUsedMiB'],23000)
   self.assertLess(g['utilizationPercent'],20)
 def test_task_releases_memory_and_cools_gradually(self):
  self.assertGreater(generate(120)[3]['memoryUsedMiB'],20000)
  self.assertLess(generate(200)[3]['memoryUsedMiB'],100)
  self.assertGreater(generate(0,'RELEASE')[3]['temperatureC'],generate(150,'RELEASE')[3]['temperatureC'])
  self.assertEqual([g['index'] for g in generate(30,'PARTIAL_LOSS')],[0,1,2,4])
if __name__=='__main__':unittest.main()
