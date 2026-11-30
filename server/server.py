"""SecureChat relay server.

End-to-end encrypted chat relay. This server:
  1. registers users (nickname + X25519 public key),
  2. lists online users / searches by nickname,
  3. relays opaque ciphertext between two clients (1:1),
  4. manages groups (membership/owner metadata) and relays group messages to
     online members like a carbon-copy (CC) mechanism,
  5. briefly stores messages for OFFLINE users and delivers them on login,
     deleting them right after delivery,
  6. answers version checks for auto-update.

It never sees plaintext or private keys. Message content is only kept in
memory/file for the short offline-delivery window, then removed.

Protocol additions (JSON text frames over WebSocket):

  client -> server
    list_online     {"type":"list_online"}
    create_group    {"type":"create_group","name":"...","members":["<userId>",...]}
    group_message   {"type":"group_message","groupId":"...",
                     "recipients":[{"to":"<userId>","nonce":"<b64>","ciphertext":"<b64>"},...]}
    list_groups     {"type":"list_groups"}
    add_members     {"type":"add_members","groupId":"...","members":["<userId>",...]}
    dissolve_group  {"type":"dissolve_group","groupId":"..."}
    kick_member     {"type":"kick_member","groupId":"...","userId":"..."}
    transfer_owner  {"type":"transfer_owner","groupId":"...","newOwnerId":"..."}
    check_update    {"type":"check_update","version":"1.0"}

  server -> client
    online_users / group_created / groups_result / group_message
    group_updated  {"type":"group_updated","group":{groupId,name,ownerId,members:[{userId,nickname,publicKey}]}}
    group_removed  {"type":"group_removed","groupId":"..."}
    update         {"type":"update","version":"...","url":"..."}
    no_update      {"type":"no_update"}
"""

import asyncio
import base64
import hashlib
import json
import logging
import secrets
import signal
import ssl
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

import websockets
from websockets.server import WebSocketServerProtocol

from config import (
    HOST,
    PORT,
    TLS_CERT,
    TLS_KEY,
    USERS_FILE,
    MAX_MESSAGE_BYTES,
    LATEST_VERSION,
    UPDATE_URL,
)

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(name)s: %(message)s",
)
log = logging.getLogger("securechat")


# --------------------------------------------------------------------------- #
# Helpers
# --------------------------------------------------------------------------- #

def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def b64d(text: str) -> bytes:
    return base64.b64decode(text)


def is_valid_public_key(pk: str) -> bool:
    try:
        return len(b64d(pk)) == 32
    except Exception:
        return False


def make_user_id(public_key: str) -> str:
    digest = hashlib.sha256(public_key.encode("ascii")).digest()[:12]
    return b64e(digest)


def make_group_id() -> str:
    return secrets.token_hex(6)


# --------------------------------------------------------------------------- #
# Registry (metadata + temporary offline queue; message content is transient)
# --------------------------------------------------------------------------- #

@dataclass
class User:
    user_id: str
    nickname: str
    public_key: str
    ws: Optional[WebSocketServerProtocol] = None

    def online(self) -> bool:
        return self.ws is not None

    def to_dict(self) -> dict:
        return {
            "userId": self.user_id,
            "nickname": self.nickname,
            "publicKey": self.public_key,
            "online": self.online(),
        }


@dataclass
class Group:
    group_id: str
    name: str
    owner_id: str
    members: list  # list[str] of user_ids, includes owner


