#!/usr/bin/env python3
"""Regression vector for deterministic signing-key derivation (not a release key)."""

import importlib.util
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization

SCRIPT = Path(__file__).with_name("derive_signing_keystore.py")
TEST_PHRASE = b"BL9000-only-test-vector-not-production"
EXPECTED_CERT_SHA256 = "e6de6500a757a2524aa4ad6c62a963ae2d5df896e1198df8210f33843f29994b"


def main() -> None:
    spec = importlib.util.spec_from_file_location("derive_signing_keystore", SCRIPT)
    if spec is None or spec.loader is None:
        raise SystemExit("Could not load the signing derivation helper.")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)

    key_1, cert_1 = module.make_rsa_key_and_certificate(TEST_PHRASE)
    key_2, cert_2 = module.make_rsa_key_and_certificate(TEST_PHRASE)
    if (key_1, cert_1) != (key_2, cert_2):
        raise SystemExit("Signing derivation is not deterministic.")

    certificate = x509.load_pem_x509_certificate(cert_1)
    fingerprint = certificate.fingerprint(hashes.SHA256()).hex()
    if fingerprint != EXPECTED_CERT_SHA256:
        raise SystemExit(
            "Signing derivation test vector changed; review this as a signing-key rotation."
        )

    private_key = serialization.load_pem_private_key(key_1, password=None)
    if certificate.public_key().public_numbers() != private_key.public_key().public_numbers():
        raise SystemExit("Test certificate does not match its derived private key.")

    passthrough_phrases = (
        "x",
        "{ordinary phrase, not a JSON bundle}",
        "  punctuation !? $ and preserved edge spaces  ",
        "строка с Unicode\nи второй строкой",
    )
    for phrase in passthrough_phrases:
        parsed = module.parse_signing_phrase(phrase)
        if parsed != phrase or parsed.encode("utf-8") != phrase.encode("utf-8"):
            raise SystemExit("Signing phrase parsing must preserve the exact supplied text.")
    for missing_phrase in (None, ""):
        try:
            module.parse_signing_phrase(missing_phrase)
        except ValueError:
            continue
        raise SystemExit("Only a missing or empty signing phrase should be rejected.")

    unicode_phrase = "BL9000 фраза для теста — только тест"
    store_password_1 = module.derive_keystore_password(unicode_phrase)
    store_password_2 = module.derive_keystore_password(unicode_phrase)
    if (
        store_password_1 != store_password_2
        or len(store_password_1) != 64
        or not store_password_1.isascii()
    ):
        raise SystemExit("Unicode signing phrases must derive a stable ASCII PKCS#12 password.")

    print("Deterministic signing derivation test vector passed.")


if __name__ == "__main__":
    main()
