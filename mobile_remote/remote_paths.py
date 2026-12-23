"""Build settings for the standalone Android repository. No desktop installation is required."""
import os
from pathlib import Path


def _optional(*names):
    value = next((os.environ[n].strip() for n in names if os.environ.get(n, '').strip()), '')
    return Path(value) if value else None


def android_sdk():
    return _optional('ANDROID_SDK_ROOT', 'ANDROID_HOME')


def android_jdk():
    return _optional('JAVA_HOME')


def signing_dir():
    return _optional('MW_MOBILE_SIGNING_DIR') or Path.home() / '.mw-mobile-signing'
