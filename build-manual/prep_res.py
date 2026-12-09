#!/usr/bin/env python3
"""Copy res dirs to work area, union-merging duplicate <declare-styleable> blocks
(AGP ResourceMerger behavior): first occurrence keeps the block, later blocks
contribute only their missing <attr> children and are then removed."""
import os, shutil, sys
import xml.etree.ElementTree as ET

ET.register_namespace('android', 'http://schemas.android.com/apk/res/android')
M = '/home/hatch/workspace/hive-src/manual'
G = '/home/hatch/workspace/hive-src/repo/src-tauri/gen/android'
T = '/home/hatch/workspace/toolchain/cargo/registry/src/index.crates.io-1949cf8c6b5b557f'

srcs = [
    f'{G}/app/src/main/res',
    '/home/hatch/workspace/hive-src/repo/src-tauri/plugins/account-session/android/src/main/res',
    f'{T}/tauri-plugin-notification-2.8.1/android/src/main/res',
]
import glob
srcs += [d for d in sorted(glob.glob(f'{M}/aar/*/res')) if os.path.isdir(d)]

dst_root = f'{M}/reswork/src-res'
shutil.rmtree(dst_root, ignore_errors=True)
os.makedirs(dst_root)

styleables = {}  # name -> (values_file_path, element)
merged = 0
out_dirs = []
for i, src in enumerate(srcs):
    dst = f'{dst_root}/r{i}'
    shutil.copytree(src, dst)
    out_dirs.append(dst)
    for vf in glob.glob(f'{dst}/values/*.xml'):
        try:
            tree = ET.parse(vf)
        except Exception:
            continue
        root = tree.getroot()
        changed = False
        for el in list(root):
            if el.tag == 'declare-styleable':
                name = el.get('name')
                if name in styleables:
                    base_el = styleables[name][1]
                    have = {c.get('name') for c in base_el if c.tag == 'attr'}
                    for c in list(el):
                        if c.tag == 'attr' and c.get('name') not in have:
                            base_el.append(c)
                            have.add(c.get('name'))
                            # persist base file rewrite later via marker
                            styleables[name] = (styleables[name][0], base_el, True)
                    root.remove(el)
                    changed = True
                    merged += 1
                else:
                    styleables[name] = (vf, el, False)
        if changed:
            tree.write(vf, encoding='utf-8', xml_declaration=True)
# rewrite files whose base styleable gained attrs
for name, (vf, el, dirty) in styleables.items():
    if dirty:
        tree = ET.parse(vf)
        # el belongs to a stale tree; re-locate by name and copy children
        for cand in tree.getroot():
            if cand.tag == 'declare-styleable' and cand.get('name') == name:
                have = {c.get('name') for c in cand if c.tag == 'attr'}
                for c in list(el):
                    if c.tag == 'attr' and c.get('name') not in have:
                        cand.append(c)
                break
        tree.write(vf, encoding='utf-8', xml_declaration=True)

print(f"styleables union-merged: {merged} duplicates folded; {len(out_dirs)} res dirs copied")
print('\n'.join(out_dirs))
