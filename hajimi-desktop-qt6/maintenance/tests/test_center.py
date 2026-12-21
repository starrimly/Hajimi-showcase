"""No ADB calls or real backups. Simulates failure and restoration."""
from pathlib import Path
from unittest import TestCase, mock
from tempfile import TemporaryDirectory
import subprocess
import device as d
import worker as center

class Phone:
    key='test'
    build='test-1'
    def guard(self):pass

class TestCenter(TestCase):
    def setUp(self):
        self.temp=TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.vals={k:'1' for k in d.TARGET}
        self.vals.update({'screen_off_timeout':'1800000','peak_refresh_rate':'120.0',
                     'high_performance_mode_on':'0','ble_scan_always_enabled':'1',
                     'wifi_scan_always_enabled':'0','com.oplus.vip':'0'})
        for k,v in dict(SNAP=Path(self.temp.name),settings=lambda p:dict(self.vals),
                       setone=lambda p,k,v:self.vals.update({k:v})).items():
            patches=mock.patch.object(d,k,v)
            patches.start()
            self.addCleanup(patches.stop)
        fast=mock.patch.object(d.time,'sleep')
        fast.start();self.addCleanup(fast.stop)
    def test_restore_only_touched(self):
        h=d.execute(Phone(),dict(mode='quiet'))
        self.assertEqual(len(h['applied']),12)
        self.assertEqual(self.vals['screen_off_timeout'],'1800000')
        self.vals['ble_scan_always_enabled']='0'
        d.execute(Phone(),dict(mode='restore',id=h['id']))
        self.assertEqual(self.vals['ble_scan_always_enabled'],'0')
        self.assertTrue(all(self.vals[k]=='1' for k in d.TARGET))
    def test_rom_rejects_change(self):
        with mock.patch.object(d,'setone',return_value=None):
            h=d.execute(Phone(),dict(mode='quiet'))
        self.assertEqual(set(h['failed']),set(d.TARGET))
        self.assertFalse(h['applied'])
    def test_noop_and_missing(self):
        self.vals.pop('is_mcs_upload')
        h=d.execute(Phone(),dict(mode='quiet'))
        self.assertIn('is_mcs_upload',h['skipped'])
        noop=d.execute(Phone(),dict(mode='quiet'))
        with self.assertRaises(ValueError):
            d.execute(Phone(),dict(mode='restore',id=noop['id']))
    def test_restore_another_rom(self):
        h=d.execute(Phone(),dict(mode='snapshot'))
        other=Phone();other.build='other'
        with self.assertRaises(ValueError):
            d.execute(other,dict(mode='restore',id=h['id']))
    def test_profile_backup(self):
        h=d.execute(Phone(),dict(mode='save'))
        self.assertEqual(self.vals['screen_off_timeout'],'120000')
        d.execute(Phone(),dict(mode='restore',id=h['id']))
        self.assertEqual(self.vals['screen_off_timeout'],'1800000')
    def test_unlisted(self):
        for key in ('com.tencent.mm','com.tencent.mobileqq','other;id','ble_scan_always_enabled'):
            with self.assertRaises(ValueError):d.execute(Phone(),dict(mode='toggle',key=key,value='0'))
    def test_line_endings(self):
        raw=b'==UIDS\r\n  Uid 1000:\r\r\n==IDLE\r\n'
        with mock.patch.object(d.sp,'run',return_value=subprocess.CompletedProcess([],0,raw,b'')):
            self.assertEqual(d.run('mock'),'==UIDS\n  Uid 1000:\n==IDLE')
            self.assertEqual(d.run('mock',binary=True),raw)
    def test_wireless_target(self):
        self.assertEqual(center.endpoint('192.168.1.1:37733'),'192.168.1.1:37733')
        for e in ('hostname:8989','1.1.1.1:8000','192.168.1.1:8080;id','192.168.1.1:000'):
            with self.assertRaises(ValueError):center.endpoint(e)
