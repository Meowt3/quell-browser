"""Check class definitions, not references (missing FIDO classes crash Gecko at startup of WebAuthn)."""
import re
import struct
import sys
import zipfile


def definitions(dex):
    def word(offset):
        return struct.unpack_from('<I', dex, offset)[0]

    strings, types = word(60), word(68)
    count, classes = word(96), word(100)
    for entry in range(classes, classes + 32 * count, 32):
        address = word(strings + 4 * word(types + 4 * word(entry)))
        while dex[address] & 128:
            address += 1
        yield dex[address + 1:dex.index(0, address + 1)]


required = {
    b'Lorg/mozilla/geckoview/WebAuthnTokenManager;',
    b'Lcom/google/android/gms/fido/fido2/api/common/Algorithm;',
    b'Lcom/google/android/gms/fido/Fido;',
    b'Lcom/google/android/gms/common/api/GoogleApiActivity;',
    b'Lcom/google/android/gms/common/GoogleApiAvailabilityLight;',
    b'Lcom/google/android/gms/tasks/Task;',
}
with zipfile.ZipFile(sys.argv[1]) as apk:
    for name in apk.namelist():
        if re.fullmatch(r'classes[0-9]*\.dex', name):
            required.difference_update(definitions(apk.read(name)))
if required:
    sys.exit('Missing WebAuthn definitions: ' + ', '.join(x.decode() for x in sorted(required)))
print('WebAuthn classes present in APK')
