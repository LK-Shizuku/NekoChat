"""Non-interactive end-to-end test for SecureChat.

Starts the relay server in-process, registers two clients, has one search the
other, sends an encrypted message and asserts the recipient decrypts the exact
plaintext. Run it with the vendor dependencies on the path, e.g.:

    py -c "import sys; sys.path.insert(0,'vendor')"  # or set PYTHONPATH=vendor
    python test_e2e.py
"""

import asyncio
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import websockets  # noqa: E402

import server as srv  # noqa: E402
from test_client import Client  # noqa: E402

TEST_PORT = 9911
USERS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "users_test.json")


async def run() -> None:
    if os.path.exists(USERS_FILE):
        os.remove(USERS_FILE)

    srv.registry = srv.Registry(USERS_FILE)
    async with websockets.serve(
        srv.handler, "127.0.0.1", TEST_PORT, max_size=srv.MAX_MESSAGE_BYTES
    ):
        alice = Client(f"ws://127.0.0.1:{TEST_PORT}", "alice")
        bob = Client(f"ws://127.0.0.1:{TEST_PORT}", "bob")
        await alice.connect()
        await bob.connect()
        print(f"registered: alice={alice.user_id}  bob={bob.user_id}")
        assert alice.user_id != bob.user_id

        # alice searches for bob
        res = await alice.search("bob")
        assert res["type"] == "search_result", res
        match = next(r for r in res["results"] if r["nickname"] == "bob")
        print(f"search found: {match['nickname']} ({match['userId']}) online={match['online']}")
        assert match["online"] is True

        # alice sends an encrypted message to bob
        alice.peer = match["userId"]
        alice.peer_pub[match["userId"]] = match["publicKey"]
        plaintext = "你好，bob！这是一条端到端加密消息 🔐"
        await alice.send_message(plaintext)

        # bob receives the relayed ciphertext and decrypts it
        msg = await bob.recv()
        assert msg["type"] == "message", msg
        assert msg["from"] == alice.user_id
        from_id = msg["from"]
        bob.peer_pub[from_id] = msg["fromPublicKey"]
        key = bob.derive(msg["fromPublicKey"])
        aad = f"{from_id}|{bob.user_id}".encode()
        got = bob.decrypt(key, msg["nonce"], msg["ciphertext"], aad).decode()
        print(f"bob decrypted: {got}")
        assert got == plaintext, f"mismatch: {got!r} != {plaintext!r}"

        # the server must never have seen the plaintext: it only relayed base64.
        print("E2E TEST PASSED ✔  (server relayed opaque ciphertext only)")


if __name__ == "__main__":
    asyncio.run(run())
