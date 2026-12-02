#!/usr/bin/env python3
"""Build this dependency-free app with SDK tools, then verify its release signature."""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile


def run(command, capture=False):
    return subprocess.run([str(x) for x in command], check=True,
                          stdout=subprocess.PIPE if capture else None,
                          text=True).stdout


def main():
    root = Path(__file__).resolve().parent.parent
    os.chdir(root)
    sdk_value = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    if not sdk_value and (root / 'local.properties').exists():
        match = re.search(r'^sdk\.dir=(.+)$', (root / 'local.properties').read_text(), re.M)
        if match:
            sdk_value = match.group(1).strip().replace('\\:', ':').replace('\\ ', ' ')
    if len(sys.argv) > 1:
        raise SystemExit('Set ANDROID_HOME or local.properties; this script takes no arguments.')
    if not sdk_value:
        raise SystemExit('Set ANDROID_HOME or sdk.dir in local.properties.')
    sdk = Path(sdk_value)
    tools = sdk / 'build-tools/35.0.0'
    configuration = (root / 'app/build.gradle').read_text()
    def value(pattern):
        match = re.search(pattern, configuration)
        if not match:
            raise SystemExit('Unsupported build configuration: ' + pattern)
        return match.group(1)
    package = value(r"applicationId\s+'([^']+)'")
    version = value(r"versionName\s+'([^']+)'")
    code = value(r'versionCode\s+(\d+)')
    minimum = value(r'minSdk\s+(\d+)')
    target = value(r'targetSdk\s+(\d+)')
    compile_sdk = value(r'compileSdk\s+(\d+)')
    if re.search(r'\bdependencies\s*\{', configuration):
        raise SystemExit('This SDK-only fallback does not resolve external dependencies. Use Gradle.')
    platform = sdk / f'platforms/android-{compile_sdk}/android.jar'
    for name in ['aapt2', 'd8', 'zipalign', 'apksigner']:
        if not (tools / name).is_file():
            raise SystemExit(f'Missing SDK tool: {tools / name}')
    jdk = Path(os.environ['JAVA_HOME']) / 'bin' if os.environ.get('JAVA_HOME') else None
    def java_tool(name):
        path = str(jdk / name) if jdk else shutil.which(name)
        if not path:
            raise SystemExit(f'A full JDK with {name} is required.')
        return path
    for key in ['GIGAVIEW_KEYSTORE', 'GIGAVIEW_KEY_ALIAS', 'GIGAVIEW_STORE_PASSWORD', 'GIGAVIEW_KEY_PASSWORD']:
        if not os.environ.get(key):
            raise SystemExit(f'Missing {key}; run sh scripts/build-release-sdk.sh to load local credentials.')
    keystore = Path(os.environ['GIGAVIEW_KEYSTORE'])
    if not keystore.is_file():
        raise SystemExit('Release keystore does not exist.')
    work = root / 'build/sdk-release'
    if work.exists():
        shutil.rmtree(work)
    for name in ['classes', 'generated', 'dex']:
        (work / name).mkdir(parents=True, exist_ok=True)
    ns = 'http://schemas.android.com/apk/res/android'
    ET.register_namespace('android', ns)
    tree = ET.parse(root / 'app/src/main/AndroidManifest.xml')
    manifest = tree.getroot()
    manifest.set('package', package)
    manifest.set(f'{{{ns}}}versionName', version)
    manifest.set(f'{{{ns}}}versionCode', code)
    manifest.insert(0, ET.Element('uses-sdk', {f'{{{ns}}}minSdkVersion': minimum,
                                             f'{{{ns}}}targetSdkVersion': target}))
    manifest.find('application').set(f'{{{ns}}}debuggable', 'false')
    tree.write(work / 'AndroidManifest.xml', encoding='utf-8', xml_declaration=True)
    print('Compiling resources and Java sources...', flush=True)
    run([tools / 'aapt2', 'compile', '--dir', root / 'app/src/main/res', '-o', work / 'resources.zip'])
    command = [tools / 'aapt2', 'link', '-o', work / 'resources.apk', '-I', platform,
               '--manifest', work / 'AndroidManifest.xml', '--java', work / 'generated', work / 'resources.zip']
    assets = root / 'app/src/main/assets'
    if assets.is_dir():
        command.extend(['-A', assets])
    run(command)
    sources = sorted((root / 'app/src/main/java').rglob('*.java')) + sorted((work / 'generated').rglob('*.java'))
    run([java_tool('javac'), '--release', '17', '-encoding', 'UTF-8', '-classpath',
         str(platform) + os.pathsep + str(tools / 'core-lambda-stubs.jar'), '-d', work / 'classes', *sources])
    run([java_tool('jar'), '--create', '--file', work / 'classes.jar', '-C', work / 'classes', '.'])
    print('Generating release DEX and signing...', flush=True)
    run([tools / 'd8', '--release', '--min-api', minimum, '--lib', platform,
         '--output', work / 'dex', work / 'classes.jar'])
    shutil.copyfile(work / 'resources.apk', work / 'unsigned.apk')
    with zipfile.ZipFile(work / 'unsigned.apk', 'a', compression=zipfile.ZIP_DEFLATED) as archive:
        for dex in sorted((work / 'dex').glob('classes*.dex')):
            archive.write(dex, dex.name)
    run([tools / 'zipalign', '-f', '-P', '16', '4', work / 'unsigned.apk', work / 'aligned.apk'])
    run([tools / 'apksigner', 'sign', '--ks', keystore, '--ks-key-alias', os.environ['GIGAVIEW_KEY_ALIAS'],
         '--ks-pass', 'env:GIGAVIEW_STORE_PASSWORD', '--key-pass', 'env:GIGAVIEW_KEY_PASSWORD',
         '--min-sdk-version', minimum, '--v1-signing-enabled', 'false', '--v2-signing-enabled', 'true',
         '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false', '--out', work / 'release.apk', work / 'aligned.apk'])
    verified = run([tools / 'apksigner', 'verify', '--verbose', '--print-certs', work / 'release.apk'], True)
    certificate = subprocess.check_output([java_tool('keytool'), '-exportcert', '-keystore', str(keystore),
                                          '-alias', os.environ['GIGAVIEW_KEY_ALIAS'], '-storepass:env', 'GIGAVIEW_STORE_PASSWORD'])
    fingerprint = hashlib.sha256(certificate).hexdigest()
    if fingerprint not in verified or 'v2): true' not in verified or 'v3): true' not in verified:
        raise SystemExit('Release signature verification failed.')
    run([tools / 'zipalign', '-c', '-P', '16', '4', work / 'release.apk'])
    xml = run([tools / 'aapt2', 'dump', 'xmltree', work / 'release.apk', '--file', 'AndroidManifest.xml'], True)
    debug = [line for line in xml.splitlines() if ':debuggable(' in line]
    if len(debug) != 1 or debug[0].rsplit('=', 1)[1].strip() != 'false':
        raise SystemExit('Release APK must not be debuggable.')
    with zipfile.ZipFile(work / 'release.apk') as archive:
        if archive.testzip() is not None or 'classes.dex' not in archive.namelist():
            raise SystemExit('Invalid APK contents.')
    dist = root / 'dist'
    dist.mkdir(exist_ok=True)
    output = dist / 'gigaview-release.apk'
    shutil.copyfile(work / 'release.apk', output)
    shutil.copyfile(output, dist / f'gigaview-{version}-release.apk')
    checksum = hashlib.sha256(output.read_bytes()).hexdigest()
    (dist / 'gigaview-release.apk.sha256').write_text(f'{checksum}  gigaview-release.apk\n')
    (dist / 'gigaview-release.build-info.txt').write_text(
        f'GigaView {version} ({code})\nPackage: {package}\nMinimum SDK: {minimum}; target SDK: {target}\n'
        f'Debuggable: false\nBuild: JDK javac + AAPT2 + D8 --release + zipalign + apksigner\n'
        f'Signing: APK v2 and v3 verified\nSigner SHA-256: {fingerprint}\nAPK SHA-256: {checksum}\n'
        'Android lint and device instrumentation were not run by this SDK-only build.\n')
    print(f'Verified signed release: {output}\nVersion: {version} ({code}); bytes: {output.stat().st_size}\nSHA-256: {checksum}')


if __name__ == '__main__':
    main()
