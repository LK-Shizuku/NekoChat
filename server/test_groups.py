import asyncio
import base64
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import websockets

import server as srv

TEST_PORT = 9912
USERS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "users_test.json")


async def register(url, name):
    ws = await websockets.connect(url)
    pub = base64.b64encode(os.urandom(32)).decode()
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
        a, aid = await register(url, "alice")
        b, bid = await register(url, "bob")
        c, cid = await register(url, "carol")

        # 1) online users
        await a.send(json.dumps({"type": "list_online"}))
        ou = await recv(a)
        assert ou["type"] == "online_users"
        assert {u["userId"] for u in ou["users"]} == {aid, bid, cid}
        print("online_users OK")

        # 2) create group (alice owner, members alice/bob/carol)
        await a.send(json.dumps({"type": "create_group", "name": "测试群", "members": [bid, cid]}))
        gc = await recv(a)
        assert gc["type"] == "group_created", gc
        g = gc["group"]
        gid = g["groupId"]
        assert g["ownerId"] == aid
        assert {m["userId"] for m in g["members"]} == {aid, bid, cid}
        print("create_group OK, groupId=", gid)

        # 3) bob lists groups
        await b.send(json.dumps({"type": "list_groups"}))
        bg = await recv(b)
        assert any(x["groupId"] == gid for x in bg["groups"])
        print("list_groups OK")

        # 4) alice CC a group message to bob + carol
        nonce = base64.b64encode(b"0" * 12).decode()
        ct = base64.b64encode(b"x" * 64).decode()
        await a.send(json.dumps({"type": "group_message", "groupId": gid, "recipients": [
            {"to": bid, "nonce": nonce, "ciphertext": ct},
            {"to": cid, "nonce": nonce, "ciphertext": ct},
        ]}))
        mb = await recv(b)
        mc = await recv(c)
        assert mb["type"] == "group_message" and mb["groupId"] == gid and mb["from"] == aid
        assert mc["type"] == "group_message" and mc["groupId"] == gid
        print("group_message CC relay OK")

        # 5) alice kicks bob
        await a.send(json.dumps({"type": "kick_member", "groupId": gid, "userId": bid}))
        rb = await recv(b)
        assert rb["type"] == "group_removed" and rb["groupId"] == gid
        uc = await recv(c)
        assert uc["type"] == "group_updated" and bid not in [m["userId"] for m in uc["group"]["members"]]
        ua1 = await recv(a)
        assert ua1["type"] == "group_updated"
        print("kick_member OK")

        # 6) alice transfers owner to carol
        await a.send(json.dumps({"type": "transfer_owner", "groupId": gid, "newOwnerId": cid}))
        ua2 = await recv(a)
        uc2 = await recv(c)
        assert ua2["type"] == "group_updated" and ua2["group"]["ownerId"] == cid
        assert uc2["type"] == "group_updated" and uc2["group"]["ownerId"] == cid
        print("transfer_owner OK")

        print("GROUP TEST PASSED")

        await a.close()
        await b.close()
        await c.close()


asyncio.run(run())
