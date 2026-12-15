"""Refresh the demo's OSS object list using local OSS credentials (requires oss2)."""

import hashlib
import json
import os
from pathlib import Path

import oss2


PREFIX = "games/game/test/"
MANIFEST = Path(__file__).resolve().parents[1] / "src/main/assets/game-test.json"


def manifest_entry(bucket, obj):
    # Pin the listing's representation, including multipart uploads whose ETag is not an MD5.
    body = bucket.get_object(obj.key, headers={"If-Match": f'"{obj.etag}"'})
    digest = hashlib.md5()
    size = 0
    while chunk := body.read(256 * 1024):
        digest.update(chunk)
        size += len(chunk)
    if size != obj.size:
        raise ValueError(f"Incomplete object: {obj.key}")
    return {"path": obj.key[len(PREFIX):], "size": size, "md5": digest.hexdigest()}


def main():
    key = os.environ["OSS_ACCESS_KEY_ID"]
    secret = os.environ["OSS_ACCESS_KEY_SECRET"]
    token = os.environ.get("OSS_SESSION_TOKEN")
    auth = oss2.StsAuth(key, secret, token) if token else oss2.Auth(key, secret)
    bucket = oss2.Bucket(auth, "https://oss-cn-hangzhou.aliyuncs.com", "tietie-static-res")
    entries = [
        manifest_entry(bucket, obj)
        for obj in oss2.ObjectIterator(bucket, prefix=PREFIX)
        if not obj.key.endswith("/")
    ]
    MANIFEST.write_text(json.dumps(entries, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"{len(entries)} files, {sum(entry['size'] for entry in entries)} bytes")


if __name__ == "__main__":
    main()
