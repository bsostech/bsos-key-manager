#!/usr/bin/env python3
"""產生 third_party/ 底下的第三方聲明：DEPENDENCIES.md、NOTICES-frontend.txt、NOTICES-backend.txt。
相依有變動時在 repo 根目錄跑：python3 tools/notices/notices.py（要先在 frontend/ 跑 npm ci，且 Maven 相依已下載）。
只列會散布出去的：前端是打包進產物的 npm 套件（不含開發工具），後端是執行期的 jar（不含測試用的）。
套件的發布檔裡沒附授權檔時，從上游原始碼取來放在 third_party/licenses/，在下面的 UPSTREAM_TEXTS 登記。"""
import json, re, subprocess, zipfile
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'third_party'
LICENSE_FILE_NAME = re.compile(r'^(licen[sc]e|notice|copying)([.-].*)?$', re.I)
APACHE_END = 'END OF TERMS AND CONDITIONS'
# 只在建置時用、不進產物的前端直接相依
BUILD_ONLY = {'@tailwindcss/vite'}
# 套件自己寫的授權名稱，統一成 SPDX 的寫法
SPDX_NAMES = {'The Apache Software License, Version 2.0': 'Apache-2.0', 'Apache License, Version 2.0': 'Apache-2.0',
              'MIT License': 'MIT'}
# 照各專案公布的授權填：jar 裡查不到名稱，或查到的只是雙授權的其中一種
LICENSE_BY_MAVEN_GROUP = {
    'ch.qos.logback': 'EPL-2.0 或 LGPL-2.1',
    'jakarta.annotation': 'EPL-2.0 或 GPL-2.0（Classpath Exception）',
    'org.hdrhistogram': 'CC0-1.0 或 BSD-2-Clause',
    'org.bouncycastle': 'Bouncy Castle Licence（條款同 MIT）',
    'org.postgresql': 'BSD-2-Clause',
    'com.microsoft.sqlserver': 'MIT',
    'org.flywaydb': 'Apache-2.0', 'org.jspecify': 'Apache-2.0', 'com.zaxxer': 'Apache-2.0', 'org.yaml': 'Apache-2.0',
}
# 發布檔裡沒附授權檔的套件：授權全文從上游原始碼取，放在 third_party/licenses/。鍵是 Maven 的 groupId 或 npm 套件名。
# 套件升版時回上游確認授權沒變，再更新這裡的檔案（來源寫在 third_party/licenses/README.md）
UPSTREAM_TEXTS = {
    'ch.qos.logback': ['logback-LICENSE.txt', 'EPL-2.0.txt', 'LGPL-2.1.txt'],
    'com.microsoft.sqlserver': ['mssql-jdbc-LICENSE.txt'],
    'react-remove-scroll-bar': ['react-remove-scroll-bar-LICENSE.txt'],
}


def upstream_texts(key):
    return [(OUT / 'licenses' / name).read_text(errors='replace').strip() for name in UPSTREAM_TEXTS.get(key, [])]


@dataclass
class Package:
    name: str
    version: str
    declared: str | None      # 套件自己宣告的授權名稱，沒有就是 None
    texts: list[str]          # 套件附的授權與聲明全文
    group: str = ''           # Maven 的 groupId；npm 套件沒有

    @property
    def license(self):
        if self.group in LICENSE_BY_MAVEN_GROUP:
            return LICENSE_BY_MAVEN_GROUP[self.group]
        if self.declared:
            return SPDX_NAMES.get(self.declared, self.declared)
        joined = re.sub(r'\s+', ' ', ' '.join(self.texts))
        if any(is_apache(text) for text in self.texts):
            return 'Apache-2.0'
        if 'Permission is hereby granted, free of charge' in joined:
            return 'MIT'
        return '見聲明全文'


def is_apache(text):
    return 'Apache License' in text and 'Version 2.0, January 2004' in text and APACHE_END in text


def without_apache_terms(text):
    """Apache-2.0 條文與 repo 根目錄的 LICENSE 相同，不重複收錄；條文後面附的其他聲明要留。"""
    if not is_apache(text):
        return text
    after = text[text.index(APACHE_END) + len(APACHE_END):]
    after = re.sub(r'^.*?APPENDIX: How to apply the Apache License.*?limitations under the License\.', '', after, flags=re.S).strip()
    return 'Apache License 2.0，條文見 repo 根目錄的 LICENSE。' + ('\n\n' + after if after else '')


