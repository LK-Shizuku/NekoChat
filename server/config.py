"""SecureChat relay server configuration.

Every setting can be overridden with an environment variable, which is the
recommended way to configure a systemd deployment (see chat.service).
"""

import os

# Listening address/port. Bind 0.0.0.0 to accept connections from any host.
HOST = os.environ.get("CHAT_HOST", "0.0.0.0")
PORT = int(os.environ.get("CHAT_PORT", "9000"))

# Optional direct TLS (wss://). If both paths are set, the server speaks wss
# itself. If you terminate TLS at nginx (recommended), leave these empty and
# run plain ws on localhost only.
TLS_CERT = os.environ.get("CHAT_TLS_CERT", "")
TLS_KEY = os.environ.get("CHAT_TLS_KEY", "")

# User registry + group metadata + offline queue are stored in this file.
# Chat message *content* is only kept briefly for offline delivery, then removed.
USERS_FILE = os.environ.get("CHAT_USERS_FILE", "users.json")

# Upper bound for a single relayed ciphertext payload (base64 text length).
MAX_MESSAGE_BYTES = int(os.environ.get("CHAT_MAX_MESSAGE_BYTES", str(256 * 1024)))

# Auto-update: the version clients should be on, and the download URL to send
# them when their reported version differs. Set UPDATE_URL empty to disable.
LATEST_VERSION = os.environ.get("CHAT_LATEST_VERSION", "1.0")
UPDATE_URL = os.environ.get("CHAT_UPDATE_URL", "")
