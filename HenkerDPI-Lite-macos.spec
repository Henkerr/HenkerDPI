# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller spec for HenkerDPI Lite on macOS.

Same engine as HenkerDPI-macos.spec, same single page as the Windows Lite build:
app.py lives in the menu bar and opens ui.py's window on demand. An .app
directory, not --onefile, for the reasons given in HenkerDPI-macos.spec.

The bundle identifier differs from the full app's so both can be installed; the
shared lock file keeps them from running at the same time.
"""
import re

with open('config.py', encoding='utf-8') as f:
    VERSION = re.search(r'^APP_VERSION = "([^"]+)"', f.read(), re.M).group(1)

a = Analysis(
    ['app.py'],
    pathex=[],
    binaries=[],
    datas=[
        ('ui/index.html', 'ui'),
        ('ui/lite.html', 'ui'),
        ('ui/bridge.js', 'ui'),
        ('ui/logo.png', 'ui'),
        ('packaging/lite.edition', '.'),
        ('icon.png', '.'),
        ('licenses', 'licenses'),
        ('THIRD-PARTY-NOTICES.md', '.'),
        ('LICENSE', '.'),
    ],
    hiddenimports=[
        'ui',                          # imported only inside the --ui branch
        'webview.platforms.cocoa',
        'pystray._darwin',
        'macos.engine',
        'macos.autostart',
        'macos.menubar',
        'macos.selftest',
    ],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=['pydivert', 'main', 'doh', 'autotune', 'strategies',
              'tkinter', 'customtkinter', 'gui'],
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name='HenkerDPI-Lite',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    name='HenkerDPI-Lite',
)

app = BUNDLE(
    coll,
    name='HenkerDPI Lite.app',
    icon='icon.icns',
    bundle_identifier='com.henkerr.henkerdpi.lite',
    info_plist={
        'CFBundleName': 'HenkerDPI Lite',
        'CFBundleDisplayName': 'HenkerDPI Lite',
        'CFBundleShortVersionString': VERSION,
        'CFBundleVersion': VERSION,
        'NSHighResolutionCapable': True,
        # Lives in the menu bar; the window process adds itself to the Dock for
        # as long as it is open.
        'LSUIElement': True,
        'LSMinimumSystemVersion': '11.0',
        # pywebview serves the page to its own window from 127.0.0.1.
        'NSAppTransportSecurity': {'NSAllowsLocalNetworking': True},
        'NSHumanReadableCopyright': 'MIT licensed',
    },
)
