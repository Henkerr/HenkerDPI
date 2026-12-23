"""AppKit pieces the Lite menu-bar process needs on top of pystray.

app.py runs without a Dock icon, so the menu-bar item is the way back to the
window. Three things pystray does not do by itself: react when the user opens
the app again from Finder, bring an already open window forward, and draw the
icon at Retina resolution.

Everything here touches AppKit, which only tolerates its main thread; callers on
other threads go through on_main().
"""

import AppKit
import Foundation
from PyObjCTools import AppHelper

ICON_PT = 18

_delegate = None          # NSApplication does not retain its delegate


class _ReopenDelegate(Foundation.NSObject):
    def applicationShouldHandleReopen_hasVisibleWindows_(self, app, visible):
        self.on_reopen()
        return False


def on_main(fn, *args) -> None:
    AppHelper.callAfter(fn, *args)


def install_reopen_handler(callback) -> None:
    """Call `callback` when the running app is opened again from Finder.

    macOS does not start a second process for that; it only sends this event, so
    without a handler double-clicking the app would appear to do nothing.
    """
    global _delegate
    _delegate = _ReopenDelegate.alloc().init()
    _delegate.on_reopen = callback
    AppKit.NSApplication.sharedApplication().setDelegate_(_delegate)


def activate(pid: int) -> None:
    app = AppKit.NSRunningApplication.runningApplicationWithProcessIdentifier_(pid)
    if app is not None:
        app.activateWithOptions_(AppKit.NSApplicationActivateIgnoringOtherApps)


def set_crisp_icon(icon, png_path: str) -> None:
    """Replace pystray's 1x bitmap with one macOS can scale for Retina."""
    try:
        image = AppKit.NSImage.alloc().initWithContentsOfFile_(png_path)
        if image is None:
            return
        image.setSize_(Foundation.NSMakeSize(ICON_PT, ICON_PT))
        icon._status_item.button().setImage_(image)
    except Exception:
        pass              # private pystray attribute: keep its own icon
