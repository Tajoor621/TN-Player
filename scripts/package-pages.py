"""Create a self-contained Pages artifact using the APK from this exact build."""
from pathlib import Path
import hashlib,json,os,re,shutil
root=Path(__file__).resolve().parents[1]
out=root/'_site'
if out.exists():shutil.rmtree(out)
out.mkdir();(out/'downloads').mkdir()
for name in ('index.html','player.html','manifest.webmanifest','pwa.js','sw.js','site.css','robots.txt','sitemap.xml'):
    shutil.copyfile(root/name,out/name)
shutil.copytree(root/'assets',out/'assets')
(out/'validation').mkdir()
shutil.copytree(root/'validation'/'reference-ui', out/'validation'/'reference-ui')
html=(out/'index.html').read_text()
previous=json.loads((root/'build-info.json').read_text())['version']
match=re.search(r'versionName\s*=\s*"([0-9][0-9A-Za-z.-]*)"', (root/'app/build.gradle.kts').read_text())
if not match:raise SystemExit('Unable to determine built application version')
version=match.group(1)
html=html.replace('TN-Player-'+previous+'-debug.apk','TN-Player-'+version+'-debug.apk')
html=html.replace('Version '+previous, 'Version '+version).replace('"softwareVersion": "'+previous+'"','"softwareVersion": "'+version+'"')
credit='<p class="status">This software uses <a href="https://ffmpeg.org/">FFmpeg</a> under LGPL 2.1 or later, with Media3, libvpx and libgav1 decoder extensions. <a href="downloads/TN-Player-native-sources.tar.xz">Download corresponding native sources and relink materials</a>. See the <a href="https://github.com/Tajoor621/TN-Player/blob/main/docs/FORMATS.md">format and decoding-path matrix</a>.</p>'
if 'TN-Player-native-sources.tar.xz' not in html:html=html.replace('</main>',credit+'\n</main>')
(out/'index.html').write_text(html)
apk=root/'app/build/outputs/apk/debug/app-debug.apk'
if not apk.is_file():raise SystemExit('Build the debug APK before packaging Pages')
name='TN-Player-'+version+'-debug.apk'
shutil.copyfile(apk,out/'downloads'/name)
sha=hashlib.sha256(apk.read_bytes()).hexdigest()
(out/'downloads/SHA256SUMS.txt').write_text(f'{sha}  {name}\n')
(out/'build-info.json').write_text(json.dumps({'app':'TN-Player','version':version,'commit':os.environ.get('GITHUB_SHA','local'),'apk_sha256':sha,'apk_bytes':apk.stat().st_size},indent=2)+'\n')
sources=root/'.native/dist/TN-Player-native-sources.tar.xz'
if not sources.is_file():raise SystemExit('Corresponding native sources must accompany APK publication')
shutil.copyfile(sources,out/'downloads'/sources.name)
info=json.loads((out/'build-info.json').read_text())
signing=apk.parent/'apk-signing.txt'
if signing.exists():
    digest=re.search(r'Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]+)',signing.read_text())
    if not digest:raise SystemExit('Missing verified APK certificate digest')
    info['apk_signer_sha256']=digest.group(1).lower()
info.update(native_sources=sources.name,native_sources_sha256=hashlib.sha256(sources.read_bytes()).hexdigest(),native_sources_bytes=sources.stat().st_size)
(out/'build-info.json').write_text(json.dumps(info,indent=2)+'\n')
with (out/'downloads/SHA256SUMS.txt').open('a') as sums:sums.write(f"{info['native_sources_sha256']}  {sources.name}\n")
(out/'.nojekyll').touch()
print('Pages artifact assembled with current APK and SHA-256 checksum.')
