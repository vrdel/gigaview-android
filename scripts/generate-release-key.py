#!/usr/bin/env python3
"""Create a private GigaView release key without exposing passwords in arguments."""
import os
from pathlib import Path
import secrets
import shutil
import subprocess


def main():
    root = Path(__file__).resolve().parent.parent
    directory = root / '.signing'
    keystore = directory / 'gigaview-release.p12'
    credentials = directory / 'credentials.env'
    if keystore.exists() or credentials.exists():
        raise SystemExit('Release signing files already exist; refusing to overwrite them.')
    keytool = shutil.which('keytool')
    if not keytool:
        java = shutil.which('java')
        if java:
            candidate = Path(java).resolve().parent / 'keytool'
            if candidate.is_file():
                keytool = str(candidate)
    if not keytool:
        raise SystemExit('A Java installation with keytool is required.')
    os.umask(0o077)
    directory.mkdir(mode=0o700, exist_ok=True)
    directory.chmod(0o700)
    password = secrets.token_hex(32)
    environment = os.environ.copy()
    environment['GIGAVIEW_NEW_KEY_PASSWORD'] = password
    result = subprocess.run([
        keytool, '-genkeypair', '-keystore', str(keystore), '-storetype', 'PKCS12',
        '-storepass:env', 'GIGAVIEW_NEW_KEY_PASSWORD',
        '-keypass:env', 'GIGAVIEW_NEW_KEY_PASSWORD',
        '-alias', 'gigaview-release', '-keyalg', 'RSA', '-keysize', '3072',
        '-sigalg', 'SHA256withRSA', '-validity', '10000',
        '-dname', 'CN=GigaView Android', '-noprompt',
    ], env=environment, capture_output=True, text=True)
    if result.returncode:
        raise SystemExit('keytool could not generate the release key: ' + result.stderr)
    keystore.chmod(0o600)
    with credentials.open('x') as out:
        out.write(
            "# Private release signing credentials. Back up with gigaview-release.p12.\n"
            "export GIGAVIEW_KEYSTORE='.signing/gigaview-release.p12'\n"
            "export GIGAVIEW_KEY_ALIAS='gigaview-release'\n"
            f"export GIGAVIEW_STORE_PASSWORD='{password}'\n"
            f"export GIGAVIEW_KEY_PASSWORD='{password}'\n"
        )
    credentials.chmod(0o600)
    print('Created .signing/gigaview-release.p12 and .signing/credentials.env.')
    print('Back up both files securely. Passwords were not printed.')


if __name__ == '__main__':
    main()
