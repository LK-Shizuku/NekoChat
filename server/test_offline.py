import asyncio
import base64
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import websockets

import server as srv

TEST_PORT = 9913
USERS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "users_test.json")


def make_pub():
    return base64.b64encode(os.urandom(32)).decode()


async def register(url, name, pub):
    ws = await websockets.connect(url)
    await ws.send(json.dumps({"type": "register", "nickname": name, "publicKey": pub}))
    msg = json.loads(await ws.recv())
    assert msg["type"] == "registered", msg
    return ws, msg["userId"]


async def recv(ws):
    return json.loads(await ws.recv())


async def run():
    if os.path.exists(USERS_FILE):
        os.remove(USERS_FILE)
    srv.registry = srv.Registry(USERS_FILE)
    url = f"ws://127.0.0.1:{TEST_PORT}"
    async with websockets.serve(srv.handler, "127.0.0.1", TEST_PORT, max_size=srv.MAX_MESSAGE_BYTES):
        pub_a, pub_b, pub_c = make_pub(), make_pub(), make_pub()
        a, aid = await register(url, "alice", pub_a)
        b, bid = await register(url, "bob", pub_b)
        c, cid = await register(url, "carol", pub_c)

        # 1) offline queue: bob goes offline, alice messages him
        await b.close()
        nonce = base64.b64encode(b"0" * 12).decode()
        ct = base64.b64encode(b"y" * 64).decode()
        await a.send(json.dumps({"type": "message", "to": bid, "nonce": nonce, "ciphertext": ct}))

        # bob reconnects with the same key -> queued message is delivered
        b2, bid2 = await register(url, "bob", pub_b)
        assert bid2 == bid
        qm = await recv(b2)
        assert qm["type"] == "message" and qm["from"] == aid and qm["nonce"] == nonce, qm
        print("offline queue OK")

        # 2) create group then add carol
        await a.send(json.dumps({"type": "create_group", "name": "g", "members": [bid]}))
        gc = await recv(a)
        gid = gc["group"]["groupId"]
        assert gc["type"] == "group_created"

        await a.send(json.dumps({"type": "add_members", "groupId": gid, "members": [cid]}))
        upa = await recv(a)
        assert upa["type"] == "group_updated" and cid in [m["userId"] for m in upa["group"]["members"]]
        upb = await recv(b2)
        upc = await recv(c)
        print("add_members OK")

        # 3) dissolve
        await a.send(json.dumps({"type": "dissolve_group", "groupId": gid}))
        ra = await recv(a)
        rb = await recv(b2)
        rc = await recv(c)
        assert ra["type"] == "group_removed" and rb["type"] == "group_removed" and rc["type"] == "group_removed"
        print("dissolve_group OK")

        # 4) check_update (UPDATE_URL empty -> no_update)
        await a.send(json.dumps({"type": "check_update", "version": "1.0"}))
        cu = await recv(a)
        assert cu["type"] == "no_update", cu
        print("check_update OK")

        print("OFFLINE/GROUP/UPDATE TEST PASSED")

        await a.close()
        await b2.close()
        await c.close()


asyncio.run(run())
