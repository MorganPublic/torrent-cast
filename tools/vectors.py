"""Reference bytes for Torrent Cast's unit tests, made by the libraries its own protocol code was written
after: pychromecast (Cast), androidtvremote2 (the Google TV remote) and cryptography.

    python tools/vectors.py > app/src/test/java/app/torrentcast/Vectors.kt

Prints a Kotlin object (test source) with hex strings. The two certificates are made on the spot for made-up
names and with fixed dates: nothing in what is printed comes from the computer it was made on, or from when.
"""
import base64
import datetime
import hashlib

from androidtvremote2 import polo_pb2, remotemessage_pb2 as rm
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from pychromecast.generated.cast_channel_pb2 import CastMessage


def hx(message) -> str:
    return message.SerializeToString().hex()


out = {}

m = CastMessage()
m.protocol_version = CastMessage.CASTV2_1_0
m.source_id = "sender-0"
m.destination_id = "receiver-0"
m.namespace = "urn:x-cast:com.google.cast.tp.connection"
m.payload_type = CastMessage.STRING
m.payload_utf8 = '{"type":"CONNECT"}'
out["CAST_CONNECT"] = hx(m)


def outer():
    o = polo_pb2.OuterMessage()
    o.protocol_version = 2
    o.status = polo_pb2.OuterMessage.Status.STATUS_OK
    return o


o = outer()
o.pairing_request.client_name = "Torrent Cast"
o.pairing_request.service_name = "atvremote"
out["POLO_PAIRING_REQUEST"] = hx(o)

o = outer()
o.options.preferred_role = polo_pb2.Options.RoleType.ROLE_TYPE_INPUT
enc = o.options.input_encodings.add()
enc.type = polo_pb2.Options.Encoding.ENCODING_TYPE_HEXADECIMAL
enc.symbol_length = 6
out["POLO_OPTIONS"] = hx(o)

o = outer()
o.configuration.client_role = polo_pb2.Options.RoleType.ROLE_TYPE_INPUT
o.configuration.encoding.type = polo_pb2.Options.Encoding.ENCODING_TYPE_HEXADECIMAL
o.configuration.encoding.symbol_length = 6
out["POLO_CONFIGURATION"] = hx(o)

o = outer()
o.secret.secret = bytes(range(32))
out["POLO_SECRET"] = hx(o)

# what a TV sends during pairing
o = outer()
o.pairing_request_ack.server_name = "Living Room TV"
out["TV_PAIRING_REQUEST_ACK"] = hx(o)
o = outer()
o.configuration_ack.SetInParent()
out["TV_CONFIGURATION_ACK"] = hx(o)
o = outer()
o.secret_ack.secret = b"\x01\x02"
out["TV_SECRET_ACK"] = hx(o)
o = polo_pb2.OuterMessage()
o.protocol_version = 2
o.status = polo_pb2.OuterMessage.Status.STATUS_BAD_SECRET
out["TV_BAD_SECRET"] = hx(o)

r = rm.RemoteMessage()
r.remote_key_inject.key_code = rm.RemoteKeyCode.KEYCODE_DPAD_UP
r.remote_key_inject.direction = rm.RemoteDirection.SHORT
out["REMOTE_KEY_UP"] = hx(r)

r = rm.RemoteMessage()
r.remote_configure.code1 = 611  # PING|KEY|POWER|VOLUME|APP_LINK
r.remote_configure.device_info.unknown1 = 1
r.remote_configure.device_info.unknown2 = "1"
r.remote_configure.device_info.package_name = "atvremote"
r.remote_configure.device_info.app_version = "1.0.0"
out["REMOTE_CONFIGURE_REPLY"] = hx(r)

r = rm.RemoteMessage()
r.remote_set_active.active = 611
out["REMOTE_SET_ACTIVE_REPLY"] = hx(r)

r = rm.RemoteMessage()
r.remote_ping_response.val1 = 42
out["REMOTE_PING_RESPONSE"] = hx(r)

