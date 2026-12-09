#!/usr/bin/env python3
"""Simplified Maven dependency walker for a fixed, pinned root set.
BFS, first-resolution-wins (roots are pinned to Gradle's newest-wins choices).
Downloads .aar/.jar artifacts from Google Maven + Maven Central via env proxy.
"""
import os, re, sys, urllib.request, urllib.error
import xml.etree.ElementTree as ET

NS = {'m': 'http://maven.apache.org/POM/4.0.0'}
REPOS = ['https://dl.google.com/dl/android/maven2', 'https://repo.maven.apache.org/maven2']
OUT = os.path.expanduser('~/workspace/hive-src/manual/deps')
SKIP_GA = {('org.json', 'json')}  # provided by Android platform; Gradle build excludes it too

def path_of(g, a, v, ext, classifier=None):
    base = f"{g.replace('.', '/')}/{a}/{v}/{a}-{v}"
    if classifier:
        base += f"-{classifier}"
    return base + f".{ext}"

import time
def fetch_first(rel):
    for attempt in range(3):
        for r in REPOS:
            try:
                with urllib.request.urlopen(f"{r}/{rel}", timeout=30) as resp:
                    return resp.read()
            except Exception:
                continue
        time.sleep(1.5 * (attempt + 1))
    return None

_pom_cache = {}
def get_pom(g, a, v):
    key = (g, a, v)
    if key in _pom_cache:
        return _pom_cache[key]
    data = fetch_first(path_of(g, a, v, 'pom'))
    if data is None:
        raise RuntimeError(f"POM not found: {g}:{a}:{v}")
    root = ET.fromstring(data)
    _pom_cache[key] = root
    return root

def text(el, tag):
    c = el.find(f"m:{tag}", NS)
    return c.text.strip() if c is not None and c.text else None

def subst(s, props, ctx):
    if s is None:
        return None
    def rep(m):
        k = m.group(1)
        if k in props:
            return props[k]
        if k == 'jackson.version':
            return '2.15.3'
        if k in ('project.version', 'pom.version'):
            return ctx[2]
        if k in ('project.groupId', 'pom.groupId'):
            return ctx[0]
        if k in ('project.artifactId', 'pom.artifactId'):
            return ctx[1]
        return m.group(0)
    return re.sub(r'\$\{([^}]+)\}', rep, s)

def effective_model(g, a, v, depth=0):
    """Returns (props, depMgmt dict GA->version, deps list of raw dep elements' parsed dicts)."""
    root = get_pom(g, a, v)
    ctx = (g, a, v)
    props = {}
    dmgmt = {}
    parent = root.find('m:parent', NS)
    if parent is not None and depth < 12:
        pg, pa, pv = text(parent, 'groupId'), text(parent, 'artifactId'), text(parent, 'version')
        pprops, pdm, _ = effective_model(pg, pa, pv, depth + 1)
        props.update(pprops)
        dmgmt.update(pdm)
    pel = root.find('m:properties', NS)
    if pel is not None:
        for child in pel:
            tag = child.tag.split('}')[-1]
            props[tag] = child.text or ''
    # own GAV may differ from requested if POM declares its own (rare); trust requested.
    dm_el = root.find('m:dependencyManagement/m:dependencies', NS)
    if dm_el is not None:
        for d in dm_el.findall('m:dependency', NS):
            dg, da = text(d, 'groupId'), text(d, 'artifactId')
            dv, dt, ds = text(d, 'version'), text(d, 'type') or 'jar', text(d, 'scope')
            dv = subst(dv, props, ctx)
            if ds == 'import' and dt == 'pom' and dv:
                try:
                    _, bdm, _ = effective_model(dg, da, dv, depth + 1)
                    for k, val in bdm.items():
                        dmgmt.setdefault(k, val)
                except Exception as e:
                    print(f"  warn: BOM import failed {dg}:{da}:{dv}: {e}")
                continue
            if dg and da and dv:
                dmgmt[(dg, da)] = dv
    deps = []
    deps_el = root.find('m:dependencies', NS)
    if deps_el is not None:
        for d in deps_el.findall('m:dependency', NS):
            dg, da = text(d, 'groupId'), text(d, 'artifactId')
            dv = subst(text(d, 'version'), props, ctx)
            if not dv and (dg, da) in dmgmt:
                dv = dmgmt[(dg, da)]
            deps.append({
                'g': dg, 'a': da, 'v': dv,
                'type': text(d, 'type') or 'jar',
                'scope': text(d, 'scope') or 'compile',
                'optional': (text(d, 'optional') or 'false') == 'true',
                'classifier': text(d, 'classifier'),
            })
    return props, dmgmt, deps

