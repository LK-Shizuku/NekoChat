# NekoChat — 端到端加密聊天软件

一个**端到端加密（E2EE）**聊天系统，支持单聊、群聊、离线消息、在线状态、消息推送与自动更新。

- **服务器端**：Linux + Python（WebSocket 中继），只转发密文；聊天记录不落盘（离线消息仅短暂暂存、送达即删）。
- **客户端**：Android（Kotlin + Jetpack Compose + Material 3）。
- **介绍/下载页**：`web/index.html`，已上线。

## 下载地址

- 介绍页 / 下载：**https://www.lk-shizuku.top/**
- 直链 APK：**https://www.lk-shizuku.top/NekoChat.apk**
- 服务器连接地址：`ws://185.243.42.80:9000`

## 功能特性

| 功能 | 说明 |
|------|------|
| 端到端加密 | X25519 密钥交换 + HKDF-SHA256 + AES-256-GCM，私钥只在本机 |
| 一对一聊天 | 搜索/在线列表发起，聊天记录仅存本机 |
| 群聊 | 建群、拉人、转让群主、踢人、解散；群消息逐成员加密「抄送」 |
| 离线消息 | 对方离线时服务器暂存密文，上线后自动推送并删除 |
| 在线状态 | 实时在线列表 + 已聊联系人离线仍显示 |
| 消息推送 | 前台服务保活 + 系统通知 + 未读角标 |
| 自动更新 | 客户端登录后比对版本号，服务器推送更新链接 |

## 目录结构

```
聊天软件/
├── server/                  # Linux 服务器端（Python）
│   ├── server.py            # 中继服务器主程序（含群组/离线队列/版本检查）
│   ├── config.py            # 配置（环境变量）
│   ├── requirements.txt
│   ├── run.sh               # 一键运行
│   ├── chat.service         # systemd 单元示例
│   ├── test_client.py       # 命令行交互测试客户端
│   ├── test_e2e.py          # 自动化端到端测试
│   ├── test_groups.py       # 群组功能测试
│   └── test_offline.py      # 离线消息/拉人/解散/版本检查测试
├── android/                 # 安卓客户端（Kotlin + Compose）
│   └── app/src/main/...
├── web/                     # 介绍页 + 下载页（index.html）
│   └── index.html
├── README.md
└── .gitignore
```

## 加密方案（两端一致）

| 步骤 | 算法 | 说明 |
|------|------|------|
| 密钥交换 | **X25519**（Bouncy Castle） | 首次启动生成永久密钥对，公钥注册到服务器 |
| 密钥派生 | **HKDF-SHA256** | `key = HKDF(shared, salt=0^32, info="secure-chat-v1", 32B)` |
| 消息加密 | **AES-256-GCM** | 每次随机 12 字节 nonce，128 位标签，`ct‖tag` |
| 群聊 | 逐成员加密 | 群消息对每个成员用各自会话密钥加密一份（AAD 绑定群+收发者） |

服务器只存**昵称 + 公钥 + 群元数据**；私钥只在各自设备；密文对服务器不可读。

## 协议要点（WebSocket + JSON）

客户端 → 服务器：`register` / `search` / `list_online` / `message` / `create_group` /
`group_message` / `list_groups` / `add_members` / `kick_member` / `transfer_owner` /
`dissolve_group` / `check_update`。

- 中继消息里的 `from` 由服务器根据已认证连接填写，客户端无法伪造。
- 转发消息附带发送方公钥，收到即可算出会话密钥。
- 离线消息：服务器暂存密文，用户上线时推送后删除。

## 服务器部署（Linux）

```bash
cd server
./run.sh        # 自动建 venv、装依赖、启动（默认 0.0.0.0:9000）
```

生产环境用 systemd（见 `chat.service`）；WebSocket 明文可用，生产建议 nginx 反代 `wss://`。

### 配置（环境变量）

| 变量 | 默认 | 说明 |
|------|------|------|
| `CHAT_HOST` / `CHAT_PORT` | `0.0.0.0` / `9000` | 监听地址/端口 |
| `CHAT_USERS_FILE` | `users.json` | 用户/群/离线队列元数据文件 |
| `CHAT_MAX_MESSAGE_BYTES` | `262144` | 单条密文长度上限 |
| `CHAT_TLS_CERT` / `CHAT_TLS_KEY` | 空 | 直接跑 `wss://` |
| `CHAT_LATEST_VERSION` | `1.0` | 客户端应更新的最新版本号 |
| `CHAT_UPDATE_URL` | 空 | 更新下载链接；设为空则关闭自动更新 |

## 安卓客户端构建

用 Android Studio 打开 `android/`（或用 `./gradlew assembleDebug`）。

- 要求：JDK 17、Android SDK（compileSdk 34）、minSdk 26。
- 发布签名：`app/build.gradle` 里 `signingConfigs.release`（本机 keystore）。
- 版本号：`defaultConfig.versionName`（自动更新靠它比对）。

> Windows 注意：项目路径不要含中文，否则 AGP/Kotlin 会报错；请放在纯英文路径（如 `SecureChat`）再打开。

## 测试

```bash
cd server && ./run.sh
.venv/bin/python test_client.py ws://127.0.0.1:9000 alice   # 交互式
.venv/bin/python test_e2e.py                                # 端到端
.venv/bin/python test_groups.py                             # 群组
.venv/bin/python test_offline.py                            # 离线消息/拉人/解散/版本检查
```

## 安全边界

- ✅ 服务器不存聊天记录、看不到明文；离线消息仅短暂暂存密文。
- ✅ 端到端加密（X25519 + HKDF + AES-256-GCM）。
- ⚠️ 信任首用（TOFU）：未校验对方公钥指纹，生产建议加「安全码」核对。
- ⚠️ 私钥存于 `SharedPreferences`，演示可用，生产建议迁 Android Keystore。
- ⚠️ 昵称注册无口令认证，仅靠密钥对识别身份。
