"""Login item for the macOS Lite app (a per-user LaunchAgent).

gui.py manages its own agent for the full app. Lite has a different bundle and a
different label, so installing one never rewrites or removes the other's choice.

Only the plist is written or deleted. launchctl is deliberately not called:
bootstrapping an agent with RunAtLoad starts a second copy on the spot, and
booting one out kills this very process when launchd is what started it. The
file alone is enough, launchd reads it at the next login.
"""

import os
import plistlib
import sys

from config import resolve_home

LABEL = "com.henkerr.henkerdpi.lite"


def agent_path() -> str:
    return os.path.join(resolve_home(), "Library", "LaunchAgents", LABEL + ".plist")


def program_arguments() -> list:
    if getattr(sys, "frozen", False):
        return [sys.executable, "--autostart"]
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    return [sys.executable, os.path.join(root, "app.py"), "--autostart"]


def path_is_temporary(executable: str) -> bool:
    """True when the app runs from somewhere that will be gone at next login.

    A quarantined app opened outside /Applications runs from a randomised
    AppTranslocation path, and one opened straight from the DMG lives on a
    volume that gets ejected. A login item to either fails silently forever.
    """
    return "/AppTranslocation/" in executable or executable.startswith("/Volumes/")


def set_enabled(enabled: bool) -> bool:
    """Make the login item match `enabled`. Returns True on success."""
    path = agent_path()
    if not enabled:
        try:
            os.remove(path)
        except FileNotFoundError:
            pass
        except OSError:
            return False
        return True
    args = program_arguments()
    if path_is_temporary(args[0]):
        return False
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp = path + ".tmp"
        with open(tmp, "wb") as f:
            plistlib.dump({
                "Label": LABEL,
                "ProgramArguments": args,
                "RunAtLoad": True,
                "LimitLoadToSessionType": "Aqua",
                "ProcessType": "Interactive",
            }, f)
        os.replace(tmp, path)
    except OSError:
        return False
    return True
