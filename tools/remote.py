"""Makes signed recovery requests for KidLock (see "Recovery from a computer" in the README).

The private key is read from the environment variable KIDLOCK_REMOTE_KEY (PEM text), so it never has to be in a
file. Needs the "cryptography" package.

  python tools/remote.py new-key                    print a new private key; keep it in a password manager
  python tools/remote.py public-key                 print its public half, for the setup of a device
  python tools/remote.py request unlock --device <device>
  python tools/remote.py request set-pin --device <device> --device-key <key>    reads the PIN from standard input
  python tools/remote.py answer --answer-key <key>                               checks an answer on standard input

The actions are unlock, set-pin, set-kidlock-pin, debugging and cancel. A request is printed as one line of JSON.
"""
import argparse
import base64
import json
import os
import re
import sys
import time

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding

PURPOSE = b"KidLock remote v1\n"  # the same as in RemoteRequest.kt
ANSWER_PURPOSE = b"KidLock answer v1\n"  # the same as in Remote.kt
ACTIONS = {"unlock": False, "set-pin": True, "set-kidlock-pin": True, "debugging": False, "cancel": False}  # True: takes a PIN


def b64(data):
    return base64.b64encode(data).decode()


def new_key():
    # P-256 is what every Android key store supports.
    # nosemgrep: python.cryptography.security.insufficient-ec-key-size.insufficient-ec-key-size
    return ec.generate_private_key(ec.SECP256R1()).private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()).decode()


def public_key(pem):
    key = serialization.load_pem_private_key(pem.encode(), None)
    return b64(key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo))


def request(pem, device, action, pin=None, device_key=None, minutes=60, now=None):
    """The request as (id, JSON text). The id is the time in milliseconds, so a newer request always has a higher one."""
    if ACTIONS[action] != (pin is not None):
        raise ValueError(f"{action} {'needs' if ACTIONS[action] else 'takes no'} PIN")
    if pin is not None and not re.fullmatch(r"[0-9]{4,16}", pin):
        raise ValueError("The PIN must be 4 to 16 digits.")
    if not 1 <= minutes <= 23 * 60:
        raise ValueError("A request can be valid for 1 minute to 23 hours.")
    now = int(time.time() * 1000) if now is None else now
    body = {"device": device, "id": now, "action": action, "expires": now + minutes * 60_000}
    if pin is not None:
        key = serialization.load_der_public_key(base64.b64decode(device_key))
        # SHA-1 only inside MGF1, where collisions do not matter; some Android versions accept nothing else there.
        # nosemgrep: python.cryptography.security.insecure-hash-algorithms.insecure-hash-algorithm-sha1
        oaep = padding.OAEP(mgf=padding.MGF1(hashes.SHA1()), algorithm=hashes.SHA256(), label=None)
        body["secret"] = b64(key.encrypt(pin.encode(), oaep))
    data = json.dumps(body).encode()
    sig = serialization.load_pem_private_key(pem.encode(), None).sign(PURPOSE + data, ec.ECDSA(hashes.SHA256()))
    return now, json.dumps({"body": b64(data), "sig": b64(sig)})


def read_answer(text, answer_key):
    """What the device said, as {"id": ..., "result": ...}. None when it was not signed by that device."""
    try:
        outer = json.loads(text)
        body = base64.b64decode(outer["body"], validate=True)
        key = serialization.load_der_public_key(base64.b64decode(answer_key))
        key.verify(base64.b64decode(outer["sig"], validate=True), ANSWER_PURPOSE + body, ec.ECDSA(hashes.SHA256()))
        return json.loads(body)
    except (ValueError, KeyError, TypeError, RecursionError, InvalidSignature):
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("new-key")
    commands.add_parser("public-key")
    ask = commands.add_parser("request")
    ask.add_argument("action", choices=ACTIONS)
    ask.add_argument("--device", required=True)
    ask.add_argument("--device-key", help="the key= value from remote-status, for the actions with a PIN")
    ask.add_argument("--minutes", type=int, default=60, help="how long it stays valid")
    check = commands.add_parser("answer")
    check.add_argument("--answer-key", required=True, help="the answer_key= value from remote-status")
    args = parser.parse_args()
    if args.command == "new-key":
        return print(new_key())
    if args.command == "answer":
        said = read_answer(sys.stdin.read(), args.answer_key) or sys.exit("This answer is not from that device.")
        return print(json.dumps(said))
    pem = os.environ.get("KIDLOCK_REMOTE_KEY") or sys.exit("Set KIDLOCK_REMOTE_KEY first.")
    if args.command == "public-key":
        return print(public_key(pem))
    pin = sys.stdin.readline().strip() if ACTIONS[args.action] else None
    if pin is not None and not args.device_key:
        sys.exit("--device-key is needed for a PIN.")
    try:
        print(request(pem, args.device, args.action, pin, args.device_key, args.minutes)[1])
    except ValueError as e:
        sys.exit(str(e))


if __name__ == "__main__":
    main()