class Registry:
    def __init__(self, path: str):
        self.path = Path(path)
        self.users: dict[str, User] = {}
        self.groups: dict[str, Group] = {}
        self.offline: dict[str, list[dict]] = {}  # user_id -> queued messages
        self._nicknames: dict[str, str] = {}
        self._lock = asyncio.Lock()
        self._load()

    # ---- persistence ----

    def _load(self) -> None:
        if not self.path.exists():
            return
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            for item in data.get("users", []):
                u = User(item["userId"], item["nickname"], item["publicKey"])
                self.users[u.user_id] = u
                self._nicknames[u.nickname.strip().lower()] = u.user_id
            for item in data.get("groups", []):
                g = Group(item["groupId"], item["name"], item["ownerId"], list(item["members"]))
                self.groups[g.group_id] = g
            self.offline = {k: list(v) for k, v in data.get("offline", {}).items()}
            log.info("loaded %d users, %d groups, %d offline queues from %s",
                     len(self.users), len(self.groups), len(self.offline), self.path)
        except Exception as exc:  # noqa: BLE001
            log.error("failed to load %s: %s", self.path, exc)

    def _save(self) -> None:
        try:
            data = {
                "users": [
                    {"userId": u.user_id, "nickname": u.nickname, "publicKey": u.public_key}
                    for u in self.users.values()
                ],
                "groups": [
                    {"groupId": g.group_id, "name": g.name,
                     "ownerId": g.owner_id, "members": list(g.members)}
                    for g in self.groups.values()
                ],
                "offline": {k: list(v) for k, v in self.offline.items()},
            }
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            tmp.replace(self.path)
        except Exception as exc:  # noqa: BLE001
            log.error("failed to save %s: %s", self.path, exc)

    # ---- users ----

    async def register(self, nickname: str, public_key: str):
        nickname = nickname.strip()
        if not (1 <= len(nickname) <= 32):
            raise ValueError("昵称长度需在 1~32 个字符之间")
        if not is_valid_public_key(public_key):
            raise ValueError("无效的公钥")

        async with self._lock:
            for u in self.users.values():
                if u.public_key == public_key:
                    new_key = nickname.lower()
                    if (new_key != u.nickname.lower()
                            and new_key in self._nicknames
                            and self._nicknames[new_key] != u.user_id):
                        raise ValueError("该昵称已被使用，请换一个")
                    old_key = u.nickname.lower()
                    if self._nicknames.get(old_key) == u.user_id:
                        del self._nicknames[old_key]
                    u.nickname = nickname
                    self._nicknames[new_key] = u.user_id
                    self._save()
                    return u, False
            key = nickname.lower()
            if key in self._nicknames:
                raise ValueError("该昵称已被使用，请换一个")
            user = User(make_user_id(public_key), nickname, public_key)
            self.users[user.user_id] = user
            self._nicknames[key] = user.user_id
            self._save()
            return user, True

    def by_id(self, user_id: str) -> Optional[User]:
        return self.users.get(user_id)

    async def search(self, query: str, limit: int = 100) -> list[dict]:
        q = query.strip().lower()
        out = []
        for u in self.users.values():
            if not q or q in u.nickname.lower():
                out.append(u.to_dict())
                if len(out) >= limit:
                    break
        return out

    async def online_users(self) -> list[dict]:
        return [u.to_dict() for u in self.users.values() if u.online()]

    async def set_online(self, user_id: str, ws) -> None:
        if user_id in self.users:
            self.users[user_id].ws = ws

    async def set_offline(self, user_id: str) -> None:
        if user_id in self.users:
            self.users[user_id].ws = None

    # ---- offline queue ----

    def queue_offline(self, user_id: str, msg: dict) -> None:
        self.offline.setdefault(user_id, []).append(msg)
        self._save()

    def pop_offline(self, user_id: str) -> list[dict]:
        msgs = self.offline.pop(user_id, [])
        if msgs:
            self._save()
        return msgs

    # ---- groups ----

    def group_to_dict(self, group: Group) -> dict:
        members = []
        for uid in group.members:
            u = self.users.get(uid)
            if u is not None:
                members.append({
                    "userId": u.user_id,
                    "nickname": u.nickname,
                    "publicKey": u.public_key,
                })
        return {
            "groupId": group.group_id,
            "name": group.name,
            "ownerId": group.owner_id,
            "members": members,
        }

    async def create_group(self, owner: User, name: str, member_ids: list) -> Group:
        name = name.strip()
        if not (1 <= len(name) <= 32):
            raise ValueError("群名长度需在 1~32 个字符之间")
        members = [owner.user_id]
        for mid in member_ids:
            if mid == owner.user_id:
                continue
            if mid in self.users and mid not in members:
                members.append(mid)
        async with self._lock:
            group = Group(make_group_id(), name, owner.user_id, members)
            self.groups[group.group_id] = group
            self._save()
            return group

    def groups_of(self, user_id: str) -> list[Group]:
        return [g for g in self.groups.values() if user_id in g.members]

    async def add_members(self, actor: User, group: Group, member_ids: list) -> None:
        async with self._lock:
            if actor.user_id not in group.members:
                raise ValueError("你不在群内")
            added = False
            for mid in member_ids:
                if mid in self.users and mid not in group.members:
                    group.members.append(mid)
                    added = True
            if added:
                self._save()

    async def kick_member(self, actor: User, group: Group, user_id: str):
        async with self._lock:
            if actor.user_id != group.owner_id:
                raise ValueError("只有群主可以踢人")
            if user_id not in group.members:
                raise ValueError("该用户不在群内")
            if user_id == group.owner_id:
                raise ValueError("不能踢出群主")
            group.members.remove(user_id)
            self._save()

    async def transfer_owner(self, actor: User, group: Group, new_owner_id: str):
        async with self._lock:
            if actor.user_id != group.owner_id:
                raise ValueError("只有群主可以转让群主")
            if new_owner_id not in group.members:
                raise ValueError("新群主必须在群内")
            group.owner_id = new_owner_id
            self._save()

    async def dissolve_group(self, actor: User, group: Group):
        async with self._lock:
            if actor.user_id != group.owner_id:
                raise ValueError("只有群主可以解散群")
            del self.groups[group.group_id]
            self._save()


