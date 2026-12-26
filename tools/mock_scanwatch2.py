#!/usr/bin/env python3
"""Mock Withings ScanWatch 2: a deterministic watch-side state machine for the WPP/BLE protocol.

It speaks the watch's framing, for tracing a session by hand without BLE hardware. It models
what is understood of the protocol, so it doesn't prove what a real watch accepts. The Kotlin
unit tests use their own simulation (MockWatch.kt), not this one.

Layers modelled (the ones that matter for the association feature):
  * WPP framing: u8 0x01 | u16 cmd | u16 payload_len | payload, big-endian, TLV payload.
  * The 0xFD77 advertisement identity (salt + folded SHA1 of the advertise key).
  * The PROBE / CHALLENGE / PROBE_REPLY authentication exchange.
  * INITIAL_CONNECT, ASSOCIATION_KEYS_SET, SETUP_FINISHED, SYNC_OK, SET_TIME, BATTERY, alarm commands.

Two watch states drive the behaviour:
  FRESH       never associated; INITIAL_CONNECT is accepted and starts the setup handshake.
  ASSOCIATED  knows a secret; INITIAL_CONNECT is refused (the phone must authenticate first).

Usage as a library:
    from mock_scanwatch2 import MockWatch, Scenario
    w = MockWatch(Scenario.FRESH_PAIR)
    reply = w.step(phone_frame_bytes)      # -> watch bytes to send back, or None

Usage as a CLI (prints a hex trace of a scripted session):
    python3 mock_scanwatch2.py --scenario fresh-pair
"""
import argparse
import hashlib
import random
import struct
import sys
from enum import Enum, auto

# ---- WPP commands and objects (mirror of Wpp.kt) ----
CMD_ERROR = 256
CMD_PROBE = 257
CMD_INITIAL_CONNECT = 273
CMD_SYNC_OK = 277
CMD_CHALLENGE = 296
CMD_SYNC_REQUEST = 321
CMD_SET_TIME = 1281
CMD_BATTERY = 1284
CMD_SET_ALARMS = 325
CMD_GET_ALARMS = 326
CMD_SET_ALARM_ENABLED = 2331
CMD_SETUP_FINISHED = 275
CMD_ASSOCIATION_KEYS_SET = 308

OBJ_NULL = 256
OBJ_CMD_ERROR = 272
OBJ_PROBE_REPLY = 257
OBJ_PROBE_CHALLENGE = 290
OBJ_PROBE_CHALLENGE_RESPONSE = 291
OBJ_APP_PROBE = 298
OBJ_TIME = 1281
OBJ_BATTERY_STATUS = 1284
OBJ_ALARM = 1298
OBJ_ALARM_NAME = 1300
OBJ_ALARM_STATUS = 2329
OBJ_VERSION = 2401
OBJ_ACCOUNT_KEY = 309
OBJ_ADV_KEY = 310

CH_PHONE = 0
CH_WATCH = 1

# Fixed device identity so traces are reproducible.
DEVICE_NAME = "ScanWatch 2"
DEVICE_MAC = b"\x12\x34\x56\x78\x9a\xbc"
BATTERY_PCT = 87


class Scenario(Enum):
    """The behaviours a test can ask the mock to exhibit."""
    FRESH_PAIR = auto()          # never associated: INITIAL_CONNECT accepted, setup proceeds
    FRESH_PAIR_THEN_REAUTH = auto()  # after setup, the watch is associated and re-auth works
    ALREADY_ASSOCIATED = auto()  # INITIAL_CONNECT refused with error -5
    REFUSE_PAIRING = auto()      # INITIAL_CONNECT refused with error -1
    SYNC_REQUEST_MIDWAY = auto() # watch initiates a SYNC_REQUEST during the session
    DROP_MIDWAY = auto()         # watch stops answering (timeout path)
    CHUNKED_FRAMES = auto()      # replies are split across several notifications


def _len_prefixed(b: bytes) -> bytes:
    return bytes([len(b)]) + b


def _u8(b, off):
    return b[off], off + 1


class WatchState(Enum):
    FRESH = auto()
    ASSOCIATED = auto()
    PAIRING_IN_PROGRESS = auto()


