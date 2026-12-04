import unittest
from unittest.mock import Mock, patch
from urllib.error import URLError
from io import BytesIO
from config import validate
from worker import MockWorker, CallbackError

ID='aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
EVENT='bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'
FIELDS={'taskId':ID,'attempt':'1','dispatchVersion':'1','eventId':EVENT}
class WorkerTest(unittest.TestCase):
    def values(self,**changes):return {'AI_WORKER_TOKEN':'test-service-token-with-at-least-32-characters','REDIS_DATABASE':'6',**changes}
    def worker(self):
        worker=MockWorker.__new__(MockWorker);worker.consumer='fixture-worker';worker.prefix='researchhub:test:worker:'
        worker.stream=worker.prefix+'stream:ai:tasks';worker.group=worker.prefix+'ai-workers';worker.redis=Mock();worker.owns=Mock(return_value=True)
        worker.heartbeat=Mock();worker.fault=Mock();worker.deadline=None;worker.token='test';worker.base='http://127.0.0.1:18080'
        return worker
    def claim(self,**changes):return {'claimed':True,'ack':False,'leaseSeconds':12,'leaseToken':EVENT,'runVersion':1,'attempt':1,'resumeProgress':95,'lastSeq':8,'input':{'durationSeconds':1,'scenario':'SUCCESS','prompt':'text'},**changes}
    def test_rejects_wrong_database_remote_callback_and_weak_token(self):
        validate(self.values())
        for changes in ({'REDIS_DATABASE':'0'},{'REDIS_PREFIX':'other:'},{'AI_BACKEND_URL':'https://example.org'},{'AI_WORKER_TOKEN':'short'}):
            with self.assertRaises(ValueError):validate(self.values(**changes))
    def test_never_executes_prompt(self):
        with patch('os.system') as system:text=MockWorker.result({'prompt':"__import__('os').system('test')\n<script>bad</script>"})
        system.assert_not_called();self.assertIn('> __import__',text);self.assertIn('模拟',text)
    def test_cancellation_is_committed_before_ack(self):
        worker=self.worker();worker.post=Mock(side_effect=[self.claim(),{'shouldCancel':True,'status':'CANCEL_REQUESTED','ack':False},{'status':'CANCELLED','ack':True}])
        self.assertTrue(worker.execute(ID,1,1,'1-0'));self.assertEqual('finish',worker.post.call_args.args[1]);self.assertEqual('CANCELLED',worker.post.call_args.args[2]['status'])
    def test_resume_checkpoint_and_callback_sequence(self):
        worker=self.worker();worker.post=Mock(side_effect=[self.claim(resumeProgress=50),{'shouldCancel':True,'status':'CANCELLED','ack':True}])
        self.assertTrue(worker.execute(ID,1,1,'1-0'));payload=worker.post.call_args.args[2]
        self.assertGreaterEqual(payload['progress'],50);self.assertEqual(9,payload['seq']);self.assertEqual(EVENT,payload['leaseToken'])
    def test_lost_ownership_stops_before_further_steps(self):
        worker=self.worker();worker.post=Mock(return_value=self.claim());worker.owns.return_value=False
        self.assertFalse(worker.execute(ID,1,1,'1-0'));self.assertEqual(1,worker.post.call_count)
    def test_failed_callback_never_acknowledges(self):
        worker=self.worker();worker.execute=Mock(side_effect=CallbackError(503));worker.process('1-0',FIELDS)
        worker.owns.assert_not_called()
    def test_committed_plan_or_terminal_acknowledges_but_running_owner_does_not(self):
        worker=self.worker();worker.execute=Mock(return_value=True);worker.process('1-0',FIELDS);worker.owns.assert_called_once_with('1-0','ACK')
        worker.owns.reset_mock();worker.execute.return_value=False;worker.process('2-0',FIELDS);worker.owns.assert_not_called()
    def test_invalid_message_is_durably_recorded_before_ack(self):
        worker=self.worker();worker.post=Mock(return_value={'stored':True})
        order=Mock();order.attach_mock(worker.post,'persist');order.attach_mock(worker.owns,'ack')
        worker.process('1-0',{'taskId':'bad-id'});self.assertEqual('persist',order.mock_calls[0][0]);self.assertEqual('ack',order.mock_calls[1][0])
        worker.owns.reset_mock();worker.post.side_effect=CallbackError(503)
        with self.assertRaises(CallbackError):worker.process('2-0',{})
        worker.owns.assert_not_called()
    def test_transient_failure_acknowledges_persisted_retry_plan(self):
        worker=self.worker();claim=self.claim();claim['input']['scenario']='FAIL_ONCE'
        worker.post=Mock(side_effect=[claim,{'shouldCancel':False,'status':'RUNNING','leaseSeconds':12},{'status':'RETRY_WAIT','ack':True}])
        self.assertTrue(worker.execute(ID,1,1,'1-0'));self.assertTrue(worker.post.call_args.args[2]['retryable'])
    def test_transport_resends_same_idempotent_callback(self):
        worker=self.worker();payload={'seq':9,'delta':'中文 ✓'};calls=[]
        def send(request,timeout):
            calls.append(request.data)
            if len(calls)==1:raise URLError('injected')
            return BytesIO(b'{"status":"RUNNING"}')
        with patch('worker.urlopen',side_effect=send),patch('worker.time.sleep'):
            worker.post(ID,'progress',payload)
        self.assertEqual(2,len(calls));self.assertEqual(calls[0],calls[1])
    def test_fault_injection_cannot_target_normal_namespace(self):
        with patch('worker.redis.Redis'):
            with self.assertRaises(ValueError):MockWorker(self.values(AI_ENABLE_TEST_FAULTS='1',AI_TEST_FAULT='after-start'))

if __name__=='__main__':unittest.main()