r = rm.RemoteMessage()
ime_object = rm.RemoteImeObject(start=2, end=2, value="hi")
edit_info = rm.RemoteEditInfo(insert=1, text_field_status=ime_object)
r.remote_ime_batch_edit.CopyFrom(rm.RemoteImeBatchEdit(ime_counter=3, field_counter=7, edit_info=[edit_info]))
out["REMOTE_TEXT_HI"] = hx(r)

r = rm.RemoteMessage()
r.remote_app_link_launch_request.app_link = "https://www.youtube.com/watch?v=abc"
out["REMOTE_APP_LINK"] = hx(r)

# what a TV sends on the remote connection
r = rm.RemoteMessage()
r.remote_configure.code1 = 639  # everything above plus IME and VOICE
r.remote_configure.device_info.model = "Chromecast"
r.remote_configure.device_info.vendor = "Google"
r.remote_configure.device_info.unknown1 = 1
r.remote_configure.device_info.unknown2 = "12"
r.remote_configure.device_info.package_name = "com.google.android.tv.remote.service"
r.remote_configure.device_info.app_version = "6.0"
out["TV_CONFIGURE"] = hx(r)
r = rm.RemoteMessage()
r.remote_set_active.SetInParent()
out["TV_SET_ACTIVE"] = hx(r)
r = rm.RemoteMessage()
r.remote_start.started = True
out["TV_START"] = hx(r)
r = rm.RemoteMessage()
r.remote_set_volume_level.volume_max = 100
r.remote_set_volume_level.volume_level = 23
r.remote_set_volume_level.volume_muted = True
r.remote_set_volume_level.player_model = "Chromecast"
out["TV_VOLUME"] = hx(r)
r = rm.RemoteMessage()
r.remote_ping_request.val1 = 42
out["TV_PING"] = hx(r)
r = rm.RemoteMessage()
r.remote_ime_key_inject.app_info.counter = 3
r.remote_ime_key_inject.app_info.app_package = "com.google.android.youtube.tv"
r.remote_ime_key_inject.text_field_status.counter_field = 7
out["TV_IME_KEY_INJECT"] = hx(r)


def selfsigned(name: str) -> x509.Certificate:
    """A certificate as androidtvremote2's generate_selfsigned_cert makes one, but for its dates: that one is
    valid from the moment it is made, which would put the time this script was run into the test's bytes."""
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
    return (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(1000)
        .not_valid_before(datetime.datetime(2026, 1, 1, tzinfo=datetime.timezone.utc))
        .not_valid_after(datetime.datetime(2036, 1, 1, tzinfo=datetime.timezone.utc))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), False)
        .add_extension(x509.SubjectAlternativeName([x509.DNSName(name)]), False)
        .sign(key, hashes.SHA256())
    )


# pairing secret: two certificates and a code that fits them
client = selfsigned("Torrent Cast (test)")
server = selfsigned("atvremote/test/test/Test TV/AA:BB:CC:DD:EE:FF")


def as_bytes(value: int) -> bytes:
    return value.to_bytes((value.bit_length() + 7) // 8, "big")


suffix = "A1B2"
h = hashlib.sha256()
for cert in (client, server):
    numbers = cert.public_key().public_numbers()
    h.update(as_bytes(numbers.n))
    h.update(as_bytes(numbers.e))
h.update(bytes.fromhex(suffix))
digest = h.digest()

print("package app.torrentcast\n")
print("/** Bytes made by pychromecast, androidtvremote2 and cryptography (tools/vectors.py writes this file). */")
print("object Vectors {")
for name, value in out.items():
    print(f'    const val {name} = "{value}"')
print(f'    const val PAIR_CODE = "{digest[0]:02X}{suffix}"')
print(f'    const val PAIR_SECRET = "{digest.hex()}"')
for name, cert in (("PAIR_CLIENT_CERT", client), ("PAIR_SERVER_CERT", server)):
    b64 = base64.b64encode(cert.public_bytes(serialization.Encoding.DER)).decode()
    chunks = [b64[i:i + 100] for i in range(0, len(b64), 100)]
    print(f"    val {name}: String = listOf(")
    for chunk in chunks:
        print(f'        "{chunk}",')
    print('    ).joinToString("")')
print("}")