class MockWatch:
    """A single virtual watch. Feed it phone frames with [step]; it returns watch frames."""

    def __init__(self, scenario: Scenario = Scenario.FRESH_PAIR, seed: int = 42):
        self.scenario = scenario
        self.rnd = random.Random(seed)
        self.state = WatchState.ASSOCIATED if scenario == Scenario.ALREADY_ASSOCIATED else WatchState.FRESH
        self.secret = "2EM5zNP37QzM00hmP6BFTD92nG15XwNd"  # what an associated watch checks
        self.adv_key = self.secret  # what the advertisement identity is derived from
        self.authenticated = False
        self.setup_done = False
        self.time_set = None
        self.alarms = []
        self.alarm_enabled = True
        self.battery = BATTERY_PCT
        self.sync_request_pending = self.scenario == Scenario.SYNC_REQUEST_MIDWAY
        self.dead = self.scenario == Scenario.DROP_MIDWAY
        self.challenge_sent = None
        # A phone challenge we received, to answer back.
        self._expect_phone_challenge = False

    # ---- framing ----
    @staticmethod
    def _encode(cmd: int, tlvs) -> bytes:
        payload = b"".join(struct.pack(">HH", t, len(d)) + d for t, d in tlvs)
        return struct.pack(">BHH", 1, cmd, len(payload)) + payload

    @staticmethod
    def decode(frame: bytes):
        """Decode one WPP frame -> (cmd, channel, [(type, data), ...])."""
        if len(frame) < 5 or frame[0] != 1:
            raise ValueError("not a WPP frame")
        cmd = struct.unpack(">H", frame[1:3])[0]
        ln = struct.unpack(">H", frame[3:5])[0]
        payload = frame[5:5 + ln]
        tlvs, off = [], 0
        while off + 4 <= len(payload):
            t, l = struct.unpack(">HH", payload[off:off + 4])
            tlvs.append((t, payload[off + 4:off + 4 + l]))
            off += 4 + l
        return cmd & 0x3FFF, cmd >> 14, tlvs

    # ---- advertisement identity (0xFD77 service data) ----
    def advertisement(self) -> bytes:
        """2-byte header (version, model) then a type-3 identity entry."""
        salt = bytes([0xA1, 0xB2])
        mixed = bytes((self.adv_key.encode()[i] ^ salt[i % len(salt)]) for i in range(len(self.adv_key)))
        d = hashlib.sha1(mixed).digest()
        want = bytearray(d[:2])
        for j in range(2, len(d)):
            want[j % 2] ^= d[j]
        return bytes([0x01, 0x02]) + bytes([0x34, len(salt) + 2]) + salt + bytes(want)

    def identity_matches(self, key: bytes) -> bool:
        """Same folding as WatchClient.identityMatches, for tests."""
        data = self.advertisement()
        i = 2
        while i < len(data):
            t = data[i] >> 4
            ln = data[i] & 0xF
            if i + 1 + ln > len(data):
                return False
            if t == 3 and ln == 4:
                salt = data[i + 1:i + 3]
                want = data[i + 3:i + 5]
                mixed = bytes((key[j] ^ salt[j % len(salt)]) for j in range(len(key)))
                d = hashlib.sha1(mixed).digest()
                out = bytearray(d[:len(want)])
                for j in range(len(want), len(d)):
                    out[j % len(want)] ^= d[j]
                return bytes(out) == want
            i += 1 + ln
        return False

    # ---- the state machine ----
    def step(self, frame: bytes):
        """Handle one phone frame; return the watch's reply frame bytes, or None."""
        if self.dead:
            return None
        cmd, channel, tlvs = self.decode(frame)
        d = dict(tlvs)

        if channel == CH_WATCH and cmd == CMD_SYNC_REQUEST:
            # The phone's reply to our own sync request; answering it would loop forever.
            self.sync_request_pending = False
            return None

        if cmd == CMD_PROBE:
            return self._on_probe(d)
        if cmd == CMD_CHALLENGE:
            return self._on_challenge(d)
        if cmd == CMD_INITIAL_CONNECT:
            return self._on_initial_connect()
        if cmd == CMD_SYNC_OK:
            return self._encode(CMD_SYNC_OK, [])
        if cmd == CMD_SET_TIME:
            self.time_set = d.get(OBJ_TIME)
            return self._encode(CMD_SET_TIME, [])
        if cmd == CMD_BATTERY:
            return self._encode(CMD_BATTERY, [(OBJ_BATTERY_STATUS, bytes([self.battery]))])
        if cmd == CMD_GET_ALARMS:
            tl = []
            for a in self.alarms:
                tl.append((OBJ_ALARM, bytes([a["h"], a["m"], a.get("flags", 0), 0, 0, 0, a.get("smart", 0)])))
                if a.get("name"):
                    tl.append((OBJ_ALARM_NAME, _len_prefixed(a["name"].encode())))
            tl.append((OBJ_NULL, b""))
            return self._encode(CMD_GET_ALARMS, tl)
        if cmd == CMD_SET_ALARMS:
            self.alarms = self._parse_alarms(tlvs)
            return self._encode(CMD_SET_ALARMS, [])
        if cmd == CMD_SET_ALARM_ENABLED:
            self.alarm_enabled = d.get(OBJ_ALARM_STATUS, b"\x01") != b"\x00"
            return self._encode(CMD_SET_ALARM_ENABLED, [])
        if cmd == CMD_ASSOCIATION_KEYS_SET:
            return self._on_association_keys(d)
        if cmd == CMD_SETUP_FINISHED:
            return self._on_setup_finished()
        # Unknown command: the watch stays silent (timeout on the phone side).
        return None

    def _on_probe(self, d):
        if self.state == WatchState.FRESH:
            # A fresh watch still sends a challenge; with no secret stored it accepts
            # whatever the phone answers (documented open question 3.7-1).
            self.challenge_sent = self.rnd.randbytes(16)
            self._expect_phone_challenge = True
            body = _len_prefixed(DEVICE_MAC) + _len_prefixed(self.challenge_sent)
            return self._encode(CMD_CHALLENGE, [(OBJ_PROBE_CHALLENGE, body)])
        # Associated watch: challenge with the stored secret.
        self.challenge_sent = self.rnd.randbytes(16)
        body = _len_prefixed(DEVICE_MAC) + _len_prefixed(self.challenge_sent)
        return self._encode(CMD_CHALLENGE, [(OBJ_PROBE_CHALLENGE, body)])

    def _on_challenge(self, d):
        # The phone's response TLV is length-prefixed; strip the prefix before comparing.
        resp_raw = d.get(OBJ_PROBE_CHALLENGE_RESPONSE, b"")
        resp = resp_raw[1:] if resp_raw else b""
        if self.state == WatchState.FRESH:
            # No secret to check against: accept and move on.
            self.state = WatchState.PAIRING_IN_PROGRESS
        else:
            want = hashlib.sha1(self.challenge_sent + DEVICE_MAC + self.secret.encode()).digest()
            if resp != want:
                return self._error(CMD_CHALLENGE, -1)
        # We don't verify the phone's own challenge answer (the real watch doesn't either).
        reply_body = struct.pack(">I", 0) + _len_prefixed(DEVICE_NAME.encode())
        self.authenticated = True
        return self._encode(CMD_PROBE, [(OBJ_PROBE_REPLY, reply_body)])

    def _on_initial_connect(self):
        if self.authenticated:
            # The phone proved it knows the secret; INITIAL_CONNECT is accepted.
            return self._encode(CMD_INITIAL_CONNECT, [])
        if self.state == WatchState.FRESH:
            if self.scenario == Scenario.REFUSE_PAIRING:
                return self._error(CMD_INITIAL_CONNECT, -1)
            # Accepted: the watch moves to PAIRING_IN_PROGRESS and waits for the
            # setup sequence (ASSOCIATION_KEYS_SET, SET_TIME, SETUP_FINISHED).
            self.state = WatchState.PAIRING_IN_PROGRESS
            return self._encode(CMD_INITIAL_CONNECT, [])
        # Already associated and not authenticated: refuse until the phone does.
        return self._error(CMD_INITIAL_CONNECT, -5)

    def _on_setup_finished(self):
        if self.state == WatchState.PAIRING_IN_PROGRESS:
            self.state = WatchState.ASSOCIATED
            self.setup_done = True
            return self._encode(CMD_SETUP_FINISHED, [])
        return self._error(CMD_SETUP_FINISHED, -5)

    def _on_association_keys(self, d):
        self.secret = d[OBJ_ACCOUNT_KEY][5:].decode()  # u32 account id, then a length byte
        self.adv_key = d[OBJ_ADV_KEY][1:].decode()
        return self._encode(CMD_ASSOCIATION_KEYS_SET, [])

    def _error(self, cmd: int, code: int) -> bytes:
        return self._encode(CMD_ERROR, [(OBJ_CMD_ERROR, struct.pack(">Hi", cmd, code))])

    @staticmethod
    def _parse_alarms(tlvs):
        out, cur = [], None
        for t, data in tlvs:
            if t == OBJ_ALARM and len(data) >= 7:
                cur = {"h": data[0], "m": data[1], "flags": data[2], "smart": data[6]}
                out.append(cur)
            elif t == OBJ_ALARM_NAME and cur is not None and data:
                cur["name"] = data[1:].decode()
        return out

    # ---- scripted session helpers (for the CLI trace) ----
    def run_session(self, phone_frames):
        """Feed a list of phone frames; return the list of watch replies."""
        return [r for r in (self.step(f) for f in phone_frames) if r is not None]


