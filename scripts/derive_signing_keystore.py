#!/usr/bin/env python3
"""Derive a stable BL9000 Android signing keystore from one secret phrase.

The phrase is the sole secret. A PBKDF2-derived seed feeds a deterministic
HMAC-SHA-256 byte stream to the pinned PyCryptodome RSA generator. PyCA
cryptography builds a fixed self-signed certificate; OpenSSL packages both as
a temporary PKCS#12 file. The same phrase and pinned dependencies therefore
produce the same signing identity on every run.

The phrase must be high entropy (six or more randomly selected words are
recommended), is read only from ANDROID_SIGNING_BUNDLE, and is never printed.
"""

import hashlib
import hmac
import os
import subprocess
import sys
import tempfile
from datetime import datetime
from pathlib import Path

from Crypto.PublicKey import RSA
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.x509.oid import NameOID

PBKDF2_ITERATIONS = 300_000
RSA_BITS = 2048
RSA_PUBLIC_EXPONENT = 65_537
DOMAIN = b"BL9000-ROOT-ASSISTANT-SIGNING-V1:"


def parse_signing_phrase(value: str | None) -> str:
    """Return the secret exactly as supplied, requiring only a non-empty value."""
    if value is None or value == "":
        raise ValueError("ANDROID_SIGNING_BUNDLE must not be empty.")
    return value


def derive_keystore_password(phrase: str) -> str:
    """Derive an ASCII PKCS#12 password without changing the source phrase."""
    return hashlib.pbkdf2_hmac(
        "sha256",
        phrase.encode("utf-8"),
        DOMAIN + b"pkcs12-password",
        PBKDF2_ITERATIONS,
        dklen=32,
    ).hex()


def make_deterministic_randfunc(seed: bytes):
    """Return a reproducible HMAC-SHA-256 stream for PyCryptodome RSA.generate."""
    key = hashlib.pbkdf2_hmac(
        "sha256", seed, DOMAIN + b"rsa-seed", PBKDF2_ITERATIONS, dklen=32
    )
    counter = 0
    buffered = bytearray()

    def random_bytes(length: int) -> bytes:
        nonlocal counter
        if length < 0:
            raise ValueError("Random byte count cannot be negative.")
        while len(buffered) < length:
            block = hmac.new(
                key,
                DOMAIN + b"rsa-stream:" + counter.to_bytes(8, "big"),
                hashlib.sha256,
            ).digest()
            buffered.extend(block)
            counter += 1
        output = bytes(buffered[:length])
        del buffered[:length]
        return output

    return random_bytes


def make_rsa_key_and_certificate(seed: bytes) -> tuple[bytes, bytes]:
    key = RSA.generate(
        RSA_BITS,
        randfunc=make_deterministic_randfunc(seed),
        e=RSA_PUBLIC_EXPONENT,
    )
    private_key_pem = key.export_key(format="PEM", pkcs=1)
    private_key = serialization.load_pem_private_key(private_key_pem, password=None)

    subject = x509.Name(
        [
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "BL9000"),
            x509.NameAttribute(NameOID.COMMON_NAME, "BL9000 Root Assistant"),
        ]
    )
    serial = max(
        1,
        int.from_bytes(
            hashlib.sha256(b"BL9000-ROOT-ASSISTANT-CERT:" + seed).digest()[:16],
            "big",
        )
        >> 1,
    )
    certificate = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(private_key.public_key())
        .serial_number(serial)
        .not_valid_before(datetime(2025, 1, 1))
        .not_valid_after(datetime(2049, 12, 31, 23, 59, 59))
        .sign(private_key, hashes.SHA256())
    )
    return private_key_pem, certificate.public_bytes(serialization.Encoding.PEM)


def main() -> int:
    if len(sys.argv) != 3:
        print(
            "Usage: derive_signing_keystore.py /path/to/output.p12 /path/to/password-file",
            file=sys.stderr,
        )
        return 2

    try:
        phrase = parse_signing_phrase(os.environ.get("ANDROID_SIGNING_BUNDLE"))
    except ValueError as error:
        print(str(error), file=sys.stderr)
        return 2

    output_path = Path(sys.argv[1]).expanduser().resolve()
    password_path = Path(sys.argv[2]).expanduser().resolve()
    if output_path == password_path:
        print("Keystore and password file must use separate paths.", file=sys.stderr)
        return 2
    output_path.parent.mkdir(parents=True, exist_ok=True)
    password_path.parent.mkdir(parents=True, exist_ok=True)
    phrase_bytes = phrase.encode("utf-8")
    store_password = derive_keystore_password(phrase)
    private_key_pem, certificate_pem = make_rsa_key_and_certificate(phrase_bytes)

    try:
        with tempfile.TemporaryDirectory(prefix="bl9000-signing-") as directory:
            temp_dir = Path(directory)
            private_key_path = temp_dir / "private-key.pem"
            certificate_path = temp_dir / "certificate.pem"
            private_key_path.write_bytes(private_key_pem)
            certificate_path.write_bytes(certificate_pem)
            private_key_path.chmod(0o600)
            certificate_path.chmod(0o600)
            password_path.write_text(store_password + "\n", encoding="ascii")
            password_path.chmod(0o600)

            env = os.environ.copy()
            env.pop("ANDROID_SIGNING_BUNDLE", None)
            env["BL9000_P12_PASSOUT"] = store_password
            previous_umask = os.umask(0o077)
            try:
                subprocess.run(
                    [
                        "openssl",
                        "pkcs12",
                        "-export",
                        "-in",
                        str(certificate_path),
                        "-inkey",
                        str(private_key_path),
                        "-name",
                        "bl9000",
                        "-passout",
                        "env:BL9000_P12_PASSOUT",
                        "-out",
                        str(output_path),
                    ],
                    check=True,
                    env=env,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.PIPE,
                )
            finally:
                os.umask(previous_umask)
    except (OSError, subprocess.CalledProcessError):
        print("Could not create the deterministic PKCS#12 signing keystore.", file=sys.stderr)
        return 1

    output_path.chmod(0o600)
    print("Deterministic BL9000 signing keystore created in the temporary build directory.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
