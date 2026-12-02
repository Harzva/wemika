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

    // Dual-Mode QR Pairing & PhoneBot control
    const val ROLE_CLIENT_TITLE = "Bot Client"
    const val ROLE_CLIENT_DESC =
        "Connect Bot Studio Bots to this phone. Zero accessibility permissions needed; remote phone control stays disabled."
    const val ROLE_PHONEBOT_TITLE = "PhoneBot"
    const val ROLE_PHONEBOT_DESC =
        "Connect this phone wirelessly as a PhoneBot node for Bot Studio. Requires Accessibility and Background Virtual Screen."
    const val ROLE_DUAL_TITLE = "Dual Mode"
    const val ROLE_DUAL_DESC =
        "Enable both Bot Client and wireless PhoneBot in one scan. You can downgrade below or pause PhoneBot anytime."

    const val PAIRING_CONFIRM_TITLE = "Confirm Pairing Mode"
    const val PAIRING_CONFIRM_BUTTON = "Confirm & Pair"
    const val PAIRING_CONFIRM_LATER_BUTTON = "Pair & Enable Later"
    const val PAIRING_CONFIRM_BACK = "Back"
    const val PAIRING_DUAL_CLIENT_TOGGLE = "Connect Desktop Bots"
    const val PAIRING_DUAL_CLIENT_HINT = "Chat with Desktop Bots, view screens, and approve actions."
    const val PAIRING_DUAL_PHONEBOT_TOGGLE = "Enable Wireless PhoneBot"
    const val PAIRING_DUAL_PHONEBOT_HINT = "Allow Bot Studio Desktop to run tasks on this phone wirelessly."
    const val PAIRING_DOWNGRADE_CLIENT_NOTE = "Downgraded to Bot Client only — zero accessibility permissions required."
    const val PAIRING_DOWNGRADE_PHONEBOT_NOTE = "Downgraded to PhoneBot only — Desktop Bot chat will be disabled."

    const val PERM_SECTION_TITLE = "Phone Control Permissions"
    const val PERM_A11Y_LABEL = "Accessibility Service"
    const val PERM_SHELL_LABEL = "Background Virtual Screen"
    const val PERM_STATUS_READY = "Ready"
    const val PERM_STATUS_REQUIRED = "Required"
    const val PERM_ACTION_A11Y = "Enable Accessibility"
    const val PERM_ACTION_SHELL = "Setup Virtual Screen"
    const val PERM_DEFERRED_HINT =
        "Complete both steps above to activate PhoneBot right away, or tap Pair & Enable Later to pair with PhoneBot paused."

    const val PHONEBOT_TOGGLE_TITLE = "Wireless PhoneBot"
    const val PHONEBOT_TOGGLE_DESC = "Pause or resume wireless phone control without re-pairing."
    const val PHONEBOT_STATE_ACTIVE = "PhoneBot ON"
    const val PHONEBOT_STATE_PAUSED = "PhoneBot Paused"
    const val PHONEBOT_STATE_REVOKED = "Desktop Paused"
    const val PHONEBOT_STATE_NEEDS_PERM = "PhoneBot Setup"
    const val PHONEBOT_REVOKED_HINT =
        "Paused on Desktop. Re-enable PhoneBot for this device in Bot Studio Desktop settings."
    const val PHONEBOT_SETUP_ACTION = "Setup Permissions"

    const val BANNER_PHONEBOT_ONLY =
        "PhoneBot-only mode active. Desktop Bot chat is disabled; run phone tasks directly from Bot Studio Desktop."
    const val BANNER_PHONEBOT_PERMISSIONS =
        "Wireless PhoneBot is enabled, but Accessibility or Background Virtual Screen is not ready yet."

    const val WELCOME_PHONEBOT_TITLE = "Wireless PhoneBot Linked"
    const val WELCOME_PHONEBOT_BODY =
        "This phone is paired with Bot Studio Desktop as a wireless PhoneBot node. You can pause PhoneBot or trigger E-Stop anytime from the top bar."
}