def _frame(cmd, tlvs=()):
    return MockWatch._encode(cmd, tlvs)


def _scenario_trace(name: str):
    """Build a deterministic (phone_frames, description) pair for a named scenario."""
    w = MockWatch(_SCENARIOS[name])
    if name == "fresh-pair":
        # Same sequence as Pairing.kt. No challenge needed on a fresh watch.
        secret = "aBcDeFgHiJkLmNoPqRsTuVwXyZ012345"
        phone = [
            _frame(CMD_INITIAL_CONNECT),
            _frame(CMD_ASSOCIATION_KEYS_SET, [(OBJ_ACCOUNT_KEY, struct.pack(">I", 123456) + _len_prefixed(secret.encode())),
                                              (OBJ_ADV_KEY, _len_prefixed(secret.encode()))]),
            _frame(CMD_SET_TIME, [(OBJ_TIME, struct.pack(">IiII", 1766000000, 3600, 1767000000, 3600))]),
            _frame(CMD_SETUP_FINISHED),
        ]
        watch = [w.step(f) for f in phone]
        return w, phone, watch
    if name == "already-associated":
        w.state = WatchState.ASSOCIATED
        phone = [_frame(CMD_INITIAL_CONNECT)]
        return w, phone, [w.step(phone[0])]
    if name == "refuse-pairing":
        phone = [_frame(CMD_INITIAL_CONNECT)]
        return w, phone, [w.step(phone[0])]
    if name == "drop-midway":
        # The watch answers the first frame then goes silent (timeout path).
        w.dead = True
        phone = [_frame(CMD_INITIAL_CONNECT)]
        return w, phone, [w.step(phone[0])]
    if name == "sync-request-midway":
        phone = [_frame(CMD_PROBE, [(OBJ_APP_PROBE, bytes([1, 1]) + struct.pack(">I", 202611020)),
                                    (2344, bytes([0x00, 0x25]))])]
        return w, phone, [w.step(phone[0])]
    if name == "chunked-frames":
        # A reply larger than the MTU, split across several notifications.
        w.state = WatchState.ASSOCIATED
        phone = [_frame(CMD_PROBE, [(OBJ_APP_PROBE, bytes([1, 1]) + struct.pack(">I", 202611020)),
                                    (2344, bytes([0x00, 0x25]))])]
        reply = w.step(phone[0])
        # Split the challenge frame into 3 chunks (as BLE notifications would).
        chunks = [reply[i:i + 8] for i in range(0, len(reply), 8)]
        return w, phone, chunks
    raise KeyError(name)


