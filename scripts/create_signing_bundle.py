#!/usr/bin/env python3
"""Print the one GitHub Actions Secret value for an Android signing keystore."""

import base64
import getpass
import json
import sys
from pathlib import Path

MAX_GITHUB_SECRET_BYTES = 48_000


def main() -> int:
    if len(sys.argv) != 2:
        print(f"Usage: {Path(sys.argv[0]).name} /path/to/new-keystore.jks", file=sys.stderr)
        return 2

    keystore_path = Path(sys.argv[1]).expanduser()
    if not keystore_path.is_file():
        print("Keystore file not found.", file=sys.stderr)
        return 2

    keystore_bytes = keystore_path.read_bytes()
    if keystore_bytes[:4] == bytes.fromhex("feedfeed"):
        keystore_type = "JKS"
    elif keystore_bytes[:1] == b"\x30":
        keystore_type = "PKCS12"
    else:
        print("Unsupported keystore format; expected JKS or PKCS12.", file=sys.stderr)
        return 2

    key_alias = input("Key alias (Enter to auto-select if there is only one key): ").strip()
    password = getpass.getpass(
        "One passphrase (must unlock both the keystore and its signing key): "
    )
    if not password:
        print("The passphrase cannot be empty.", file=sys.stderr)
        return 2

    bundle = {
        "format": "bl9000-signing-bundle-v1",
        "keystoreType": keystore_type,
        "keystoreBase64": base64.b64encode(keystore_bytes).decode("ascii"),
        "keyAlias": key_alias,
        "password": password,
    }
    secret_value = json.dumps(bundle, separators=(",", ":"), ensure_ascii=True)
    if len(secret_value.encode("utf-8")) > MAX_GITHUB_SECRET_BYTES:
        print("The bundled secret exceeds GitHub's 48 KB secret limit.", file=sys.stderr)
        return 2

    # This single line is the value of the sole GitHub Actions Secret.
    print(secret_value)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
