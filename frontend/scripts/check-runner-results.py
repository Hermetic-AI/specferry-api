"""Verify actual test execution without printing assertion bodies, requests or fixtures."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

targets = {
    'unit': ['runPlan.test.ts', 'requestPrivacy.test.ts', 'responseDownload.test.ts'],
    'e2e': ['run-plan.spec.ts', 'request-privacy.spec.ts', 'response-download.spec.ts',
            'contract-delivery.spec.ts', 'phase2.spec.ts'],
}
mode, path = sys.argv[1:]
cases = list(ET.parse(Path(path)).iter('testcase'))
bad = sum(any(case.find(k) is not None for k in ('skipped', 'error', 'failure')) for case in cases)
print(f'{mode}: {len(cases)} tests, {bad} skipped or failed')
if not cases or bad:
    sys.exit('No tests, failures or skips in isolated suite')
for target in targets[mode]:
    selected = [case for case in cases if target in case.get('classname', '')]
    print(f'{target}: {len(selected)} passed')
    if not selected:
        sys.exit(f'Missing {target}')
if mode == 'e2e':
    for name in ['隔离平台真库', '在线重导预览', '局部运行包含上游写操作', '旧下标重发']:
        if not any(name in case.get('name', '') for case in cases):
            sys.exit(f'Missing {name}')