def frontend_packages():
    """從 package-lock 走訪 dependencies（不走 optional 與 peer），結果不隨開發機的作業系統而變。"""
    frontend = ROOT / 'frontend'
    locked = json.loads((frontend / 'package-lock.json').read_text())['packages']
    to_visit = [f'node_modules/{name}' for name in locked['']['dependencies'] if name not in BUILD_ONLY]
    visited, packages = set(), []
    while to_visit:
        path = to_visit.pop()
        if path in visited:
            continue
        visited.add(path)
        for dependency in locked[path].get('dependencies', {}):
            base = path
            while True:   # 先找自己底下的 node_modules，再一層層往上
                candidate = f'{base}/node_modules/{dependency}' if base else f'node_modules/{dependency}'
                if candidate in locked:
                    to_visit.append(candidate)
                    break
                if not base:
                    break
                base = base.rpartition('/node_modules/')[0]
        texts = [f.read_text(errors='replace').strip() for f in sorted((frontend / path).iterdir())
                 if f.is_file() and LICENSE_FILE_NAME.match(f.name)]
        name = path.rpartition('node_modules/')[2]
        packages.append(Package(name, locked[path]['version'], locked[path].get('license'), texts or upstream_texts(name)))
    return packages


def backend_packages():
    listing = ROOT / 'backend' / 'target' / 'runtime-deps.txt'
    subprocess.run(['./mvnw', '-q', 'dependency:list', '-DincludeScope=runtime', '-DoutputAbsoluteArtifactFilename=true',
                    f'-DoutputFile={listing}'], cwd=ROOT / 'backend', check=True)
    packages = []
    for line in re.finditer(r'^\s+([\w.-]+):([\w.-]+):jar:(?:[\w.-]+:)?([\w.-]+):(?:compile|runtime|provided|system):(\S+\.jar)', listing.read_text(), re.M):
        group, artifact, version, jar_path = line.groups()
        with zipfile.ZipFile(jar_path) as jar:
            entries = sorted(n for n in jar.namelist()
                             if n.startswith('META-INF/') and n.count('/') == 1 and LICENSE_FILE_NAME.match(n.split('/')[1]))
            texts = [jar.read(n).decode(errors='replace').strip() for n in entries]
            pom = next((n for n in jar.namelist() if n.endswith(f'/{group}/{artifact}/pom.xml')), None)
            declared = re.search(r'<licenses>.*?<name>(.*?)</name>', jar.read(pom).decode(errors='replace'), re.S) if pom else None
        packages.append(Package(f'{group}:{artifact}', version, declared.group(1).strip() if declared else None, texts or upstream_texts(group), group))
    return packages


def notices(title, packages):
    separator = '=' * 78
    sections = [f'{title}\n\n由 tools/notices/notices.py 產生，不要手改。字型列在 NOTICE，授權全文在 third_party/fonts/。\n']
    for package in packages:
        body = '\n\n'.join(map(without_apache_terms, package.texts)) or (
            '（套件內沒有附授權檔。）Apache License 2.0，條文見 repo 根目錄的 LICENSE。' if package.license == 'Apache-2.0'
            else '（套件內沒有附授權檔，授權名稱見上一行；上一行也查不到時，請到套件的官方來源確認）')
        sections.append(f'{separator}\n{package.name} {package.version}\n授權：{package.license}\n{"-" * 78}\n{body}\n')
    return '\n'.join(sections)


def main():
    parts = [('frontend', 'BSOS Key Manager 管理後台所含的第三方軟體', frontend_packages()),
             ('backend', 'BSOS Key Manager 後端所含的第三方軟體', backend_packages())]
    OUT.mkdir(exist_ok=True)
    rows = []
    for part, title, found in parts:
        # 同一個版本可能裝在 node_modules 的好幾層，只列一次
        packages = list({(p.name, p.version): p for p in sorted(found, key=lambda p: (p.name, p.version))}.values())
        (OUT / f'NOTICES-{part}.txt').write_text(notices(title, packages))
        rows += [(p.name, p.version, p.license, part) for p in packages]
        print(part, len(packages))
    table = '\n'.join(f'| `{name}` | {version} | {license} | {part} |' for name, version, license, part in sorted(rows))
    (OUT / 'DEPENDENCIES.md').write_text(
        '# 第三方相依\n\n會散布出去的第三方程式：前端是打包進產物的 npm 套件，後端是執行期的 jar。\n'
        '由 `tools/notices/notices.py` 產生，不要手改；授權全文在旁邊的 `NOTICES-*.txt`。\n\n'
        '| 套件 | 版本 | 授權 | 用在 |\n|---|---|---|---|\n' + table + '\n')


if __name__ == '__main__':
    main()
