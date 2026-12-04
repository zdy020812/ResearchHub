#!/usr/bin/env python3
"""五卡模拟采集器。场景与来源由服务端配置，独立令牌，固定数学轨迹可重放。"""
import argparse
import hashlib
import hmac
import json
import math
import os
import secrets
import sys
import time
from datetime import datetime, timezone
from urllib.request import Request, urlopen
from urllib.error import HTTPError


def request(base, token, path, data=None):
    body = b'' if data is None else json.dumps(data, separators=(',', ':')).encode()
    sent, nonce = str(int(time.time())), secrets.token_urlsafe(24)
    sig = hmac.new(token.encode(), (sent+'\n'+nonce+'\n').encode()+body, hashlib.sha256).hexdigest()
    req = Request(base.rstrip('/')+path, data=None if data is None else body,
                  headers={'Content-Type': 'application/json', 'X-GPU-Sent-At': sent,
                           'X-GPU-Nonce': nonce, 'X-GPU-Signature': sig})
    with urlopen(req, timeout=10) as response:
        return json.load(response)


def generate(elapsed, scenario='NORMAL'):
    """以场景开始后的秒数产生连续轨迹；不读取预约，不暗中保证预约可用。"""
    result = []
    for i in range(5):
        if scenario == 'PARTIAL_LOSS' and i == 3:
            continue
        wobble = math.sin(elapsed/13+i)*0.5 + math.sin(elapsed/37+i*2)*0.5
        used, util, temp = 84+i*12, max(0, int(wobble*2)), 42+i
        if i == 1:
            used = 9957+int(wobble*120)
            util = int(8+38*max(0, math.sin(elapsed/20)))
            temp = 53+util*.12
        if i == 2:
            phase = elapsed % 360
            if phase < 45:
                used, util = int(27000*phase/45), int(8+phase*.5)
            elif phase < 270:
                used, util = 27000+int(wobble*350), int(88+wobble*10)
            elif phase < 300:
                used, util = 27000, 8
            else:
                used, util = 15, 0
            temp = 45+max(0, math.sin(min(phase, 300)/300*math.pi))*30
        if i == 3:
            phase = elapsed % 240
            if phase < 30:
                used, util = int(22000*phase/30), int(phase)
            elif phase < 160:
                used, util = 22000+int(wobble*150), int(75+wobble*16)
            elif phase < 180:
                used, util = 22000, 5
            else:
                used, util = 16, 0
            temp = 43+24*max(0, math.sin(min(phase, 220)/220*math.pi))
        if i == 4:
            used, util, temp = 24648+int(wobble*100), int(8+wobble*5), 53+wobble
        if scenario == 'TRAINING':
            used, util, temp = 26000+int(wobble*500), int(88+wobble*9), 72+wobble*3
        if scenario == 'CONFLICT':
            used, util, temp = 24000+int(wobble*500), int(10+wobble*5), 55+wobble*2
        if scenario == 'RELEASE':
            used, util = 64+i*5, max(0, int(wobble*2))
            temp = 43+25*math.exp(-elapsed/75)
        util = max(0, min(100, util))
        power = round(22+util*4.3+(used/32604)*45, 1)
        result.append({'uuid': f'GPU-DEMO-5090-{i:08d}', 'index': i,
                       'model': 'NVIDIA GeForce RTX 5090', 'memoryTotalMiB': 32604,
                       'memoryUsedMiB': max(0, min(32604, used)), 'utilizationPercent': util,
                       'temperatureC': round(temp), 'powerW': power,
                       'fanPercent': 0 if temp < 48 else round(min(80, (temp-35)*1.5))})
    return result


def cycle(base, token):
    for server in request(base, token, '/internal/gpu/mock-config'):
        if not server['enabled'] or server['scenario'] in ('OFFLINE', 'STOPPED'):
            continue
        start = datetime.fromisoformat(server['scenario_at'].replace('Z', '+00:00')).timestamp()
        data = {'serverId': server['id'], 'generation': server['generation'],
                'collectedAt': datetime.now(timezone.utc).isoformat(),
                'gpus': generate(max(0, time.time()-start), server['scenario'])}
        request(base, token, '/internal/gpu/mock-telemetry', data)
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--once', action='store_true')
    parser.add_argument('--interval', type=int, default=15)
    args = parser.parse_args()
    base = os.environ.get('GPU_MOCK_URL', 'http://127.0.0.1:18080')
    token = os.environ.get('GPU_MOCK_TOKEN', '')
    if len(token) < 32 or args.interval < 5:
        parser.error('请配置独立 GPU_MOCK_TOKEN；间隔至少5秒')
    while True:
        try:
            cycle(base, token)
            if args.once:
                return 0
        except Exception as error:
            print('GPU mock report deferred: '+type(error).__name__, file=sys.stderr, flush=True)
            if args.once:
                return 1
        time.sleep(args.interval)


if __name__ == '__main__':
    sys.exit(main())
