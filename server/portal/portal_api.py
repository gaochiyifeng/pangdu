"""Pangdu Portal backward-compatible launcher."""
from pangdu_portal.app import PREFIX, Settings, create_app

__all__ = ["create_app", "PREFIX", "Settings"]