# --------------------------------------------------------------------------- #
# Protocol helpers
# --------------------------------------------------------------------------- #

async def send(ws, obj: dict) -> None:
    await ws.send(json.dumps(obj, ensure_ascii=False))


async def send_error(ws, message: str) -> None:
    await send(ws, {"type": "error", "message": message})


async def broadcast_to_group(registry: Registry, group: Group, obj: dict) -> None:
    for uid in group.members:
        u = registry.by_id(uid)
        if u is not None and u.online():
            await send(u.ws, obj)


# --------------------------------------------------------------------------- #
# Handlers
# --------------------------------------------------------------------------- #

async def handle_register(ws, registry: Registry, msg: dict):
    nickname = str(msg.get("nickname", ""))
    public_key = str(msg.get("publicKey", ""))
    try:
        user, created = await registry.register(nickname, public_key)
    except ValueError as exc:
        await send_error(ws, str(exc))
        return None
    await registry.set_online(user.user_id, ws)
    await send(ws, {
        "type": "registered",
        "userId": user.user_id,
        "nickname": user.nickname,
        "created": created,
    })
    # Deliver any messages queued while this user was offline.
    pending = registry.pop_offline(user.user_id)
    for m in pending:
        await send(ws, m)
    if pending:
        log.info("delivered %d queued messages to %s", len(pending), user.user_id)
    log.info("user %s (%s) %s", user.user_id, user.nickname,
             "registered" if created else "logged in")
    return user


async def handle_search(ws, registry: Registry, msg: dict) -> None:
    results = await registry.search(str(msg.get("query", "")))
    await send(ws, {"type": "search_result", "results": results})


async def handle_list_online(ws, registry: Registry) -> None:
    await send(ws, {"type": "online_users", "users": await registry.online_users()})


