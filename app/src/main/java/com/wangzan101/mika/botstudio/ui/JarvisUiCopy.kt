package com.wangzan101.mika.botstudio.ui

/**
 * UI copy for the Bot Studio Jarvis mobile screen, pairing dialog, and 45-Bot drawer.
 * Kept in Kotlin (like [com.wangzan101.mika.about.ui.AboutCopy] and [com.wangzan101.mika.chat.ui.ChatCopy])
 * so `app/src/main/res/values/strings*.xml` and `StringResourcesTest` stay untouched.
 */
internal object JarvisUiCopy {
    const val HEADER_TITLE = "Bot Studio"
    const val STATUS_CONNECTING = "Connecting"
    const val STATUS_ONLINE = "Online"
    const val STATUS_OFFLINE = "Offline"
    const val STATUS_PAUSED = "Paused"
    const val STATUS_SLEEP_8S = "8s Sleep"
    const val STATUS_UNPAIRED = "Unpaired"
    const val STATUS_LOCAL_ISOLATED = "Local Isolated"
    const val STATUS_UNKNOWN_OUTCOME = "Unknown Outcome"

    const val TRANSPORT_LAN = "LAN"
    const val TRANSPORT_TAILSCALE = "Tailscale"

    const val ACTION_PAIR = "Pair"
    const val ACTION_PAIRED = "Host"
    const val ACTION_UNPAIR = "Unpair"
    const val ACTION_CONNECT = "Connect"
    const val ACTION_RECONNECT = "Reconnect"
    const val ACTION_CANCEL = "Cancel"
    const val ACTION_CLOSE = "Close"
    const val ACTION_DONE = "Done"
    const val ACTION_DISMISS = "Dismiss"
    const val ACTION_SWITCH_TO_LOCAL = "Local"
    const val ACTION_SWITCH_TO_DESKTOP = "Desktop"
    const val ACTION_ESTOP = "E-Stop"
    const val ACTION_ESTOP_ALL = "P0 Stop All"
    const val ACTION_STOP = "Stop"
    const val ACTION_APPROVE = "Approve"
    const val ACTION_DENY = "Deny"
    const val ACTION_APPROVING = "Signing..."
    const val ACTION_OPEN_DRAWER = "Bots"
    const val ACTION_SCREEN_PIP = "Screen"
    const val ACTION_EXPAND = "Expand"
    const val ACTION_COLLAPSE = "Collapse"

    const val PIP_DESKTOP = "Desktop Virtual Screen"
    const val PIP_PHONE = "Phone Background Screen"
    const val PIP_DESKTOP_WAITING = "Waiting for Desktop virtual screen frame..."
    const val PIP_DESKTOP_OFFLINE = "Connect to Desktop to stream virtual screen."
    const val PIP_PHONE_EMPTY = "No active phone background screen."

    const val BANNER_OFFLINE_DRAFT =
        "Desktop is offline. Your single draft is held locally only and will NOT auto-replay on reconnect."
    const val BANNER_UNKNOWN_OUTCOME =
        "Interrupted turn or task has unknown outcome and will NOT auto-replay. Review status or retry manually."
    const val BANNER_LOCAL_ISOLATED =
        "Isolated Local Mode active — running on-device PersonalAgent only (zero Desktop sync or dual-brain merge)."
    const val BANNER_SLEEP_WARNING =
        "Desktop heartbeat missed (>8s sleep/disconnect). Active turns will not auto-replay."

    const val WELCOME_UNPAIRED_TITLE = "Pair with Bot Studio Desktop"
    const val WELCOME_UNPAIRED_BODY =
        "Scan the pairing QR code or paste an openbot:// link from Bot Studio Desktop over LAN or Tailscale. Zero API keys are stored on your phone."
    const val WELCOME_READY_TITLE = "Jarvis Connected"
    const val WELCOME_READY_BODY =
        "Send a message to your primary Bot, or type @ to mention any Desktop, Codex, or remote Node Bot."

    const val DRAWER_TITLE = "Bot Roster"
    const val DRAWER_SEARCH_HINT = "Filter bots or hosts"
    const val DRAWER_EMPTY = "No bots reported by Desktop yet."
    const val DRAWER_PRIMARY_BADGE = "Primary"
    const val DRAWER_NODE_BADGE = "Node"
    const val DRAWER_MENTION_BUTTON = "@Mention"
    const val DRAWER_AUTO_BOT = "Auto (Desktop Primary)"

    const val PAIRING_TITLE = "Desktop Pairing"
    const val PAIRING_TAB_QR = "Scan QR"
    const val PAIRING_TAB_LINK = "Paste Link"
    const val PAIRING_TAB_MANUAL = "Manual Host"
    const val PAIRING_SCAN_HINT = "Point camera at the Bot Studio Desktop QR code"
    const val PAIRING_CHOOSE_IMAGE = "Choose QR Image"
    const val PAIRING_CAMERA_PERMISSION = "Allow Camera to Scan QR"
    const val PAIRING_CAMERA_UNAVAILABLE = "Camera preview unavailable; choose a QR image or paste the link."
    const val PAIRING_LINK_LABEL = "Pairing Link"
    const val PAIRING_LINK_PLACEHOLDER = "openbot://pair?url=https://... or https://.../phone/#pair=..."
    const val PAIRING_ORIGIN_LABEL = "Desktop Origin (LAN or Tailscale)"
    const val PAIRING_ORIGIN_PLACEHOLDER = "https://192.168.1.20:3847 or https://host.ts.net:3847"
    const val PAIRING_TOKEN_LABEL = "Pairing Token"
    const val PAIRING_TOKEN_PLACEHOLDER = "43-character token"
    const val PAIRING_SPKI_LABEL = "SPKI Pin (optional)"
    const val PAIRING_SPKI_PLACEHOLDER = "Base64 SHA-256 SPKI pin"
    const val PAIRING_DEVICE_LABEL = "Device Name"
    const val PAIRING_ZERO_KEYS_NOTE = "Zero Desktop API keys are transferred or stored on Android."

    const val APPROVAL_RISK_PREFIX = "Risk"
    const val APPROVAL_EXPIRED = "Expired"
}
