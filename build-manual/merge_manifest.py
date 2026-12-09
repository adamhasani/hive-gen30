#!/usr/bin/env python3
"""Merge donor manifest components into the app manifest (AGP-merger approximation)."""
import sys, glob
import xml.etree.ElementTree as ET

A = 'http://schemas.android.com/apk/res/android'
ET.register_namespace('android', A)
def q(tag):
    return f"{{{A}}}{tag}"

G = '/home/hatch/workspace/hive-src/repo/src-tauri/gen/android'
M = '/home/hatch/workspace/hive-src/manual'
T = '/home/hatch/workspace/toolchain/cargo/registry/src/index.crates.io-1949cf8c6b5b557f'

base = ET.parse(f"{G}/app/src/main/AndroidManifest.xml")
root = base.getroot()
root.set('package', 'mod.ldjx.accountmanager')  # AGP injects this from namespace; source manifest omits it
app = root.find('application')

app.set(q('usesCleartextTraffic'), 'false')
# account-session contributes the network security config on <application>
app.set(q('networkSecurityConfig'), '@xml/maam_network_security_config')

donors = [
    '/home/hatch/workspace/hive-src/repo/src-tauri/plugins/account-session/android/src/main/AndroidManifest.xml',
    f'{T}/tauri-plugin-notification-2.8.1/android/src/main/AndroidManifest.xml',
] + sorted(glob.glob(f'{M}/aar/*/AndroidManifest.xml'))

have_perm = {e.get(q('name')) for e in root.findall('uses-permission')}
have_feat = {e.get(q('name')) for e in root.findall('uses-feature')}
have_comp = set()
comp_elem = {}
for e in app:
    n = e.get(q('name'))
    if n:
        have_comp.add((e.tag, n))
        comp_elem[(e.tag, n)] = e

import copy
def merge_children(dst, src):
    """AGP-style child merge: when a same-named component already exists,
    merge the donor's children (e.g. meta-data under a provider) into it
    instead of dropping the donor component wholesale. This is what carries
    ProcessLifecycleInitializer/ProfileInstallerInitializer meta-data into
    the shared androidx.startup.InitializationProvider."""
    have = {(c.tag, c.get(q('name'))) for c in dst}
    merged = 0
    for c in list(src):
        k = (c.tag, c.get(q('name')))
        if c.get(q('name')) is not None and k in have:
            for ec in dst:
                if (ec.tag, ec.get(q('name'))) == k:
                    merged += merge_children(ec, c)
                    break
            continue
        dst.append(copy.deepcopy(c))
        have.add(k)
        merged += 1
    return merged

added_p = added_c = 0
for dpath in donors:
    try:
        d = ET.parse(dpath).getroot()
    except Exception:
        continue
    for e in d.findall('uses-permission'):
        n = e.get(q('name'))
        if n and n not in have_perm:
            root.append(e); have_perm.add(n); added_p += 1
    for e in d.findall('uses-feature'):
        n = e.get(q('name'))
        if n and n not in have_feat:
            root.append(e); have_feat.add(n)
    dapp = d.find('application')
    if dapp is not None:
        for e in list(dapp):
            n = e.get(q('name'))
            key = (e.tag, n)
            if n and key in have_comp:
                added_c += merge_children(comp_elem[key], e)
                continue
            app.append(e)
            if n:
                have_comp.add(key)
                comp_elem[key] = e
            added_c += 1

# AGP merger implies READ_EXTERNAL_STORAGE whenever WRITE_EXTERNAL_STORAGE
# is declared (stock manifest carries it; no donor AAR declares it directly)
if ('android.permission.WRITE_EXTERNAL_STORAGE' in have_perm
        and 'android.permission.READ_EXTERNAL_STORAGE' not in have_perm):
    pe = ET.Element('uses-permission')
    pe.set(q('name'), 'android.permission.READ_EXTERNAL_STORAGE')
    root.append(pe)
    have_perm.add('android.permission.READ_EXTERNAL_STORAGE')
    added_p += 1

# gen12: static launcher shortcuts (long-press Hive icon → Beranda /
# Perlu kamu). aapt2 only accepts the meta-data on the LAUNCHER
# activity (.MainActivity); @xml/shortcuts is a persistent
# hand-maintained resource in the gen/android app sources.
for act in app.iter('activity'):
    if act.get(q('name')) == '.MainActivity':
        if not any(md.get(q('name')) == 'android.app.shortcuts'
                   for md in act.findall('meta-data')):
            md = ET.SubElement(act, 'meta-data')
            md.set(q('name'), 'android.app.shortcuts')
            md.set(q('resource'), '@xml/shortcuts')
        break

# placeholders (release) — after merge so donor placeholders are covered too
for el in root.iter():
    for k, v in list(el.attrib.items()):
        if '${applicationId}' in v:
            el.set(k, v.replace('${applicationId}', 'mod.ldjx.accountmanager'))
        if '${usesCleartextTraffic}' in v:
            el.set(k, v.replace('${usesCleartextTraffic}', 'false'))

base.write(sys.argv[1], encoding='utf-8', xml_declaration=True)
print(f"merged: +{added_p} permissions, +{added_c} components; total components={len(have_comp)}")