async def handle_message(ws, registry: Registry, sender: User, msg: dict) -> None:
    to = str(msg.get("to", ""))
    nonce = str(msg.get("nonce", ""))
    ciphertext = str(msg.get("ciphertext", ""))
    if not to or not nonce or not ciphertext:
        await send_error(ws, "消息字段不完整")
        return
    if len(ciphertext) > MAX_MESSAGE_BYTES:
        await send_error(ws, "消息过大")
        return
    target = registry.by_id(to)
    if target is None:
        await send_error(ws, "联系人不存在")
        return
    relay = {
        "type": "message",
        "from": sender.user_id,
        "fromNickname": sender.nickname,
        "fromPublicKey": sender.public_key,
        "nonce": nonce,
        "ciphertext": ciphertext,
        "ts": int(time.time()),
    }
    if target.online():
        await send(target.ws, relay)
    else:
        # Queue for delivery when the recipient comes back online.
        registry.queue_offline(to, relay)


async def handle_create_group(ws, registry: Registry, sender: User, msg: dict) -> None:
    name = str(msg.get("name", ""))
    member_ids = [str(x) for x in msg.get("members", [])]
    try:
        group = await registry.create_group(sender, name, member_ids)
    except ValueError as exc:
        await send_error(ws, str(exc))
        return
    await send(ws, {"type": "group_created", "group": registry.group_to_dict(group)})
    log.info("group %s (%s) created by %s", group.group_id, group.name, sender.user_id)


async def handle_group_message(ws, registry: Registry, sender: User, msg: dict) -> None:
    group_id = str(msg.get("groupId", ""))
    recipients = msg.get("recipients", [])
    group = registry.groups.get(group_id)
    if group is None or sender.user_id not in group.members:
        await send_error(ws, "群不存在或你不在群内")
        return
    for r in recipients:
        to = str(r.get("to", ""))
        if to == sender.user_id or to not in group.members:
            continue
        target = registry.by_id(to)
        if target is None:
            continue
        gmsg = {
            "type": "group_message",
            "from": sender.user_id,
            "fromNickname": sender.nickname,
            "fromPublicKey": sender.public_key,
            "groupId": group_id,
            "nonce": str(r.get("nonce", "")),
            "ciphertext": str(r.get("ciphertext", "")),
            "ts": int(time.time()),
        }
        if target.online():
            await send(target.ws, gmsg)
        else:
            registry.queue_offline(to, gmsg)


async def handle_list_groups(ws, registry: Registry, sender: User) -> None:
    groups = [registry.group_to_dict(g) for g in registry.groups_of(sender.user_id)]
    await send(ws, {"type": "groups_result", "groups": groups})


async def handle_add_members(ws, registry: Registry, sender: User, msg: dict) -> None:
    group = registry.groups.get(str(msg.get("groupId", "")))
    if group is None:
        await send_error(ws, "群不存在")
        return
    member_ids = [str(x) for x in msg.get("members", [])]
    try:
        await registry.add_members(sender, group, member_ids)
    except ValueError as exc:
        await send_error(ws, str(exc))
        return
    await broadcast_to_group(registry, group, {
        "type": "group_updated", "group": registry.group_to_dict(group),
    })


async def handle_kick_member(ws, registry: Registry, sender: User, msg: dict) -> None:
    group = registry.groups.get(str(msg.get("groupId", "")))
    if group is None:
        await send_error(ws, "群不存在")
        return
    target_id = str(msg.get("userId", ""))
    try:
        await registry.kick_member(sender, group, target_id)
    except ValueError as exc:
        await send_error(ws, str(exc))
        return
    await broadcast_to_group(registry, group, {
        "type": "group_updated", "group": registry.group_to_dict(group),
    })
    kicked = registry.by_id(target_id)
    if kicked is not None and kicked.online():
        await send(kicked.ws, {"type": "group_removed", "groupId": group.group_id})
    log.info("user %s kicked %s from group %s", sender.user_id, target_id, group.group_id)