_SCENARIOS = {
    "fresh-pair": Scenario.FRESH_PAIR,
    "already-associated": Scenario.ALREADY_ASSOCIATED,
    "refuse-pairing": Scenario.REFUSE_PAIRING,
    "drop-midway": Scenario.DROP_MIDWAY,
    "sync-request-midway": Scenario.SYNC_REQUEST_MIDWAY,
    "chunked-frames": Scenario.CHUNKED_FRAMES,
}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--scenario", required=True, choices=sorted(_SCENARIOS), help="scripted session to trace")
    ap.add_argument("--hex", action="store_true", help="print frames as hex instead of decoded")
    args = ap.parse_args()

    w, phone, watch = _scenario_trace(args.scenario)
    print(f"# scenario: {args.scenario}  state: {w.state.name}")
    for i, (p, r) in enumerate(zip(phone + [None], watch + [None])):
        if p is not None:
            print(f"phone[{i}] -> {p.hex()}  {MockWatch.decode(p)}")
        if r is not None:
            try:
                print(f"watch[{i}] <- {r.hex()}  {MockWatch.decode(r)}")
            except ValueError:
                # A chunked reply: fragments are not complete frames on their own.
                print(f"watch[{i}] <- {r.hex()}  (chunk, not a full frame)")


if __name__ == "__main__":
    main()