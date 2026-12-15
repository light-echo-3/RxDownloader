import hashlib
import io
import unittest
from types import SimpleNamespace
from unittest.mock import Mock

from refresh_game_test import PREFIX, manifest_entry


class ManifestEntryTest(unittest.TestCase):
    def test_hashes_the_listed_version_including_multipart_objects(self):
        data = b"game asset" * 32_768
        obj = SimpleNamespace(key=PREFIX + "game.zip", etag="multipart-2", size=len(data))
        bucket = Mock()
        bucket.get_object.return_value = io.BytesIO(data)
        self.assertEqual(
            {"path": "game.zip", "size": len(data), "md5": hashlib.md5(data).hexdigest()},
            manifest_entry(bucket, obj),
        )
        bucket.get_object.assert_called_once_with(obj.key, headers={"If-Match": '"multipart-2"'})

    def test_truncated_object_cannot_supply_a_manifest_digest(self):
        obj = SimpleNamespace(key=PREFIX + "game.zip", etag="v1", size=9)
        bucket = Mock()
        bucket.get_object.return_value = io.BytesIO(b"short")
        with self.assertRaises(ValueError):
            manifest_entry(bucket, obj)