async def handle_transfer_owner(ws, registry: Registry, sender: User, msg: dict) -> None:
    group = registry.groups.get(str(msg.get("groupId", "")))
    if group is None:
        await send_error(ws, "群不存在")
        return
    new_owner = str(msg.get("newOwnerId", ""))
    try:
        await registry.transfer_owner(sender, group, new_owner)
    except ValueError as exc:
        await send_error(ws, str(exc))
        return
    await broadcast_to_group(registry, group, {
        "type": "group_updated", "group": registry.group_to_dict(group),
    })
    log.info("group %s owner transferred to %s", group.group_id, new_owner)


async def handle_dissolve_group(ws, registry: Registry, sender: User, msg: dict) -> None:
    group = registry.groups.get(str(msg.get("groupId", "")))
    if group is None:
        await send_error(ws, "群不存在")
        return
    gid = group.group_id
    members = list(group.members)
    try:
        await registry.dissolve_group(sender, group)
    except ValueError as exc:
        await send_error(ws, str(exc))
        return
    for uid in members:
        u = registry.by_id(uid)
        if u is not None and u.online():
            await send(u.ws, {"type": "group_removed", "groupId": gid})
    log.info("group %s dissolved by %s", gid, sender.user_id)


async def handle_check_update(ws, registry: Registry, msg: dict) -> None:
    version = str(msg.get("version", ""))
    if UPDATE_URL and version != LATEST_VERSION:
        await send(ws, {"type": "update", "version": LATEST_VERSION, "url": UPDATE_URL})
    else:
        await send(ws, {"type": "no_update"})


# --------------------------------------------------------------------------- #
# Connection lifecycle
# --------------------------------------------------------------------------- #

async def handler(ws: WebSocketServerProtocol) -> None:
    user: Optional[User] = None
    try:
        async for raw in ws:
            try:
                msg = json.loads(raw)
            except json.JSONDecodeError:
                await send_error(ws, "无效的 JSON")
                continue
            if not isinstance(msg, dict):
                await send_error(ws, "无效的消息")
                continue

            mtype = msg.get("type")
            if mtype == "register":
                user = await handle_register(ws, registry, msg)
            elif user is None:
                await send_error(ws, "请先注册")
            elif mtype == "search":
                await handle_search(ws, registry, msg)
            elif mtype == "list_online":
                await handle_list_online(ws, registry)
            elif mtype == "message":
                await handle_message(ws, registry, user, msg)
            elif mtype == "create_group":
                await handle_create_group(ws, registry, user, msg)
            elif mtype == "group_message":
                await handle_group_message(ws, registry, user, msg)
            elif mtype == "list_groups":
                await handle_list_groups(ws, registry, user)
            elif mtype == "add_members":
                await handle_add_members(ws, registry, user, msg)
            elif mtype == "kick_member":
                await handle_kick_member(ws, registry, user, msg)
            elif mtype == "transfer_owner":
                await handle_transfer_owner(ws, registry, user, msg)
            elif mtype == "dissolve_group":
                await handle_dissolve_group(ws, registry, user, msg)
            elif mtype == "check_update":
                await handle_check_update(ws, registry, msg)
            else:
                await send_error(ws, "未知的消息类型")
    except websockets.ConnectionClosed:
        pass
    finally:
        if user is not None:
            await registry.set_offline(user.user_id)
            log.info("user %s disconnected", user.user_id)


async def main() -> None:
    global registry
    registry = Registry(USERS_FILE)

    stop = asyncio.Future()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set_result, None)
        except NotImplementedError:
            pass

    ssl_ctx = None
    if TLS_CERT and TLS_KEY:
        ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ssl_ctx.load_cert_chain(TLS_CERT, TLS_KEY)

    async with websockets.serve(handler, HOST, PORT, ssl=ssl_ctx, max_size=MAX_MESSAGE_BYTES):
        scheme = "wss" if ssl_ctx else "ws"
        log.info("SecureChat relay listening on %s://%s:%d", scheme, HOST, PORT)
        await stop


registry: Registry


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
