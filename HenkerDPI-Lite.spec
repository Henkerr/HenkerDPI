# -*- mode: python ; coding: utf-8 -*-
# HenkerDPI Lite: the same engine and core (app.py) as HenkerDPI-webview.spec,
# with one plain window and nothing else. Only the Lite page and the bridge are
# bundled - no other themes, no game - and the "lite.edition" marker makes
# config.IS_LITE true, which pins the Lite page and turns the updater off (a
# Lite exe must never replace itself with the full HenkerDPI.exe).

a = Analysis(
    ['app.py'],
    pathex=[],
    binaries=[],
    datas=[
        ('ui/index.html', 'ui'),
        ('ui/lite.html', 'ui'),
        ('ui/bridge.js', 'ui'),
        ('ui/logo.png', 'ui'),
        ('packaging/lite.edition', '.'),  # the marker config.IS_LITE looks for (kept out
                                          # of the source root so a source run stays full)
        ('icon.ico', '.'),
        ('icon.png', '.'),
        ('licenses', 'licenses'),
        ('THIRD-PARTY-NOTICES.md', '.'),
        ('LICENSE', '.'),
    ],
    hiddenimports=[
        'ui',                          # imported only inside the --ui branch
        'webview.platforms.edgechromium',
        'webview.platforms.winforms',
        'pystray._win32',
        'clr',
    ],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=['macos'],               # Windows build: the macOS engine is dead weight
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='HenkerDPI-Lite',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    icon='icon.ico',
    uac_admin=True,
    version='version_info_lite.txt',
)
