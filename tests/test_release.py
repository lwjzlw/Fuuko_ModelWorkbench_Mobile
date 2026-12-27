"""Offline checks for a standalone checkout, with no Android SDK or key material."""
from __future__ import annotations

from pathlib import Path
import json
import hashlib
import re
import unittest
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / 'mobile_remote/android'
from mobile_remote.android import build


class MobileReleaseTest(unittest.TestCase):
    def test_identity(self):
        version, code = build.manifest_version(ANDROID / 'AndroidManifest.xml')
        self.assertRegex(version, r'^\d+\.\d+\.\d+$')
        self.assertGreaterEqual(code, 16)
        self.assertRegex(build.SIGNER_SHA256, r'^[0-9a-f]{64}$')
        self.assertEqual(build.output_paths(version, ROOT / 'work', False)[0].name, f'MW-Mobile-{version}.apk')
        with self.assertRaises(RuntimeError):
            build.check_certificate('Signer #1 certificate SHA-256 digest: ' + '0'*64)

    def test_permissions(self):
        manifest = ET.parse(ANDROID / 'AndroidManifest.xml').getroot()
        attr = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual(manifest.get('package'), 'io.github.fuuko.mw')
        names = {n.get(attr+'name') for n in manifest.findall('uses-permission')}
        self.assertEqual(names, build.PERMISSIONS)
        self.assertNotIn('android.permission.REQUEST_INSTALL_PACKAGES', names)
        self.assertEqual(manifest.find('application').get(attr+'usesCleartextTraffic'), 'false')
        permission = 'android.permission.BIND_ACCESSIBILITY_SERVICE'
        self.assertEqual(sum(n.get(attr+'permission') == permission for n in manifest.findall('application/service')), 1)
        control = ET.parse(ANDROID / 'res/xml/phone_control.xml').getroot()
        for field in ('canTakeScreenshot', 'canRetrieveWindowContent'):
            self.assertEqual(control.get(attr+field), 'true')
        self.assertIsNone(control.get(attr+'accessibilityEventTypes'))
        self.assertIsNone(control.get(attr+'accessibilityFlags'))
        self.assertEqual(control.get(attr+'canRequestFilterKeyEvents','false'), 'false')

    def test_bound_session_transport_and_offline_assets(self):
        local = ROOT/'mobile_local/src/io/github/fuuko/mwlocal'
        transport = (local/'SessionTransport.java').read_text('utf8')
        self.assertIn('new URL(io.github.fuuko.mw.WorkstationHost.sessionBase(host)+path)', transport)
        self.assertNotIn('https://', transport)
        self.assertIn('setInstanceFollowRedirects(false)', transport)
        self.assertIn('request("inbox/"+id,sealed,true)', transport)
        host = (ANDROID/'src/io/github/fuuko/mw/WorkstationHost.java').read_text('utf8')
        self.assertIn('if (!load(context)) throw', host)
        self.assertIn('return origin() + "/mw/"', host)
        self.assertIn('SessionTransport.freeze(q,project(q),this,flag,vault)', (local/'MainActivity.java').read_text('utf8'))
        _, assets, _ = build.build_inputs()
        for name in ('tasks.js', 'session.js'):
            self.assertIn(name, assets)
            self.assertIn(name, assets['index.html'].read_text('utf8'))
        sessions = assets['session.js'].read_text('utf8')
        self.assertIn("rpc('sessionCommit'", sessions)
        for blocked in ("rpc('call'", "rpc('copy'", 'sendChat('):
            self.assertNotIn(blocked, sessions)

    def test_standalone(self):
        src, assets, hashes = build.build_inputs()
        self.assertTrue(src)
        self.assertTrue(all(p.resolve().is_relative_to(ROOT) for p in hashes))
        self.assertIn('index.html', assets)
        self.assertIn('vendor/katex/LICENSE', assets)
        self.assertIn('handoff/phone.js', assets)
        self.assertFalse((ROOT / 'server.py').exists())
        self.assertFalse((ROOT / 'mobile_remote/gateway.py').exists())
        for p in hashes:
            if p.suffix in {'.java', '.js', '.sh', '.py'}:
                text = p.read_text('utf8')
                self.assertNotIn('@TERMUX_GUEST_HOME@', text)
                self.assertNotIn('remote.example.invalid', text)
        update = (ANDROID/'src/io/github/fuuko/mw/UpdateController.java').read_text('utf8')
        self.assertIn('https://github.com/lwjzlw/Fuuko_ModelWorkbench_Mobile/releases/latest', update)

    def test_built_apk_if_present(self):
        path = ANDROID/'dist/build.json'
        if not path.is_file():
            self.skipTest('Build an APK to check the package as well')
        info = json.loads(path.read_text('utf8'))
        apk = path.parent / info['apk']
        self.assertEqual(info['sha256'], hashlib.sha256(apk.read_bytes()).hexdigest())
        self.assertEqual(apk.with_suffix('.apk.sha256').read_text('ascii').strip(),
                         info['sha256'] + '  ' + apk.name)
        with zipfile.ZipFile(apk) as archive:
            self.assertIsNone(archive.testzip())
            for name, file in build.build_inputs()[1].items():
                self.assertEqual(archive.read('assets/' + name), file.read_bytes())


if __name__ == '__main__':
    unittest.main()
