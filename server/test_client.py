"""Command-line test client for SecureChat.

Mirrors the Android client's end-to-end crypto exactly:
    X25519 key exchange -> HKDF-SHA256 (salt=zeros, info="secure-chat-v1") -> AES-256-GCM.

Useful for verifying the relay server and the crypto handshake without a phone:

    # terminal 1
    python server.py

    # terminal 2
    python test_client.py ws://127.0.0.1:9000 alice
    # terminal 3
    python test_client.py ws://127.0.0.1:9000 bob

Then in alice's terminal type: /search bob, /chat bob, then plain text lines.
"""

import asyncio
import base64
import json
import os
import sys

import websockets
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

INFO = b"secure-chat-v1"


def b64e(b: bytes) -> str:
    return base64.b64encode(b).decode("ascii")


def b64d(s: str) -> bytes:
    return base64.b64decode(s)


class Client:
    def __init__(self, url: str, nickname: str):
        self.url = url
        self.nickname = nickname
        self.priv = X25519PrivateKey.generate()
        self.pub_b64 = b64e(
            self.priv.public_key().public_bytes(
                serialization.Encoding.Raw, serialization.PublicFormat.Raw
            )
        )
        self.ws = None
        self.user_id = None
        self.peer = None          # current peer user_id
        self.peer_pub = {}        # user_id -> public_key bytes

    def derive(self, peer_pub_b64: str) -> bytes:
        peer = X25519PublicKey.from_public_bytes(b64d(peer_pub_b64))
        shared = self.priv.exchange(peer)
        return HKDF(algorithm=hashes.SHA256(), length=32, salt=None, info=INFO).derive(shared)

    def encrypt(self, key: bytes, plaintext: bytes, aad: bytes):
        nonce = os.urandom(12)
        ct = AESGCM(key).encrypt(nonce, plaintext, aad)
        return b64e(nonce), b64e(ct)

    def decrypt(self, key: bytes, nonce_b64: str, ct_b64: str, aad: bytes) -> bytes:
        return AESGCM(key).decrypt(b64d(nonce_b64), b64d(ct_b64), aad)

    async def connect(self):
        self.ws = await websockets.connect(self.url)
        await self.ws.send(json.dumps({
            "type": "register",
            "nickname": self.nickname,
            "publicKey": self.pub_b64,
        }))
        msg = json.loads(await self.ws.recv())
        if msg["type"] == "error":
            raise RuntimeError(msg["message"])
        self.user_id = msg["userId"]

    async def send(self, obj):
        await self.ws.send(json.dumps(obj))

    async def recv(self):
        return json.loads(await self.ws.recv())

    async def search(self, q):
        await self.send({"type": "search", "query": q})
        return await self.recv()

    async def send_message(self, text: str):
        if self.peer not in self.peer_pub:
            print("(尚未获得对方公钥，请先 /search 并 /chat <昵称>)")
            return
        key = self.derive(self.peer_pub[self.peer])
        aad = f"{self.user_id}|{self.peer}".encode()
        nonce, ct = self.encrypt(key, text.encode(), aad)
        await self.send({
            "type": "message",
            "to": self.peer,
            "nonce": nonce,
            "ciphertext": ct,
        })


async def input_loop(client: Client):
    loop = asyncio.get_running_loop()
    print(f"已注册: 昵称={client.nickname}  userId={client.user_id}")
    print("命令: /search <关键字>  /chat <userId>  直接输入文字即发送")
    while True:
        line = await loop.run_in_executor(None, sys.stdin.readline)
        line = line.strip()
        if not line:
            continue
        if line.startswith("/search"):
            q = line[len("/search"):].strip()
            res = await client.search(q)
            if res["type"] == "search_result":
                for r in res["results"]:
                    if r["userId"] == client.user_id:
                        continue
                    print(f"  {r['nickname']:<16} {r['userId']}  {'在线' if r['online'] else '离线'}")
            else:
                print(res)
        elif line.startswith("/chat"):
            uid = line[len("/chat"):].strip()
            # resolve nickname -> userId via search if needed
            res = await client.search(uid)
            for r in res.get("results", []):
                if r["userId"] == client.user_id:
                    continue
                if r["nickname"] == uid or r["userId"] == uid:
                    client.peer = r["userId"]
                    client.peer_pub[r["userId"]] = r["publicKey"]
                    print(f"正在与 {r['nickname']} 聊天")
                    break
            else:
                print("未找到该联系人")
        elif line == "/quit":
            break
        else:
            await client.send_message(line)


async def receive_loop(client: Client):
    while True:
        msg = await client.recv()
        if msg["type"] == "message":
            from_id = msg["from"]
            client.peer_pub[from_id] = msg["fromPublicKey"]
            key = client.derive(msg["fromPublicKey"])
            aad = f"{from_id}|{client.user_id}".encode()
            try:
                text = client.decrypt(key, msg["nonce"], msg["ciphertext"], aad).decode()
                print(f"\n[{msg['fromNickname']}] {text}")
            except Exception as exc:
                print(f"\n[解密失败 from={msg['fromNickname']}: {exc}]")
        elif msg["type"] == "notice":
            print(f"\n(提示) {msg['message']}")
        else:
            print(f"\n(收到) {msg}")


async def main():
    if len(sys.argv) < 3:
        print("用法: python test_client.py ws://127.0.0.1:9000 <昵称>")
        return
    client = Client(sys.argv[1], sys.argv[2])
    await client.connect()
    await asyncio.gather(input_loop(client), receive_loop(client))


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