def clean_version(v):
    if v is None:
        return None
    v = v.strip()
    m = re.fullmatch(r'\[([^\],]+)\]', v)
    if m:
        return m.group(1)
    if v.startswith('[') or v.startswith('('):
        # soft range: take the upper/last concrete token
        toks = re.findall(r'[0-9][0-9A-Za-z.\-+]*', v)
        return toks[-1] if toks else v
    return v

ROOTS = [
    ('androidx.webkit', 'webkit', '1.18.0', 'aar'),
    ('androidx.appcompat', 'appcompat', '1.7.1', 'aar'),
    ('androidx.activity', 'activity-ktx', '1.10.1', 'aar'),
    ('com.google.android.material', 'material', '1.12.0', 'aar'),
    ('androidx.lifecycle', 'lifecycle-process', '2.10.0', 'aar'),
    ('androidx.core', 'core-ktx', '1.15.0', 'aar'),
    ('androidx.browser', 'browser', '1.8.0', 'aar'),
    ('com.journeyapps', 'zxing-android-embedded', '4.3.0', 'aar'),
    ('com.fasterxml.jackson.core', 'jackson-databind', '2.15.3', 'jar'),
    ('com.fasterxml.jackson.datatype', 'jackson-datatype-json-org', '2.15.3', 'jar'),
    ('org.jetbrains.kotlin', 'kotlin-stdlib', '2.2.10', 'jar'),
    ('com.fasterxml.jackson.core', 'jackson-core', '2.15.3', 'jar'),
    ('com.fasterxml.jackson.core', 'jackson-annotations', '2.15.3', 'jar'),
]

os.makedirs(OUT, exist_ok=True)
def vkey(v):
    parts = []
    for tok in re.split(r'[.\-+_]', v):
        parts.append((0, int(tok)) if tok.isdigit() else (1, tok))
    return parts

resolved = {}   # (g,a) -> (v, type)
queue = [(g, a, v, t) for g, a, v, t in ROOTS]
order = []
while queue:
    g, a, v, t = queue.pop(0)
    if (g, a) in SKIP_GA:
        continue
    if v and '$' in v:
        continue
    v = clean_version(v)
    if (g, a) in resolved:
        old_v, old_t = resolved[(g, a)]
        if vkey(v) <= vkey(old_v):
            continue
        # upgrade: re-resolve at the higher version (Gradle newest-wins)
        resolved[(g, a)] = (v, t if t == 'aar' else old_t)
        order = [o for o in order if (o[0], o[1]) != (g, a)]
        order.append((g, a, v, resolved[(g, a)][1]))
    else:
        resolved[(g, a)] = (v, t)
        order.append((g, a, v, t))
    try:
        _, _, deps = effective_model(g, a, v)
    except Exception as e:
        print(f"  warn: model failed {g}:{a}:{v}: {e}")
        continue
    for d in deps:
        if d['scope'] in ('test', 'provided', 'system') or d['optional']:
            continue
        if (d['g'], d['a']) in SKIP_GA:
            continue
        if (d['g'], d['a']) in resolved and d['v'] and vkey(clean_version(d['v'])) <= vkey(resolved[(d['g'], d['a'])][0]):
            continue
        if not d['v']:
            print(f"  warn: no version for {d['g']}:{d['a']} (from {g}:{a})")
            continue
        queue.append((d['g'], d['a'], d['v'], d['type']))

print(f"resolved {len(order)} artifacts")
with open(os.path.join(os.path.dirname(OUT), 'resolved.txt'), 'w') as fh:
    for g, a, v, t in order:
        fh.write(f'{a}-{v}\n')
failed = []
for g, a, v, t in order:
    ext = 'aar' if t == 'aar' else 'jar'
    rel = path_of(g, a, v, ext)
    dest = os.path.join(OUT, f"{a}-{v}.{ext}")
    if os.path.exists(dest):
        continue
    data = fetch_first(rel)
    if data is None and ext == 'aar':
        rel = path_of(g, a, v, 'jar')
        data = fetch_first(rel)
        dest = os.path.join(OUT, f"{a}-{v}.jar")
    if data is None and ext == 'jar':
        rel = path_of(g, a, v, 'aar')
        data = fetch_first(rel)
        dest = os.path.join(OUT, f"{a}-{v}.aar")
    if data is None:
        failed.append(f"{g}:{a}:{v}:{t}")
        continue
    open(dest, 'wb').write(data)
    print(f"  {g}:{a}:{v} ({ext}, {len(data)//1024} KiB)")
if failed:
    print("FAILED:", failed)
    sys.exit(1)
print("ALL OK")
