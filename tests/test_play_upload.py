import base64
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))

import play_upload  # noqa: E402


class PlayUploadTests(unittest.TestCase):
    def test_b64url_strips_padding_and_uses_url_safe_chars(self):
        encoded = play_upload.b64url(b"\xfb\xff\xfe")
        self.assertNotIn("=", encoded)
        self.assertNotIn("+", encoded)
        self.assertNotIn("/", encoded)

    def test_build_jwt_signing_input_has_expected_header_and_claims(self):
        signing_input = play_upload.build_jwt_signing_input(
            "release-bot@example.iam.gserviceaccount.com",
            "https://oauth2.googleapis.com/token",
            now=1_700_000_000,
        )
        parts = signing_input.split(".")
        self.assertEqual(2, len(parts))

        def decode_part(part: str) -> dict:
            pad = "=" * (-len(part) % 4)
            return json.loads(base64.urlsafe_b64decode(part + pad).decode("utf-8"))

        header = decode_part(parts[0])
        claims = decode_part(parts[1])
        self.assertEqual({"alg": "RS256", "typ": "JWT"}, header)
        self.assertEqual("release-bot@example.iam.gserviceaccount.com", claims["iss"])
        self.assertEqual(play_upload.OAUTH_SCOPE, claims["scope"])
        self.assertEqual("https://oauth2.googleapis.com/token", claims["aud"])
        self.assertEqual(1_700_000_000, claims["iat"])
        self.assertEqual(1_700_003_600, claims["exp"])

    def test_find_openssl_locates_local_binary(self):
        exe = play_upload.find_openssl()
        self.assertTrue(Path(exe).is_file())

    def test_missing_service_account_raises_clear_error(self):
        with self.assertRaises(FileNotFoundError):
            play_upload.upload_aab(
                package_name="com.vera.downloader",
                aab_path=ROOT / "app" / "build.gradle.kts",
                service_account_path=ROOT / "nonexistent-play-key.json",
            )


if __name__ == "__main__":
    unittest.main()
