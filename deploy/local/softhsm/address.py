# 本機用：從 pkcs11-tool 讀出的公鑰（DER 的 SubjectPublicKeyInfo，從 stdin 讀）算出未壓縮公鑰與以太坊地址，印成「公鑰 地址」一行。
# 地址的算法跟後端 Secp256k1 一樣：keccak256(X‖Y) 的後 20 bytes，小寫。
import sys

from Cryptodome.Hash import keccak  # Ubuntu 的 python3-pycryptodome 套件名稱是 Cryptodome

der = sys.stdin.buffer.read()
point = der[-65:]
if len(der) < 65 or point[0] != 0x04:
    sys.exit("讀不到未壓縮的 secp256k1 公鑰")
h = keccak.new(digest_bits=256)
h.update(point[1:])
print("0x" + point.hex(), "0x" + h.digest()[-20:].hex())
