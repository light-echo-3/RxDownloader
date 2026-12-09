"""Refresh the demo's OSS object list using local OSS credentials (requires oss2)."""

import json
import os
from pathlib import Path

import oss2


PREFIX = "games/game/test/"
MANIFEST = Path(__file__).resolve().parents[1] / "src/main/assets/game-test.json"


def main():
    key = os.environ["OSS_ACCESS_KEY_ID"]
    secret = os.environ["OSS_ACCESS_KEY_SECRET"]
    token = os.environ.get("OSS_SESSION_TOKEN")
    auth = oss2.StsAuth(key, secret, token) if token else oss2.Auth(key, secret)
    bucket = oss2.Bucket(auth, "https://oss-cn-hangzhou.aliyuncs.com", "tietie-static-res")
    entries = [
        {"path": obj.key[len(PREFIX):], "size": obj.size}
        for obj in oss2.ObjectIterator(bucket, prefix=PREFIX)
        if not obj.key.endswith("/")
    ]
    MANIFEST.write_text(json.dumps(entries, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"{len(entries)} files, {sum(entry['size'] for entry in entries)} bytes")


if __name__ == "__main__":
    main()
