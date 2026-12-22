#!/usr/bin/env python3
"""On CI failure, surface failing tests/lint as ::error:: annotations (public via API, no login)."""
import glob, sys, xml.etree.ElementTree as ET
def esc(s): return s.replace('%','%25').replace('\r',' ').replace('\n',' ')[:900]
found=0
for f in glob.glob('**/build/test-results/**/TEST-*.xml', recursive=True):
    try: root=ET.parse(f).getroot()
    except Exception: continue
    for tc in root.iter('testcase'):
        for tag in ('failure','error'):
            el=tc.find(tag)
            if el is not None:
                found+=1
                print(f"::error title={esc(tc.get('classname','')+'.'+tc.get('name',''))}::{esc((el.get('message') or '')+' | '+(el.text or '')[:600])}")
for f in glob.glob('**/build/reports/lint-results-*.txt', recursive=True):
    txt=open(f,errors='ignore').read()
    if 'Error:' in txt:
        found+=1; print(f"::error title=lint {f}::{esc(txt[txt.find('Error:'):][:900])}")
if not found: print("::error title=no-test-xml::failure before/without test results (compile/lint/go?)")
